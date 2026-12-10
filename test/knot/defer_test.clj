(ns knot.defer-test
  "Deferral: the deferred status, the defer/undefer commands, the
   write-time cascade down :parent, and the views that hide deferred
   tickets by default (ADR 0023)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as cheshire]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.check :as check]
            [knot.cli :as cli]
            [knot.config :as config]
            [knot.store :as store]
            [knot.test-support :refer [with-tmp]]))

(defn- ctx
  ([root] (ctx root {}))
  ([root overrides]
   (merge (config/defaults)
          {:project-root root
           :prefix       "kno"
           :now          "2026-12-08T10:00:00Z"
           :assignee     nil}
          overrides)))

(def ^:private off
  "Overrides for a project made by an older `knot init`: no deferred status."
  {:statuses ["open" "in_progress" "closed"] :deferred-status nil})

(defn- mk!
  "Create a ticket and return its id."
  ([root title] (mk! root title {}))
  ([root title opts] (mk! root title opts {}))
  ([root title opts overrides]
   (get-in (cheshire/parse-string
            (cli/create-cmd (ctx root overrides)
                            (merge {:title title :json? true} opts))
            true)
           [:data :id])))

(defn- status-of [root id]
  (get-in (store/load-one root ".tickets" id) [:frontmatter :status]))

(defn- snapshot
  "Every ticket file's text, keyed by path, compared before and after a
   refused call to show nothing was written."
  [root]
  (into {} (map (fn [f] [(str f) (slurp (str f))]))
        (fs/glob (fs/path root ".tickets") "**.md")))

(defn- refusal [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e e)))

(deftest deferred-status-config-test
  (testing "the default :statuses list the deferred status, so deferral is on"
    (is (some #{"deferred"} (:statuses (config/defaults))))
    (is (= "deferred" (:deferred-status (config/defaults)))))
  (testing "unset and absent from :statuses, deferral is off and the config loads"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:statuses ["open" "in_progress" "closed"]}))
      (is (nil? (:deferred-status (config/load-config tmp))))))
  (testing "unset with \"deferred\" listed, the deferred status is \"deferred\""
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:statuses ["open" "in_progress" "deferred" "closed"]}))
      (is (= "deferred" (:deferred-status (config/load-config tmp))))))
  (testing "set explicitly, it names the deferred status"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:statuses ["open" "in_progress" "parked" "closed"]
                     :deferred-status "parked"}))
      (is (= "parked" (:deferred-status (config/load-config tmp))))))
  (testing "set explicitly, it must be listed in :statuses"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:statuses ["open" "in_progress" "closed"]
                     :deferred-status "parked"}))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":deferred-status"
                            (config/load-config tmp)))))
  (testing "when on, it can't be terminal, the active status or the intake status"
    (doseq [[label cfg] [["terminal" {:statuses ["open" "in_progress" "deferred" "closed"]
                                      :terminal-statuses #{"closed" "deferred"}}]
                         ["active" {:statuses ["open" "in_progress" "closed"]
                                    :deferred-status "in_progress"}]
                         ["intake" {:statuses ["deferred" "open" "in_progress" "closed"]}]]]
      (with-tmp tmp
        (spit (str (fs/path tmp ".knot.edn")) (pr-str cfg))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":deferred-status"
                              (config/load-config tmp))
            label)))))

