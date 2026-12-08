(ns knot.query
  "Pure graph algorithms over ticket sequences:
   cycle detection, dep-tree, ready/blocked, filters."
  (:require [clojure.string :as str]
            [knot.acceptance :as acceptance]))

(defn non-terminal
  "Return only those tickets whose `:status` is not in `terminal-statuses`.
   Preserves input order. Tickets without a `:status` are kept (lenient)."
  [tickets terminal-statuses]
  (remove (fn [t]
            (contains? terminal-statuses
                       (get-in t [:frontmatter :status])))
          tickets))

(defn- match-criterion?
  "True when ticket `t` matches the value-set `vs` under criteria key `k`.
   Empty/nil `vs` is a no-op match. `:tag` checks set overlap with the
   ticket's `:tags`; the scalar enum keys (`:type`, `:status`, `:mode`,
   `:assignee`, `:priority`, `:parent`) do equality lookup on the matching
   frontmatter key. `:assignee` additionally reads `\"\"` in `vs` as
   \"unassigned\" — it matches tickets with no `:assignee` key and tickets
   whose `:assignee` is blank, mirroring the write-side clear convention
   (`update --assignee \"\"`). `:priority` matches integer-equality; tickets without a
   `:priority` field are excluded (mirrors `:assignee`/`:mode`). `:parent`
   matches direct children by canonical-id equality; tickets without a
   `:parent` are excluded (no orphan sentinel).
   `:acceptance-complete` requires the ticket to have at least one
   `:acceptance` entry and matches against the boolean
   `(every? :done acceptance)` — tickets with no AC list are excluded
   from both `#{true}` and `#{false}` filters. Throws on unknown
   criterion keys — silent fall-through would let a typo'd key match
   every ticket and quietly disable the user's intended filter."
  [k vs t]
  (if (empty? vs)
    true
    (let [fm (:frontmatter t)]
      (case k
        :tag      (boolean (some vs (or (:tags fm) [])))
        :status   (contains? vs (:status fm))
        :mode     (contains? vs (:mode fm))
        :assignee (let [a (:assignee fm)]
                    (or (contains? vs a)
                        (and (contains? vs "") (str/blank? (or a "")))))
        :type     (contains? vs (:type fm))
        :priority (contains? vs (:priority fm))
        :parent   (contains? vs (:parent fm))
        :acceptance-complete
        (let [ac (:acceptance fm)]
          (and (seq ac) (contains? vs (every? :done ac))))
        (throw (ex-info (str "filter-tickets: unknown criterion key " k)
                        {:key k}))))))

