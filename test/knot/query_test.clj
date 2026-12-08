(ns knot.query-test
  (:require [clojure.test :refer [deftest is testing]]
            [knot.query :as query]))

(def ^:private terminal-statuses #{"closed"})

(def ^:private sample-tickets
  [{:frontmatter {:id "a" :status "open"}}
   {:frontmatter {:id "b" :status "in_progress"}}
   {:frontmatter {:id "c" :status "closed"}}])

(deftest non-terminal-test
  (testing "non-terminal filters out tickets whose status is in terminal-statuses"
    (let [result (query/non-terminal sample-tickets terminal-statuses)
          ids    (set (map #(get-in % [:frontmatter :id]) result))]
      (is (= #{"a" "b"} ids))))

  (testing "non-terminal with multiple terminal statuses excludes them all"
    (let [result (query/non-terminal sample-tickets #{"closed" "in_progress"})
          ids    (set (map #(get-in % [:frontmatter :id]) result))]
      (is (= #{"a"} ids))))

  (testing "non-terminal returns an empty seq when given an empty input"
    (is (empty? (query/non-terminal [] terminal-statuses))))

  (testing "non-terminal preserves input order"
    (let [result (query/non-terminal sample-tickets terminal-statuses)]
      (is (= ["a" "b"] (mapv #(get-in % [:frontmatter :id]) result))))))

(defn- ticket
  "Test helper: build a ticket map from id, status, deps, and optional kvs."
  [id status deps & {:as extras}]
  {:frontmatter (merge {:id id :status status :deps deps} extras)
   :body        (str "# " id "\n")})

(deftest would-create-cycle?-test
  (testing "self-loop: from = to returns the offending path"
    (let [tickets [(ticket "a" "open" [])]]
      (is (= ["a" "a"] (query/would-create-cycle? tickets "a" "a")))))

  (testing "simple back-edge: a→b exists, adding b→a creates cycle"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" [])]]
      ;; the cycle starts at b (the new edge target) and ends at b again
      (is (= ["b" "a" "b"] (query/would-create-cycle? tickets "b" "a")))))

  (testing "longer cycle: a→b→c, adding c→a closes the loop"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" ["c"])
                   (ticket "c" "open" [])]]
      (is (= ["c" "a" "b" "c"] (query/would-create-cycle? tickets "c" "a")))))

  (testing "legal DAG: adding parallel dep does not create a cycle"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" [])
                   (ticket "c" "open" [])]]
      (is (nil? (query/would-create-cycle? tickets "a" "c")))))

  (testing "diamond: shared sub-dep does not create a cycle"
    (let [tickets [(ticket "a" "open" ["b" "c"])
                   (ticket "b" "open" ["d"])
                   (ticket "c" "open" ["d"])
                   (ticket "d" "open" [])]]
      (is (nil? (query/would-create-cycle? tickets "b" "c")))))

  (testing "missing target ticket: no cycle (broken ref is not a cycle)"
    (let [tickets [(ticket "a" "open" [])]]
      (is (nil? (query/would-create-cycle? tickets "a" "ghost"))))))

(defn- canonicalize-cycle
  "Rotate a cycle path so its smallest id is first; drop the trailing
   duplicate. Lets tests assert cycle membership without depending on
   the DFS entry point."
  [path]
  (let [open  (vec (butlast path))
        min-i (reduce (fn [a b]
                        (if (neg? (compare (nth open b) (nth open a))) b a))
                      0
                      (range 1 (count open)))]
    (vec (concat (subvec open min-i) (subvec open 0 min-i)))))

(deftest project-cycles-test
  (testing "empty input: no cycles"
    (is (empty? (query/project-cycles []))))

  (testing "pure DAG: no cycles"
    (let [tickets [(ticket "a" "open" ["b" "c"])
                   (ticket "b" "open" ["d"])
                   (ticket "c" "open" ["d"])
                   (ticket "d" "open" [])]]
      (is (empty? (query/project-cycles tickets)))))

  (testing "self-loop is reported as a single-id cycle"
    (let [tickets [(ticket "a" "open" ["a"])]
          cycles  (query/project-cycles tickets)]
      (is (= 1 (count cycles)))
      (is (= ["a" "a"] (first cycles)))))

  (testing "single back-edge cycle: a→b→a"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" ["a"])]
          cycles  (set (map canonicalize-cycle (query/project-cycles tickets)))]
      (is (= #{["a" "b"]} cycles))))

  (testing "multiple disjoint cycles"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" ["a"])
                   (ticket "c" "open" ["d"])
                   (ticket "d" "open" ["c"])]
          cycles  (set (map canonicalize-cycle (query/project-cycles tickets)))]
      (is (= #{["a" "b"] ["c" "d"]} cycles))))

  (testing "missing dep refs do not produce phantom cycles"
    (let [tickets [(ticket "a" "open" ["ghost"])]]
      (is (empty? (query/project-cycles tickets))))))

(deftest ready-test
  (testing "open ticket with no deps is ready"
    (let [tickets [(ticket "a" "open" [])]]
      (is (= ["a"] (mapv #(get-in % [:frontmatter :id])
                         (query/ready tickets terminal-statuses))))))

  (testing "open ticket with all-terminal deps is ready"
    (let [tickets [(ticket "a" "open" ["b" "c"])
                   (ticket "b" "closed" [])
                   (ticket "c" "closed" [])]]
      (is (= ["a"] (mapv #(get-in % [:frontmatter :id])
                         (query/ready tickets terminal-statuses))))))

  (testing "in_progress ticket with all-terminal deps is ready"
    (let [tickets [(ticket "a" "in_progress" ["b"])
                   (ticket "b" "closed" [])]]
      (is (= ["a"] (mapv #(get-in % [:frontmatter :id])
                         (query/ready tickets terminal-statuses))))))

  (testing "open ticket with one non-terminal dep is NOT ready (but its dep is)"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" [])]
          ids     (set (map #(get-in % [:frontmatter :id])
                            (query/ready tickets terminal-statuses)))]
      ;; a is blocked by b; b has no deps, so b is ready.
      (is (= #{"b"} ids))))

  (testing "closed ticket is never ready"
    (let [tickets [(ticket "a" "closed" [])]]
      (is (empty? (query/ready tickets terminal-statuses)))))

  (testing "missing dep ref blocks readiness (broken ref is not terminal)"
    (let [tickets [(ticket "a" "open" ["ghost"])]]
      (is (empty? (query/ready tickets terminal-statuses)))))

  (testing "ready is sorted by priority asc, then :created desc"
    (let [tickets [(ticket "a" "open" [] :priority 3 :created "2026-01-01T00:00:00Z")
                   (ticket "b" "open" [] :priority 0 :created "2026-01-02T00:00:00Z")
                   (ticket "c" "open" [] :priority 0 :created "2026-01-03T00:00:00Z")
                   (ticket "d" "open" [] :priority 1 :created "2026-01-04T00:00:00Z")]
          ids (mapv #(get-in % [:frontmatter :id])
                    (query/ready tickets terminal-statuses))]
      ;; pri 0 group: c (newer) before b; then pri 1 d; then pri 3 a
      (is (= ["c" "b" "d" "a"] ids)))))

(deftest blocked-test
  (testing "open ticket with a non-terminal dep is blocked"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" [])]]
      (is (= ["a"] (mapv #(get-in % [:frontmatter :id])
                         (query/blocked tickets terminal-statuses))))))

  (testing "open ticket with all-terminal deps is NOT blocked"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "closed" [])]]
      (is (empty? (query/blocked tickets terminal-statuses)))))

  (testing "ticket with no deps is NOT blocked"
    (let [tickets [(ticket "a" "open" [])]]
      (is (empty? (query/blocked tickets terminal-statuses)))))

  (testing "closed tickets are excluded from blocked"
    (let [tickets [(ticket "a" "closed" ["b"])
                   (ticket "b" "open" [])]]
      (is (empty? (query/blocked tickets terminal-statuses)))))

  (testing "missing dep ref counts as blocking"
    (let [tickets [(ticket "a" "open" ["ghost"])]]
      (is (= ["a"] (mapv #(get-in % [:frontmatter :id])
                         (query/blocked tickets terminal-statuses)))))))

(deftest dep-tree-test
  (testing "root with no deps: single node, no children"
    (let [tickets [(ticket "a" "open" [])]
          tree    (query/dep-tree tickets "a" {})]
      (is (= "a" (:id tree)))
      (is (some? (:ticket tree)))
      (is (empty? (:children tree)))))

  (testing "root with one dep: recurses into the child"
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" [])]
          tree    (query/dep-tree tickets "a" {})]
      (is (= "a" (:id tree)))
      (is (= ["b"] (mapv :id (:children tree))))
      (is (empty? (:children (first (:children tree)))))))

  (testing "diamond, default mode: second occurrence is marked :seen-before?"
    ;; a -> b -> d
    ;; a -> c -> d
    (let [tickets [(ticket "a" "open" ["b" "c"])
                   (ticket "b" "open" ["d"])
                   (ticket "c" "open" ["d"])
                   (ticket "d" "open" [])]
          tree    (query/dep-tree tickets "a" {})
          [b-node c-node] (:children tree)
          b-d     (first (:children b-node))
          c-d     (first (:children c-node))]
      (is (= "d" (:id b-d)))
      (is (false? (boolean (:seen-before? b-d)))
          "first occurrence of d expanded normally")
      (is (= "d" (:id c-d)))
      (is (true? (:seen-before? c-d))
          "second occurrence is deduped")))

  (testing "diamond with --full: both branches expanded fully, no seen-before"
    (let [tickets [(ticket "a" "open" ["b" "c"])
                   (ticket "b" "open" ["d"])
                   (ticket "c" "open" ["d"])
                   (ticket "d" "open" [])]
          tree    (query/dep-tree tickets "a" {:full? true})
          [b-node c-node] (:children tree)
          b-d     (first (:children b-node))
          c-d     (first (:children c-node))]
      (is (= "d" (:id b-d)))
      (is (= "d" (:id c-d)))
      (is (not (:seen-before? b-d)))
      (is (not (:seen-before? c-d)))))

  (testing "missing dep ref: child node has :missing? true"
    (let [tickets [(ticket "a" "open" ["ghost"])]
          tree    (query/dep-tree tickets "a" {})
          child   (first (:children tree))]
      (is (= "ghost" (:id child)))
      (is (true? (:missing? child)))))

  (testing "root id missing: returns a single :missing? node"
    (let [tickets [(ticket "a" "open" [])]
          tree    (query/dep-tree tickets "ghost" {})]
      (is (= "ghost" (:id tree)))
      (is (true? (:missing? tree)))))

  (testing "full mode terminates on cycles in the input graph"
    ;; a -> b -> a (cycle)
    ;; smoke: must not infinite-loop. The cycle break must be marked
    ;; somehow (seen-before? on the second a).
    (let [tickets [(ticket "a" "open" ["b"])
                   (ticket "b" "open" ["a"])]
          tree    (query/dep-tree tickets "a" {:full? true})
          b       (first (:children tree))
          a*      (first (:children b))]
      (is (= "a" (:id a*)))
      (is (true? (:seen-before? a*))
          "even in --full, a true cycle terminates with seen-before?"))))

(deftest broken-refs-test
  (testing "ticket with no :deps and no :parent: empty result"
    (let [t      (ticket "a" "open" [])
          others [t (ticket "b" "open" [])]]
      (is (empty? (query/broken-refs t others)))))

  (testing "ticket with :deps all resolvable: empty result"
    (let [t      (ticket "a" "open" ["b" "c"])
          others [t (ticket "b" "open" []) (ticket "c" "open" [])]]
      (is (empty? (query/broken-refs t others)))))

  (testing "ticket with one missing :deps entry: returns one :deps broken ref"
    (let [t      (ticket "a" "open" ["b" "ghost"])
          others [t (ticket "b" "open" [])]
          refs   (query/broken-refs t others)]
      (is (= 1 (count refs)))
      (is (= {:kind :deps :id "ghost"} (first refs)))))

  (testing "ticket with missing :parent: returns one :parent broken ref"
    (let [t      {:frontmatter {:id "a" :status "open" :parent "ghost"}}
          others [t]
          refs   (query/broken-refs t others)]
      (is (= [{:kind :parent :id "ghost"}] refs))))

  (testing "ticket with both broken :deps and broken :parent"
    (let [t      {:frontmatter {:id "a" :status "open"
                                :deps ["x" "y"] :parent "z"}}
          others [t]
          refs   (set (query/broken-refs t others))]
      (is (contains? refs {:kind :deps :id "x"}))
      (is (contains? refs {:kind :deps :id "y"}))
      (is (contains? refs {:kind :parent :id "z"}))))

  (testing "broken-refs preserves declaration order: deps in declared order, parent last"
    ;; warn-broken-refs! iterates with doseq, so output order = vector order.
    ;; This is a stability contract: stderr lines must be reproducible.
    (let [t      {:frontmatter {:id "a" :status "open"
                                :deps ["m" "n" "o"] :parent "p"}}
          others [t]]
      (is (= [{:kind :deps   :id "m"}
              {:kind :deps   :id "n"}
              {:kind :deps   :id "o"}
              {:kind :parent :id "p"}]
             (query/broken-refs t others))))))

(deftest blocking-test
  (testing "blocking returns tickets that have id in their :deps"
    (let [a (ticket "a" "open" ["x"])
          b (ticket "b" "open" ["x" "y"])
          c (ticket "c" "open" ["y"])
          d (ticket "d" "open" [])]
      (is (= ["a" "b"] (mapv #(get-in % [:frontmatter :id])
                             (query/blocking [a b c d] "x"))))
      (is (= ["b" "c"] (mapv #(get-in % [:frontmatter :id])
                             (query/blocking [a b c d] "y"))))))

  (testing "blocking returns empty when no ticket has id in :deps"
    (let [a (ticket "a" "open" ["x"])
          b (ticket "b" "open" [])]
      (is (empty? (query/blocking [a b] "z")))))

  (testing "blocking is nil-safe on tickets without :deps"
    (let [a {:frontmatter {:id "a" :status "open"}}
          b (ticket "b" "open" ["a"])]
      (is (= ["b"] (mapv #(get-in % [:frontmatter :id])
                         (query/blocking [a b] "a"))))))

  (testing "blocking preserves input order"
    (let [a (ticket "a" "open" ["t"])
          b (ticket "b" "open" ["t"])
          c (ticket "c" "open" ["t"])]
      (is (= ["a" "b" "c"] (mapv #(get-in % [:frontmatter :id])
                                 (query/blocking [a b c] "t")))))))

(deftest documents-for-test
  (testing "documents are matched to their owner by the ticket field"
    (let [docs [{:frontmatter {:id "kno-d01a" :ticket "kno-01x"}}
                {:frontmatter {:id "kno-d01b" :ticket "kno-01y"}}
                {:frontmatter {:id "kno-d01c" :ticket "kno-01x"}}]]
      (is (= ["kno-d01a" "kno-d01c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/documents-for docs "kno-01x"))))
      (is (empty? (query/documents-for docs "kno-01none")))))

  (testing "documents-for is nil-safe on records without :ticket"
    (let [docs [{:frontmatter {:id "kno-d01a"}}
                {:frontmatter {:id "kno-d01b" :ticket "kno-01x"}}]]
      (is (= ["kno-d01b"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/documents-for docs "kno-01x"))))))

  (testing "documents-for preserves input order"
    (let [docs [{:frontmatter {:id "kno-d01c" :ticket "kno-01x"}}
                {:frontmatter {:id "kno-d01a" :ticket "kno-01x"}}
                {:frontmatter {:id "kno-d01b" :ticket "kno-01x"}}]]
      (is (= ["kno-d01c" "kno-d01a" "kno-d01b"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/documents-for docs "kno-01x")))))))

(deftest children-test
  (testing "children returns tickets whose :parent is id"
    (let [p {:frontmatter {:id "p" :status "open"}}
          c1 {:frontmatter {:id "c1" :status "open" :parent "p"}}
          c2 {:frontmatter {:id "c2" :status "open" :parent "p"}}
          o  {:frontmatter {:id "o" :status "open" :parent "other"}}]
      (is (= ["c1" "c2"] (mapv #(get-in % [:frontmatter :id])
                               (query/children [p c1 c2 o] "p"))))))

  (testing "children returns empty when no ticket has the parent"
    (let [a {:frontmatter {:id "a" :status "open"}}]
      (is (empty? (query/children [a] "p")))))

  (testing "children is nil-safe on tickets without :parent"
    (let [a {:frontmatter {:id "a" :status "open"}}
          b {:frontmatter {:id "b" :status "open" :parent "p"}}]
      (is (= ["b"] (mapv #(get-in % [:frontmatter :id])
                         (query/children [a b] "p"))))))

  (testing "children preserves input order"
    (let [c1 {:frontmatter {:id "c1" :status "open" :parent "p"}}
          c2 {:frontmatter {:id "c2" :status "open" :parent "p"}}
          c3 {:frontmatter {:id "c3" :status "open" :parent "p"}}]
      (is (= ["c1" "c2" "c3"] (mapv #(get-in % [:frontmatter :id])
                                    (query/children [c1 c2 c3] "p")))))))

(deftest children-progress-test
  (testing "returns [terminal total] for direct children of id"
    (let [p  {:frontmatter {:id "p" :status "open"}}
          c1 {:frontmatter {:id "c1" :status "closed" :parent "p"}}
          c2 {:frontmatter {:id "c2" :status "open"   :parent "p"}}
          c3 {:frontmatter {:id "c3" :status "open"   :parent "p"}}]
      (is (= [1 3] (get (query/children-progress [p c1 c2 c3] #{"closed"}) "p")))))

  (testing "Won't-do / any terminal-status closure counts toward terminal"
    (let [p  {:frontmatter {:id "p" :status "open"}}
          c1 {:frontmatter {:id "c1" :status "closed"    :parent "p"}}
          c2 {:frontmatter {:id "c2" :status "cancelled" :parent "p"}}]
      (is (= [2 2] (get (query/children-progress [p c1 c2] #{"closed" "cancelled"}) "p")))))

  (testing "no entry for a ticket with no children (non-umbrella)"
    (let [a {:frontmatter {:id "a" :status "open"}}]
      (is (nil? (get (query/children-progress [a] #{"closed"}) "a")))))

  (testing "counts only direct children, not children-of-children"
    (let [p  {:frontmatter {:id "p" :status "open"}}
          c  {:frontmatter {:id "c" :status "open" :parent "p"}}
          gc {:frontmatter {:id "gc" :status "closed" :parent "c"}}]
      (is (= [0 1] (get (query/children-progress [p c gc] #{"closed"}) "p"))))))

(defn- ft
  "Compact ticket constructor for filter tests."
  [id & {:as fm}]
  {:frontmatter (merge {:id id} fm)})

(deftest filter-tickets-test
  (testing "nil/empty criteria returns input unchanged (preserves order)"
    (let [ts [(ft "a" :status "open")
              (ft "b" :status "closed")]]
      (is (= ts (query/filter-tickets ts nil)))
      (is (= ts (query/filter-tickets ts {})))))

  (testing ":status criteria filters by ticket status (set semantics)"
    (let [ts [(ft "a" :status "open")
              (ft "b" :status "in_progress")
              (ft "c" :status "closed")]]
      (is (= ["a"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:status #{"open"}}))))
      (is (= ["a" "b"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:status #{"open" "in_progress"}}))))))

  (testing ":mode criteria filters by ticket mode"
    (let [ts [(ft "a" :mode "afk")
              (ft "b" :mode "hitl")
              (ft "c" :mode "afk")]]
      (is (= ["a" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:mode #{"afk"}}))))))

  (testing ":assignee criteria filters by ticket assignee"
    (let [ts [(ft "a" :assignee "alice")
              (ft "b" :assignee "bob")
              (ft "c" :assignee "alice")]]
      (is (= ["a" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:assignee #{"alice"}}))))))

  (testing ":assignee \"\" matches tickets with no assignee"
    (let [ts [(ft "a" :assignee "alice")
              (ft "b")
              (ft "c" :assignee "")]]
      (is (= ["b" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:assignee #{""}})))
          "an absent :assignee key and a blank value both count as unassigned")
      (is (= ["a" "b" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:assignee #{"alice" ""}})))
          "\"\" composes with named assignees in the same value set")))

  (testing ":type criteria filters by ticket type"
    (let [ts [(ft "a" :type "bug")
              (ft "b" :type "feature")
              (ft "c" :type "bug")]]
      (is (= ["a" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:type #{"bug"}}))))))

  (testing ":priority criteria filters by ticket priority (integer equality)"
    (let [ts [(ft "a" :priority 0)
              (ft "b" :priority 1)
              (ft "c" :priority 0)
              (ft "no-prio")]]
      (is (= ["a" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:priority #{0}})))
          "matches integer priority")
      (is (= ["a" "b" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:priority #{0 1}})))
          "set semantics: a value-set unions matches across priorities")
      (is (empty? (query/filter-tickets [(ft "no-prio")] {:priority #{0}}))
          "nil priority is excluded — mirrors :assignee/:mode")))

  (testing ":tag criteria matches when any tag overlaps"
    (let [ts [(ft "a" :tags ["urgent" "backend"])
              (ft "b" :tags ["frontend"])
              (ft "c" :tags ["urgent"])
              (ft "d")]]
      (is (= ["a" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:tag #{"urgent"}}))))
      (is (= ["a" "b" "c"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:tag #{"urgent" "frontend"}}))))))

  (testing ":parent criteria matches direct children by :parent equality"
    (let [ts [(ft "c1" :parent "p")
              (ft "c2" :parent "p")
              (ft "c3" :parent "other")
              (ft "orphan")]]
      (is (= ["c1" "c2"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:parent #{"p"}})))
          "direct children only — flat equality on :parent")
      (is (= ["c1" "c2" "c3"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:parent #{"p" "other"}})))
          "set semantics: repeatable values OR together")
      (is (empty? (query/filter-tickets [(ft "orphan")] {:parent #{"p"}}))
          "tickets without :parent never match — no none sentinel")))

  (testing ":acceptance-complete filters by frontmatter acceptance completion"
    (let [ts [(ft "no-ac")
              (ft "one-undone" :acceptance [{:title "x" :done false}])
              (ft "all-done"   :acceptance [{:title "x" :done true}])
              (ft "mixed"      :acceptance [{:title "x" :done true}
                                            {:title "y" :done false}])]]
      (is (= ["one-undone" "mixed"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:acceptance-complete #{false}})))
          "=false matches tickets with at least one undone AC")
      (is (= ["all-done"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:acceptance-complete #{true}})))
          "=true matches tickets where every AC is done")
      (is (= ["no-ac" "one-undone" "all-done" "mixed"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:acceptance-complete #{}})))
          "empty set is a no-op")))

  (testing "multiple criteria keys AND together"
    (let [ts [(ft "a" :status "open" :mode "afk")
              (ft "b" :status "open" :mode "hitl")
              (ft "c" :status "in_progress" :mode "afk")]]
      (is (= ["a"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:status #{"open"}
                                             :mode   #{"afk"}}))))))

  (testing "criteria with empty set is ignored (treated as no filter)"
    (let [ts [(ft "a" :status "open")
              (ft "b" :status "closed")]]
      (is (= ts (query/filter-tickets ts {:status #{}})))))

  (testing "filter preserves input order"
    (let [ts [(ft "z" :mode "afk")
              (ft "y" :mode "afk")
              (ft "x" :mode "afk")]]
      (is (= ["z" "y" "x"]
             (mapv #(get-in % [:frontmatter :id])
                   (query/filter-tickets ts {:mode #{"afk"}}))))))

  (testing "unknown criterion key throws — no silent fall-through"
    ;; A typo like {:taggs #{...}} would, under a `true` default, let
    ;; every ticket match and quietly disable the intended filter. The
    ;; thrown ex-info names the offending key so callers can pinpoint it.
    (let [ts [(ft "a" :mode "afk")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"unknown criterion key :taggs"
                            (doall (query/filter-tickets ts {:taggs #{"x"}})))))))

(deftest ready-to-close?-test
  (testing "true when status equals active-status, has AC, and every AC is done"
    (let [t (ft "a" :status "in_progress"
                :acceptance [{:title "x" :done true}
                             {:title "y" :done true}])]
      (is (true? (query/ready-to-close? t "in_progress")))))

  (testing "false when status differs from active-status (even with all AC done)"
    (let [t (ft "a" :status "open"
                :acceptance [{:title "x" :done true}])]
      (is (false? (query/ready-to-close? t "in_progress")))))

  (testing "false when AC is empty — vacuously-complete must NOT trigger ready-to-close"
    (let [t (ft "a" :status "in_progress" :acceptance [])]
      (is (false? (query/ready-to-close? t "in_progress")))))

  (testing "false when AC key is absent (nil)"
    (let [t (ft "a" :status "in_progress")]
      (is (false? (query/ready-to-close? t "in_progress")))))

  (testing "false when at least one AC entry is undone"
    (let [t (ft "a" :status "in_progress"
                :acceptance [{:title "x" :done true}
                             {:title "y" :done false}])]
      (is (false? (query/ready-to-close? t "in_progress")))))

  (testing "predicate is keyed off the project's active-status, not the literal \"in_progress\""
    (let [t (ft "a" :status "active"
                :acceptance [{:title "x" :done true}])]
      (is (true? (query/ready-to-close? t "active")))
      (is (false? (query/ready-to-close? t "in_progress"))))))

(defn- ct
  "Closure-test ticket fixture: id plus optional :parent / :deps / :links."
  [id & {:as extras}]
  {:frontmatter (merge {:id id :status "open"} extras)})

(deftest closure-set-test
  (testing "undirected parent axis: seed reaches both its parent and its children"
    (let [tickets [(ct "root")
                   (ct "mid"  :parent "root")
                   (ct "leaf" :parent "mid")]]
      (is (= #{"root" "mid" "leaf"}
             (query/closure-set tickets ["mid"] #{:parent :deps :links}))))))

(deftest closure-set-deps-axis-test
  (testing "undirected deps axis: seed reaches both its blockers and its dependents"
    (let [tickets [(ct "blocker")
                   (ct "mid" :deps ["blocker"])
                   (ct "dependent" :deps ["mid"])]]
      (is (= #{"blocker" "mid" "dependent"}
             (query/closure-set tickets ["mid"] #{:parent :deps :links}))))))

(deftest closure-set-links-axis-test
  (testing "links axis is symmetric: only one side declares the link"
    (let [tickets [(ct "a" :links ["b"])
                   (ct "b")
                   (ct "c")]]
      (is (= #{"a" "b"}
             (query/closure-set tickets ["b"] #{:parent :deps :links}))
          "b reaches a even though only a declares the :links edge"))))

(deftest closure-set-transitive-mixed-axes-test
  (testing "closure walks transitively across a mix of parent/deps/links edges"
    (let [tickets [(ct "p")
                   (ct "child" :parent "p")
                   (ct "dep" :deps ["child"])
                   (ct "link" :links ["dep"])
                   (ct "island")]]
      (is (= #{"p" "child" "dep" "link"}
             (query/closure-set tickets ["p"] #{:parent :deps :links}))))))

(deftest closure-set-multi-seed-union-test
  (testing "multi-seed closure is the union of each seed's closure"
    (let [tickets [(ct "a1") (ct "a2" :parent "a1")
                   (ct "b1") (ct "b2" :deps ["b1"])
                   (ct "lonely")]]
      (is (= #{"a1" "a2" "b1" "b2"}
             (query/closure-set tickets ["a1" "b2"] #{:parent :deps :links}))))))

(deftest closure-set-cycle-guard-test
  (testing "a cycle in the deps graph terminates and yields every node once"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["c"])
                   (ct "c" :deps ["a"])]]
      (is (= #{"a" "b" "c"}
             (query/closure-set tickets ["a"] #{:parent :deps :links}))))))

(deftest closure-set-broken-ref-test
  (testing "edges to ids absent from the corpus are dropped from membership"
    (let [tickets [(ct "a" :deps ["ghost"] :parent "phantom" :links ["void"])]]
      (is (= #{"a"}
             (query/closure-set tickets ["a"] #{:parent :deps :links}))
          "broken refs do not appear as members and do not extend the walk"))))

(deftest closure-set-via-narrowing-test
  (let [tickets [(ct "root")
                 (ct "child" :parent "root")
                 (ct "dep" :deps ["root"])
                 (ct "link" :links ["root"])]]
    (testing ":via parent only ignores deps and links edges"
      (is (= #{"root" "child"}
             (query/closure-set tickets ["root"] #{:parent}))))
    (testing ":via deps only ignores parent and links edges"
      (is (= #{"root" "dep"}
             (query/closure-set tickets ["root"] #{:deps}))))
    (testing ":via parent,deps still ignores links"
      (is (= #{"root" "child" "dep"}
             (query/closure-set tickets ["root"] #{:parent :deps}))))))

(deftest closure-set-isolated-seed-test
  (testing "an isolated seed yields a singleton of itself"
    (let [tickets [(ct "lonely") (ct "other" :parent "elsewhere")]]
      (is (= #{"lonely"}
             (query/closure-set tickets ["lonely"] #{:parent :deps :links}))))))

(deftest leverage-test
  (testing "keystone cone size: transitive reverse-:deps reach, all live"
    ;; a -> b -> c (a deps b, b deps c). c's cone is {a b} => 2.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["c"])
                   (ct "c")]]
      (is (= 2 (get (query/leverage tickets #{"closed"}) "c")))
      (is (= 1 (get (query/leverage tickets #{"closed"}) "b")))
      (is (= 0 (get (query/leverage tickets #{"closed"}) "a"))
          "a deps-leaf with no dependents has leverage 0")))

  (testing "live-induced severing: a closed intermediary cuts the cone"
    ;; a -> b(closed) -> c. b severs, so a is unreachable through b and b is
    ;; not tallied => c's leverage is 0.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :status "closed" :deps ["c"])
                   (ct "c")]]
      (is (= 0 (get (query/leverage tickets #{"closed"}) "c")))))

  (testing "closed dependents are not tallied"
    ;; a(closed) deps c directly. a is reachable but not live => 0.
    (let [tickets [(ct "a" :status "closed" :deps ["c"])
                   (ct "c")]]
      (is (= 0 (get (query/leverage tickets #{"closed"}) "c")))))

  (testing "deps-leaf with a large cone: many tickets depend on one keystone"
    (let [tickets [(ct "a" :deps ["x"])
                   (ct "b" :deps ["x"])
                   (ct "c" :deps ["x"])
                   (ct "d" :deps ["x"])
                   (ct "x")]]
      (is (= 4 (get (query/leverage tickets #{"closed"}) "x")))))

  (testing "broken refs are dropped (no crash, not counted)"
    (let [tickets [(ct "a" :deps ["ghost"])
                   (ct "x")]]
      (is (= 0 (get (query/leverage tickets #{"closed"}) "x"))
          "a dep on a missing id never reaches x")
      (is (= 0 (get (query/leverage tickets #{"closed"}) "a"))
          "a's only dep is broken; a has no live dependents")))

  (testing "cycle guard: a deps b, b deps a terminates and excludes self"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["a"])]]
      (is (= 1 (get (query/leverage tickets #{"closed"}) "a"))
          "a reaches b (live); a itself is excluded from the tally")))

  (testing "diamond: a live path survives even when a parallel path is severed"
    ;; top depends on both mid-open and mid-closed; both depend on base.
    ;; base reaches top via the open mid; the closed mid contributes nothing.
    (let [tickets [(ct "top" :deps ["mid-open" "mid-closed"])
                   (ct "mid-open" :deps ["base"])
                   (ct "mid-closed" :status "closed" :deps ["base"])
                   (ct "base")]]
      (is (= 2 (get (query/leverage tickets #{"closed"}) "base"))
          "base's live cone is {mid-open top}; mid-closed severs its own path"))))

(deftest levels-test
  (testing "ready ⇔ level 0; each further live link adds one"
    ;; a deps b deps c, all live. c is ready (0), b waits on one (1),
    ;; a waits on a two-link chain (2).
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["c"])
                   (ct "c")]
          lv      (query/levels tickets #{"closed"})]
      (is (= 0 (get lv "c")))
      (is (= 1 (get lv "b")))
      (is (= 2 (get lv "a")))))

  (testing "every ready ticket is level 0 and every blocked ticket is >= 1"
    (let [tickets [(ct "root" :deps ["mid" "solo"])
                   (ct "mid" :deps ["leaf"])
                   (ct "leaf")
                   (ct "solo")
                   (ct "broken" :deps ["ghost"])
                   (ct "done" :status "closed")]
          lv      (query/levels tickets #{"closed"})]
      (doseq [t (query/ready tickets #{"closed"})]
        (is (= 0 (get lv (get-in t [:frontmatter :id])))
            (str (get-in t [:frontmatter :id]) " is ready, so level 0")))
      (doseq [t (query/blocked tickets #{"closed"})]
        (is (<= 1 (get lv (get-in t [:frontmatter :id])))
            (str (get-in t [:frontmatter :id]) " is blocked, so level >= 1")))))

  (testing "longest chain wins when a ticket has several live deps"
    ;; a deps both solo (a leaf) and mid (one link deep) => 2, not 1.
    (let [tickets [(ct "a" :deps ["solo" "mid"])
                   (ct "solo")
                   (ct "mid" :deps ["leaf"])
                   (ct "leaf")]
          lv      (query/levels tickets #{"closed"})]
      (is (= 2 (get lv "a")))))

  (testing "a missing referent is a live leaf blocker: level 1, not 0"
    (let [tickets [(ct "a" :deps ["ghost"])]
          lv      (query/levels tickets #{"closed"})]
      (is (= 1 (get lv "a"))
          "a broken ref still gates, so a is not ready and not level 0")
      (is (not (contains? lv "ghost"))
          "a missing id is not a corpus ticket, so it gets no level of its own")))

  (testing "a broken ref deeper in the chain lengthens it"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["ghost"])]
          lv      (query/levels tickets #{"closed"})]
      (is (= 2 (get lv "a")))
      (is (= 1 (get lv "b")))))

  (testing "a closed intermediary severs the chain"
    ;; a deps b(closed) deps c(open): b is non-conductive, so a is ready.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :status "closed" :deps ["c"])
                   (ct "c")]
          lv      (query/levels tickets #{"closed"})]
      (is (= 0 (get lv "a"))
          "a's only dep is closed, so nothing live gates a")
      (is (= 0 (get lv "c")))))

  (testing "closed tickets carry no level"
    (let [tickets [(ct "a" :status "closed" :deps ["b"])
                   (ct "b")]
          lv      (query/levels tickets #{"closed"})]
      (is (not (contains? lv "a"))
          "a closed ticket is not a node of the live-induced subgraph")))

  (testing "members of a live deps cycle get nil"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["a"])
                   (ct "outside")]
          lv      (query/levels tickets #{"closed"})]
      (is (contains? lv "a") "cycle members are still keys of the map")
      (is (nil? (get lv "a")))
      (is (nil? (get lv "b")))
      (is (= 0 (get lv "outside"))
          "a ticket off the cycle is unaffected")))

  (testing "a self-loop is a cycle of one"
    (let [tickets [(ct "a" :deps ["a"])]
          lv      (query/levels tickets #{"closed"})]
      (is (contains? lv "a"))
      (is (nil? (get lv "a")))))

  (testing "depending through a live cycle has no finite chain either"
    ;; top deps a; a and b cycle. top's longest chain is unbounded => nil.
    (let [tickets [(ct "top" :deps ["a"])
                   (ct "a" :deps ["b"])
                   (ct "b" :deps ["a"])]
          lv      (query/levels tickets #{"closed"})]
      (is (contains? lv "top"))
      (is (nil? (get lv "top")))))

  (testing "a cycle broken by a closed member is no longer a cycle"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :status "closed" :deps ["a"])]
          lv      (query/levels tickets #{"closed"})]
      (is (= 0 (get lv "a")))))

  (testing "level is whole-graph: a blocker outside the parent still gates"
    ;; child sits under umbrella p; its blocker lives under another parent.
    (let [tickets [(ct "p")
                   (ct "child" :parent "p" :deps ["elsewhere"])
                   (ct "elsewhere" :parent "other")
                   (ct "other")]
          lv      (query/levels tickets #{"closed"})]
      (is (= 1 (get lv "child"))
          "the blocker is outside the umbrella but still counts")))

  (testing "a diamond counts the longest path once, not each route"
    (let [tickets [(ct "top" :deps ["left" "right"])
                   (ct "left" :deps ["base"])
                   (ct "right" :deps ["base"])
                   (ct "base")]
          lv      (query/levels tickets #{"closed"})]
      (is (= 2 (get lv "top")))))

  (testing "an empty corpus yields an empty map"
    (is (= {} (query/levels [] #{"closed"})))))

(deftest coupling-test
  (testing "both directions of :deps count"
    ;; a deps b; c deps a. a's neighbors are {b (forward) c (reverse)} => 2.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b")
                   (ct "c" :deps ["a"])]]
      (is (= 2 (get (query/coupling tickets #{"closed"}) "a")))
      (is (= 1 (get (query/coupling tickets #{"closed"}) "b")))
      (is (= 1 (get (query/coupling tickets #{"closed"}) "c")))))

  (testing ":links count as undirected edges"
    (let [tickets [(ct "a" :links ["b"])
                   (ct "b")]]
      (is (= 1 (get (query/coupling tickets #{"closed"}) "a")))))

  (testing "deps and links union dedup: a pair joined by both counts once"
    ;; a deps b AND a links b => b is one distinct neighbor, not two.
    (let [tickets [(ct "a" :deps ["b"] :links ["b"])
                   (ct "b")]]
      (is (= 1 (get (query/coupling tickets #{"closed"}) "a")))))

  (testing ":parent edges are excluded"
    ;; child has parent p; p has child child. Neither carries a :deps/:links
    ;; edge to the other, so coupling is 0 on both.
    (let [tickets [(ct "p")
                   (ct "child" :parent "p")]]
      (is (= 0 (get (query/coupling tickets #{"closed"}) "p")))
      (is (= 0 (get (query/coupling tickets #{"closed"}) "child")))))

  (testing "closed neighbors are excluded (live-induced)"
    ;; a deps b(closed) and links c(open). Only c counts => 1.
    (let [tickets [(ct "a" :deps ["b"] :links ["c"])
                   (ct "b" :status "closed")
                   (ct "c")]]
      (is (= 1 (get (query/coupling tickets #{"closed"}) "a")))))

  (testing "broken refs are dropped"
    (let [tickets [(ct "a" :deps ["ghost"] :links ["b"])
                   (ct "b")]]
      (is (= 1 (get (query/coupling tickets #{"closed"}) "a"))
          "the dep on a missing id is dropped; only b counts")))

  (testing "isolated node has coupling 0"
    (let [tickets [(ct "a")
                   (ct "b")]]
      (is (= 0 (get (query/coupling tickets #{"closed"}) "a"))))))

(deftest connected-components-test
  (testing "two members joined by a deps edge share an ordinal; a singleton is absent"
    ;; a -deps-> b form one 2-member component; c is isolated.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b")
                   (ct "c")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (= (get cc "a") (get cc "b")) "a and b land in the same component")
      (is (some? (get cc "a")) "the 2-member component carries an ordinal")
      (is (nil? (get cc "c")) "an isolated live ticket is a singleton: no ordinal"))))

(deftest connected-components-ordinal-test
  (testing "size-descending: the largest multi-member component is 1"
    ;; big: {a b c} via deps chain; small: {x y} via a link. big -> 1, small -> 2.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :deps ["c"])
                   (ct "c")
                   (ct "x" :links ["y"])
                   (ct "y")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (= 1 (get cc "a") (get cc "b") (get cc "c")))
      (is (= 2 (get cc "x") (get cc "y")))))

  (testing "size ties broken by minimum member id (ascending)"
    ;; two 2-member components: {a b} and {m n}. {a b} has the smaller min id
    ;; ⇒ ordinal 1; {m n} ⇒ ordinal 2.
    (let [tickets [(ct "a" :links ["b"])
                   (ct "b")
                   (ct "m" :links ["n"])
                   (ct "n")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (= 1 (get cc "a") (get cc "b")))
      (is (= 2 (get cc "m") (get cc "n")))))

  (testing "live-induced severing: a closed bridge splits the cluster into singletons"
    ;; a -links-> mid(closed) -links-> b. mid is non-conductive ⇒ a and b are
    ;; each isolated ⇒ no ordinals; mid itself is never a node.
    (let [tickets [(ct "a" :links ["mid"])
                   (ct "mid" :status "closed" :links ["b"])
                   (ct "b")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (nil? (get cc "a")))
      (is (nil? (get cc "b")))
      (is (nil? (get cc "mid")))))

  (testing "broken refs are dropped without crashing"
    (let [tickets [(ct "a" :deps ["ghost"])
                   (ct "b")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (= {} cc) "no multi-member component forms; both stay singletons")))

  (testing "all three axes union into one component"
    ;; p -parent- child, child -deps- dep, dep -links- link → one 4-member comp.
    (let [tickets [(ct "p")
                   (ct "child" :parent "p" :deps ["dep"])
                   (ct "dep" :links ["link"])
                   (ct "link")]
          cc      (query/connected-components tickets #{"closed"})]
      (is (= 1 (get cc "p") (get cc "child") (get cc "dep") (get cc "link"))))))

(deftest live-component-test
  (testing "seed in a 2-member component returns both members"
    ;; a -deps-> b; c is unrelated.
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b")
                   (ct "c")]]
      (is (= #{"a" "b"} (query/live-component tickets "a" #{"closed"})))
      (is (= #{"a" "b"} (query/live-component tickets "b" #{"closed"}))
          "any member names the whole island")))

  (testing "an isolated live seed returns the singleton {seed}"
    (let [tickets [(ct "a")
                   (ct "b")]]
      (is (= #{"a"} (query/live-component tickets "a" #{"closed"})))))

  (testing "a closed bridge is non-conductive: the seed's side only"
    ;; a -links- mid(closed) -links- b. mid severs ⇒ component of a is {a}.
    (let [tickets [(ct "a" :links ["mid"])
                   (ct "mid" :status "closed" :links ["b"])
                   (ct "b")]]
      (is (= #{"a"} (query/live-component tickets "a" #{"closed"})))
      (is (= #{"b"} (query/live-component tickets "b" #{"closed"})))))

  (testing "broken refs are dropped: seed stays a singleton"
    (let [tickets [(ct "a" :deps ["ghost"])
                   (ct "b")]]
      (is (= #{"a"} (query/live-component tickets "a" #{"closed"})))))

  (testing "all three axes union into the seed's component"
    ;; p -parent- child -deps- dep -links- link → one 4-member component.
    (let [tickets [(ct "p")
                   (ct "child" :parent "p" :deps ["dep"])
                   (ct "dep" :links ["link"])
                   (ct "link")]]
      (is (= #{"p" "child" "dep" "link"}
             (query/live-component tickets "child" #{"closed"})))))

  (testing "a closed seed is non-conductive: yields {seed}, never the corpus cluster"
    ;; seed itself closed but its neighbor b is live; seed is not a node.
    (let [tickets [(ct "seed" :status "closed" :deps ["b"])
                   (ct "b")]]
      (is (= #{"seed"} (query/live-component tickets "seed" #{"closed"}))))))

(deftest graph-metric-maps-cover-live-tickets-only-test
  (testing "leverage and coupling key only live tickets, as levels does"
    (let [tickets [(ct "a" :deps ["b"])
                   (ct "b" :status "closed")]]
      (is (= #{"a"} (set (keys (query/leverage tickets #{"closed"})))))
      (is (= #{"a"} (set (keys (query/coupling tickets #{"closed"}))))))))