(deftest deferred-status-issue-test
  (is (nil? (config/deferred-status-issue
             {:statuses ["open" "in_progress" "closed"] :terminal-statuses #{"closed"}
              :active-status "in_progress" :deferred-status nil})))
  (is (= :invalid_deferred_status
         (:code (config/deferred-status-issue
                 {:statuses ["open" "in_progress" "closed"] :terminal-statuses #{"closed"}
                  :active-status "in_progress" :deferred-status "parked"}))))
  (testing "check surfaces it as a global error"
    (let [{:keys [issues]} (check/run {:tickets []
                                       :config {:statuses ["open" "in_progress" "closed"]
                                                :terminal-statuses #{"closed"}
                                                :active-status "in_progress"
                                                :types ["task"] :modes ["hitl"]
                                                :deferred-status "parked"}})]
      (is (some #(= :invalid_deferred_status (:code %)) issues)))))

(deftest info-reports-deferred-status-test
  (with-tmp tmp
    (let [info #(cheshire/parse-string (cli/info-cmd (ctx tmp %) {:json? true}) true)]
      (is (= "deferred" (get-in (info {}) [:data :allowed_values :deferred_status])))
      (let [d (get-in (info off) [:data :allowed_values])]
        (is (contains? d :deferred_status))
        (is (nil? (:deferred_status d))))
      (is (str/includes? (cli/info-cmd (ctx tmp off) {}) "Deferred status: off"))
      (is (str/includes? (cli/info-cmd (ctx tmp) {}) "Deferred status: deferred")))))

(deftest init-writes-the-deferred-status-test
  (with-tmp tmp
    (cli/init-cmd {:project-root tmp} {})
    (let [cfg (config/load-config tmp)]
      (is (some #{"deferred"} (:statuses cfg)))
      (is (= "deferred" (:deferred-status cfg))))))

(deftest create-never-lands-in-deferred-test
  (with-tmp tmp
    (let [overrides {:statuses ["in_progress" "open" "deferred" "closed"]}]
      (is (= "open" (status-of tmp (mk! tmp "T" {} overrides)))))))

(deftest defer-and-undefer-refused-when-deferral-is-off-test
  (with-tmp tmp
    (let [id     (mk! tmp "T" {} off)
          before (snapshot tmp)]
      (doseq [f [#(cli/defer-cmd (ctx tmp off) {:ids [id]})
                 #(cli/undefer-cmd (ctx tmp off) {:ids [id]})]]
        (let [e (refusal f)]
          (is (some? e))
          (is (= :deferral-off (:invalid-argument (ex-data e))))
          (is (str/includes? (ex-message e) ":statuses")
              "the error says how to turn deferral on")))
      (is (= before (snapshot tmp))))))

(deftest status-deferred-with-deferral-off-is-refused-test
  (testing "regression: with deferral off, \"deferred\" is not in :statuses, so
            status and update --status refuse it and write nothing"
    (with-tmp tmp
      (let [parent (mk! tmp "P" {} off)
            _child (mk! tmp "C" {:parent parent} off)
            before (snapshot tmp)]
        (doseq [[label f] [["status" #(cli/status-cmd (ctx tmp off) {:id parent :status "deferred"})]
                           ["update --status" #(cli/update-cmd (ctx tmp off) {:id parent :status "deferred"})]]]
          (is (= :unknown-status (:invalid-argument (ex-data (refusal f)))) label))
        (is (= before (snapshot tmp)))))))

(deftest cascade-refused-over-an-in-progress-descendant-test
  (doseq [[label f] [["defer"  (fn [c id] (cli/defer-cmd c {:ids [id]}))]
                     ["status" (fn [c id] (cli/status-cmd c {:id id :status "deferred"}))]
                     ["update --status" (fn [c id] (cli/update-cmd c {:id id :status "deferred"}))]]]
    (with-tmp tmp
      (let [parent (mk! tmp "P")
            mid    (mk! tmp "M" {:parent parent})
            leaf   (mk! tmp "L" {:parent mid})
            _      (cli/start-cmd (ctx tmp) {:id leaf})
            before (snapshot tmp)
            e      (refusal #(f (ctx tmp) parent))]
        (is (some? e) label)
        (is (str/includes? (str (ex-message e)) leaf) label)
        (is (= before (snapshot tmp)) (str label ": nothing written"))))))

(deftest defer-refuses-every-id-before-writing-any-test
  (with-tmp tmp
    (let [a      (mk! tmp "A")
          parent (mk! tmp "P")
          child  (mk! tmp "C" {:parent parent})
          _      (cli/start-cmd (ctx tmp) {:id child})
          before (snapshot tmp)]
      (is (some? (refusal #(cli/defer-cmd (ctx tmp) {:ids [a parent]}))))
      (is (= before (snapshot tmp))))))

(deftest moves-locate-every-file-before-writing-any-test
  (let [file-of  (fn [root id] (str (store/ticket-file root ".tickets" id)))
        misname! (fn [root id name]
                   (fs/move (file-of root id) (str (fs/path root ".tickets" name))))
        archive! (fn [root id]
                   (let [dir (fs/path root ".tickets" "archive")]
                     (fs/create-dirs dir)
                     (fs/copy (file-of root id) dir)))
        refused  (fn [label kind root f]
                   (let [before (snapshot root)
                         e      (refusal f)]
                     (is (= kind (:kind (ex-data e))) label)
                     (is (= before (snapshot root)) (str label ": nothing written"))))]
    (testing "a misnamed descendant refuses defer and status"
      (doseq [[label f] [["defer"  #(cli/defer-cmd %1 {:ids [%2]})]
                         ["status" #(cli/status-cmd %1 {:id %2 :status "deferred"})]]]
        (with-tmp tmp
          (let [p (mk! tmp "P") c (mk! tmp "C" {:parent p})]
            (misname! tmp c "notes.md")
            (refused label :misnamed-ticket-file tmp #(f (ctx tmp) p))))))
    (testing "a descendant held live and in the archive refuses update --status"
      (with-tmp tmp
        (let [p (mk! tmp "P") c (mk! tmp "C" {:parent p})]
          (archive! tmp c)
          (refused "update --status" :duplicate-id tmp
                   #(cli/update-cmd (ctx tmp) {:id p :status "deferred"})))))
    (testing "a descendant misnamed after the defer refuses undefer"
      (with-tmp tmp
        (let [p (mk! tmp "P") c (mk! tmp "C" {:parent p})]
          (cli/defer-cmd (ctx tmp) {:ids [p]})
          (misname! tmp c "notes.md")
          (refused "undefer" :misnamed-ticket-file tmp
                   #(cli/undefer-cmd (ctx tmp) {:ids [p]})))))
    (testing "a misnamed second id refuses defer before the first is written"
      (with-tmp tmp
        (let [a (mk! tmp "A") b (mk! tmp "B")]
          (misname! tmp b "bee.md")
          (refused "defer A B" :misnamed-ticket-file tmp
                   #(cli/defer-cmd (ctx tmp) {:ids [a b] :json? true})))))))

(deftest cascade-leaves-a-copy-of-a-descendant-alone-test
  (with-tmp tmp
    (let [p     (mk! tmp "P")
          c     (mk! tmp "C" {:parent p})
          own   (str (store/ticket-file tmp ".tickets" c))
          copy  (str (fs/path tmp ".tickets" "zz-01zzzzzzzzzz--copy.md"))
          _     (fs/copy own copy)
          stale (slurp copy)]
      (cli/add-note-cmd (ctx tmp) {:id c :text "keep me"})
      (testing "defer writes the descendant's own file and leaves the copy"
        (cli/defer-cmd (ctx tmp) {:ids [p]})
        (is (str/includes? (slurp own) "keep me"))
        (is (= "deferred" (status-of tmp p) (status-of tmp c)))
        (is (= stale (slurp copy))))
      (testing "undefer does the same"
        (cli/undefer-cmd (ctx tmp) {:ids [p]})
        (is (str/includes? (slurp own) "keep me"))
        (is (= "open" (status-of tmp p) (status-of tmp c)))
        (is (= stale (slurp copy)))))))

(deftest undefer-refuses-a-ticket-that-is-not-deferred-test
  (with-tmp tmp
    (let [a      (mk! tmp "A")
          b      (mk! tmp "B")
          _      (cli/defer-cmd (ctx tmp) {:ids [a]})
          before (snapshot tmp)
          e      (refusal #(cli/undefer-cmd (ctx tmp) {:ids [a b]}))]
      (is (some? e))
      (is (= :not-deferred (:invalid-argument (ex-data e))))
      (is (= before (snapshot tmp))))))

(deftest defer-refuses-a-ticket-in-a-terminal-status-test
  (with-tmp tmp
    (let [ov     {:statuses          ["open" "in_progress" "deferred" "closed" "wontfix"]
                  :terminal-statuses #{"closed" "wontfix"}}
          a      (mk! tmp "A" {} ov)
          b      (mk! tmp "B" {} ov)
          c      (mk! tmp "C" {} ov)
          _      (cli/close-cmd (ctx tmp ov) {:id a})
          _      (cli/status-cmd (ctx tmp ov) {:id b :status "wontfix"})
          before (snapshot tmp)]
      (doseq [id [a b]]
        (testing id
          (let [e (refusal #(cli/defer-cmd (ctx tmp ov) {:ids [c id]}))]
            (is (= :terminal (:invalid-argument (ex-data e))))
            (is (= (str id " is closed; reopen it first") (ex-message e))))))
      (is (= before (snapshot tmp))))))

(deftest defer-and-undefer-test
  (with-tmp tmp
    (let [a (mk! tmp "A")
          b (mk! tmp "B")]
      (cli/defer-cmd (ctx tmp) {:ids [a b] :summary "next quarter"})
      (is (= ["deferred" "deferred"] [(status-of tmp a) (status-of tmp b)]))
      (is (str/includes? (:body (store/load-one tmp ".tickets" a)) "next quarter")
          "--summary is recorded as a note")
      (testing "defer on a deferred ticket succeeds"
        (is (some? (cli/defer-cmd (ctx tmp) {:ids [a]}))))
      (cli/undefer-cmd (ctx tmp) {:ids [a b]})
      (is (= ["open" "open"] [(status-of tmp a) (status-of tmp b)])))))

(deftest defer-summary-survives-a-named-descendant-test
  (testing "a child named before its parent keeps its note: the parent's
            cascade doesn't write a stale copy over it"
    (with-tmp tmp
      (let [parent (mk! tmp "P")
            child  (mk! tmp "C" {:parent parent})]
        (cli/defer-cmd (ctx tmp) {:ids [child parent] :summary "parking for Q3"})
        (is (= ["deferred" "deferred"] [(status-of tmp parent) (status-of tmp child)]))
        (is (str/includes? (:body (store/load-one tmp ".tickets" child)) "parking for Q3"))))))

(deftest defer-json-test
  (with-tmp tmp
    (let [a   (mk! tmp "A")
          out (cheshire/parse-string (cli/defer-cmd (ctx tmp) {:ids [a] :json? true}) true)]
      (is (:ok out))
      (is (= ["deferred"] (mapv :status (:data out)))))))

(deftest cascade-follows-parent-only-test
  (doseq [[label into! out!]
          [["defer/undefer"
            #(cli/defer-cmd (ctx %1) {:ids [%2]})
            #(cli/undefer-cmd (ctx %1) {:ids [%2]})]
           ["status"
            #(cli/status-cmd (ctx %1) {:id %2 :status "deferred"})
            #(cli/status-cmd (ctx %1) {:id %2 :status "open"})]
           ["update --status"
            #(cli/update-cmd (ctx %1) {:id %2 :status "deferred"})
            #(cli/update-cmd (ctx %1) {:id %2 :status "open"})]
           ["defer/reopen"
            #(cli/defer-cmd (ctx %1) {:ids [%2]})
            #(cli/reopen-cmd (ctx %1) {:id %2})]]]
    (with-tmp tmp
      (let [parent  (mk! tmp "P")
            child   (mk! tmp "C" {:parent parent})
            grand   (mk! tmp "G" {:parent child})
            closed  (mk! tmp "X" {:parent parent})
            dep     (mk! tmp "D")
            linked  (mk! tmp "L")
            _       (cli/close-cmd (ctx tmp) {:id closed})
            _       (cli/dep-cmd (ctx tmp) {:from parent :to dep})
            _       (cli/link-cmd (ctx tmp) {:ids [parent linked]})]
        (into! tmp parent)
        (is (= ["deferred" "deferred" "deferred"]
               (mapv #(status-of tmp %) [parent child grand])) label)
        (is (= "closed" (status-of tmp closed)) (str label ": closed children stay closed"))
        (is (= ["open" "open"] (mapv #(status-of tmp %) [dep linked]))
            (str label ": deps and links are never followed"))
        (out! tmp parent)
        (is (= ["open" "open" "open"]
               (mapv #(status-of tmp %) [parent child grand])) label)))))

(deftest start-from-deferred-does-not-cascade-and-close-skips-ac-gate-test
  (with-tmp tmp
    (let [parent (mk! tmp "P")
          child  (mk! tmp "C" {:parent parent})
          other  (mk! tmp "O" {:acceptance ["unchecked"]})]
      (cli/defer-cmd (ctx tmp) {:ids [parent other]})
      (testing "close from deferred is intake -> terminal: no acceptance gate"
        (cli/close-cmd (ctx tmp) {:id other})
        (is (= "closed" (status-of tmp other))))
      (testing "start from deferred does not cascade"
        (cli/start-cmd (ctx tmp) {:id parent :force? true})
        (is (= "in_progress" (status-of tmp parent)))
        (is (= "deferred" (status-of tmp child)))))))

(defn- ids-of [json-out]
  (set (map :id (:data (cheshire/parse-string json-out true)))))

(deftest views-hide-deferred-unless-status-names-it-test
  (with-tmp tmp
    (let [a  (mk! tmp "A")
          b  (mk! tmp "B")
          c  (mk! tmp "C")
          d  (mk! tmp "D")
          _  (cli/dep-cmd (ctx tmp) {:from c :to d})
          _  (cli/defer-cmd (ctx tmp) {:ids [b c]})
          v  (fn [src opts] (ids-of (cli/view-cmd src (ctx tmp) (merge {:json? true} opts))))]
      (is (= #{a d} (v :list {})))
      (is (= #{a d} (v :ready {})))
      (is (= #{} (v :blocked {})))
      (is (= #{b c} (v :list {:status #{"deferred"}})))
      (is (= #{b} (v :ready {:status #{"deferred"}})))
      (is (= #{c} (v :blocked {:status #{"deferred"}})))
      (testing "--closure and --component go through the same filter"
        (is (= #{d} (v :list {:closure [c]})))
        (is (= #{d} (v :list {:component d})))))))

(deftest views-unchanged-with-deferral-off-test
  (with-tmp tmp
    (let [a (mk! tmp "A" {} off)
          f (str (first (fs/glob (fs/path tmp ".tickets") (str a "*.md"))))
          _ (spit f (str/replace (slurp f) "status: open" "status: deferred"))]
      (is (= #{a} (ids-of (cli/view-cmd :list (ctx tmp off) {:json? true}))))
      (is (= #{a} (ids-of (cli/view-cmd :ready (ctx tmp off) {:json? true}))))
      (let [prime (:data (cheshire/parse-string
                          (cli/prime-cmd (ctx tmp (merge off {:project-found? true})) {:json? true})
                          true))]
        (is (= [a] (mapv :id (:ready prime))))
        (is (not (contains? (:project prime) :deferred_count))))
      (is (not (str/includes? (cli/prime-cmd (ctx tmp (merge off {:project-found? true})) {})
                              "deferred:"))))))

(defn- disk-ctx
  "A command context built the way `knot.main` builds one: from the
   .knot.edn written to `root`, so an explicit nil key reaches the
   commands as the file wrote it."
  [root edn]
  (spit (str (fs/path root ".knot.edn")) (pr-str edn))
  (merge (config/load-config root)
         {:project-root root
          :prefix       "kno"
          :now          "2026-12-08T10:00:00Z"
          :assignee     nil}))

(deftest explicit-nil-deferred-status-turns-deferral-off-test
  (testing "explicit nil with \"deferred\" listed: deferral is off"
    (with-tmp tmp
      (is (nil? (:deferred-status
                 (disk-ctx tmp {:statuses ["open" "in_progress" "deferred" "closed"]
                                :deferred-status nil}))))))
  (testing "explicit nil with \"deferred\" terminal: the config loads, deferral off"
    (with-tmp tmp
      (let [c (disk-ctx tmp {:statuses          ["open" "in_progress" "deferred" "closed"]
                             :terminal-statuses #{"closed" "deferred"}
                             :deferred-status   nil})]
        (is (nil? (:deferred-status c)))
        (is (nil? (config/deferred-status-issue c)))
        (is (nil? (get-in (cheshire/parse-string (cli/info-cmd c {:json? true}) true)
                          [:data :allowed_values :deferred_status])))
        (let [id (mk! tmp "T" {} {:statuses          (:statuses c)
                                  :terminal-statuses (:terminal-statuses c)
                                  :deferred-status   nil})]
          (is (some #{"archive"}
                    (map str (fs/components (str (cli/status-cmd c {:id id :status "deferred"})))))
              "a terminal \"deferred\" archives like any terminal status")))))
  (testing "defer and undefer refuse, and nothing is written"
    (with-tmp tmp
      (let [c      (disk-ctx tmp {:statuses ["open" "in_progress" "deferred" "closed"]
                                  :deferred-status nil})
            id     (mk! tmp "T" {} {:statuses (:statuses c) :deferred-status nil})
            before (snapshot tmp)]
        (doseq [f [#(cli/defer-cmd c {:ids [id]})
                   #(cli/undefer-cmd c {:ids [id]})]]
          (let [e (refusal f)]
            (is (= :deferral-off (:invalid-argument (ex-data e))))
            (is (str/includes? (str (ex-message e)) ":deferred-status nil")
                "the error names the explicit nil as a way deferral is off")))
        (is (= before (snapshot tmp))))))
  (testing "a ticket in \"deferred\" is an ordinary ticket: the views show it, prime counts nothing"
    (with-tmp tmp
      (let [c (disk-ctx tmp {:statuses ["open" "in_progress" "deferred" "closed"]
                             :deferred-status nil})
            a (mk! tmp "A" {} {:statuses (:statuses c) :deferred-status nil})]
        (cli/status-cmd c {:id a :status "deferred"})
        (is (= #{a} (ids-of (cli/view-cmd :list c {:json? true}))))
        (is (not (contains? (:project (:data (cheshire/parse-string
                                              (cli/prime-cmd (assoc c :project-found? true)
                                                             {:json? true})
                                              true)))
                            :deferred_count)))))))

(deftest deferred-ticket-stays-in-the-graph-test
  (with-tmp tmp
    (let [parent (mk! tmp "P")
          blocker (mk! tmp "B")
          waiter  (mk! tmp "W")
          child   (mk! tmp "C" {:parent parent})
          _       (cli/dep-cmd (ctx tmp) {:from waiter :to blocker})
          _       (cli/defer-cmd (ctx tmp) {:ids [blocker]})
          _       (cli/status-cmd (ctx tmp) {:id child :status "deferred"})
          rows    (:data (cheshire/parse-string
                          (cli/view-cmd :list (ctx tmp) {:json? true :status #{"deferred" "open"}})
                          true))
          row     (fn [id] (first (filter #(= id (:id %)) rows)))]
      (testing "a deferred ticket still blocks its dependents"
        (is (contains? (ids-of (cli/view-cmd :blocked (ctx tmp) {:json? true})) waiter)))
      (testing "a deferred ticket counts in the graph metrics"
        (is (= 1 (:leverage (row blocker))))
        (is (= 1 (:coupling (row blocker))))
        (is (= 1 (:level (row waiter))))
        (is (some? (:cc (row blocker))))
        (is (= (:cc (row blocker)) (:cc (row waiter)))))
      (testing "Ready stays structural: a deferred ticket with no open deps is ready"
        (is (contains? (ids-of (cli/view-cmd :ready (ctx tmp) {:json? true :status #{"deferred"}}))
                       blocker)))
      (testing "a deferred child holds its umbrella open"
        (cli/start-cmd (ctx tmp) {:id parent :force? true})
        (is (:open-children (ex-data (refusal #(cli/close-cmd (ctx tmp) {:id parent})))))))))

(deftest prime-counts-and-hides-deferred-test
  (with-tmp tmp
    (let [a   (mk! tmp "A")
          b   (mk! tmp "B")
          _   (cli/defer-cmd (ctx tmp) {:ids [b]})
          pc  (ctx tmp {:project-found? true})
          j   (:data (cheshire/parse-string (cli/prime-cmd pc {:json? true}) true))]
      (is (= [a] (mapv :id (:ready j))))
      (is (= 1 (get-in j [:project :deferred_count])))
      (is (str/includes? (cli/prime-cmd pc {}) "deferred: 1"))
      (is (= [b] (mapv :id (get-in (cheshire/parse-string
                                    (cli/prime-cmd pc {:json? true :status #{"deferred"}})
                                    true)
                                   [:data :ready])))))))

(deftest check-warns-about-deferral-inconsistencies-test
  (with-tmp tmp
    (let [parent  (mk! tmp "P")
          child   (mk! tmp "C" {:parent parent})
          blocker (mk! tmp "B")
          waiter  (mk! tmp "W")
          _       (cli/dep-cmd (ctx tmp) {:from waiter :to blocker})
          _       (cli/defer-cmd (ctx tmp) {:ids [parent blocker]})
          ;; a hand edit (or `start` on the child) leaves the child undeferred
          _       (cli/status-cmd (ctx tmp) {:id child :status "open"})
          issues  (get-in (cheshire/parse-string
                           (:stdout (cli/check-cmd (ctx tmp) {:json? true}))
                           true)
                          [:data :issues])
          by-code (group-by :code issues)]
      (is (= [[child]] (mapv :ids (get by-code "child_of_deferred"))))
      (is (= ["warning"] (mapv :severity (get by-code "child_of_deferred"))))
      (is (= [[waiter]] (mapv :ids (get by-code "depends_on_deferred"))))
      (is (= ["warning"] (mapv :severity (get by-code "depends_on_deferred")))))))

(def ^:private classpath
  (str (fs/path (System/getProperty "user.dir") "src")
       java.io.File/pathSeparator
       (fs/path (System/getProperty "user.dir") "resources")))

(defn- run-knot [cwd & args]
  @(p/process (concat ["bb" "-cp" classpath "-e"
                       (str "(require '[knot.main]) "
                            "(apply (resolve 'knot.main/-main) *command-line-args*)")
                       "--"]
                      args)
              {:dir cwd :in "" :out :string :err :string}))

(deftest defer-cli-envelopes-test
  (with-tmp tmp
    (run-knot tmp "init")
    (let [id (get-in (cheshire/parse-string (:out (run-knot tmp "create" "A" "--json")) true)
                     [:data :id])
          r  (run-knot tmp "undefer" id "--json")
          e  (cheshire/parse-string (:out r) true)]
      (is (= 1 (:exit r)))
      (is (= "invalid_argument" (get-in e [:error :code])))
      (let [r (run-knot tmp "defer" id "--summary" "later" "--json")]
        (is (zero? (:exit r)) (:err r))
        (is (= ["deferred"] (mapv :status (:data (cheshire/parse-string (:out r) true))))))
      (let [r (run-knot tmp "undefer" id)]
        (is (zero? (:exit r)) (:err r)))
      (spit (str (fs/path tmp ".knot.edn")) (pr-str {:statuses ["open" "in_progress" "closed"]}))
      (let [r (run-knot tmp "defer" id "--json")
            e (cheshire/parse-string (:out r) true)]
        (is (= 1 (:exit r)))
        (is (= "invalid_argument" (get-in e [:error :code])))
        (is (str/includes? (get-in e [:error :message]) ":statuses"))))))