(defn hide-deferred
  "Drop the tickets in `deferred-status` unless `criteria`'s `:status`
   names it: the default views' rule for deferred tickets (ADR 0023). A
   no-op when deferral is off (`deferred-status` nil). Preserves input
   order."
  [tickets deferred-status criteria]
  (if (and deferred-status
           (not (contains? (:status criteria) deferred-status)))
    (remove #(= deferred-status (get-in % [:frontmatter :status])) tickets)
    tickets))

(defn filter-tickets
  "Return tickets matching every criterion in `criteria`. Composable filter
   primitive shared by `ls` and `ready`. `criteria` is a map from criterion
   key to a set of allowed values:
     :status, :type, :mode, :assignee — equality on the corresponding
       frontmatter key.
     :tag — set overlap with the ticket's `:tags` list.
   nil/empty `criteria`, or a key with an empty set, applies no filter for
   that dimension. Preserves input order."
  [tickets criteria]
  (if (or (nil? criteria) (empty? criteria))
    tickets
    (filter (fn [t]
              (every? (fn [[k vs]] (match-criterion? k vs t)) criteria))
            tickets)))

(defn- index-by-id
  "Build an `{id -> ticket}` map from a tickets seq."
  [tickets]
  (into {} (map (fn [t] [(get-in t [:frontmatter :id]) t])) tickets))

(defn- deps-of
  "Read the `:deps` list out of a ticket's frontmatter; nil-safe."
  [ticket]
  (or (get-in ticket [:frontmatter :deps]) []))

(defn- find-path
  "DFS from `start` to `target` in the deps graph defined by `index`.
   Returns the id-vector path `[start ... target]` when found, else nil.
   The visited-set guards against pre-existing cycles in the graph so the
   walk terminates regardless of input shape. Missing nodes (broken refs)
   are treated as having no children."
  [index start target]
  (letfn [(go [node visited]
            (cond
              (= node target)          [node]
              (contains? visited node) nil
              :else
              (let [visited* (conj visited node)
                    children (deps-of (get index node))]
                (some (fn [c]
                        (when-let [sub (go c visited*)]
                          (cons node sub)))
                      children))))]
    (some-> (go start #{}) vec)))

(defn would-create-cycle?
  "Return the offending cycle path as a vector of ids when adding the edge
   `from → to` to `tickets` would introduce a cycle. The path starts and
   ends at `from`. Returns nil when the edge is safe to add. Self-loops
   (from = to) return `[from to]` directly. Missing tickets are treated
   as having no deps — broken refs are not cycles."
  [tickets from to]
  (if (= from to)
    [from to]
    (let [index     (index-by-id tickets)
          path-back (find-path index to from)]
      (when path-back
        (vec (cons from path-back))))))

(defn- terminal-status?
  [terminal-statuses status]
  (contains? terminal-statuses status))

(defn- live?
  "True when ticket's status is not in `terminal-statuses` (i.e., live work)."
  [terminal-statuses ticket]
  (not (terminal-status? terminal-statuses
                         (get-in ticket [:frontmatter :status]))))

(defn- dep-status
  "Lookup the status of the ticket referenced by `dep-id` in `index`.
   Returns nil for missing refs (broken)."
  [index dep-id]
  (get-in (get index dep-id) [:frontmatter :status]))

(defn- all-deps-terminal?
  "True when every entry in the ticket's `:deps` resolves to a ticket whose
   status is in `terminal-statuses`. A missing referent is NOT terminal —
   it blocks readiness, in keeping with broken-ref-as-blocker semantics."
  [terminal-statuses index ticket]
  (let [deps (deps-of ticket)]
    (every? #(terminal-status? terminal-statuses (dep-status index %)) deps)))

(defn- any-dep-non-terminal?
  "True when at least one of the ticket's `:deps` is not in a terminal
   status. Missing referents count as non-terminal."
  [terminal-statuses index ticket]
  (let [deps (deps-of ticket)]
    (boolean (some #(not (terminal-status? terminal-statuses (dep-status index %))) deps))))

(defn- by-priority-then-created-desc
  "Sort comparator key for `ready`: lower priority first (0 = highest),
   then newer `:created` first. Tickets without a priority sort after
   any explicit priority. Tickets without `:created` sort last within
   their priority bucket."
  [t]
  (let [fm (:frontmatter t)
        p  (:priority fm)
        c  (:created fm)]
    [(if (number? p) p Long/MAX_VALUE)
     ;; descending by created → invert via a string compare on a
     ;; placeholder for nils so they sort last
     (or c "")]))

(defn- compare-ready-order
  "Two-arg comparator: priority ascending, then `:created` descending."
  [a b]
  (let [[pa ca] (by-priority-then-created-desc a)
        [pb cb] (by-priority-then-created-desc b)
        cmp     (compare pa pb)]
    (if (zero? cmp)
      (compare cb ca)
      cmp)))

(defn ready-to-close?
  "True when `ticket` is in the project's `active-status` lane, has at
   least one acceptance entry, and every entry is `:done`. The empty/nil
   AC short-circuit is deliberate — `acceptance/complete?` is vacuously
   true on no AC, but a ticket with no checklist isn't 'ready to close',
   it's just normal in-progress work."
  [ticket active-status]
  (let [fm (:frontmatter ticket)
        ac (:acceptance fm)]
    (boolean (and (= (:status fm) active-status)
                  (seq ac)
                  (acceptance/complete? ac)))))

(defn ready
  "Return live (non-terminal) tickets whose every `:deps` entry resolves to
   a terminal-status ticket. Sorted by priority ascending (0 = highest),
   then `:created` descending. Missing dep refs block readiness."
  [tickets terminal-statuses]
  (let [index (index-by-id tickets)
        live  (filter (partial live? terminal-statuses) tickets)]
    (->> live
         (filter (partial all-deps-terminal? terminal-statuses index))
         (sort compare-ready-order)
         vec)))

(defn blocked
  "Return live (non-terminal) tickets that have at least one `:deps` entry
   whose referent is not in a terminal status. Missing refs count as
   non-terminal (broken-ref-as-blocker). Same sort order as `ready`."
  [tickets terminal-statuses]
  (let [index (index-by-id tickets)
        live  (filter (partial live? terminal-statuses) tickets)]
    (->> live
         (filter (partial any-dep-non-terminal? terminal-statuses index))
         (sort compare-ready-order)
         vec)))

(defn blocking
  "Return tickets whose `:deps` contains `id` — i.e. the tickets that the
   ticket with `id` is blocking. Preserves input order. Tickets without
   `:deps` are skipped (nil-safe)."
  [tickets id]
  (filter (fn [t] (some #{id} (or (get-in t [:frontmatter :deps]) [])))
          tickets))

(defn children
  "Return tickets whose `:parent` equals `id`. Preserves input order.
   Tickets without `:parent` are skipped (nil-safe)."
  [tickets id]
  (filter (fn [t] (= id (get-in t [:frontmatter :parent])))
          tickets))

(defn documents-for
  "Return documents whose `:ticket` equals `id`. Preserves input order.
   Documents without `:ticket` are skipped (nil-safe). The document side
   owns the edge; nothing is stored on the ticket, so there is nothing to
   drift. Mirrors `children`."
  [docs id]
  (filter (fn [d] (= id (get-in d [:frontmatter :ticket])))
          docs))

(defn children-progress
  "Map of `parent-id -> [terminal-count total-count]` over the direct
   children in `tickets`, each pair ordered as `acceptance/progress`
   orders its own. `total` is the number of tickets whose `:parent` is
   that id; `terminal` is the subset whose `:status` is in
   `terminal-statuses` (so a `Won't do:` closure counts: the metric is
   \"off the umbrella's plate\", not \"shipped\"). An id with no children
   has no entry, so callers read a non-umbrella as `nil`. Counts direct
   children only, never descendants."
  [tickets terminal-statuses]
  (reduce (fn [m t]
            (let [{:keys [parent status]} (:frontmatter t)]
              (if (some? parent)
                (let [[terminal total] (get m parent [0 0])]
                  (assoc m parent [(cond-> terminal
                                     (terminal-status? terminal-statuses status) inc)
                                   (inc total)]))
                m)))
          {}
          tickets))

(defn- resolve-ref-list
  "Map a sequence of ids to inverse-section entries: `{:id ... :ticket ...}`
   for known ids, `{:id ... :missing? true}` for unknown ones. Preserves
   input order."
  [ids index]
  (mapv (fn [id]
          (if-let [t (get index id)]
            {:id id :ticket t}
            {:id id :missing? true}))
        ids))

(defn- ticket->entry
  "Project a full ticket into the resolved-ref entry shape used by inverse
   sections."
  [t]
  {:id (get-in t [:frontmatter :id]) :ticket t})

(defn inverses
  "Compute the four inverse sections for `ticket` against `tickets`:
     :blockers — entries built from `ticket`'s `:deps` ids
     :blocking — entries for tickets that have `ticket`'s id in their `:deps`
     :children — entries for tickets whose `:parent` is `ticket`'s id
     :linked   — entries built from `ticket`'s `:links` ids
   Each entry is `{:id ... :ticket <full-ticket>}` for resolved refs or
   `{:id ... :missing? true}` for broken ones. `:blocking` and `:children`
   come from query results so they can never be missing; `:blockers` and
   `:linked` come from the source ticket's own ref lists and may include
   missing entries."
  [ticket tickets]
  (let [index (index-by-id tickets)
        fm    (:frontmatter ticket)
        id    (:id fm)]
    {:blockers (resolve-ref-list (or (:deps fm) []) index)
     :blocking (mapv ticket->entry (blocking tickets id))
     :children (mapv ticket->entry (children tickets id))
     :linked   (resolve-ref-list (or (:links fm) []) index)}))

(defn broken-refs
  "Return a vector of broken reference descriptors for `ticket` against
   the id-set defined by `tickets`. Each entry is `{:kind <:deps|:parent>
   :id <missing-id>}`. The deps refs appear in declaration order before
   the parent ref. Empty when `ticket` has no broken refs."
  [ticket tickets]
  (let [known (into #{} (map #(get-in % [:frontmatter :id])) tickets)
        fm    (:frontmatter ticket)
        dep-refs   (for [d (or (:deps fm) [])
                         :when (not (contains? known d))]
                     {:kind :deps :id d})
        parent-id  (:parent fm)
        parent-ref (when (and parent-id (not (contains? known parent-id)))
                     {:kind :parent :id parent-id})]
    (vec (cond-> dep-refs
           parent-ref (concat [parent-ref])))))

(defn dep-tree
  "Build a nested data structure rooted at `root-id` showing the deps
   subtree. Each node is `{:id ... :ticket ... :children [...]}`.

   Default mode dedupes: an id seen earlier in the left-to-right walk
   yields a leaf `{:id ... :ticket ... :seen-before? true}` with no
   children — used by the renderer to mark with `↑`. With `:full? true`
   in `opts`, every occurrence is expanded fully; only true cycles
   (ids in the current ancestor path) are broken with `:seen-before?
   true` to prevent infinite recursion.

   Missing referents (broken refs, including a missing root) yield
   `{:id ... :missing? true}` — no `:ticket`, no `:children`."
  [tickets root-id {:keys [full?] :or {full? false}}]
  (let [index (index-by-id tickets)]
    (letfn [(build [id ancestors seen]
              (cond
                (nil? (get index id))
                [{:id id :missing? true} seen]

                (and (not full?) (contains? seen id))
                [{:id id :ticket (get index id) :seen-before? true} seen]

                (and full? (contains? ancestors id))
                [{:id id :ticket (get index id) :seen-before? true} seen]

                :else
                (let [t     (get index id)
                      deps  (deps-of t)
                      seen* (conj seen id)
                      anc*  (conj ancestors id)
                      [children seen-out]
                      (reduce (fn [[acc s] d]
                                (let [[child s*] (build d anc* s)]
                                  [(conj acc child) s*]))
                              [[] seen*]
                              deps)]
                  [{:id id :ticket t :children children} seen-out])))]
      (first (build root-id #{} #{})))))

(defn project-cycles
  "Return a vector of cycle paths found anywhere in the deps graph defined
   by `tickets`. Each cycle path is a vector of ids `[v ... v]` whose first
   and last elements are equal. Self-loops appear as `[id id]`. Missing
   refs do not produce phantom cycles. Order is deterministic per the
   DFS traversal — tests should canonicalize before equality."
  [tickets]
  (let [index (index-by-id tickets)
        ids   (mapv #(get-in % [:frontmatter :id]) tickets)]
    (loop [remaining ids
           color     {}
           cycles    []]
      (if-let [start (first remaining)]
        (if (contains? color start)
          (recur (rest remaining) color cycles)
          (let [;; iterative DFS: stack frames carry (node, deps-iterator).
                ;; on first visit we mark :gray and push children; on pop
                ;; we mark :black. when a child is :gray, that's a cycle.
                [color* cycles*]
                (loop [stack  [[start (seq (deps-of (get index start))) [start]]]
                       color  (assoc color start :gray)
                       cycles cycles]
                  (if (empty? stack)
                    [color cycles]
                    (let [[node deps path] (peek stack)]
                      (if-let [child (first deps)]
                        (let [stack* (conj (pop stack)
                                           [node (next deps) path])]
                          (cond
                            (= :gray (color child))
                            (let [idx        (.indexOf ^java.util.List path child)
                                  cycle-path (-> (subvec path idx)
                                                 (conj child))]
                              (recur stack* color (conj cycles cycle-path)))

                            (= :black (color child))
                            (recur stack* color cycles)

                            (nil? (get index child))
                            ;; broken ref: skip without coloring
                            (recur stack* color cycles)

                            :else
                            (recur (conj stack* [child
                                                 (seq (deps-of (get index child)))
                                                 (conj path child)])
                                   (assoc color child :gray)
                                   cycles)))
                        ;; no more deps at this frame: mark black and pop
                        (recur (pop stack) (assoc color node :black) cycles)))))]
            (recur (rest remaining) color* cycles*)))
        cycles))))

(defn closure-set
  "Return the set of ticket ids in the undirected transitive closure of
   `seed-ids` over the relationship `axes` (a subset of #{:parent :deps
   :links}), computed across the full `tickets` corpus.

   Each axis contributes undirected edges: `:parent` links a ticket to its
   parent (and so, in reverse, to its children), `:deps` links a ticket to
   each blocker (and to its dependents), `:links` to each linked ticket.
   The walk is symmetric in all three.

   Membership is graph-faithful regardless of status. A seed that resolves
   to a known ticket is always included; an isolated seed yields a
   singleton. Edges to ids absent from the corpus (broken refs) are dropped
   from membership, and cycles are guarded by the visited set, so the walk
   terminates on any input shape."
  [tickets seed-ids axes]
  (let [known (into #{} (map #(get-in % [:frontmatter :id])) tickets)
        out   (fn [fm]
                (cond-> []
                  (contains? axes :parent) (into (when-let [p (:parent fm)] [p]))
                  (contains? axes :deps)   (into (:deps fm))
                  (contains? axes :links)  (into (:links fm))))
        adj   (reduce (fn [m t]
                        (let [fm (:frontmatter t)
                              id (:id fm)]
                          (reduce (fn [m* nbr]
                                    (if (contains? known nbr)
                                      (-> m*
                                          (update id (fnil conj #{}) nbr)
                                          (update nbr (fnil conj #{}) id))
                                      m*))
                                  m
                                  (out fm))))
                      {}
                      tickets)]
    (loop [stack (vec (filter known seed-ids))
           seen  #{}]
      (if-let [node (peek stack)]
        (if (contains? seen node)
          (recur (pop stack) seen)
          (recur (into (pop stack) (get adj node)) (conj seen node)))
        seen))))

(defn- dependents-by-id
  "Reverse-:deps adjacency over the ids in `index`: `{d -> #{ids of tickets
   that list d in their :deps}}`. Broken refs (deps on ids absent from
   `index`) are dropped."
  [index tickets]
  (reduce (fn [m t]
            (let [tid (get-in t [:frontmatter :id])]
              (reduce (fn [m* d]
                        (if (get index d)
                          (update m* d (fnil conj #{}) tid)
                          m*))
                      m
                      (deps-of t))))
          {}
          tickets))

(defn leverage
  "Map of `id -> count` for every LIVE ticket in `tickets`: how many live
   tickets transitively depend on it through `:deps` (the directed
   reverse-:deps cone), computed over the live-induced deps subgraph. A
   closed (terminal) intermediary is NON-CONDUCTIVE: it severs the cone, so
   dependents reachable only through it are not counted, and a closed node
   is never tallied. The ticket itself is excluded. Closed tickets are
   absent from the map, as in `levels`.

   Cycles are guarded by a visited set and broken refs (deps pointing at
   ids absent from the corpus) are dropped — same conventions as
   `closure-set`/`dep-tree`."
  [tickets terminal-statuses]
  (let [index      (index-by-id tickets)
        dependents (dependents-by-id index tickets)
        cone-size  (fn [id]
                     (loop [stack (vec (get dependents id))
                            seen  #{}]
                       (if-let [node (peek stack)]
                         (cond
                           (contains? seen node)
                           (recur (pop stack) seen)
                           ;; closed intermediary severs the cone: mark seen as
                           ;; a cycle guard but do not traverse through it (its
                           ;; own dependents are unreached via this path) and
                           ;; do not tally it (count is live-only).
                           (terminal-status? terminal-statuses (dep-status index node))
                           (recur (pop stack) (conj seen node))
                           :else
                           (recur (into (pop stack) (get dependents node)) (conj seen node)))
                         (count (filter #(and (not= % id)
                                              (live? terminal-statuses (get index %)))
                                        seen)))))]
    (into {}
          (comp (filter (partial live? terminal-statuses))
                (map (fn [t]
                       (let [id (get-in t [:frontmatter :id])]
                         [id (cone-size id)]))))
          tickets)))

(defn levels
  "Map of `id -> level` for every LIVE ticket in `tickets`: the length of
   the longest chain of live blockers beneath it through `:deps`, computed
   over the live-induced deps subgraph. `0` exactly when the ticket is
   `ready` (no live dep), `n` when some chain of `n` still-open deps must
   close before it can start.

   Whole-graph, never umbrella-scoped — a blocker under another parent
   still gates. A closed (terminal) dep is NON-CONDUCTIVE, exactly as in
   `leverage`: it severs the chain, so `a -> b(closed) -> c` leaves `a` at
   0. Unlike `leverage`, a broken ref is NOT dropped — a missing referent
   counts as a live leaf blocker (level >= 1), which is what keeps
   `ready <=> level 0` exact and matches how `blocked` reads it.

   A ticket that sits on a live `:deps` cycle, or depends through one, has
   no finite longest chain: its value is `nil` (rendered `-`, emitted as
   JSON `null`). A cycle is a data error `knot check` reports, not a
   schedule. Closed tickets are not nodes of the live-induced subgraph and
   are absent from the map entirely, so callers reading it with `get` see
   `nil` for them too.

   One memoised depth-first pass over the whole corpus, guarded by the
   on-stack path set."
  [tickets terminal-statuses]
  (let [index (index-by-id tickets)
        memo  (atom {})]
    (letfn [(live-dep? [dep-id]
              (not (terminal-status? terminal-statuses (dep-status index dep-id))))
            (level-of [id on-stack]
              (cond
                (contains? on-stack id) nil
                (contains? @memo id)    (get @memo id)
                :else
                (let [live-deps (filter live-dep? (deps-of (get index id)))
                      ;; a missing referent is a live leaf: chain length 0
                      ;; below it, so it counts toward live-deps but has no
                      ;; subtree to walk
                      sub       (map #(level-of % (conj on-stack id))
                                     (filter #(get index %) live-deps))
                      value     (cond
                                  (empty? live-deps)  0
                                  (some nil? sub)     nil
                                  :else               (inc (apply max 0 sub)))]
                  (swap! memo assoc id value)
                  value)))]
      (into {}
            (comp (filter (partial live? terminal-statuses))
                  (map (fn [t]
                         (let [id (get-in t [:frontmatter :id])]
                           [id (level-of id #{})]))))
            tickets))))

(defn coupling
  "Map of `id -> count` for every LIVE ticket in `tickets`: how many
   DISTINCT live tickets it is directly connected to at one hop through
   `:deps` (in EITHER direction) or `:links` — the undirected 1-hop degree
   over those two axes, computed on the live-induced graph. Closed tickets
   are absent from the map, as in `levels`.

   `:parent` is excluded. Both directions of `:deps` count: forward
   `(:deps fm)` plus reverse (tickets that list the id in their own
   `:deps`). Neighbors are deduped across axes, so a pair joined by BOTH a
   dep and a link counts once. Closed (terminal) neighbors and broken refs
   (ids absent from the corpus) are dropped, and the ticket itself is never
   counted."
  [tickets terminal-statuses]
  (let [index        (index-by-id tickets)
        reverse-deps (dependents-by-id index tickets)
        degree       (fn [id]
                       (let [fm        (:frontmatter (get index id))
                             forward   (concat (:deps fm) (:links fm))
                             neighbors (disj (into #{} (concat forward (get reverse-deps id))) id)]
                         (->> neighbors
                              (map index)
                              (filter some?)
                              (filter #(live? terminal-statuses %))
                              count)))]
    (into {}
          (comp (filter (partial live? terminal-statuses))
                (map (fn [t]
                       (let [id (get-in t [:frontmatter :id])]
                         [id (degree id)]))))
          tickets)))

(defn connected-components
  "Partition the LIVE-INDUCED undirected graph of `tickets` into connected
   components over `:parent` ∪ `:deps` ∪ `:links`, and return a map from
   ticket id to a global ordinal for members of MULTI-member components.

   Only live (non-terminal) tickets are nodes; closed tickets are
   NON-CONDUCTIVE — they are not nodes and edges incident to them are
   dropped, so a cluster joined only through a closed ticket splits.
   Broken refs (ids absent from the live corpus) are likewise dropped.
   This deliberately diverges from `closure-set`, which is corpus-wide.

   Ordinals are assigned globally and filter-independently: components with
   ≥2 members are sorted size-descending (largest = 1), ties broken by the
   minimum member id, and numbered 1, 2, 3, …. Singleton live tickets get
   NO entry (lookup → nil), as do closed tickets. The map is intended to be
   looked up per row: present ⇒ multi-member ordinal, absent ⇒ render `-`
   (text) / `null` (JSON)."
  [tickets terminal-statuses]
  (let [live  (filter #(live? terminal-statuses %) tickets)
        known (into #{} (map #(get-in % [:frontmatter :id])) live)
        out   (fn [fm]
                (cond-> []
                  (:parent fm) (conj (:parent fm))
                  true         (into (:deps fm))
                  true         (into (:links fm))))
        adj   (reduce (fn [m t]
                        (let [fm (:frontmatter t)
                              id (:id fm)]
                          (reduce (fn [m* nbr]
                                    (if (contains? known nbr)
                                      (-> m*
                                          (update id (fnil conj #{}) nbr)
                                          (update nbr (fnil conj #{}) id))
                                      m*))
                                  m
                                  (out fm))))
                      {}
                      live)
        ;; flood each unseen node to collect its full component as a set
        comps (loop [ids (map #(get-in % [:frontmatter :id]) live)
                     seen #{}
                     acc  []]
                (if-let [id (first ids)]
                  (if (contains? seen id)
                    (recur (rest ids) seen acc)
                    (let [comp (loop [stack [id] members #{}]
                                 (if-let [node (peek stack)]
                                   (if (contains? members node)
                                     (recur (pop stack) members)
                                     (recur (into (pop stack) (get adj node))
                                            (conj members node)))
                                   members))]
                      (recur (rest ids) (into seen comp) (conj acc comp))))
                  acc))
        ranked (->> comps
                    (filter #(>= (count %) 2))
                    (sort-by (juxt #(- (count %)) #(first (sort %)))))]
    (into {}
          (mapcat (fn [ordinal comp]
                    (map (fn [id] [id ordinal]) comp))
                  (iterate inc 1)
                  ranked))))

(defn live-component
  "Return the id-set of the connected component containing `seed` in the
   LIVE-INDUCED undirected graph of `tickets` over `:parent` ∪ `:deps` ∪
   `:links`. This is the per-seed member-set `connected-components` floods
   internally but does not expose; here it INCLUDES a singleton `{seed}`.

   Only live (non-terminal) tickets are nodes: closed tickets are
   NON-CONDUCTIVE (not nodes, incident edges dropped), so a cluster joined
   only through a closed ticket splits — `--component` and the `CC` column
   see the same partition. Broken refs (ids absent from the live corpus)
   are dropped and the flood is visited-guarded, so it terminates on any
   input. A live seed with no live neighbors yields `{seed}`; a closed or
   unknown seed (the cli liveness gate forbids the former) yields `{seed}`
   too, since it is not a node and floods nowhere."
  [tickets seed terminal-statuses]
  (let [live  (filter #(live? terminal-statuses %) tickets)
        known (into #{} (map #(get-in % [:frontmatter :id])) live)
        out   (fn [fm]
                (cond-> []
                  (:parent fm) (conj (:parent fm))
                  true         (into (:deps fm))
                  true         (into (:links fm))))
        adj   (reduce (fn [m t]
                        (let [fm (:frontmatter t)
                              id (:id fm)]
                          (reduce (fn [m* nbr]
                                    (if (contains? known nbr)
                                      (-> m*
                                          (update id (fnil conj #{}) nbr)
                                          (update nbr (fnil conj #{}) id))
                                      m*))
                                  m
                                  (out fm))))
                      {}
                      live)]
    (loop [stack [seed] members #{}]
      (if-let [node (peek stack)]
        (if (contains? members node)
          (recur (pop stack) members)
          (recur (into (pop stack) (get adj node)) (conj members node)))
        members))))
