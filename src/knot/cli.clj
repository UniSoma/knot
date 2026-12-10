(ns knot.cli
  "Per-command argument specs and handlers. Wired by knot.main via
   babashka.cli/dispatch."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [flatland.ordered.map :as om]
            [knot.acceptance :as acceptance]
            [knot.check :as check]
            [knot.config :as config]
            [knot.doc :as doc]
            [knot.git :as git]
            [knot.listing :as listing]
            [knot.output :as output]
            [knot.query :as query]
            [knot.schema :as schema]
            [knot.store :as store]
            [knot.ticket :as ticket]
            [knot.version :as version])
  (:import (java.time Instant)))

(defn on-path?
  "True when `cmd` resolves on the current PATH."
  [cmd]
  (some? (fs/which cmd)))

(defn resolve-editor
  "Pick an editor command from `env`: `$VISUAL → $EDITOR → nano → vi`.
   `env` is a map of env-var name → value (typically `(System/getenv)`)."
  [env]
  (let [visual (get env "VISUAL")
        editor (get env "EDITOR")]
    (cond
      (and visual (not (str/blank? visual))) visual
      (and editor (not (str/blank? editor))) editor
      (on-path? "nano")                      "nano"
      :else                                  "vi")))

(defn- now-iso []
  (str (Instant/now)))

(defn- build-body
  "Assemble the markdown body from the optional section flags. The title
   and the acceptance criteria live in frontmatter, not the body — with
   no sections supplied the body is the empty string."
  [{:keys [description design]}]
  (let [sections
        (cond-> []
          (not (str/blank? description))
          (conj (str "## Description\n\n" description "\n"))

          (not (str/blank? design))
          (conj (str "## Design\n\n" design "\n")))]
    (if (empty? sections)
      ""
      (str/join "\n" sections))))

(def ^:private stored-fence-remedy
  "Close a stored fence with `knot update --body` or `knot edit`.")

(defn- validate-closed-fences!
  "Refuse `content` when it ends with a fenced code block still open,
   which would swallow every section after it. `label` names the
   offending input in the message; `remedy`, when given, replaces the
   message's closing `Add the closing fence.` Throws `ex-info` carrying
   `:open-fence` before any write."
  ([label content]
   (validate-closed-fences! label content "Add the closing fence."))
  ([label content remedy]
   (when-let [fence (ticket/open-fence content)]
     (throw (ex-info (str label " opens a code fence at \"" fence
                          "\" that it does not close: a section must close "
                          "its own fences. " remedy)
                     {:open-fence fence})))))

(defn- validate-section-fragment!
  "Refuse `content` when it carries a heading outside a fenced code block
   that would end the section it is written into, or ends with a fence
   still open, which would swallow the sections after it. `label` names
   the offending input in the message (`--description`, `--design`,
   `note content`, `--summary`). Throws `ex-info` carrying
   `:offending-heading` or `:open-fence`, so every sectional write path
   can refuse before touching a file."
  [label content]
  (when-let [heading (ticket/section-breaking-heading content)]
    (throw (ex-info (str label " contains the heading \"" heading
                         "\": a section ends at the next ## line, so headings "
                         "inside a section must be ### or deeper. Use "
                         "update --body to write whole sections.")
                    {:offending-heading heading})))
  (validate-closed-fences! label content))

(defn- validate-no-reserved-sections!
  "Refuse a `--body` carrying a section `show` synthesizes rather than
   stores. Stored, it duplicates the field it names and drifts from it.
   Throws `ex-info` carrying `:offending-section` before any write."
  [body]
  (when-let [heading (first (ticket/reserved-sections body))]
    (throw (ex-info (str "--body contains the reserved heading \"## " heading
                         "\": knot show renders that section from "
                         (ticket/reserved-section-source heading)
                         ", written with "
                         (:writer (ticket/reserved-section-owner heading))
                         ". If a frontmatter field holds it, the body doesn't.")
                    {:offending-section heading}))))

(defn- build-frontmatter
  "Build a frontmatter map with a stable, human-readable key order. Keys
   present in this canonical order: id, title, status, type, priority,
   mode, created, updated, assignee, parent, tags, external_refs,
   acceptance, deps, links. Optional keys are omitted when their value
   is nil/blank/empty."
  [{:keys [id title status type priority assignee mode created updated
           tags parent external-ref acceptance deps links]}]
  (let [pairs [[:id            id]
               [:title         title]
               [:status        status]
               [:type          type]
               [:priority      priority]
               [:mode          mode]
               [:created       created]
               [:updated       updated]
               [:assignee      assignee]
               [:parent        parent]
               [:tags          (when (seq tags) (vec tags))]
               [:external_refs (when (seq external-ref) (vec external-ref))]
               [:acceptance    (when (seq acceptance) (vec acceptance))]
               [:deps          (when (seq deps) (vec deps))]
               [:links         (when (seq links) (vec links))]]]
    (into (om/ordered-map)
          (filter (fn [[_ v]] (some? v)))
          pairs)))

(defn- resolve-ctx
  "Fill in defaults and lazy lookups (git user.name, current time) when the
   caller did not provide them. Assignee precedence: explicit ctx
   `:assignee` wins; else `:default-assignee` from config when that key is
   present (even with a nil value, which means \"no default — do not
   consult git\"); else git `user.name`. `:deferred-status`, when ctx
   doesn't carry the key, is settled against the merged `:statuses`, not
   taken from the defaults; a nil the ctx carries keeps deferral off."
  [ctx]
  (let [defaults (dissoc (config/defaults) :deferred-status)
        merged   (merge defaults
                        {:assignee (when-not (contains? ctx :assignee)
                                     (if (contains? ctx :default-assignee)
                                       (:default-assignee ctx)
                                       (git/user-name)))}
                        ctx
                        ;; deterministic 'now' for tests; fall back to wall clock
                        (when-not (:now ctx) {:now (now-iso)}))
        merged   (config/with-deferred-status merged)]
    ;; The document corpus root is derived from three config values, so it
    ;; is resolved once here rather than at each of the fifteen call sites
    ;; that need it. `knot.store` still never reads config: it is handed an
    ;; already-resolved root.
    (cond-> merged
      ;; A ctx without a project root cannot name a corpus, and some callers
      ;; build one before discovery has run.
      (:project-root merged)
      (assoc :docs-root (store/docs-root (:project-root merged)
                                         (:tickets-dir merged)
                                         (:docs-dir merged))))))

(defn- add-link
  "Add `other` to `ticket`'s `:links`, idempotent. Returns the updated
   ticket; nil-safe on missing `:links`."
  [ticket other]
  (let [existing (vec (or (get-in ticket [:frontmatter :links]) []))]
    (if (some #{other} existing)
      ticket
      (assoc-in ticket [:frontmatter :links] (conj existing other)))))

(defn- remove-link
  "Remove `other` from `ticket`'s `:links`. When the resulting list is
   empty, drop the `:links` key entirely (mirrors `undep-cmd`'s on-disk
   cleanliness rule)."
  [ticket other]
  (let [existing (vec (or (get-in ticket [:frontmatter :links]) []))
        kept     (vec (remove #{other} existing))]
    (if (empty? kept)
      (update ticket :frontmatter dissoc :links)
      (assoc-in ticket [:frontmatter :links] kept))))

(defn- warn!
  "Emit a single line to stderr."
  [msg]
  (binding [*out* *err*] (println msg)))

(defn create-cmd
  "Create a new ticket from `opts` and write it via `knot.store/save-new!`.
   Returns the saved path. `ctx` carries `:project-root`, `:prefix`, and
   optional overrides for defaults (`:tickets-dir`, `:default-type`, etc.).
   `opts` is the parsed argument map, e.g. `{:title \"Fix login\" :priority 0}`.
   The id is regenerated on filesystem-level collision (via `save-new!`)
   so concurrent same-ms creates can never silently overwrite each other.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the new ticket under `:data` instead of the saved path."
  [ctx opts]
  (validate-section-fragment! "--description" (:description opts))
  (validate-section-fragment! "--design" (:design opts))
  (let [{:keys [project-root prefix tickets-dir statuses active-status
                terminal-statuses deferred-status default-type
                default-priority default-mode now assignee]}
        (resolve-ctx ctx)
        title    (:title opts)
        slug     (ticket/derive-slug title)
        body     (build-body opts)
        gen-id   #(ticket/generate-id prefix)
        intake   (config/first-intake-status statuses active-status terminal-statuses
                                             deferred-status)
        rel-order (or (:rel-order opts)
                      (concat (for [d (:dep opts)]  [:dep d])
                              (for [l (:link opts)] [:link l])))
        ;; one ordered pass — first strict failure (left-to-right) wins
        resolved (mapv (fn [[kind input]]
                         (case kind
                           :dep  [:dep
                                  (store/try-resolve-id
                                   project-root tickets-dir input)]
                           :link [:link
                                  (get-in
                                   (store/resolve-id
                                    project-root tickets-dir input)
                                   [:frontmatter :id])]))
                       rel-order)
        deps*    (when (some #(= :dep (first %)) resolved)
                   (->> resolved
                        (filter #(= :dep (first %)))
                        (mapv second)
                        distinct
                        vec))
        link-ids (when (some #(= :link (first %)) resolved)
                   (->> resolved
                        (filter #(= :link (first %)))
                        (mapv second)
                        distinct
                        vec))
        build-fn (fn [id]
                   {:slug   slug
                    :ticket {:frontmatter
                             (build-frontmatter
                              {:id           id
                               :title        title
                               :status       intake
                               :type         (or (:type opts) default-type)
                               :priority     (or (:priority opts) default-priority)
                               :mode         (or (:mode opts) default-mode)
                               :created      now
                               :updated      now
                               :assignee     (or (:assignee opts) assignee)
                               :tags         (:tags opts)
                               :parent       (:parent opts)
                               :external-ref (:external-ref opts)
                               :acceptance   (acceptance/from-titles
                                              (:acceptance opts))
                               :deps         deps*
                               :links        link-ids})
                             :body body}})
        saved    (store/save-new! project-root tickets-dir gen-id build-fn
                                  {:now now :terminal-statuses terminal-statuses})
        filename (str (fs/file-name saved))
        new-id   (or (second (re-matches #"(.+?)(?:--.+)?\.md" filename))
                     filename)
        save-opts {:now now :terminal-statuses terminal-statuses}
        applied   (atom [])]
    (try
      (doseq [tid link-ids]
        (let [t  (store/load-one project-root tickets-dir tid)
              t* (add-link t new-id)]
          (store/save! project-root tickets-dir tid nil t* save-opts)
          (swap! applied conj tid)))
      (catch Throwable e
        ;; Best-effort rollback: revert reciprocal links applied so far,
        ;; then delete the new ticket file. A revert that itself fails
        ;; emits a stderr breadcrumb and we still re-throw the original.
        (doseq [tid @applied]
          (try
            (let [t  (store/load-one project-root tickets-dir tid)
                  t* (remove-link t new-id)]
              (store/save! project-root tickets-dir tid nil t* save-opts))
            (catch Throwable re
              (warn! (str "knot create: rollback of reciprocal link on "
                          tid " failed: " (.getMessage re))))))
        (try (fs/delete-if-exists saved)
             (catch Throwable re
               (warn! (str "knot create: rollback of new ticket file "
                           saved " failed: " (.getMessage re)))))
        (throw e)))
    (if (:json? opts)
      (output/touched-ticket-json
       (store/load-one project-root tickets-dir new-id))
      saved)))

(defn- resolve-or-nil
  "Run `store/resolve-id` and translate a `:not-found` ex-info into nil so
   commands that historically returned nil on missing ids preserve that
   contract. Ambiguous-match exceptions still propagate — the caller has
   no sensible default to substitute. Returns the parsed ticket map on a
   unique resolution."
  [project-root tickets-dir input]
  (try
    (store/resolve-id project-root tickets-dir input)
    (catch clojure.lang.ExceptionInfo e
      (when-not (= :not-found (:kind (ex-data e)))
        (throw e)))))

(defn- warn-broken-refs!
  "Print one stderr warning per broken `:deps` or `:parent` reference on
   the loaded ticket, framed by the source ticket's id for context. No
   output when there are no broken refs."
  [loaded all-tickets]
  (let [src-id (get-in loaded [:frontmatter :id])]
    (doseq [{:keys [kind id]} (query/broken-refs loaded all-tickets)]
      (warn! (str "knot: " src-id ": " (name kind)
                  " reference " id " is missing")))))

(defn show-cmd
  "Load the ticket whose id is `(:id opts)` from the project's tickets-dir
   and return its rendered text. `:id` may be partial — `store/resolve-id`
   handles the layered prefix-matching (full-id, then post-prefix ULID).
   With `:json? true`, returns a bare JSON object instead. Returns nil
   when no matching ticket exists; throws `ex-info` with `:kind :ambiguous`
   when the partial id matches more than one ticket. Output includes the
   four computed inverse sections — Blockers, Blocking, Children, Linked
   — and the ticket's documents, for both human and JSON modes. Broken `:deps`/`:parent` references
   emit one stderr warning each — they never abort the command."
  [ctx opts]
  (let [{:keys [project-root tickets-dir terminal-statuses docs-root]} (resolve-ctx ctx)
        loaded (resolve-or-nil project-root tickets-dir (:id opts))]
    (when loaded
      (let [all       (store/load-all project-root tickets-dir)
            inverses* (query/inverses loaded all)
            ;; Scoped to this ticket on purpose: `load-all-docs` sits
            ;; beside this loader with a similar name and would produce
            ;; the same output here, while turning the most common read
            ;; into a whole-corpus parse. Nothing downstream can catch
            ;; that swap. The directory scopes the read; the `ticket`
            ;; field decides ownership, so the result is filtered by it —
            ;; a document filed under this ticket while claiming another
            ;; is not this ticket's to list, and `check` reports it.
            docs      (query/documents-for
                       (store/load-docs-for
                        docs-root
                        (get-in loaded [:frontmatter :id]))
                       (get-in loaded [:frontmatter :id]))
            loaded    (first (listing/attach-children-progress [loaded] all terminal-statuses))]
        (warn-broken-refs! loaded all)
        (if (:json? opts)
          (output/show-json loaded inverses* docs)
          (output/show-text loaded inverses* docs))))))

(defn- first-terminal-status
  "Return the first status from `statuses` that is also in `terminal-statuses`,
   or nil when none of the configured statuses is terminal."
  [statuses terminal-statuses]
  (first (filter (set terminal-statuses) statuses)))

(defn- archive-meta
  "Return the `--json` envelope's `:meta` opts reporting where the ticket
   file now lives, or nil when there is nothing to report.

   `meta.archived_to` is a *location report*, not a movement event: it
   asserts \"this ticket is in the archive at this path\" and so is
   emitted whenever `status` is in `terminal-statuses` — including a
   terminal → terminal transition that moves no file. A non-terminal
   `status` means the ticket is in the live directory and yields nil
   (see ADR 0015). Shared by every transition path so the reporting
   cannot drift from the routing `knot.store/save!` already performs."
  [terminal-statuses status saved]
  (when (contains? (or terminal-statuses #{}) status)
    {:meta {:archived_to (fs/unixify saved)}}))

(defn- gate-acceptance!
  "Evaluate the v0.3 acceptance gate for a status transition. Fires when
   `source` equals `active-status`, `target` is in `terminal-statuses`,
   and `acceptance` has at least one unchecked entry. Throws ex-info
   `:acceptance-incomplete` unless `force?` is true and `summary` is
   non-blank — `--force` requires `--summary` so the override leaves a
   record. Returns `:bypass` when the gate would fire but is forced
   through (caller emits a stderr warning); returns nil otherwise."
  [{:keys [source target acceptance active-status terminal-statuses
           force? summary]}]
  (let [fires? (and (= source active-status)
                    (contains? (or terminal-statuses #{}) target)
                    (seq acceptance)
                    (not (acceptance/complete? acceptance)))]
    (cond
      (not fires?) nil

      (not force?)
      (let [open  (acceptance/open-titles acceptance)
            [d t] (acceptance/progress acceptance)]
        (throw (ex-info
                (str (count open) " of " t " acceptance criteria are unchecked")
                {:acceptance-incomplete true
                 :open-titles           open
                 :progress              [d t]})))

      (str/blank? (or summary ""))
      (throw (ex-info "--force requires a non-blank --summary"
                      {:invalid-argument :force-summary}))

      :else :bypass)))

(defn- open-child-ids
  "Return ids of `ticket`'s children whose status is not in
   `terminal-statuses`. Order matches `query/children` (input order)."
  [ticket all-tickets terminal-statuses]
  (let [id        (get-in ticket [:frontmatter :id])
        terminal? (set terminal-statuses)]
    (->> (query/children all-tickets id)
         (remove (fn [c] (terminal? (get-in c [:frontmatter :status]))))
         (mapv #(get-in % [:frontmatter :id])))))

(defn- warn-open-children-bypass!
  "Emit the stderr warning for an `--force`-ed open-children bypass.
   `gate` is `:close` or `:start`; the close-side warning includes
   the `recorded in summary` tail (start has no summary requirement)."
  [gate open-ids]
  (warn! (str "knot: forcing " (name gate) " past "
              (count open-ids)
              " open child"
              (when (> (count open-ids) 1) "ren")
              (when (= gate :close) "; recorded in summary")
              ". "
              (str/join " " open-ids))))

(defn- gate-open-children!
  "Evaluate the open-children gate for a status transition. Fires on
   `active-status → terminal-statuses` (close transitions) and on
   `* → active-status` (start transitions, where `source` is anything
   other than `active-status`) when `ticket` has at least one child
   whose status is non-terminal. Throws ex-info `:open-children`
   unless `force?` is true.

   `--force` is asymmetric: on close transitions a non-blank `summary`
   is also required (the override leaves a recorded reason); on start
   transitions no summary is required (per ADR-0003, start is
   provisional). Returns `:bypass` when the gate would fire but is
   forced through (caller emits a stderr warning); returns nil
   otherwise."
  [{:keys [source target ticket all-tickets active-status terminal-statuses
           force? summary]}]
  (let [close-transition? (and (= source active-status)
                               (contains? (or terminal-statuses #{}) target))
        start-transition? (and (= target active-status)
                               (not= source active-status))
        open    (when (or close-transition? start-transition?)
                  (open-child-ids ticket all-tickets terminal-statuses))
        fires?  (seq open)
        gate    (if close-transition? :close :start)]
    (cond
      (not fires?) nil

      (not force?)
      (throw (ex-info
              (str (count open) " open child"
                   (when (> (count open) 1) "ren")
                   " block this " (name gate))
              {:open-children  true
               :open-child-ids (vec open)
               :gate           gate}))

      (and close-transition? (str/blank? (or summary "")))
      (throw (ex-info "--force requires a non-blank --summary"
                      {:invalid-argument :force-summary}))

      :else :bypass)))

(defn- missing-required-docs
  "The required document types `target` demands that `ticket-docs` does not
   supply, sorted. One computation shared by the gate and the bypass
   warning: two would drift, and they would drift into disagreeing about
   what the operator was just told."
  [required-docs target ticket-docs]
  (let [present (set (keep #(get-in % [:frontmatter :type]) ticket-docs))]
    (vec (sort (remove present (get required-docs target))))))

(defn- gate-required-docs!
  "Evaluate the required-documents gate for a status transition. Fires on
   `* -> target` when `:required-docs` names `target` and the ticket is
   missing a document of any type it lists. Re-entering a status the ticket
   already holds does not fire: the gate guards the move into a status, not
   residence in it.

   This is what makes `:doc-types` more than a spell-checker. An allow-list
   that nothing refuses to act on only stops a typo; a transition that
   refuses without a spec is the reason to have named the type at all.

   `--force` needs a non-blank `summary` when `target` is terminal, as the
   other two gates do; into any other status it needs none. Returns
   `:bypass` when the gate would fire but is forced through (caller emits a
   stderr warning); returns nil otherwise. `:ticket-docs` may be a delay:
   it is forced only when `target` carries a requirement, so a project with
   no `:required-docs` never reads the corpus."
  [{:keys [source target ticket-docs required-docs terminal-statuses force? summary]}]
  (let [;; Deref only when this target actually carries a requirement. The
        ;; question is the gate's own, so it is asked here rather than in
        ;; each caller: a caller that forgot to ask would hand over nil and
        ;; the gate would silently find nothing missing.
        missing (when (seq (get required-docs target))
                  (missing-required-docs required-docs target (force ticket-docs)))
        fires?  (and (not= source target) (seq missing))]
    (cond
      (not fires?) nil

      (not force?)
      (throw (ex-info
              (str (count missing) " required document type"
                   (when (> (count missing) 1) "s")
                   " missing")
              {:missing-required-docs true
               :missing-doc-types     missing
               :target                target}))

      (and (contains? (or terminal-statuses #{}) target)
           (str/blank? (or summary "")))
      (throw (ex-info "--force requires a non-blank --summary"
                      {:invalid-argument :force-summary}))

      :else :bypass)))

(defn- warn-required-docs-bypass!
  [missing target]
  (warn! (str "knot: forcing transition to " target " without "
              (str/join ", " (sort missing))
              "; attach with `knot document add`.")))

(defn- run-required-docs-gate!
  "Evaluate the required-documents gate for a transition and emit the
   bypass warning when it is forced through. Both transition paths call
   this rather than repeating the block: `update --status` reaching the
   same transition as `start` while skipping the gate is exactly the bug
   this shape prevents."
  [{:keys [source target ticket-docs required-docs terminal-statuses force? summary]}]
  (when (= :bypass (gate-required-docs! {:source            source
                                         :target            target
                                         :ticket-docs       ticket-docs
                                         :required-docs     required-docs
                                         :terminal-statuses terminal-statuses
                                         :force?            force?
                                         :summary           summary}))
    (warn-required-docs-bypass!
     (missing-required-docs required-docs target (force ticket-docs)) target)))

(defn- clear-when
  "Set-or-clear convention for the optional frontmatter fields: drop `k`
   from `fm` when `(pred v)`, else set it to `v`. Shared by `status-cmd`
   and `update-frontmatter`."
  [fm k pred v]
  (if (pred v) (dissoc fm k) (assoc fm k v)))

(defn- guard-unassigned!
  "The conditional-claim predicate behind `--if-unassigned`. A no-op
   unless `(:if-unassigned? opts)` is set; otherwise throws when
   `loaded` already carries a non-blank `:assignee`. Both `status-cmd`
   and `update-cmd` call this on the freshly-read ticket before any
   mutation, so a losing claim leaves the file byte-identical. The
   thrown `ex-data` carries `:already-assigned` and `:current-assignee`
   for the handler to project into the `already_assigned` error
   envelope. A ticket already assigned to the claimant is a conflict
   too — the point is that exactly one caller wins a contested claim."
  [loaded opts]
  (when (:if-unassigned? opts)
    (let [current (get-in loaded [:frontmatter :assignee])]
      (when-not (str/blank? (or current ""))
        (throw (ex-info (str "ticket is already assigned to " current)
                        {:already-assigned true
                         :current-assignee current}))))))

(defn- apply-list-deltas
  "Apply add/remove deltas to the list under `fm-key` in `fm`. Existing
   order is preserved; removes drop in place; adds append at the end in
   flag order, deduped against the post-remove set. Repeated values
   within a single direction silently dedupe. An empty resulting list
   clears the key, consistent with the replace-all flag's `\"\"` form.

   The one shape behind `--add-tag`/`--remove-tag` and
   `--add-external-ref`/`--remove-external-ref`; `close` passes adds
   alone so the appended ref rides along in the single close write.
   Callers guarantee the replace-all flag and the delta flags are not
   both present."
  [fm fm-key adds removes]
  (let [kept    (vec (remove (set removes) (vec (get fm fm-key))))
        appends (->> adds (remove (set kept)) distinct vec)
        result  (vec (concat kept appends))]
    (if (empty? result)
      (dissoc fm fm-key)
      (assoc fm fm-key result))))

(defn- live-descendants
  "Every non-terminal ticket below `id` down `:parent`, at any depth.
   The walk passes through terminal tickets, so a live grandchild under a
   closed child is still reached. `:deps` and `:links` are never
   followed."
  [all-tickets id terminal-statuses]
  (let [tid       #(get-in % [:frontmatter :id])
        by-parent (group-by #(get-in % [:frontmatter :parent]) all-tickets)
        terminal? (set terminal-statuses)]
    (loop [queue [id] seen #{id} out []]
      (if (empty? queue)
        (remove #(terminal? (get-in % [:frontmatter :status])) out)
        (let [kids (remove #(seen (tid %)) (get by-parent (first queue)))]
          (recur (into (subvec queue 1) (map tid kids))
                 (into seen (map tid kids))
                 (into out kids)))))))

(defn- located-descendants
  "`live-descendants` of `id` in `all-tickets`, where a descendant that
   `all-tickets` holds more than once is read from the file
   `store/ticket-file` locates instead. Throws as `store/load-one` does."
  [project-root tickets-dir all-tickets id terminal-statuses]
  (let [tid            #(get-in % [:frontmatter :id])
        walk           (live-descendants all-tickets id terminal-statuses)
        copies         (frequencies (map tid all-tickets))
        duplicated-ids (set (filter #(> (copies %) 1) (map tid walk)))]
    (if (empty? duplicated-ids)
      walk
      (live-descendants
       (concat (remove #(duplicated-ids (tid %)) all-tickets)
               (keep #(store/load-one project-root tickets-dir %) duplicated-ids))
       id terminal-statuses))))

(defn- cascade-direction
  "`:into` for a move from `source` to `target` that enters the deferred
   status, `:out` for one that leaves it for the intake status, else nil:
   the moves that carry a ticket's descendants with it (ADR 0023)."
  [{:keys [statuses active-status terminal-statuses deferred-status]} source target]
  (cond
    (not deferred-status) nil
    (and (= target deferred-status) (not= source deferred-status)) :into
    (and (= source deferred-status)
         (= target (config/first-intake-status statuses active-status
                                               terminal-statuses deferred-status)))
    :out))

(defn- move-corpus
  "Every ticket, for the checks a move from `source` to `target` runs. A
   move into a terminal status or the active status, or one that cascades,
   reads it through `store/load-all-strict`, so it throws while any ticket
   file does not parse: its open-children gate and cascade must not pass
   over a ticket they could not read. Any other move skips such a file."
  [{:keys [project-root tickets-dir active-status terminal-statuses] :as resolved}
   source target]
  (if (or (contains? (set terminal-statuses) target)
          (= target active-status)
          (cascade-direction resolved source target))
    (store/load-all-strict project-root tickets-dir)
    (store/load-all project-root tickets-dir)))

(defn- plan-cascade
  "The descendants that `ticket`'s move from `source` to `target`
   carries with it (ADR 0023), each with its new status, or nil when the
   move doesn't cascade. A move into the deferred status carries every
   live descendant not already deferred; a move from the deferred status
   to the intake status carries every deferred descendant back. A
   descendant that `all-tickets` holds more than once, such as a copy in
   a file named for another id, is read from the file
   `store/ticket-file` locates, the one its write goes to. Throws
   before anything is written when a live descendant is in the active
   status, when the required-documents gate refuses a descendant, or
   when a descendant's file is not named for its id or more than one
   file holds it (`store/ticket-file`)."
  [{:keys [project-root tickets-dir active-status terminal-statuses
           deferred-status required-docs docs-root] :as resolved}
   ticket source target all-tickets {:keys [force? summary]}]
  (let [direction (cascade-direction resolved source target)
        into?     (= :into direction)]
    (when direction
      (let [id     (get-in ticket [:frontmatter :id])
            status #(get-in % [:frontmatter :status])
            desc   (located-descendants project-root tickets-dir all-tickets id
                                        terminal-statuses)
            active (mapv #(get-in % [:frontmatter :id])
                         (filter #(= active-status (status %)) desc))
            moved  (filter #(if into?
                              (not= deferred-status (status %))
                              (= deferred-status (status %)))
                           desc)]
        (when (seq active)
          (throw (ex-info (str "can't move " id (if into? " into " " out of ")
                               deferred-status " while a descendant is in "
                               active-status ": " (str/join ", " active))
                          {:invalid-argument      :active-descendants
                           :active-descendant-ids active})))
        (doseq [d moved
                :let [did (get-in d [:frontmatter :id])]]
          (run-required-docs-gate!
           {:source            (status d)
            :target            target
            :ticket-docs       (delay (query/documents-for
                                       (store/load-docs-meta-for docs-root did)
                                       did))
            :required-docs     required-docs
            :terminal-statuses terminal-statuses
            :force?            force?
            :summary           summary}))
        (doseq [d moved]
          (store/ticket-file project-root tickets-dir (get-in d [:frontmatter :id])))
        (mapv #(assoc-in % [:frontmatter :status] target) moved)))))

(defn- save-cascade!
  "Write each ticket `plan-cascade` returned."
  [{:keys [project-root tickets-dir terminal-statuses now]} moved]
  (doseq [d moved]
    (store/save! project-root tickets-dir (get-in d [:frontmatter :id]) nil d
                 {:now now :terminal-statuses terminal-statuses})))

(defn- plan-status
  "Run every check a transition of `loaded` to `(:status opts)` makes
   (the claim, the three gates and the deferral cascade) and return the
   writes it needs as `{:full-id :ticket :cascade}`, writing nothing.
   It locates the file of every ticket those writes touch
   (`store/ticket-file`), so a misnamed file or a duplicate id refuses
   here rather than partway through the writes.
   `(:summary opts)` or `(:note opts)`, when non-blank, is appended as a
   note. Ahead of the gates, it refuses that note when the note fails
   add-note's section checks or the stored body ends inside an open fence."
  [{:keys [project-root tickets-dir active-status terminal-statuses docs-root
           required-docs now] :as resolved}
   loaded {:keys [status summary force? assignee note] :as opts}]
  (guard-unassigned! loaded opts)
  (let [text     (some #(when-not (str/blank? (or % "")) (str/trim %))
                       [summary note])
        _        (when text
                   (validate-section-fragment! "--summary" text)
                   (validate-closed-fences!
                    "the ticket body" (:body loaded) stored-fence-remedy))
        full-id  (get-in loaded [:frontmatter :id])
        source   (get-in loaded [:frontmatter :status])
        ac       (get-in loaded [:frontmatter :acceptance])
        all      (delay (move-corpus resolved source status))
        bypass?  (= :bypass
                    (gate-acceptance! {:source            source
                                       :target            status
                                       :acceptance        ac
                                       :active-status     active-status
                                       :terminal-statuses terminal-statuses
                                       :force?            force?
                                       :summary           summary}))
        _        (when bypass?
                   (warn! (str "knot: forcing transition with "
                               (count (acceptance/open-titles ac))
                               " unchecked acceptance criteria; "
                               "recorded in summary.")))
        oc-bypass?
        (= :bypass
           (gate-open-children! {:source            source
                                 :target            status
                                 :ticket            loaded
                                 :all-tickets       @all
                                 :active-status     active-status
                                 :terminal-statuses terminal-statuses
                                 :force?            force?
                                 :summary           summary}))
        _        (when oc-bypass?
                   (warn-open-children-bypass!
                    (if (= source active-status) :close :start)
                    (open-child-ids loaded @all terminal-statuses)))
        ;; Read the corpus only when a requirement is configured for this
        ;; target, so the gate costs nothing in the common case where
        ;; :required-docs is empty.
        ;; Directory-scoped read, then filtered by the authoritative
        ;; `ticket` field, exactly as `show` and `document list` do. The
        ;; directory scopes; the field decides. Unfiltered, a ticket
        ;; passes its gate on a document that belongs to another one.
        docs*    (delay (query/documents-for
                         (store/load-docs-meta-for docs-root full-id)
                         full-id))
        _        (run-required-docs-gate! {:source            source
                                           :target            status
                                           :ticket-docs       docs*
                                           :required-docs     required-docs
                                           :terminal-statuses terminal-statuses
                                           :force?            force?
                                           :summary           summary})
        cascade  (plan-cascade resolved loaded source status @all opts)
        _        (store/ticket-file project-root tickets-dir full-id)
        new-fm   (cond-> (assoc (:frontmatter loaded) :status status)
                   (contains? opts :assignee)
                   (clear-when :assignee str/blank? assignee)
                   (seq (:external-ref opts))
                   (apply-list-deltas :external_refs
                                      (:external-ref opts) nil))
        body*    (if text
                   (ticket/append-note (:body loaded) now text)
                   (:body loaded))]
    {:full-id full-id
     :ticket  (assoc loaded :frontmatter new-fm :body body*)
     :cascade cascade}))

(defn- apply-status!
  "Write a `plan-status` plan: the ticket, then its cascade. Returns the
   ticket's saved path."
  [{:keys [project-root tickets-dir terminal-statuses now] :as resolved}
   {:keys [full-id ticket cascade]}]
  (let [saved (store/save! project-root tickets-dir full-id nil ticket
                           {:now now :terminal-statuses terminal-statuses})]
    (save-cascade! resolved cascade)
    saved))

(defn- require-listed-status!
  "Throw the `invalid_argument` refusal when `statuses` doesn't list
   `status`. Callers run it before any write."
  [statuses status]
  (when-not (some #{status} statuses)
    (throw (ex-info (str (pr-str status) " is not one of :statuses "
                         (pr-str (vec statuses)))
                    {:invalid-argument :unknown-status
                     :status           status
                     :statuses         (vec statuses)}))))

(defn status-cmd
  "Transition the ticket whose id is `(:id opts)` (full or partial) to
   `(:status opts)`. The resolver canonicalizes the id before save so
   archive auto-move and slug recovery operate on the full id. Returns
   the saved path, or nil when no ticket matches; throws on ambiguous
   partial ids.

   When `(:summary opts)` is supplied (any string, including \"\"), the
   target status must be in `:terminal-statuses` — non-terminal targets
   throw before any file is written. A non-blank summary is appended as
   a timestamped note under `## Notes` via `ticket/append-note`, sharing
   the same writer path as `add-note-cmd`.

   `(:external-ref opts)` (declared only on `close`) appends each value
   to `:external_refs`, deduped against what the ticket already carries
   — it never replaces the list, and it rides along in the same write
   as the status change and the summary note.

   The acceptance gate fires on `:active-status → :terminal-statuses`
   transitions when at least one frontmatter `:acceptance` entry has
   `:done false`. The open-children gate fires on the same transition
   when at least one child (a ticket whose `:parent` is this id) has
   a non-terminal status. `(:force? opts)` bypasses both gates, and
   when a gate actually fires it requires a non-blank `:summary` (the
   summary becomes the override record); with no gate to bypass,
   `:force?` is a no-op and the summary stays optional. When both gates
   would fire, a single `--force` bypasses both and stderr emits one
   warning per gate.

   A move into the deferred status, or from it back to the intake
   status, also writes the live descendants it carries down `:parent`
   (`plan-cascade`), and throws before any write while a descendant is
   in the active status.

   A move into a terminal status or the active status, or one that
   cascades, throws `:unparseable-tickets` before any write while any
   ticket file does not parse (`move-corpus`).

   A target not listed in `:statuses` throws before any file is written.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the post-mutation ticket under `:data` instead of the saved
   path. When the new status is in `:terminal-statuses`, the envelope
   adds `:meta {:archived_to <path>}` via `archive-meta` so callers do
   not have to infer archive routing. Returns nil when no ticket
   matches (json mode does not change the not-found contract; the
   handler emits the envelope)."
  [ctx {:keys [id status summary json?] :as opts}]
  (let [{:keys [project-root tickets-dir statuses terminal-statuses] :as resolved}
        (resolve-ctx ctx)]
    (require-listed-status! statuses status)
    (when (and (some? summary)
               (not (contains? (or terminal-statuses #{}) status)))
      (throw (ex-info (str "--summary is only valid on transitions to a "
                           "terminal status; " status " is non-terminal")
                      {:status status})))
    (when-let [loaded (resolve-or-nil project-root tickets-dir id)]
      (let [plan  (plan-status resolved loaded opts)
            saved (apply-status! resolved plan)]
        (if json?
          (output/touched-ticket-json
           (store/load-one project-root tickets-dir (:full-id plan))
           (archive-meta terminal-statuses status saved))
          saved)))))

(defn start-cmd
  "Sugar for `status-cmd`: transition `(:id opts)` to the project's
   active status (`:active-status` from config; defaults to `\"in_progress\"`)."
  [ctx opts]
  (let [{:keys [active-status]} (resolve-ctx ctx)]
    (status-cmd ctx (assoc opts :status active-status))))

(defn close-cmd
  "Sugar for `status-cmd`: transition `(:id opts)` to the first status from
   the configured `:statuses` list that is also in `:terminal-statuses`."
  [ctx opts]
  (let [{:keys [statuses terminal-statuses]} (resolve-ctx ctx)
        target (first-terminal-status statuses terminal-statuses)]
    (status-cmd ctx (assoc opts :status target))))

(defn reopen-cmd
  "Sugar for `status-cmd`: transition `(:id opts)` to the project's
   intake status: the first entry in `:statuses` that is not
   `:active-status`, the deferred status or in `:terminal-statuses`. Reopening
   a deferred ticket undefers it, with the cascade `status-cmd` applies.
   The `:closed` frontmatter key is cleared by `knot.store/save!`
   because the intake lane is non-terminal."
  [ctx opts]
  (let [{:keys [statuses active-status terminal-statuses deferred-status]}
        (resolve-ctx ctx)
        target (config/first-intake-status statuses active-status terminal-statuses
                                           deferred-status)]
    (status-cmd ctx (assoc opts :status target))))

(defn- require-deferral!
  "Throw the `invalid_argument` refusal `defer` and `undefer` give
   when the project has no deferred status, naming how to turn it on."
  [{:keys [deferred-status]} cmd-name]
  (when-not deferred-status
    (throw (ex-info (str "deferral is off in this project, so " cmd-name
                         " has nothing to do: to turn it on, list a deferred"
                         " status in :statuses in .knot.edn (\"deferred\", or"
                         " the one :deferred-status names; not terminal, the"
                         " active status or the intake status) and remove any"
                         " :deferred-status nil")
                    {:invalid-argument :deferral-off}))))

(defn- run-plans!
  "Write every plan in `plans` and return the saved paths, or under
   `json?` an envelope holding the named tickets after the write. Every
   plan was made, and so checked, before this first write."
  [{:keys [project-root tickets-dir] :as resolved} plans json?]
  ;; Each plan was made from the corpus as it stood before any write, so a
  ;; named ticket can also sit in another plan's cascade, as a stale copy
  ;; without its note. Its own plan writes it; the cascade copy is dropped.
  (let [named (set (map :full-id plans))
        plans (mapv (fn [p]
                      (update p :cascade
                              (fn [c] (vec (remove #(named (get-in % [:frontmatter :id])) c)))))
                    plans)
        paths (mapv #(apply-status! resolved %) plans)]
    (if json?
      (output/touched-tickets-json
       (mapv #(store/load-one project-root tickets-dir (:full-id %)) plans))
      paths)))

(defn defer-cmd
  "Move every ticket in `(:ids opts)` (full or partial) into the deferred
   status, cascading down `:parent` (ADR 0023). `(:summary opts)`, when
   non-blank, is recorded as a note on each named ticket. Every id and
   every descendant is checked before the first write, so a refused call
   writes nothing. A ticket already deferred is saved again, with the
   note, rather than refused. A named ticket in a terminal status is an
   `invalid_argument` refusal: reopen it first. Throws `:deferral-off`
   when the project has no deferred status. Returns the saved paths, or
   under `:json?` an envelope holding the named tickets."
  [ctx {:keys [ids summary json?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses deferred-status]
         :as resolved}
        (resolve-ctx ctx)
        _      (require-deferral! resolved "defer")
        loaded (mapv #(store/resolve-id project-root tickets-dir %) ids)
        terminal? (set terminal-statuses)]
    (doseq [t loaded
            :let [{:keys [id status]} (:frontmatter t)]
            :when (terminal? status)]
      (throw (ex-info (str id " is closed; reopen it first")
                      {:invalid-argument :terminal :id id})))
    (run-plans! resolved
                (mapv #(plan-status resolved % {:status deferred-status
                                                :note   summary})
                      loaded)
                json?)))

(defn undefer-cmd
  "Move every ticket in `(:ids opts)` (full or partial) from the deferred
   status back to the intake status, cascading down `:parent` (ADR 0023).
   A named ticket that isn't deferred is an `invalid_argument` refusal.
   Every id and every descendant is checked before the first write, so a
   refused call writes nothing. Throws `:deferral-off` when the project
   has no deferred status. Returns what `defer-cmd` returns."
  [ctx {:keys [ids json?]}]
  (let [{:keys [project-root tickets-dir statuses active-status
                terminal-statuses deferred-status] :as resolved}
        (resolve-ctx ctx)
        _      (require-deferral! resolved "undefer")
        intake (config/first-intake-status statuses active-status terminal-statuses
                                           deferred-status)
        loaded (mapv #(store/resolve-id project-root tickets-dir %) ids)]
    (doseq [t loaded
            :let [{:keys [id status]} (:frontmatter t)]
            :when (not= deferred-status status)]
      (throw (ex-info (str id " is " status ", not " deferred-status
                           "; only a deferred ticket can be undeferred")
                      {:invalid-argument :not-deferred :id id})))
    (run-plans! resolved
                (mapv #(plan-status resolved % {:status intake}) loaded)
                json?)))

(defn- format-cycle-path
  "Format a cycle path `[a b c a]` as `a → b → c → a` for human messages."
  [cycle]
  (str/join " → " cycle))

(defn dep-cmd
  "Add `(:to opts)` to the `:deps` array of the ticket whose id is
   `(:from opts)`. Both args may be partial ids: `from` resolves
   strictly (returns nil on no match, throws on ambiguous); `to` resolves
   softly via `try-resolve-id` so a deliberately-broken ref still goes
   in verbatim — broken refs are tolerated and surface as `[missing]`
   markers at render time. Idempotent on the deps list. Runs cycle
   detection on the would-be graph before persisting; throws `ex-info`
   with `:cycle` data when the edge would close a cycle, and with
   `:kind :unparseable-tickets` while any ticket file does not parse,
   writing nothing either way.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the post-mutation `from` ticket under `:data` instead of
   the saved path."
  [ctx {:keys [from to json?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)]
    (when-let [loaded (resolve-or-nil project-root tickets-dir from)]
      (let [from-id       (get-in loaded [:frontmatter :id])
            to-id         (store/try-resolve-id project-root tickets-dir to)
            existing-deps (vec (or (get-in loaded [:frontmatter :deps]) []))
            already?      (some #{to-id} existing-deps)
            tickets       (store/load-all-strict project-root tickets-dir)]
        (when-not already?
          (let [cycle (query/would-create-cycle? tickets from-id to-id)]
            (when cycle
              (throw (ex-info (str "cycle detected: "
                                   (format-cycle-path cycle))
                              {:cycle cycle})))))
        (let [new-deps (if already? existing-deps (conj existing-deps to-id))
              new-fm   (assoc (:frontmatter loaded) :deps new-deps)
              ticket*  (assoc loaded :frontmatter new-fm)
              saved    (store/save! project-root tickets-dir from-id nil ticket*
                                    {:now now :terminal-statuses terminal-statuses})]
          (if json?
            (output/touched-ticket-json
             (store/load-one project-root tickets-dir from-id))
            saved))))))

(defn undep-cmd
  "Remove `(:to opts)` from the `:deps` array of the ticket whose id is
   `(:from opts)`. Both args may be partial ids: `from` strict, `to` soft
   (so a stale broken ref can still be undepped by typing it verbatim).
   Idempotent: removing a non-present dep is a no-op (still bumps
   `:updated`). When the resulting deps array is empty, the `:deps` key
   is dropped from frontmatter so the on-disk file stays clean. Returns
   the saved path, or nil when `from` does not exist.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the post-mutation `from` ticket under `:data` instead."
  [ctx {:keys [from to json?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)]
    (when-let [loaded (resolve-or-nil project-root tickets-dir from)]
      (let [from-id  (get-in loaded [:frontmatter :id])
            to-id    (store/try-resolve-id project-root tickets-dir to)
            existing (vec (or (get-in loaded [:frontmatter :deps]) []))
            kept     (vec (remove #{to-id} existing))
            new-fm   (if (empty? kept)
                       (dissoc (:frontmatter loaded) :deps)
                       (assoc (:frontmatter loaded) :deps kept))
            ticket*  (assoc loaded :frontmatter new-fm)
            saved    (store/save! project-root tickets-dir from-id nil ticket*
                                  {:now now :terminal-statuses terminal-statuses})]
        (if json?
          (output/touched-ticket-json
           (store/load-one project-root tickets-dir from-id))
          saved)))))

(defn link-cmd
  "Create symmetric `:links` between every pair of ids in `(:ids opts)`.
   Requires two or more ids. Each id may be partial — `store/resolve-id`
   canonicalizes them. A missing id propagates a `:not-found` ex-info
   with message `\"ticket not found: <input>\"`; an ambiguous partial
   propagates `:ambiguous`. Idempotent on each side — re-linking is a
   no-op (no duplicate entries). Returns a vector of the saved paths,
   one per modified ticket, in the resolved-id order.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the array of post-mutation tickets under `:data` (body
   excluded, ls-shape) instead of the path vector."
  [ctx {:keys [ids json?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)
        ids* (vec ids)]
    (when (< (count ids*) 2)
      (throw (ex-info "link requires two or more ticket ids"
                      {:ids ids*})))
    (let [resolved (mapv #(store/resolve-id project-root tickets-dir %) ids*)
          full-ids (mapv #(get-in % [:frontmatter :id]) resolved)
          loaded   (zipmap full-ids resolved)
          updated  (reduce
                    (fn [acc id]
                      (let [others (remove #{id} full-ids)
                            t      (reduce add-link (get acc id) others)]
                        (assoc acc id t)))
                    loaded
                    full-ids)
          paths    (mapv (fn [id]
                           (store/save! project-root tickets-dir id nil
                                        (get updated id)
                                        {:now now :terminal-statuses terminal-statuses}))
                         full-ids)]
      (if json?
        (output/touched-tickets-json
         (mapv #(store/load-one project-root tickets-dir %) full-ids))
        paths))))

(defn unlink-cmd
  "Remove the symmetric link between `(:from opts)` and `(:to opts)`.
   Both args may be partial: `from` is resolved strictly (a `:not-found`
   propagates as ex-info); `to` is resolved softly so a previously-broken
   link can still be undone by typing it verbatim. Idempotent: removing
   a non-present link is a clean no-op (still bumps `:updated`). Returns
   a vector of saved paths (1 when only `from` exists, 2 when both exist).

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the array of post-mutation tickets under `:data` (body
   excluded, ls-shape) — 1 entry when only `from` exists, 2 when both."
  [ctx {:keys [from to json?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)
        save-opts  {:now now :terminal-statuses terminal-statuses}
        from-t     (store/resolve-id project-root tickets-dir from)
        from-id    (get-in from-t [:frontmatter :id])
        to-id      (store/try-resolve-id project-root tickets-dir to)
        to-t       (store/load-one project-root tickets-dir to-id)
        from-saved (store/save! project-root tickets-dir from-id nil
                                (remove-link from-t to-id)
                                save-opts)
        paths      (if to-t
                     [from-saved
                      (store/save! project-root tickets-dir to-id nil
                                   (remove-link to-t from-id)
                                   save-opts)]
                     [from-saved])]
    (if json?
      (let [touched-ids (if to-t [from-id to-id] [from-id])]
        (output/touched-tickets-json
         (mapv #(store/load-one project-root tickets-dir %) touched-ids)))
      paths)))

(defn- incoming-refs
  "Scan every ticket in `all-tickets` (already loaded — live + archive)
   for `:parent`/`:deps`/`:links` references to `target-id`. Returns a
   vector of `{:id <referrer-id> :field <kw>}` rows sorted by referrer
   id for stable scripting. A ticket may contribute multiple rows when
   it references the target through more than one field."
  [all-tickets target-id]
  (->> (for [t     all-tickets
             :let  [fm    (:frontmatter t)
                    ref-id (:id fm)]
             :when (not= ref-id target-id)
             field [:parent :deps :links]
             :let  [v (get fm field)]
             :when (case field
                     :parent (= v target-id)
                     (contains? (set v) target-id))]
         {:id ref-id :field field})
       (sort-by :id)
       vec))

(defn delete-cmd
  "Remove the on-disk file for the ticket whose id is `(:id opts)` (full
   or partial). Strict-resolves the id (throws `:not-found` /
   `:ambiguous` ex-info on failure). Throws as `store/ticket-file` does,
   writing nothing, when the ticket's file is not named for its id or more
   than one file holds it; a referrer that throws the same way stops a
   cascade, keeping the referrers already rewritten and the target.
   Throws `:unparseable-tickets`, writing nothing, while any ticket file
   does not parse, since the referrer check must read every ticket.
   Without `:cascade?`, refuses (throws `:has-incoming-refs`) when any
   other ticket — live or archived — names this id in `:parent`, `:deps`, or `:links`, or when
   the target owns any documents; the ex-data carries `:referrers` and
   `:documents` so the caller can report both. With
   `:cascade?`, rewrites every referrer first to drop the target from
   `:deps`/`:links` and dissoc `:parent`, dropping the field key when
   the resulting list is empty (mirrors `undep`/`unlink`); the save
   bumps each referrer's `:updated`.

   Write order is referrers first (alphabetical by id), then the target,
   then its documents. The asymmetry is forced, not chosen: a referrer is
   *rewritten*, so it must be consistent before the target disappears; a
   document is *destroyed*, so it must outlive the target — an interrupted
   cascade then leaves orphans `knot check` reports instead of a live
   ticket silently missing documents. See ADR 0022.

   Returns `{:path <removed-path> :cleaned [{:id, :fields [<kw>...]} ...]
   :documents [<id>...]}`; `cleaned` and `documents` are `[]` when there
   were none.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping `{:deleted {:id <id> :path <posix-path>} :cleaned [{:id,
   :fields [<string>...]}] :documents [<id>...]}` under `:data` (field
   names serialized as strings)."
  [ctx {:keys [id json? cascade?]}]
  (let [{:keys [project-root tickets-dir terminal-statuses docs-root now]}
        (resolve-ctx ctx)
        loaded   (store/resolve-id project-root tickets-dir id)
        full-id  (get-in loaded [:frontmatter :id])
        ;; Located before any referrer is rewritten, so a refusal writes nothing.
        path     (store/ticket-file project-root tickets-dir full-id)
        all      (store/load-all-strict project-root tickets-dir)
        refs     (incoming-refs all full-id)
        ;; Filter by the `ticket` field: a misfiled document is not this ticket's.
        docs     (query/documents-for
                  (store/load-docs-for docs-root full-id)
                  full-id)
        doc-ids  (mapv #(get-in % [:frontmatter :id]) docs)]
    (when (and (or (seq refs) (seq docs)) (not cascade?))
      (let [clauses (remove nil?
                            [(when (seq refs)
                               (str (count refs) " incoming reference"
                                    (when (> (count refs) 1) "s")))
                             (when (seq docs)
                               (str (count docs) " attached document"
                                    (when (> (count docs) 1) "s")))])
            ;; One singular clause takes a singular verb; two clauses are a
            ;; compound subject and take the plural whatever the counts.
            verb    (if (and (= 1 (count clauses))
                             (= 1 (+ (count refs) (count docs))))
                      " prevents deletion of "
                      " prevent deletion of ")]
        (throw (ex-info (str (str/join " and " clauses) verb full-id)
                        {:kind      :has-incoming-refs
                         :id        full-id
                         :referrers refs
                         :documents doc-ids}))))
    (let [grouped   (->> refs
                         (group-by :id)
                         (sort-by key)
                         (mapv (fn [[rid rows]]
                                 {:id rid :fields (mapv :field rows)})))
          save-opts {:now now :terminal-statuses terminal-statuses}
          cleaned   (atom [])]
      (try
        (doseq [{rid :id rfields :fields} grouped]
          (let [t  (store/load-one project-root tickets-dir rid)
                t* (reduce (fn [acc field]
                             (case field
                               :parent (update acc :frontmatter dissoc :parent)
                               (:deps :links)
                               (let [existing (vec (or (get-in acc [:frontmatter field]) []))
                                     kept     (vec (remove #{full-id} existing))]
                                 (if (empty? kept)
                                   (update acc :frontmatter dissoc field)
                                   (assoc-in acc [:frontmatter field] kept)))))
                           t rfields)]
            (store/save! project-root tickets-dir rid nil t* save-opts)
            (swap! cleaned conj {:id rid :fields rfields})))
        (catch Throwable e
          (warn! (str "knot delete: cascade aborted mid-write; cleaned referrers so far: "
                      (if (seq @cleaned)
                        (str/join ", " (map :id @cleaned))
                        "(none)")
                      "; target " full-id " was NOT deleted"))
          (throw e)))
      (let [deleted (store/delete! path)
            ;; Documents go last, after the ticket is already unlinked. The
            ;; reverse order destroys documents beneath a still-live ticket
            ;; if the run is interrupted — unrecoverable AND undetectable,
            ;; because nothing is stored on the ticket (the relation is read
            ;; backwards), so a ticket that lost documents is byte-identical
            ;; to one that never had any. Documents-last leaves orphans that
            ;; `knot check` reports under :doc_unknown_ticket. See ADR 0022.
            _       (doseq [d docs] (store/delete-doc! (:path d)))
            rows    @cleaned]
        (if json?
          (output/envelope-str
           {:deleted   {:id   full-id
                        :path (fs/unixify deleted)}
            :cleaned   (mapv (fn [r] (update r :fields #(mapv name %))) rows)
            :documents doc-ids})
          {:path deleted :cleaned rows :documents doc-ids})))))

(defn- resolve-note-content
  "Resolve the note content string from the layered input options:
   explicit `:text` arg wins; if absent and `:stdin-tty?` is false, call
   `:stdin-reader-fn`; otherwise call `:editor-fn` with a context line.
   Missing fns at the chosen branch return an empty string."
  [{:keys [text stdin-tty? stdin-reader-fn editor-fn] :as _opts} ctx-line]
  (cond
    (some? text)         text
    (false? stdin-tty?)  (if stdin-reader-fn (stdin-reader-fn) "")
    :else                (if editor-fn (editor-fn ctx-line) "")))

(defn add-note-cmd
  "Append a timestamped note to the body of the ticket with id `(:id opts)`
   (full or partial). Layered input: explicit `:text` wins; otherwise
   reads stdin (when `:stdin-tty?` is false) via `(:stdin-reader-fn)`;
   otherwise opens the editor via `(:editor-fn ctx-line)`. Empty/blank
   content is a no-op: no file change, returns nil. Missing id returns
   nil; ambiguous id throws. Text carrying a `#` or `##` heading outside a
   fenced code block, or leaving a fence open, throws before any write,
   as does non-blank text on a ticket whose body already ends inside an
   open fence. On success returns the saved path.

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the post-mutation ticket (including the appended note)
   under `:data` instead of the saved path. Empty-content cancellation
   and missing-id paths still return nil; the handler emits the
   appropriate envelope."
  [ctx opts]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)]
    (when-let [loaded (resolve-or-nil project-root tickets-dir (:id opts))]
      (let [full-id  (get-in loaded [:frontmatter :id])
            ctx-line (str "Adding a note to " full-id ".")
            content  (resolve-note-content opts ctx-line)]
        (validate-section-fragment! "note content" (some-> content str/trim))
        (when-not (str/blank? content)
          (validate-closed-fences! "the ticket body" (:body loaded)
                                   stored-fence-remedy)
          (let [trimmed (str/trim content)
                body*   (ticket/append-note (:body loaded) now trimmed)
                ticket* (assoc loaded :body body*)
                saved   (store/save! project-root tickets-dir full-id nil ticket*
                                     {:now now :terminal-statuses terminal-statuses})]
            (if (:json? opts)
              (output/touched-ticket-json
               (store/load-one project-root tickets-dir full-id))
              saved)))))))

(defn edit-cmd
  "Open the ticket file for `(:id opts)` (full or partial) in the editor
   via `(:editor-fn path)`. After the editor returns, the file is
   reloaded and re-saved through `knot.store/save!` so `:updated` bumps
   (even on no-op edits) and any status-edit triggers archive routing.
   The slug suffix is preserved — `save!` recovers it from the existing
   filename. Returns the saved path, or nil when no ticket matches the
   id; ambiguous partial ids throw. Throws as `store/ticket-file` does,
   before the editor opens, when the ticket's file is not named for its id
   or more than one file holds it."
  [ctx {:keys [id editor-fn]}]
  (let [{:keys [project-root tickets-dir terminal-statuses now]}
        (resolve-ctx ctx)]
    (when-let [resolved (resolve-or-nil project-root tickets-dir id)]
      (let [full-id       (get-in resolved [:frontmatter :id])
            existing-path (store/ticket-file project-root tickets-dir full-id)]
        (editor-fn existing-path)
        (let [reloaded (ticket/parse (slurp existing-path))]
          (store/save! project-root tickets-dir full-id nil reloaded
                       {:now now :terminal-statuses terminal-statuses}))))))

(defn- replace-section
  "Return `body` with the `## <heading>` section replaced by `content`.
   When the section is missing and `content` is non-blank, append it as
   a new section to the end (mirrors `build-body`'s shape). When
   `content` is blank, drop the section if present; otherwise no-op
   (the input is returned verbatim — caller is responsible for the
   shape of bodies that have never been touched). All shapes that
   actually mutate the body normalize to a single trailing newline so
   round-trips through `ticket/render` stay idempotent."
  [body heading content]
  (let [body* (or body "")
        region (ticket/section-region body* heading)]
    (cond
      (and (str/blank? content) (nil? region))
      body*

      (str/blank? content)
      (let [{:keys [start end]} region
            head (str/replace (subs body* 0 start) #"\s+$" "")
            tail (subs body* end)]
        (cond
          (str/blank? tail) (if (seq head) (str head "\n") "")
          (seq head)        (str head "\n\n" tail)
          :else             tail))

      (some? region)
      (let [{:keys [start end]} region
            head     (subs body* 0 start)
            tail     (subs body* end)
            sep-tail (if (str/blank? tail) "\n" "\n\n")]
        (str head "## " heading "\n\n" content sep-tail tail))

      :else
      (let [head (str/replace body* #"\s+$" "")
            sep  (if (str/blank? head) "" "\n\n")]
        (str head sep "## " heading "\n\n" content "\n")))))

(defn- update-frontmatter
  "Project `opts` onto `fm`. Keys absent from `opts` leave `fm`
   unchanged; keys present with a non-empty value set the field; keys
   present with a blank string or empty collection clear the field
   (drop the YAML key) for the optional fields (`:assignee`, `:parent`,
   `:tags`, `:external_refs`). The required-ish fields (`:title`,
   `:type`, `:priority`, `:mode`) are set to whatever value the caller
   passed — clearing those is not a sanctioned operation."
  [fm opts]
  (let [{:keys [title type priority mode assignee parent tags external-ref]} opts]
    (cond-> fm
      (contains? opts :title)        (assoc :title title)
      (contains? opts :type)         (assoc :type type)
      (contains? opts :priority)     (assoc :priority priority)
      (contains? opts :mode)         (assoc :mode mode)
      (contains? opts :assignee)     (clear-when :assignee str/blank? assignee)
      (contains? opts :parent)       (clear-when :parent   str/blank? parent)
      (contains? opts :tags)         (clear-when :tags  empty? (vec tags))
      (or (contains? opts :add-tag)
          (contains? opts :remove-tag)) (apply-list-deltas :tags
                                                           (:add-tag opts)
                                                           (:remove-tag opts))
      (contains? opts :external-ref) (clear-when :external_refs
                                                 empty? (vec external-ref))
      (or (contains? opts :add-external-ref)
          (contains? opts :remove-external-ref))
      (apply-list-deltas :external_refs
                         (:add-external-ref opts)
                         (:remove-external-ref opts)))))

(defn- update-body
  "Apply the body-mutation flags from `opts` to `body`. `--body`
   replaces the whole body; the sectional flags
   (`:description`/`:design`) replace named sections in place (or
   append when missing). `--body` is mutually exclusive with the
   sectional flags — the caller must validate that before calling.
   Acceptance criteria are not body content under v0.3; they live in
   frontmatter and flip via `--ac --done/--undone`."
  [body opts]
  (cond
    (contains? opts :body)
    (:body opts)

    :else
    (cond-> body
      (contains? opts :description) (replace-section "Description" (:description opts))
      (contains? opts :design)      (replace-section "Design" (:design opts)))))

(defn- validate-ac-opts!
  "Validate the `--ac` / `--done` / `--undone` / `--retitle` flags.
   `--ac` requires `--done`, `--undone` or `--retitle`; `--done` and
   `--undone` exclude each other and each require `--ac`; `--retitle`
   requires exactly one `--ac` and a non-blank title. Throws `ex-info`
   on misuse so `update-cmd` can surface a clean message."
  [opts]
  (let [ac?      (contains? opts :ac)
        done?    (boolean (:done opts))
        undone?  (boolean (:undone opts))
        retitle? (contains? opts :retitle)]
    (cond
      (and done? undone?)
      (throw (ex-info "--done and --undone are mutually exclusive"
                      {:offending [:done :undone]}))

      (and ac? (not (or done? undone? retitle?)))
      (throw (ex-info "--ac requires --done, --undone or --retitle"
                      {:offending [:ac]}))

      (and retitle? (not= 1 (count (:ac opts))))
      (throw (ex-info "--retitle requires exactly one --ac <ordinal|\"title\">"
                      {:offending [:retitle :ac]}))

      (and retitle? (str/blank? (:retitle opts)))
      (throw (ex-info "--retitle requires a non-blank title"
                      {:offending [:retitle]}))

      (and (or done? undone?) (not ac?))
      (throw (ex-info (str "--" (if done? "done" "undone")
                           " requires --ac <ordinal|\"title\">")
                      {:offending [(if done? :done :undone)]})))))

(defn- validate-list-delta-opts!
  "Validate an add/remove delta flag pair against its replace-all flag.
   Throws `ex-info` when the call mixes the replace flag with either
   delta flag, or when the same value appears in both directions on the
   same call. Flag names in the messages are derived from the keys, so
   `:tags`/`:add-tag`/`:remove-tag` reads as `--tags is mutually
   exclusive with --add-tag / --remove-tag`. `update-cmd` surfaces the
   message as either a `die` or a
   `{ok:false, error:{code:\"invalid_argument\", …}}` envelope under
   `--json`."
  [opts replace-key add-key remove-key]
  (let [flag       #(str "--" (name %))
        delta-keys (filter #(contains? opts %) [add-key remove-key])]
    (when (and (contains? opts replace-key) (seq delta-keys))
      (throw (ex-info (str (flag replace-key) " is mutually exclusive with "
                           (flag add-key) " / " (flag remove-key))
                      {:offending (vec (cons replace-key delta-keys))})))
    (let [adds    (set (get opts add-key))
          removes (set (get opts remove-key))
          overlap (set/intersection adds removes)]
      (when (seq overlap)
        (throw (ex-info (str (flag add-key) " and " (flag remove-key)
                             " overlap on: " (str/join ", " (sort overlap)))
                        {:offending [add-key remove-key]
                         :overlap   (vec (sort overlap))}))))))

(defn- validate-ac-delta-opts!
  "Validate the `--add-ac` / `--remove-ac` flag pair. Throws `ex-info`
   when the same title appears in both directions on the same call.
   `update-cmd` surfaces the message as either a `die` or a
   `{ok:false, error:{code:\"invalid_argument\", …}}` envelope under
   `--json`."
  [opts]
  (let [adds    (set (:add-ac opts))
        removes (set (:remove-ac opts))
        overlap (set/intersection adds removes)]
    (when (seq overlap)
      (throw (ex-info (str "--add-ac and --remove-ac overlap on: "
                           (str/join ", " (sort overlap)))
                      {:offending [:add-ac :remove-ac]
                       :overlap   (vec (sort overlap))})))))

(defn- apply-ac-adds
  "Apply `--add-ac` from `opts` to `fm`'s `:acceptance`. Each new title
   is appended in flag order as `{:title <s> :done false}`. Existing
   entries are kept untouched (preserving their `:done` state); repeated
   values within a single direction silently dedupe."
  [fm opts]
  (if-not (contains? opts :add-ac)
    fm
    (let [existing (vec (or (:acceptance fm) []))
          present  (set (map :title existing))
          appends  (->> (:add-ac opts)
                        (remove present)
                        distinct
                        (mapv (fn [t] {:title t :done false})))]
      (assoc fm :acceptance (vec (concat existing appends))))))

(defn- ac-not-found!
  "Raise the user-facing error for an `--ac` / `--remove-ac` value that
   addresses no criterion — an unknown title, or an ordinal outside the
   list. Both flags share the message shape."
  [arg]
  (throw (ex-info (str "no acceptance criterion matching " (pr-str arg))
                  {:ac-not-found arg})))

(defn- apply-ac-removes
  "Apply `--remove-ac` from `opts` to `fm`'s `:acceptance`. Each value is
   an exact title (dropping every entry that carries it) or a 1-based
   ordinal. Every value resolves against the list as it stands at this
   step — the post-flip-and-retitle snapshot — so removals never shift
   each other.
   A value matching nothing throws. An empty resulting list drops the
   YAML key."
  [fm opts]
  (if-not (contains? opts :remove-ac)
    fm
    (let [existing (vec (or (:acceptance fm) []))
          drop-idx (into #{}
                         (mapcat (fn [arg]
                                   (let [hits (acceptance/resolve-indices existing arg)]
                                     (if (seq hits) hits (ac-not-found! arg)))))
                         (:remove-ac opts))
          kept     (vec (keep-indexed (fn [i e] (when-not (drop-idx i) e))
                                      existing))]
      (if (empty? kept)
        (dissoc fm :acceptance)
        (assoc fm :acceptance kept)))))

(defn- apply-ac-flip
  "When `opts` carries `--ac` with `--done` or `--undone`, flip the
   addressed frontmatter entries on `fm`. `--ac` is repeatable and
   every value shares the single `--done` / `--undone` direction. A
   value is an exact title or a 1-based ordinal into the list as it
   stands at this step — the post-add snapshot. Throws when a value
   addresses no entry."
  [fm opts]
  (if-not (and (contains? opts :ac) (or (:done opts) (:undone opts)))
    fm
    (let [done? (boolean (:done opts))]
      (reduce (fn [fm* arg]
                (let [ac  (:acceptance fm*)
                      idx (acceptance/resolve-index ac arg)]
                  (if idx
                    (assoc fm* :acceptance
                           (assoc-in (vec ac) [idx :done] done?))
                    (ac-not-found! arg))))
              fm
              (:ac opts)))))

(defn- apply-ac-retitle
  "When `opts` carries `--retitle`, replace the title of the single
   criterion its `--ac` addresses, keeping the entry's position and
   `:done` state. Resolves against the post-add snapshot, as the flip
   does: a flip moves no entry. Throws when the selector addresses no
   entry or several (duplicate titles), or when another entry already
   carries the new title."
  [fm opts]
  (if-not (contains? opts :retitle)
    fm
    (let [ac    (vec (or (:acceptance fm) []))
          arg   (first (:ac opts))
          title (:retitle opts)
          hits  (acceptance/resolve-indices ac arg)
          idx   (first hits)]
      (cond
        (empty? hits) (ac-not-found! arg)

        (next hits)
        (throw (ex-info (str (count hits) " acceptance criteria match "
                             (pr-str arg) "; address one by its ordinal")
                        {:offending [:ac]}))

        (some (fn [[i e]] (and (not= i idx) (= title (:title e))))
              (map-indexed vector ac))
        (throw (ex-info (str "another acceptance criterion is already titled "
                             (pr-str title))
                        {:offending [:retitle]}))

        :else (assoc fm :acceptance (assoc-in ac [idx :title] title))))))

(defn update-cmd
  "Apply non-interactive updates to the ticket whose id is `(:id opts)`
   (full or partial). Frontmatter flags (`:title`, `:type`, `:priority`,
   `:mode`, `:assignee`, `:parent`, `:tags`, `:external-ref`) set field
   values; sectional body flags (`:description`, `:design`) replace
   those `## ...` sections in place; `:body` replaces the whole body
   and is mutually exclusive with the sectional flags. The acceptance
   triple `(:ac [<ordinal|title> ...] + :done|:undone)` flips the
   `:done` state of the addressed frontmatter `acceptance` entries; an
   all-digits value is a 1-based ordinal, anything else must match a
   title exactly. `:retitle` with a single `:ac` replaces that entry's
   title in place, keeping its position and `:done` state.
   `(:status opts)` transitions the ticket's status in the same call, and
   is refused before any write when `:statuses` doesn't list it;
   the v0.3 acceptance gate fires *after* AC mutations so
   `--ac \"last\" --done --status closed` works in one shot. A
   `:status` move into the deferred status, or from it back to the
   intake status, cascades as in `status-cmd`. A `:status` move into a
   terminal status or the active status, or one that cascades, throws
   `:unparseable-tickets` before any write while any ticket file does
   not parse (`move-corpus`). A non-blank `:summary`
   with `:status` takes add-note's section checks. On a ticket whose
   body ends inside an open fence, `:description`, `:design` and that
   summary without `:body` throw before any write.
   Optional frontmatter fields (`:assignee`, `:parent`, `:tags`,
   `:external_refs`) are cleared when the supplied value is blank or
   empty. Returns the saved path, or nil when no ticket matches; throws
   on ambiguous partial ids. `:updated` bumps on every successful save
   (re-uses `store/save!`).

   With `:json? true`, returns a v0.3 success-envelope JSON string
   wrapping the post-mutation ticket under `:data` instead of the
   saved path. The `:updated` timestamp inside `:data` reflects the
   bump. When the resulting status is in `:terminal-statuses` the
   envelope adds `:meta {:archived_to <path>}` via `archive-meta`, the
   same contract `status-cmd` emits: a terminal `--status` here
   performs the identical archive routing, so it owes the identical
   report (ADR 0015)."
  [ctx opts]
  (when (and (contains? opts :body)
             (some #(contains? opts %) [:description :design]))
    (throw (ex-info (str "--body is mutually exclusive with "
                         "--description / --design")
                    {:offending (filter #(contains? opts %)
                                        [:description :design])})))
  (validate-section-fragment! "--description" (:description opts))
  (validate-section-fragment! "--design" (:design opts))
  (validate-no-reserved-sections! (:body opts))
  (validate-closed-fences! "--body" (:body opts))
  (validate-list-delta-opts! opts :tags :add-tag :remove-tag)
  (validate-list-delta-opts! opts :external-ref
                             :add-external-ref :remove-external-ref)
  (validate-ac-delta-opts! opts)
  (validate-ac-opts! opts)
  (let [{:keys [project-root tickets-dir statuses active-status terminal-statuses
                docs-root required-docs now] :as resolved}
        (resolve-ctx ctx)]
    (when (contains? opts :status)
      (require-listed-status! statuses (:status opts)))
    (when (and (some? (:summary opts))
               (contains? opts :status)
               (not (contains? (or terminal-statuses #{}) (:status opts))))
      (throw (ex-info (str "--summary is only valid on transitions to a "
                           "terminal status; " (:status opts)
                           " is non-terminal")
                      {:status (:status opts)})))
    (when (and (contains? opts :status) (not (str/blank? (or (:summary opts) ""))))
      (validate-section-fragment! "--summary" (str/trim (:summary opts))))
    (when-let [loaded (resolve-or-nil project-root tickets-dir (:id opts))]
      (guard-unassigned! loaded opts)
      (when (or (contains? opts :description)
                (contains? opts :design))
        (validate-closed-fences! "the ticket body" (:body loaded)))
      (when (and (contains? opts :status)
                 (not (contains? opts :body))
                 (not (str/blank? (or (:summary opts) ""))))
        (validate-closed-fences! "the ticket body" (:body loaded)
                                 stored-fence-remedy))
      (let [full-id  (get-in loaded [:frontmatter :id])
            source   (get-in loaded [:frontmatter :status])
            fm*      (-> (:frontmatter loaded)
                         (update-frontmatter opts)
                         (apply-ac-adds opts)
                         (apply-ac-flip opts)
                         (apply-ac-retitle opts)
                         (apply-ac-removes opts))
            target   (if (contains? opts :status) (:status opts) source)
            ac*      (:acceptance fm*)
            all      (delay (move-corpus resolved source target))
            bypass?  (when (contains? opts :status)
                       (= :bypass
                          (gate-acceptance!
                           {:source            source
                            :target            target
                            :acceptance        ac*
                            :active-status     active-status
                            :terminal-statuses terminal-statuses
                            :force?            (:force? opts)
                            :summary           (:summary opts)})))
            _        (when bypass?
                       (warn! (str "knot: forcing transition with "
                                   (count (acceptance/open-titles ac*))
                                   " unchecked acceptance criteria; "
                                   "recorded in summary.")))
            oc-bypass?
            (when (contains? opts :status)
              (= :bypass
                 (gate-open-children!
                  {:source            source
                   :target            target
                   :ticket            loaded
                   :all-tickets       @all
                   :active-status     active-status
                   :terminal-statuses terminal-statuses
                   :force?            (:force? opts)
                   :summary           (:summary opts)})))
            _        (when oc-bypass?
                       (warn-open-children-bypass!
                        (if (= source active-status) :close :start)
                        (open-child-ids loaded @all terminal-statuses)))
            ;; `update --status` reaches the same transition `start` and
            ;; `status` do, so it takes the same gate. Wiring it into some
            ;; paths and not others makes the ungated one a documented
            ;; bypass.
            ;; Directory-scoped read, then filtered by the authoritative
            ;; `ticket` field, exactly as `show` and `document list` do. The
            ;; directory scopes; the field decides. Unfiltered, a ticket
            ;; passes its gate on a document that belongs to another one.
            docs*    (delay (query/documents-for
                             (store/load-docs-meta-for docs-root full-id)
                             full-id))
            _        (when (contains? opts :status)
                       (run-required-docs-gate! {:source            source
                                                 :target            target
                                                 :ticket-docs       docs*
                                                 :required-docs     required-docs
                                                 :terminal-statuses terminal-statuses
                                                 :force?            (:force? opts)
                                                 :summary           (:summary opts)}))
            cascade  (when (contains? opts :status)
                       (plan-cascade resolved loaded source target @all
                                     {:force?  (:force? opts)
                                      :summary (:summary opts)}))
            fm**     (cond-> fm*
                       (contains? opts :status) (assoc :status target))
            body0    (update-body (:body loaded) opts)
            body*    (if (and (contains? opts :status)
                              (some? (:summary opts))
                              (not (str/blank? (:summary opts))))
                       (ticket/append-note body0 now (str/trim (:summary opts)))
                       body0)
            ticket*  (assoc loaded :frontmatter fm** :body body*)
            saved    (store/save! project-root tickets-dir full-id nil ticket*
                                  {:now now :terminal-statuses terminal-statuses})
            _        (save-cascade! resolved cascade)]
        (if (:json? opts)
          (output/touched-ticket-json
           (store/load-one project-root tickets-dir full-id)
           (archive-meta terminal-statuses target saved))
          saved)))))

(def ^:private prime-default-limit 20)
(def ^:private prime-recently-closed-limit 3)
(def ^:private prime-stale-days 14)
(def ^:private millis-per-day 86400000)

(defn- parse-instant-ms
  "Parse an ISO 8601 timestamp string to epoch millis. Returns nil for
   nil/blank/unparseable input so the staleness check degrades silently
   on malformed timestamps rather than crashing prime."
  [iso]
  (when (and (string? iso) (not (str/blank? iso)))
    (try
      (.toEpochMilli (Instant/parse iso))
      (catch Exception _ nil))))

(defn- stale-in-progress?
  "True when an in-progress ticket's `:updated` is `prime-stale-days` or
   more older than `now-iso`. Returns false on any nil/unparseable input
   so unmigrated tickets degrade gracefully."
  [ticket now-iso]
  (let [updated (get-in ticket [:frontmatter :updated])
        a (parse-instant-ms updated)
        b (parse-instant-ms now-iso)]
    (boolean
     (when (and a b)
       (>= (- b a) (* prime-stale-days millis-per-day))))))

(defn- age-days-from-updated
  "Compute integer-days delta between a ticket's `:updated` and `now-iso`.
   Returns nil for nil/unparseable input so the renderer's `format-age-days`
   falls back to `-`. Negative deltas (clock skew) clamp to 0 — a future
   timestamp shouldn't render as a meaningful age."
  [ticket now-iso]
  (let [updated (get-in ticket [:frontmatter :updated])
        a (parse-instant-ms updated)
        b (parse-instant-ms now-iso)]
    (when (and a b)
      (max 0 (long (quot (- b a) millis-per-day))))))

(defn- annotate-age-days
  "Inject `:age-days` (computed against `now-iso`) onto every ticket in
   `tickets`. The single shared age-days source for all listing pipelines
   (list / ready / blocked / closed / prime). Tickets with nil/unparseable
   `:updated` get nil, which `output/format-age-days` renders as `-`."
  [tickets now-iso]
  (mapv (fn [t] (assoc t :age-days (age-days-from-updated t now-iso))) tickets))

(defn- ls-table-opts
  "Build the `output/ls-table` options map from CLI `opts` plus the
   resolved-ctx status and mode fields. Threading these through is what
   lets the table color custom-status / custom-mode projects correctly —
   the renderer otherwise falls back to defaults that hide custom
   :active-status lanes and custom :afk-mode marker."
  [resolved opts]
  (merge (select-keys opts [:tty? :color? :width])
         (select-keys resolved [:statuses :terminal-statuses :active-status
                                :modes :default-mode :afk-mode])))

(defn view-cmd
  "Run the view that starts at `source` (`:list` `:ready` `:blocked`
   `:closed`) and render it: `output/ls-json` under `:json?`, else the
   text table. `opts` carries the scope
   (`:closure`/`:via`/`:component`), the filter flags (each a set of
   values — see `listing/criteria`), `:limit`, and the table options."
  [source ctx opts]
  (let [resolved (resolve-ctx ctx)
        {:keys [project-root tickets-dir terminal-statuses deferred-status
                docs-root now]} resolved
        all    (store/load-all project-root tickets-dir)
        ;; Frontmatter only: a listing needs each document's type and
        ;; nothing else, and the bodies are the large part by design.
        ;; Attached after `rows` so the view stays a pure function of the
        ;; ticket corpus and the filesystem read stays in this layer.
        docs   (store/load-all-docs-meta
                docs-root)
        result (-> (listing/rows all terminal-statuses
                                 {:source          source
                                  :scope           (select-keys opts [:closure :via :component])
                                  :filters         (listing/criteria opts)
                                  :limit           (:limit opts)
                                  :deferred-status deferred-status})
                   (listing/attach-doc-types docs))]
    (if (:json? opts)
      (output/ls-json result)
      (output/ls-table (annotate-age-days result now)
                       (ls-table-opts resolved opts)))))

(defn- tree-tickets
  "Walk a dep-tree node and return the unique full tickets it contains, in
   pre-order. Skips `:missing?` and `:seen-before?` leaves — missing nodes
   carry no ticket, and seen-before? leaves are duplicates of earlier
   nodes that we've already visited."
  [tree]
  (->> (tree-seq #(seq (:children %)) :children tree)
       (remove :missing?)
       (remove :seen-before?)
       (keep :ticket)
       distinct))

(defn dep-tree-cmd
  "Render the deps subtree rooted at `(:id opts)` (full or partial).
   The root id is resolved softly: a unique partial match is canonicalized
   to the full id; a non-resolving input is passed through verbatim so the
   renderer can emit a `[missing]` line. Ambiguous partial ids propagate
   as ex-info — the user must disambiguate. Default mode dedupes
   already-seen branches with `↑` markers; with `:full? true`, every
   occurrence is expanded fully (only true cycles are broken with `↑`
   to prevent infinite recursion). With `:json? true`, returns a bare
   nested JSON object. Broken refs encountered anywhere in the rendered
   subtree emit one stderr warning per source ticket, mirroring `show-cmd`."
  [ctx {:keys [id full? json?]}]
  (let [{:keys [project-root tickets-dir]} (resolve-ctx ctx)
        full-id (store/try-resolve-id project-root tickets-dir id)
        all     (store/load-all project-root tickets-dir)
        tree    (query/dep-tree all full-id {:full? (boolean full?)})]
    (doseq [t (tree-tickets tree)]
      (warn-broken-refs! t all))
    (if json?
      (output/dep-tree-json tree)
      (output/dep-tree-text tree))))

(defn- absolutize-dir
  "Normalized absolute path for a user-supplied directory: `~` expands,
   and a relative path resolves against `base`."
  [dir base]
  (let [expanded (fs/expand-home dir)]
    (str (fs/normalize (if (fs/absolute? expanded)
                         (fs/path expanded)
                         (fs/path base expanded))))))

(defn effective-skill-dir
  "Where `knot skill install` writes without an explicit directory:
   `:skill-dir` from `.knot.edn` when set (relative to the project root),
   else `<project-root>/.claude/skills/knot`."
  [{:keys [project-root skill-dir]}]
  (if skill-dir
    (absolutize-dir skill-dir project-root)
    (str (fs/path project-root ".claude" "skills" "knot"))))

(defn- holds-skill-md? [dir]
  (fs/regular-file? (fs/path dir "SKILL.md")))

(defn- project-skill-dir
  "The project's own installed skill directory, or nil. Candidates, first
   `SKILL.md` wins: `:skill-dir` from `.knot.edn` (relative paths resolve
   from the project root), then `<project-root>/.claude/skills/knot`."
  [{:keys [project-root skill-dir]}]
  (->> [(when skill-dir (absolutize-dir skill-dir project-root))
        (when project-root (str (fs/path project-root ".claude" "skills" "knot")))]
       (filter some?)
       (filter holds-skill-md?)
       first))

(defn installed-skill-dir
  "The directory of the agent skill this project should point at, or nil
   when no skill is installed: `project-skill-dir`, else
   `<home>/.claude/skills/knot`. `:home` is injectable so the search is
   testable; it defaults to the real home directory."
  [{:keys [home] :as ctx}]
  (or (project-skill-dir ctx)
      (let [dir (str (fs/path (or home (fs/home)) ".claude" "skills" "knot"))]
        (when (holds-skill-md? dir) dir))))

(defn- read-skill-md
  "`{:path :text}` for the SKILL.md under `dir`; `:text` is nil when the
   file cannot be read, which counts as a missing stamp."
  [dir]
  (let [path (str (fs/path dir "SKILL.md"))]
    {:path path
     :text (try (slurp path) (catch Exception _ nil))}))

(defn- jsonify-issue
  "Project an issue map into the JSON-friendly shape: stringify
   `:severity`, `:code`, `:field`; unixify `:path` so it matches the
   absolute POSIX-separated form every other JSON path field ships; pass
   through everything else verbatim (so future closed-set additions
   remain forward-compat)."
  [issue]
  (cond-> issue
    (:severity issue) (update :severity name)
    (:code     issue) (update :code     name)
    (:field    issue) (update :field    name)
    (:path     issue) (update :path     fs/unixify)))

(defn- jsonify-result
  "Build the `data` body of the check envelope: sorted issues + scanned counts."
  [{:keys [issues scanned]}]
  (array-map :issues  (mapv jsonify-issue issues)
             :scanned scanned))

(defn- ->kw-set
  "Coerce CLI input (string/keyword set or sequential, or nil) into a
   set of keywords. Used for both --severity and --code; the closed-vs-
   open enum distinction lives in `check/validate-filter-spec`."
  [v]
  (cond
    (nil? v) nil
    (or (set? v) (sequential? v))
    (when (seq v) (set (map #(if (keyword? %) % (keyword %)) v)))
    :else nil))

(defn check-cmd
  "Run `knot check`. `opts` may include:
     :json?    — emit a JSON envelope on stdout instead of the table
     :severity — set/seq of severity values (keyword or string) to keep
     :code     — set/seq of code values (keyword or string) to keep
     :ids      — vector of full ids; narrows the per-ticket tier only

   Returns `{:exit n :stdout s :stderr s}`. `nil` for stdout/stderr means
   no output on that channel. `:exit` is 0 (clean filtered view), 1
   (errors in filtered view), or 2 (invalid filter spec). Cannot-scan
   exit-2 (no project, malformed `.knot.edn`) is the upstream caller's
   responsibility, not this fn's. Globals always run on the full ticket
   set; the id list only narrows the per-ticket tier. The skill_stale
   global reads the project's skill copy only, never the home one. The `--severity`
   enum is closed (rejects unknown); `--code` is open (silently passes
   through; matches nothing if unrecognized)."
  [ctx {:keys [json? severity code ids]}]
  (let [resolved (resolve-ctx ctx)
        {:keys [project-root tickets-dir docs-root]} resolved
        spec     {:severity (->kw-set severity)
                  :code     (->kw-set code)}]
    (if-let [bad (check/validate-filter-spec spec)]
      ;; Argument-parse errors land on stderr in both modes — matches
      ;; the arg-parsing-stays-on-stderr policy and the bb-cli parse
      ;; path in `main/check-handler`. Cannot-scan errors, by contrast,
      ;; route to stdout as an envelope under --json.
      {:exit 2 :stdout nil :stderr (str "knot check: " (:error bad))}
      ;; The whole scan result is merged rather than rebuilt key by key.
      ;; Naming the keys here has dropped a new one twice: `:documents`
      ;; disarmed every document arm while `:scanned :docs` kept counting,
      ;; and `:stranded-docs` silently disabled the unreachable-corpus
      ;; warning. Both times the unit tests passed, because they call
      ;; `check/run` directly.
      (let [result    (check/run
                       (merge (check/scan project-root tickets-dir docs-root)
                              {:config     resolved
                               :ids-filter (when (seq ids) (set ids))
                               :skill      (some-> (project-skill-dir resolved)
                                                   read-skill-md)}))
            filtered  (check/filter-issues (:issues result) spec)
            has-err?  (some #(= :error (:severity %)) filtered)
            scanned*  (:scanned result)
            view      {:issues filtered :scanned scanned*}]
        {:exit   (if has-err? 1 0)
         :stderr nil
         :stdout (if json?
                   (output/envelope-str (jsonify-result view) {:ok? (not has-err?)})
                   (let [table (output/check-table-text filtered)
                         foot  (output/check-summary-footer filtered scanned*)]
                     (if (str/blank? table)
                       foot
                       (str table "\n" foot))))}))))

(defn- recently-closed-tickets
  "Project the top-N most recently closed tickets into the compact shape
   prime renders: the `:closed` view (terminal status, `:closed`
   descending, stamp-less last) capped at `prime-recently-closed-limit`,
   with the latest body note extracted as `:summary` (typically the close
   --summary)."
  [tickets terminal-statuses]
  (->> (listing/rows tickets terminal-statuses
                     {:source :closed :limit prime-recently-closed-limit})
       (mapv (fn [t]
               (let [fm (:frontmatter t)]
                 {:id      (:id fm)
                  :title   (or (:title fm) "")
                  :closed  (:closed fm)
                  :summary (ticket/latest-note-content (:body t))})))))

(defn- prime-in-progress-tickets
  "Pick non-terminal tickets whose status equals `active-status` (the
   project's active lane) and sort by `:updated` descending so the
   most-recently-touched work surfaces first. Tickets without `:updated`
   sort last in stable input order. Each returned map carries
   `:prime-stale?` — true when `:updated` is `prime-stale-days` or more
   older than `now-iso` — and `:age-days` (or nil when `:updated`
   is missing/unparseable), shared with the four listing pipelines via
   `annotate-age-days`. The renderer reads `:age-days` for the age
   column; `:prime-stale?` only drives the `\"stale\":true` field in
   the JSON projection. The text/JSON asymmetry is intentional: human
   readers get a relative-age signal, JSON consumers keep the binary
   flag they already depend on.

   Named `prime-`-prefixed because the result is decorated specifically
   for `prime`'s consumption — not a generic in-progress selector."
  [tickets active-status now-iso]
  (->> tickets
       (filter (fn [t] (= active-status (get-in t [:frontmatter :status]))))
       (sort-by (fn [t] (or (get-in t [:frontmatter :updated]) ""))
                #(compare %2 %1))
       (mapv (fn [t] (assoc t :prime-stale? (stale-in-progress? t now-iso))))
       (#(annotate-age-days % now-iso))))

(defn- count-archive
  "Count tickets whose status is in `terminal-statuses`."
  [tickets terminal-statuses]
  (count (filter (fn [t] (contains? (or terminal-statuses #{})
                                    (get-in t [:frontmatter :status])))
                 tickets)))

(defn- prime-cap
  "Resolve the ready-section cap. Positive integers win; any non-positive
   or non-integer value silently falls back to `prime-default-limit` so
   `knot prime` honours its always-exit-0 contract even on garbage input."
  [limit]
  (if (and (integer? limit) (pos? limit)) limit prime-default-limit))

(defn- skill-pointer-fields
  "The renderer inputs behind `prime`'s closing pointer: whether a skill
   is installed, where (POSIX-separated, like every other path in the JSON
   envelope), its version stamp, and whether that stamp is stale.
   `:skill-notice` is the stale line; its fix depends on where the copy
   lives: a project copy is reinstalled and committed, a home copy is
   reinstalled in place."
  [ctx]
  (let [dir       (installed-skill-dir ctx)
        stamp     (some-> dir read-skill-md :text check/skill-stamp)
        staleness (when dir (check/skill-staleness stamp version/version))
        fix       (if (= dir (project-skill-dir ctx))
                    check/project-skill-fix
                    "run `knot skill install ~/.claude/skills/knot`")
        notice    (when staleness
                    (check/skill-stale-message staleness stamp version/version fix))]
    {:skill-installed? (some? dir)
     :skill-dir        (some-> dir fs/unixify)
     :skill-version    stamp
     :skill-stale?     (some? staleness)
     :skill-notice     (when notice
                         (str (str/upper-case (subs notice 0 1)) (subs notice 1) "."))}))

(defn prime-cmd
  "Render the agent context primer for the project. Returns a string for
   the markdown text or JSON payload. Pair with `main/prime-handler`,
   which wraps the call in a try/catch to honour the always-exit-0
   contract for the global Claude Code `SessionStart` hook. A ticket file
   that does not parse is left out of the primer and listed under
   `:project :parse-errors`, so one such file cannot hide the project.

   `ctx` carries the usual project context plus `:project-found?` (set
   when the walk-up discovery hit a `.knot.edn`/`.tickets/` marker) and
   an optional `:project-name`. A ctx with `:config-error` (the loader's
   message for a `.knot.edn` that failed to load) reads no tickets: every
   section is empty and the message goes under `:project :config-error`.
   `opts` supports `:mode` (scalar string — filters all sections), `:limit`
   (override the default ready cap of 20; non-positive values fall back
   to the default), `:json?` (emit the actionable bare-object payload
   instead of markdown), and the standard filter set `:status`,
   `:assignee`, `:tag`, `:type`, `:priority`, `:parent` (each a set of
   values from `filter-opts-from-cli`). `:parent` carries canonical full
   ids — `main/prime-handler` resolves partial ids before the call,
   except on a config error, where `:parent` goes unread — and scopes every section to direct children, so the parent itself is
   excluded.

   The closing pointer is live: it routes to the installed skill when
   there is one, else to `knot help topics`, with a line under it when
   that skill's version stamp is stale. `--json` reports the same search
   as `skill_installed`/`skill_dir`/`skill_stale`/`skill_version`.

   Filters apply uniformly across all four sections (in_progress,
   ready_to_close, ready, recently_closed). Ready also hides deferred
   tickets unless `:status` names the deferred status, and the project
   header counts every deferred ticket. For ready, filters apply BEFORE the cap, so
   `--mode afk --limit 5` yields up to 5 afk-mode ready tickets. The
   recently_closed section is filtered before the compact projection so
   the full ticket fields are available for matching."
  [ctx {:keys [json? mode limit] :as opts}]
  (if (or (not (:project-found? ctx)) (:config-error ctx))
    (let [data (merge {:project          (if-let [msg (:config-error ctx)]
                                           {:found? true :config-error msg}
                                           {:found? false})
                       :in-progress      []
                       :ready-to-close   []
                       :ready            []
                       :ready-truncated? false
                       :ready-remaining  0
                       :active-status    (:active-status (config/defaults))
                       :afk-mode         (:afk-mode (config/defaults))}
                      (skill-pointer-fields ctx))]
      (if json?
        (output/prime-json data)
        (output/prime-text data)))
    (let [{:keys [project-root tickets-dir terminal-statuses active-status
                  deferred-status prefix project-name now afk-mode docs-root]}
          (resolve-ctx ctx)
          {all :tickets parse-errors :parse-errors}
          (store/load-all-reporting project-root tickets-dir)
          archive-cnt  (count-archive all terminal-statuses)
          live-cnt     (- (count all) archive-cnt)
          ;; Deferred tickets leave Ready, so the header counts them: parked
          ;; work must never vanish from the primer entirely (ADR 0023).
          deferred-cnt (when deferred-status
                         (count (filter #(= deferred-status
                                            (get-in % [:frontmatter :status]))
                                        all)))
          ;; Mode is a scalar here (backward compat with existing callers);
          ;; wrap it so the view's criteria projection sees a set.
          criteria     (listing/criteria (assoc opts :mode (when (some? mode) #{mode})))
          active*      (query/filter-tickets
                        (prime-in-progress-tickets all active-status now)
                        criteria)
          ;; Mutually-exclusive partition: a ticket whose AC are all
          ;; checked is "ready to close" — surface it under that
          ;; section, not duplicated under In Progress. The
          ;; ready-to-close? predicate already short-circuits on empty
          ;; AC so vacuously-complete tickets don't migrate.
          {ready-to-close* true
           in-progress*    false} (group-by (fn [t] (query/ready-to-close? t active-status))
                                            active*)
          ;; Frontmatter only, read once and shared by all three sections.
          ;; An agent reading prime is deciding what to pick up, and whether
          ;; a ticket already has a spec is part of that decision.
          doc-meta     (store/load-all-docs-meta
                        docs-root)
          in-progress*    (listing/attach-doc-types (vec in-progress*) doc-meta)
          ready-to-close* (listing/attach-doc-types (vec ready-to-close*) doc-meta)
          ready*       (query/ready all terminal-statuses)
          ready-filtered (listing/attach-doc-types
                          (vec (-> ready*
                                   (query/hide-deferred deferred-status criteria)
                                   (query/filter-tickets criteria)))
                          doc-meta)
          cap          (prime-cap limit)
          ready-shown  (vec (take cap ready-filtered))
          ready-total  (count ready-filtered)
          truncated?   (> ready-total cap)
          remaining    (if truncated? (- ready-total cap) 0)
          recently-closed* (recently-closed-tickets
                            (query/filter-tickets all criteria)
                            terminal-statuses)
          ;; resolve-ctx merges defaults first, so :afk-mode is always
          ;; populated (default "afk" or the user's override, including a
          ;; nil opt-out). Thread it explicitly so the renderer doesn't
          ;; have to fall back to (config/defaults) on the project path.
          data         {:project          {:found?        true
                                           :prefix        prefix
                                           :name          project-name
                                           :live-count    live-cnt
                                           :archive-count archive-cnt
                                           :deferred-count deferred-cnt
                                           :parse-errors   parse-errors}
                        :in-progress      in-progress*
                        :ready-to-close   ready-to-close*
                        :ready            ready-shown
                        :ready-truncated? truncated?
                        :ready-remaining  remaining
                        :recently-closed  recently-closed*
                        :mode             mode
                        :active-status    active-status
                        :afk-mode         afk-mode}
          data         (merge data (skill-pointer-fields ctx))]
      (if json?
        (output/prime-json data)
        (output/prime-text data)))))

(defn- effective-create-assignee
  "Mirror `resolve-ctx`'s assignee precedence: an explicit `:default-assignee`
   key in `ctx` (even with a nil value) wins; otherwise fall back to git
   `user.name`. Pure-ish — pulls git through `git/user-name`, which other
   tests redef with `with-redefs`."
  [ctx]
  (if (contains? ctx :default-assignee)
    (:default-assignee ctx)
    (git/user-name)))

(defn- count-md-files
  "Count `*.md` files under `dir` matching `pattern`, which defaults to the
   top-level `\"*.md\"`; the document corpus passes `\"*/*.md\"` to reach one
   level down, across every owner directory. Does not parse — a malformed
   ticket or document still counts — and does not classify, so a document
   filed in the ticket directory counts there and `knot check` is what
   diagnoses it. Returns 0 if `dir` is missing."
  ([dir] (count-md-files dir "*.md"))
  ([dir pattern]
   (if-not (fs/directory? dir)
     0
     (count (filter #(and (fs/regular-file? %)
                          (str/ends-with? (str (fs/file-name %)) ".md"))
                    (fs/glob dir pattern))))))

(def skill-files
  "Every file of the bundled agent skill, as classpath paths under
   `knot/skill/`. Listed rather than walked: an uberjar has no resource
   directory to enumerate. Print order is install order."
  ["SKILL.md"
   "agents/openai.yaml"
   "references/autonomous.md"
   "references/graph.md"
   "references/json.md"
   "references/lifecycle.md"
   "references/writes.md"])

(defn- stamp-skill-md
  "Insert `<!-- installed by knot <version> -->` right after SKILL.md's
   YAML frontmatter. An HTML comment, not a frontmatter key, so no agent
   harness rejects the file over an unknown key."
  [md]
  (str/replace-first md
                     #"(?s)\A(---\n.*?\n---\n)"
                     (str "$1<!-- installed by knot " version/version " -->\n")))

(defn resolve-skill-dir
  "Absolute install directory for `dir` as typed on the command line: an
   explicit `dir` (resolved against `:cwd`, falling back to the project
   root) wins over the effective skill dir. Native separators — this is
   the path knot prints for a human to paste back into a shell."
  [ctx dir]
  (if dir
    (absolutize-dir dir (or (:cwd ctx) (:project-root ctx)))
    (effective-skill-dir ctx)))

(defn skill-install-cmd
  "Write the bundled agent skill out as files under `resolve-skill-dir`.
   Existing files are overwritten — knot owns them — but nothing else in
   the target directory is touched, and no file is ever removed. `opts`
   supports `:dir` and `:json?`. Returns a string."
  [ctx {:keys [dir json?]}]
  (let [target (resolve-skill-dir ctx dir)]
    (doseq [f skill-files
            :let [out     (fs/path target f)
                  content (slurp (io/resource (str "knot/skill/" f)))]]
      (fs/create-dirs (fs/parent out))
      (spit (str out) (cond-> content (= f "SKILL.md") stamp-skill-md)))
    (if json?
      (output/skill-install-json {:dir (fs/unixify target) :files skill-files})
      (output/skill-install-text {:dir (str target) :files skill-files}))))

(defn- info-data
  "Build the snake_case data map used by both `output/info-text` and
   `output/info-json`. Five fixed sections: project, paths, defaults,
   allowed_values, counts. The document config keys ride the existing
   sections instead of a sixth: `:doc-types` is an allow-list like
   `:types`, and `:default-doc-type` a default like `:default-type`."
  [{:keys [project-root prefix project-name config-present? cwd tickets-dir
           default-type default-priority default-mode
           statuses terminal-statuses active-status deferred-status types
           modes afk-mode doc-types default-doc-type docs-dir required-docs]
    :as ctx}]
  ;; `info-data` takes a raw ctx, not `resolve-ctx` output, so it derives the
  ;; corpus root itself rather than reading the key `resolve-ctx` adds.
  (let [docs-root* (store/docs-root project-root tickets-dir docs-dir)]
    {:project {:knot_version   version/version
               :name           project-name
               :prefix         prefix
               :config_present (boolean config-present?)}
     :paths {:cwd          (fs/unixify cwd)
             :project_root (fs/unixify project-root)
             :config_path  (fs/unixify (fs/path project-root ".knot.edn"))
             :tickets_dir  (fs/unixify tickets-dir)
             :tickets_path (fs/unixify (fs/path project-root tickets-dir))
             :archive_path (fs/unixify (fs/path project-root tickets-dir store/archive-subdir))
             :docs_path    (fs/unixify docs-root*)
             :skill_dir    (:skill-dir ctx)
             :skill_path   (fs/unixify (effective-skill-dir ctx))}
     :defaults {:default_assignee          (when (contains? ctx :default-assignee)
                                             (:default-assignee ctx))
                :effective_create_assignee (effective-create-assignee ctx)
                :default_type              default-type
                :default_priority          default-priority
                :default_mode              default-mode
                :default_doc_type          default-doc-type}
     :allowed_values {:statuses          (vec statuses)
                      :active_status     active-status
                      ;; Normalize the terminal-statuses set to an ordered
                      ;; array by filtering :statuses in display order.
                      :terminal_statuses (vec (filter (set terminal-statuses) statuses))
                      ;; nil when deferral is off, like the other unset fields.
                      :deferred_status   deferred-status
                      :types             (vec types)
                      :modes             (vec modes)
                      :afk_mode          afk-mode
                      :doc_types         (vec doc-types)
                      ;; A gate nobody can see is a gate that surprises the
                      ;; caller by refusing. Keyed by target status, values
                      ;; in declaration order.
                      :required_docs     (into {} (map (fn [[k v]] [k (vec v)]))
                                               required-docs)
                      :priority_range    {:min 0 :max 4}}
     :counts (let [tickets-path (fs/path project-root tickets-dir)
                   archive-path (fs/path tickets-path store/archive-subdir)
                   docs-path    (fs/path docs-root*)
                   live    (count-md-files tickets-path)
                   archive (count-md-files archive-path)]
               {:live_count    live
                :archive_count archive
                ;; Deliberately not folded into total_count: documents are a
                ;; separate corpus, and a consumer reading total_count today
                ;; means tickets.
                :total_count   (+ live archive)
                :doc_count     (count-md-files docs-path store/corpus-glob)})}))

(defn info-cmd
  "Report the project's effective runtime configuration and allowed values.
   Returns a string. Unlike `prime-cmd`, the caller (handler) must have
   already discovered and validated the project — `info-cmd` does no
   discovery and never degrades. `opts` supports `:json?`."
  [ctx {:keys [json?]}]
  (let [data (info-data ctx)]
    (if json?
      (output/info-json data)
      (output/info-text data))))

(defn schema-cmd
  "Emit the ticket frontmatter JSON Schema derived from `info-data`.
   Returns a JSON string with a trailing newline. The caller (handler)
   is responsible for project discovery — `schema-cmd` does no I/O and
   produces deterministic output."
  [ctx]
  (schema/schema-json (info-data ctx)))

(defn migrate-ac-cmd
  "One-shot v0.3 migration: walk every ticket file (live + archive),
   lift the body's `## Acceptance Criteria` section into a frontmatter
   `:acceptance` list, strip the body section. Tickets with nothing
   to migrate are left untouched on disk so re-running is idempotent
   and `:updated` is preserved for unchanged files. A ticket with a section
   to lift whose body ends inside an open code fence
   (`acceptance/fence-blocks-migration?`) is left untouched too, counted
   as unchanged and listed in `:skipped` as `{:id :fence}`, sorted by id,
   `:fence` the line that opened the fence. Returns
   `{:migrated <n> :unchanged <n> :total <n> :skipped [{:id :fence} ...]}`."
  [ctx _opts]
  (let [{:keys [project-root tickets-dir terminal-statuses docs-root now]}
        (resolve-ctx ctx)
        ;; migrate-ac only reads `:tickets`, but `scan` needs a corpus root
        ;; to glob, so it gets the configured one rather than a guess.
        scan-result (check/scan project-root tickets-dir
                                docs-root)
        tickets     (:tickets scan-result)
        results     (vec (for [t tickets
                               :let [migrated (acceptance/migrate-ticket t)
                                     changed? (not= t migrated)]]
                           {:ticket   t
                            :migrated migrated
                            :changed? changed?}))]
    (doseq [{:keys [migrated changed?]} results
            :when changed?]
      (let [full-id (get-in migrated [:frontmatter :id])]
        (store/save! project-root tickets-dir full-id nil migrated
                     {:now now :terminal-statuses terminal-statuses})))
    {:total     (count results)
     :migrated  (count (filter :changed? results))
     :unchanged (count (remove :changed? results))
     :skipped   (vec (sort-by :id (for [{:keys [ticket]} results
                                        :when (acceptance/fence-blocks-migration?
                                               (:body ticket))]
                                    {:id    (get-in ticket [:frontmatter :id])
                                     :fence (ticket/open-fence (:body ticket))})))}))

(defn- stub-config
  "Render a self-documenting `.knot.edn` stub with every known key present
   and inline-commented. `tickets-dir` and `prefix` default to PRD values
   when not overridden via `--tickets-dir` / `--prefix`."
  [{:keys [tickets-dir prefix]}]
  (let [d (config/defaults)
        td (or tickets-dir (:tickets-dir d))
        pr-line (if prefix
                  (str " :prefix \"" prefix "\"")
                  " ;; :prefix \"abc\"           ; auto-derived from project dir name when omitted")]
    (str
     ";; Knot project config. All keys are optional; sensible defaults apply.\n"
     ";; See the project README for the full schema.\n"
     "{\n"
     " ;; Where ticket files live, relative to this file.\n"
     " :tickets-dir \"" td "\"\n"
     "\n"
     " ;; Project shortcode prefixed onto every generated ticket id.\n"
     pr-line "\n"
     "\n"
     " ;; Optional human-readable project name shown in `knot prime`.\n"
     " ;; :project-name \"my project\"\n"
     "\n"
     " ;; Default assignee on `knot create`. When this key is set here,\n"
     " ;; it wins over git config user.name. Set to nil to opt out of\n"
     " ;; auto-assignment entirely (no assignee unless --assignee is passed).\n"
     " ;; :default-assignee \"alice\"\n"
     "\n"
     " ;; Default ticket type on `knot create` (must be in :types below).\n"
     " :default-type \"" (:default-type d) "\"\n"
     "\n"
     " ;; Default priority on `knot create` — integer 0..4 (0 = highest).\n"
     " :default-priority " (:default-priority d) "\n"
     "\n"
     " ;; Status workflow, in display order. Edit to add e.g. \"review\".\n"
     " ;; List-table colors are role-driven: terminal statuses render dim,\n"
     " ;; the active lane renders yellow, and the first entry below that is\n"
     " ;; neither active nor terminal renders cyan as the intake lane; any\n"
     " ;; remaining entries render uncolored. The list must hold an intake\n"
     " ;; status (neither active, deferred nor terminal): knot create starts\n"
     " ;; tickets in the first one and knot reopen returns them there.\n"
     " :statuses " (pr-str (:statuses d)) "\n"
     "\n"
     " ;; \"deferred\" parks tickets that are sound but not for now: `knot\n"
     " ;; defer` moves a ticket there, and list, ready, blocked and prime\n"
     " ;; hide it unless --status names it. Remove it, or set\n"
     " ;; :deferred-status nil, to turn deferral off.\n"
     " ;; To park tickets under another name, list that status here and\n"
     " ;; name it with :deferred-status.\n"
     " ;; :deferred-status \"deferred\"\n"
     "\n"
     " ;; Statuses that are terminal — files of tickets in these statuses\n"
     " ;; auto-move to <tickets-dir>/archive/. Name at least one: knot close\n"
     " ;; moves a ticket to the first, in :statuses order.\n"
     " :terminal-statuses " (pr-str (:terminal-statuses d)) "\n"
     "\n"
     " ;; The active lane: status `knot start` transitions to, and the one\n"
     " ;; the prime ## In Progress section filters by. Must be a member of\n"
     " ;; :statuses and not in :terminal-statuses. Update this when you\n"
     " ;; edit :statuses to a list that does not include \"in_progress\".\n"
     " :active-status \"" (:active-status d) "\"\n"
     "\n"
     " ;; Allowed values for the :type field on each ticket.\n"
     " :types " (pr-str (:types d)) "\n"
     "\n"
     " ;; Allowed values for the :mode field — `afk` is agent-runnable,\n"
     " ;; `hitl` requires a human. Set the mode on `knot create` with\n"
     " ;; --mode <value> always; do not add per-mode shortcut flags\n"
     " ;; (--<mode-name>) — they bake the values of `:modes` into CLI\n"
     " ;; parsing and break projects that customize this list.\n"
     " :modes " (pr-str (:modes d)) "\n"
     "\n"
     " ;; Default mode on `knot create` (must be in :modes above).\n"
     " :default-mode \"" (:default-mode d) "\"\n"
     "\n"
     " ;; Names which entry in :modes denotes the autonomous-agent role.\n"
     " ;; Drives the `knot prime` agent preamble: when --mode matches this\n"
     " ;; value, prime emits the autonomous-flow directive instead of the\n"
     " ;; human-oriented intent table. Set to nil to disable the agent\n"
     " ;; preamble entirely. Must be a member of :modes (or nil).\n"
     " :afk-mode \"" (:afk-mode d) "\"\n"
     "\n"
     " ;; Allowed values for the :type field on each document attached to a\n"
     " ;; ticket (`knot document add`). Must be non-empty — unlike the ticket\n"
     " ;; enums there is no skip-when-empty branch, so an empty list refuses\n"
     " ;; every document.\n"
     " :doc-types " (pr-str (:doc-types d)) "\n"
     "\n"
     " ;; Default document type when `knot document add` omits --type\n"
     " ;; (must be in :doc-types above).\n"
     " :default-doc-type \"" (:default-doc-type d) "\"\n"
     "\n"
     " ;; Where documents live. Commented out means <tickets-dir>/docs, so\n"
     " ;; renaming :tickets-dir carries them with it. Set it to keep this\n"
     " ;; writing wherever the project already keeps long-form writing.\n"
     " ;; Relative paths resolve from the project root and ~ expands, but\n"
     " ;; the result must stay inside the project.\n"
     " ;; Documents never move when a ticket closes, wherever they live.\n"
     " ;; :docs-dir \"docs/tickets\"\n"
     "\n"
     " ;; Documents a ticket must own before it may enter a status, keyed by\n"
     " ;; target status. Refuses the transition until every named type is\n"
     " ;; attached; --force overrides. Keys must be in :statuses and values\n"
     " ;; in :doc-types. Empty means no gate.\n"
     " ;; :required-docs {\"in_progress\" [\"spec\"]}\n"
     " :required-docs " (pr-str (:required-docs d)) "\n"
     "\n"
     " ;; Where `knot skill install` writes the agent skill. Relative paths\n"
     " ;; resolve from the project root; ~ expands.\n"
     " ;; :skill-dir \".claude/skills/knot\"\n"
     "}\n")))

(defn init-cmd
  "Write a self-documenting `.knot.edn` stub at the project root and ensure
   the `:tickets-dir` exists. `ctx` carries `:project-root`. `opts` may
   include `:prefix`, `:tickets-dir`, and `:force`. Without `:force`,
   throws if `.knot.edn` already exists. Validates `:prefix` and
   `:tickets-dir` against the same schema `load-config` uses, so the
   written stub is guaranteed to load cleanly. Returns the written config
   path."
  [ctx opts]
  (let [{:keys [project-root]} ctx
        target (str (fs/path project-root ".knot.edn"))]
    (when (and (fs/exists? target) (not (:force opts)))
      (throw (ex-info (str ".knot.edn already exists at " target
                           " — pass --force to overwrite") {})))
    (config/validate! (merge (config/defaults)
                             (select-keys opts [:prefix :tickets-dir])))
    (let [td (or (:tickets-dir opts) (:tickets-dir (config/defaults)))]
      (fs/create-dirs (fs/path project-root td))
      (spit target (stub-config opts))
      target)))

;; A document is a whole markdown file owned by one ticket, not a section of
;; one. Two rules follow from that and diverge from the ticket write surface:
;; a document body is opaque, so the reserved-heading refusal that guards
;; ticket bodies does not apply to it; and the update replaces title, type
;; and body together, never carrying one over from the stored document. A
;; missing title or type is an error; a missing body is an empty one.

(defn- validate-doc-type!
  "Refuse a type outside `:doc-types` before anything is written."
  [doc-types type]
  (when-not (contains? (set doc-types) type)
    (throw (ex-info (str "invalid document type " (pr-str type)
                         ": expected one of " (str/join ", " doc-types))
                    {:kind :invalid-doc-type :value type :allowed (vec doc-types)}))))

(defn- resolve-doc-by-type!
  "`store/resolve-doc-by-type` with the same `:kind` re-tagging `resolve-doc!`
   does, so the envelope names the document corpus."
  [docs-root owner-id type]
  (try
    (store/resolve-doc-by-type docs-root owner-id type)
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (throw (ex-info (.getMessage e)
                        (assoc data :kind (case (:kind data)
                                            :not-found :doc-not-found
                                            :ambiguous :ambiguous-doc
                                            (:kind data)))))))))

(defn- resolve-owner!
  "Strict-resolve the owning ticket id, so a partial id works and a ticket
   that resolves to nothing is refused, not filed as an orphan the
   next `knot check` would report."
  [project-root tickets-dir input]
  (get-in (store/resolve-id project-root tickets-dir input) [:frontmatter :id]))

(defn- resolve-doc!
  "Resolve a document selector, re-tagging `store/resolve-doc`'s generic
   `:kind` so the envelope names the document corpus and not the ticket
   one — `not_found` on a document selector would send the reader looking
   for a ticket."
  [docs-root selector owner-id]
  (try
    (store/resolve-doc docs-root selector owner-id)
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (throw (ex-info (.getMessage e)
                        (assoc data :kind (case (:kind data)
                                            :not-found :doc-not-found
                                            :ambiguous :ambiguous-doc
                                            (:kind data)))))))))

(defn- doc->json
  "The metadata view of a document. Never carries the body — `document
   show` adds it explicitly, and every other surface is a listing."
  [d]
  (let [{:keys [id ticket title type created updated]} (:frontmatter d)]
    {:id id :ticket ticket :title title :type type
     :created created :updated updated}))

(defn document-add-cmd
  "Create a document owned by the ticket `(:ticket opts)` (full or partial
   id). The type defaults to `:default-doc-type` and is checked against
   `:doc-types` before any write. The body uses the same layered input as
   note content: explicit `:text` wins; otherwise stdin when `:stdin-tty?`
   is false; otherwise the editor. A blank body is a valid empty document,
   not a cancellation — unlike a note, which has nowhere to land.

   Returns the written path, or with `:json? true` a success envelope
   carrying the document's metadata."
  [ctx {:keys [ticket title type json?] :as opts}]
  (let [{:keys [project-root tickets-dir doc-types default-doc-type
                docs-root now]}
        (resolve-ctx ctx)
        owner (resolve-owner! project-root tickets-dir ticket)
        type* (or type default-doc-type)]
    (validate-doc-type! doc-types type*)
    (let [body (resolve-note-content opts (str "Adding a document to " owner "."))
          path (store/save-new-doc!
                docs-root
                #(doc/generate-id owner)
                (fn [id] {:doc {:frontmatter {:id id :ticket owner
                                              :title title :type type*}
                                :body body}})
                {:now now})]
      (if json?
        (output/envelope-str (doc->json (ticket/parse (slurp path))))
        path))))

(defn document-show-cmd
  "Render the document `(:id opts)` resolves to. `:ticket` narrows an
   owner-plus-title selector. Text mode prints the file as stored; `:json?`
   emits the metadata plus the body.

   With `:type`, `(:id opts)` is the owning ticket, not a document selector."
  [ctx {:keys [id ticket type json?]}]
  (let [{:keys [project-root tickets-dir docs-root]} (resolve-ctx ctx)
        owner (when ticket (resolve-owner! project-root tickets-dir ticket))
        d     (if type
                (do
                  (when ticket
                    (throw (ex-info "--type and --ticket cannot be combined; with --type the selector is the owning ticket"
                                    {:kind :invalid-argument})))
                  (resolve-doc-by-type! docs-root
                                        (resolve-owner! project-root tickets-dir id)
                                        type))
                (resolve-doc! docs-root id owner))]
    (if json?
      (output/envelope-str (assoc (doc->json d) :body (:body d)))
      (ticket/render {:frontmatter (:frontmatter d) :body (:body d)}))))

(defn document-replace-cmd
  "Replace a document: title, type and body together. Refuses a selector
   that matches nothing — creation is `document add`, and an update that
   silently created would let a mistyped selector produce a second document
   whose replaced body looks correct. `:title` and `:type` are required for
   the same reason this is a replace: carrying either over from the
   stored document would make this a merge. `:created` is preserved and
   `:updated` bumps."
  [ctx {:keys [id ticket title type json?] :as opts}]
  (let [{:keys [project-root tickets-dir doc-types docs-root now]} (resolve-ctx ctx)
        root docs-root]
    ;; No command prefix on either message: `main`'s document router adds
    ;; one, and both would print.
    (when (str/blank? title)
      (throw (ex-info "--title is required"
                      {:kind :invalid-argument :field :title})))
    (when (str/blank? type)
      (throw (ex-info "--type is required"
                      {:kind :invalid-argument :field :type})))
    (validate-doc-type! doc-types type)
    (let [owner    (when ticket (resolve-owner! project-root tickets-dir ticket))
          existing (resolve-doc! root id owner)
          fm       (:frontmatter existing)
          body     (resolve-note-content
                    opts (str "Replacing document " (:id fm) "."))
          path     (store/save-doc! root
                                    ;; `:path` is carried through from the
                                    ;; resolved document so the replace writes
                                    ;; the file that was found, not one
                                    ;; recomputed from the owning ticket — the
                                    ;; two differ for a misplaced document.
                                    {:frontmatter (assoc fm :title title :type type)
                                     :body        body
                                     :path        (:path existing)}
                                    {:now now})]
      (if json?
        (output/envelope-str (doc->json (ticket/parse (slurp path))))
        path))))

(defn document-delete-cmd
  "Delete the one document `(:id opts)` resolves to. Refuses an ambiguous
   selector rather than deleting a first match."
  [ctx {:keys [id ticket json?]}]
  (let [{:keys [project-root tickets-dir docs-root]} (resolve-ctx ctx)
        owner   (when ticket (resolve-owner! project-root tickets-dir ticket))
        d       (resolve-doc! docs-root
                              id owner)
        removed (store/delete-doc! (:path d))]
    (if json?
      (output/envelope-str {:deleted {:id   (get-in d [:frontmatter :id])
                                      :path (fs/unixify removed)}})
      removed)))

(defn document-list-cmd
  "List the documents owned by `(:ticket opts)`, in filename order. A ticket
   owning none lists an empty set, not an error: absent and empty are
   the same answer."
  [ctx {:keys [ticket json?]}]
  (let [{:keys [project-root tickets-dir docs-root]} (resolve-ctx ctx)
        owner (resolve-owner! project-root tickets-dir ticket)
        ;; Same rule as `show`: the directory scopes the read, the
        ;; `ticket` field decides ownership.
        docs  (query/documents-for
               (store/load-docs-for
                docs-root owner)
               owner)]
    (if json?
      (output/envelope-str {:ticket owner :documents (mapv doc->json docs)})
      (if (empty? docs)
        (str owner " has no documents.")
        (str/join "\n"
                  (for [d docs
                        :let [{:keys [id title type]} (:frontmatter d)]]
                    (str id "  " type "  " title)))))))
