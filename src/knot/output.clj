(ns knot.output
  "Renderers: human (markdown/text + ANSI), JSON, dep-tree.
   stdout = data; stderr = warnings/errors."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [knot.acceptance :as acceptance]
            [knot.config :as config]
            [knot.listing :as listing]
            [knot.ticket :as ticket]))

(defn- ticket-title
  "Read the title from a ticket's frontmatter, falling back to `\"\"` when
   absent. Read sites stay forgiving so an unmigrated or malformed ticket
   degrades gracefully instead of crashing."
  [ticket]
  (or (get-in ticket [:frontmatter :title]) ""))

(defn- status-marker
  "Render a ticket's literal frontmatter status as `[<status>]  `, ready to sit
   between an id and a title. Yields `\"\"` when the frontmatter carries no
   status, so an absent marker never stands in for a guessed one."
  [ticket]
  (if-let [status (get-in ticket [:frontmatter :status])]
    (str "[" status "]  ")
    ""))

(defn- inverse-line
  "Format a single inverse entry as `- <id>  [<status>]  <title>` or
   `- <id>  [missing]`. The status marker is omitted when the resolved
   ticket's frontmatter carries none."
  [{:keys [id ticket missing?]}]
  (str "- " id "  "
       (if missing?
         "[missing]"
         (str (status-marker ticket) (ticket-title ticket)))))

(def ^:private inverse-section-order
  "Canonical render order — Blockers, Blocking, Children, Linked — each
   keyed to its entry in `inverses`. The sections are derived, not
   stored; `ticket/reserved-section-provenance` says so under each
   heading."
  [[:blockers "Blockers"]
   [:blocking "Blocking"]
   [:children "Children"]
   [:linked   "Linked"]])

(defn- render-inverse-sections
  "Build the trailing inverse-section markdown for `show-text`. Empty
   sections are omitted; sections are separated by a blank line. Returns
   `\"\"` when every section is empty. When `children-progress` (a
   `[terminal total]` tuple) is supplied, the `## Children` heading carries
   the `(d/t)` rollup; otherwise it renders plain `## Children`."
  [inverses children-progress]
  (let [parts (for [[k heading] inverse-section-order
                    :let [entries (get inverses k)
                          header  (if (and (= k :children) children-progress)
                                    (let [[term total] children-progress]
                                      (str "## " heading " (" term "/" total ")"))
                                    (str "## " heading))]
                    :when (seq entries)]
                (str header "\n" (ticket/reserved-section-provenance heading) "\n\n"
                     (str/join "\n" (map inverse-line entries))
                     "\n"))]
    (if (empty? parts)
      ""
      (str "\n" (str/join "\n" parts)))))

(defn- document-line
  "Format one document as `- <title> (<type>) — <id>`. Title first: it is
   what a reader scans for, and the id is what they copy into the next
   command."
  [d]
  (let [{:keys [id title type]} (:frontmatter d)]
    (str "- " title " (" type ") — " id)))

(defn- render-documents-section
  "The `## Documents` block for `show-text`, or `\"\"` when the ticket owns
   none. Derived from the document corpus, never from the body: a ticket
   that carries a hand-written `## Documents` heading still gets this
   section, and its authored prose stays where it was written, as body."
  [docs]
  (if (empty? docs)
    ""
    (str "\n## Documents\n"
         (ticket/reserved-section-provenance "Documents") "\n\n"
         (str/join "\n" (map document-line docs))
         "\n")))

(defn show-text
  "Render a ticket map for the `show` command. Returns a string containing
   the YAML frontmatter, the markdown body, the synthesized
   `## Acceptance Criteria` checklist (built from frontmatter
   `:acceptance`), and (when supplied) the four computed inverse
   sections — `## Blockers`, `## Blocking`, `## Children`, `## Linked`
   — plus `## Documents`, appended after the body. Each inverse entry is
   `{:id ... :ticket <full-ticket>}` for a resolved ref or
   `{:id ... :missing? true}` for a broken one. Empty sections are
   omitted. A blank line separates the stored body from the derived
   block even when the body has no trailing newline, and each derived
   section carries a provenance comment under its heading."
  ([ticket]
   (show-text ticket nil nil))
  ([ticket inverses]
   (show-text ticket inverses nil))
  ([ticket inverses docs]
   (let [stored  (ticket/render ticket)
         derived (str (acceptance/render-section
                       (get-in ticket [:frontmatter :acceptance]))
                      (render-inverse-sections inverses
                                               (:children-progress ticket))
                      (render-documents-section docs))]
     (str stored
          (when (and (seq derived) (not (str/ends-with? stored "\n")))
            "\n")
          derived))))

(def ^:private ansi-codes
  "Map of friendly names to ANSI SGR parameters (numbers as strings)."
  {:reset   "0"
   :bold    "1"
   :faint   "2"
   :dim     "2"
   :red     "31"
   :green   "32"
   :yellow  "33"
   :blue    "34"
   :magenta "35"
   :cyan    "36"})

(def ^:private ansi-reset "[0m")

(defn tty?
  "True when stdout is connected to a terminal. Uses System/console which
   returns nil when stdout is piped or redirected."
  []
  (some? (System/console)))

(defn- positive-int
  "Parse `s` as an integer; return it when positive, else nil. Never throws."
  [s]
  (try
    (let [n (Integer/parseInt (str/trim (str s)))]
      (when (pos? n) n))
    (catch Exception _ nil)))

(defn- env-cols
  "Read $COLUMNS as a positive integer; nil if unset/invalid."
  []
  (positive-int (System/getenv "COLUMNS")))

(defn- stty-cols
  "Probe the controlling terminal via `stty size </dev/tty`. Returns the
   column count as a positive integer, or nil when stty is unavailable,
   no controlling tty exists, or the output can't be parsed.
   `stty size` prints `<rows> <cols>`; the second token is what we want."
  []
  (try
    (let [{:keys [exit out]} (deref (p/process ["sh" "-c" "stty size </dev/tty"]
                                               {:out :string :err :string}))]
      (when (zero? exit)
        (some-> out str/trim (str/split #"\s+") second positive-int)))
    (catch Exception _ nil)))

(defn terminal-width
  "Best-effort detection of the current terminal's column count.
   Tries $COLUMNS first, then probes the controlling terminal with
   `stty size`, then falls back to `default` (80). Always returns a
   positive integer."
  ([] (terminal-width 80))
  ([default]
   (or (env-cols) (stty-cols) default)))

(defn color-enabled?
  "Return true when ANSI color output is appropriate.
   `opts` may include :tty?, :no-color?, :no-color-env. Missing keys fall
   back to the actual environment (System/console, NO_COLOR env var). Per
   no-color.org, NO_COLOR disables color when set to any non-empty value."
  ([] (color-enabled? {}))
  ([opts]
   (let [tty?* (if (contains? opts :tty?)
                 (boolean (:tty? opts))
                 (tty?))
         no-color? (boolean (:no-color? opts))
         env (if (contains? opts :no-color-env)
               (:no-color-env opts)
               (System/getenv "NO_COLOR"))
         env-disables? (and (string? env) (not= env ""))]
     (and tty?* (not no-color?) (not env-disables?)))))

(def schema-version
  "v0.3 JSON envelope schema version. Bumped only on shape-incompatible
   changes; new keys (e.g. a future `warnings` slot) are additive and
   do not change this number."
  1)

(defn envelope-str
  "Serialize a v0.3 JSON envelope around `data`. Default shape is
   `{schema_version: 1, ok: true, data: <data>}`.

   With `{:ok? false}`, emits the same shape but with `ok: false` —
   reserved for commands whose `ok: false` keeps a `data` slot: `knot
   check`, whose `ok` flag mirrors a health verdict, and `knot
   migrate-ac`, when it left a ticket untouched. (The
   error-only envelope produced by `error-envelope-str` does NOT carry
   `:data`; this 2-arity extension is the only path to `ok:false +
   data`.)

   With `{:meta {...}}`, the envelope appends a top-level `:meta` slot
   after `:data` carrying operation metadata (e.g. `{:archived_to ...}`
   from `close --json`). Omitted when `:meta` is nil/absent.

   `array-map` keeps the key order stable for snapshot tests."
  ([data]
   (envelope-str data nil))
  ([data {:keys [ok? meta] :or {ok? true}}]
   (json/generate-string
    (cond-> (array-map :schema_version schema-version
                       :ok             ok?
                       :data           data)
      (some? meta) (assoc :meta meta)))))

(defn error-envelope-str
  "Serialize a v0.3 JSON error envelope. `error` is a map with `:code`,
   `:message`, and an optional `:candidates` vector (used by
   `ambiguous_id`). Extra keys on `error` pass through unchanged so
   richer error shapes can land later without changing this helper."
  [error]
  (json/generate-string
   (array-map :schema_version schema-version
              :ok             false
              :error          error)))

(def ^:private json-vector-default-keys
  "Frontmatter vector fields that `jsonify-ticket` always emits as `[]`
   when absent. Disk YAML still prunes empty seqs at write time; the
   default is injected at the JSON boundary so `jq '.data[].tags[]'`
   works uniformly. Extend here when adding future optional vector
   fields (e.g. `:acceptance_criteria`)."
  [:tags :deps :links :external_refs])

(defn- jsonify-ticket
  "Project a `{:frontmatter ... :body ...}` map into the JSON shape used by
   `show --json` and `ls --json`. Keeps frontmatter keys at the top level
   and adds the body as a `body` field. Frontmatter keys are already
   snake_case in the on-disk YAML and pass straight through.
   The frontmatter map is passed through unchanged so the ordered-map type
   produced by `clj-yaml` survives into Cheshire — keys serialize in the
   on-disk order. `(into {} ordered-map)` would silently rebuild as a
   hash-map past 8 entries and scramble the order. Missing
   `json-vector-default-keys` are appended as `[]` at the end of the map
   (JSON object key order is non-semantic) so consumers can iterate
   without `null[]` errors. Each computed column then contributes the
   fields its `:json` declares — nothing when the view did not attach it,
   so show, touched-mutators and closed stay byte-unchanged."
  [{:keys [frontmatter body] :as ticket} {:keys [include-body?]
                                          :or {include-body? true}}]
  (reduce (fn [m {:keys [json]}] (merge m (json ticket)))
          (cond-> (reduce (fn [m k] (if (contains? m k) m (assoc m k [])))
                          frontmatter
                          json-vector-default-keys)
            include-body? (assoc :body body))
          listing/columns))

(defn- jsonify-inverse-entry
  "Project an inverse-section entry into the JSON shape: resolved entries
   carry `{id, title, status}`; missing entries carry `{id, missing:true}`."
  [{:keys [id ticket missing?]}]
  (if missing?
    {:id id :missing true}
    {:id     id
     :title  (ticket-title ticket)
     :status (get-in ticket [:frontmatter :status])}))

(defn- inverses->json-fields
  [inverses]
  (when inverses
    {:blockers (mapv jsonify-inverse-entry (:blockers inverses))
     :blocking (mapv jsonify-inverse-entry (:blocking inverses))
     :children (mapv jsonify-inverse-entry (:children inverses))
     :linked   (mapv jsonify-inverse-entry (:linked   inverses))}))

(defn- jsonify-document
  "Metadata only. A body here would make `show --json` — the most common
   read — grow without bound with the size of the attached documents."
  [d]
  (let [{:keys [id title type]} (:frontmatter d)]
    {:id id :title title :type type}))

(defn- show-payload
  "Ticket payload for `show --json`: the shared `jsonify-ticket`
   projection plus `sections`, the body split by `## ` heading slug (see
   `ticket/body-sections`). `body` is untouched — `sections` is a second
   view of the same markdown, so an agent can `jq .data.sections.design`
   instead of re-parsing a full render. Kept out of `jsonify-ticket`
   deliberately: that helper also feeds `ls --json` and the mutator
   envelopes, which stay byte-unchanged."
  [ticket]
  (assoc (jsonify-ticket ticket {:include-body? true})
         :sections (ticket/body-sections (:body ticket))))

(defn show-json
  "Render a ticket map wrapped in the v0.3 success envelope. The ticket
   sits under `:data`; keys inside it are snake_case. `sections` carries
   the body split by heading slug; `acceptance` passes through from
   frontmatter as the same `[{title, done}]` list `ls --json` emits.
   With `inverses`, adds `blockers`, `blocking`, `children`, `linked`
   arrays alongside the frontmatter under `:data` — entries are
   `{id, title, status}` for resolved refs or `{id, missing:true}` for
   broken ones. `documents` is always present — `[]` when the ticket owns
   none — and carries `{id, title, type}` metadata, never bodies."
  ([ticket]
   (show-json ticket nil nil))
  ([ticket inverses]
   (show-json ticket inverses nil))
  ([ticket inverses docs]
   (envelope-str
    (merge (show-payload ticket)
           (inverses->json-fields inverses)
           ;; Always present, `[]` when the ticket owns none — the same
           ;; vector-default treatment `json-vector-default-keys` gives
           ;; the frontmatter arrays, so `jq '.data.documents[]'` works
           ;; without a null guard.
           {:documents (mapv jsonify-document docs)}))))

(defn ls-json
  "Render a sequence of ticket maps wrapped in the v0.3 success envelope.
   The ticket array sits under `:data`; keys inside each entry are
   snake_case; the body is omitted to keep list output compact."
  [tickets]
  (envelope-str
   (mapv #(jsonify-ticket % {:include-body? false}) tickets)))

(defn touched-ticket-json
  "Render a v0.3 success envelope around a single post-mutation ticket
   for `--json` on a mutating command. The ticket sits under `:data`
   with full frontmatter + body (snake_case keys). When `:meta` is
   supplied in `opts`, the envelope adds a top-level `:meta` slot for
   operation metadata (e.g. `{:archived_to \"...\"}` from `close`)."
  ([ticket]
   (touched-ticket-json ticket nil))
  ([ticket {:keys [meta]}]
   (envelope-str (jsonify-ticket ticket {:include-body? true})
                 (when meta {:meta meta}))))

(defn touched-tickets-json
  "Render a v0.3 success envelope around an array of post-mutation
   tickets for `--json` on multi-target mutating commands (`link`,
   `unlink`). Body is excluded per entry — same shape as `ls --json`'s
   `:data` — to keep aggregate output compact."
  [tickets]
  (envelope-str
   (mapv #(jsonify-ticket % {:include-body? false}) tickets)))

(defn colorize
  "Wrap `s` in an ANSI SGR sequence built from `codes` when `color?` is true.
   Returns `s` unchanged when `color?` is false or `codes` is empty.
   `codes` is a sequence of keys from `ansi-codes`."
  [color? codes s]
  (if (or (not color?) (empty? codes))
    s
    (let [params (->> codes (keep ansi-codes) (str/join ";"))]
      (if (str/blank? params)
        s
        (str "[" params "m" s ansi-reset)))))

(def ^:private ls-columns-base
  [{:key :id        :header "ID"       :align :left}
   {:key :status    :header "STATUS"   :align :left}
   {:key :priority  :header "PRI"      :align :right}
   {:key :mode      :header "MODE"     :align :left}
   {:key :type      :header "TYPE"     :align :left}
   {:key :assignee  :header "ASSIGNEE" :align :left}
   {:key :age       :header "AGE"      :align :left}
   {:key :title     :header "TITLE"    :align :left}])

(defn- ls-columns-for
  "Return the column list for `tickets`: the base columns plus every
   `listing/columns` declaration whose `:shown?` holds for these rows.
   A `:leading` column goes before ID; the others are spliced in
   immediately before TITLE, in declaration order. Any omitted column
   makes its header and slot disappear, so quiet projects see none."
  [tickets]
  (let [shown   (filter (fn [{:keys [shown?]}] (shown? tickets)) listing/columns)
        leading (filter #(= :leading (:position %)) shown)
        middle  (remove #(= :leading (:position %)) shown)]
    (-> (vec leading)
        (into (butlast ls-columns-base))
        (into middle)
        (conj (last ls-columns-base)))))

(def ^:private col-sep "  ")
(def ^:private col-sep-len (count col-sep))

(declare format-age-days)

(def ^:private cell-fns
  (into {} (map (juxt :key :cell)) listing/columns))

(defn- value-of
  "Plain string for a single ls cell — no padding, no color."
  [ticket k]
  (if-let [cell (get cell-fns k)]
    (cell ticket)
    (case k
      :title (ticket-title ticket)
      :age (format-age-days (:age-days ticket))
      (let [v (get (:frontmatter ticket) k)]
        (if (some? v) (str v) "")))))

(defn- pad
  [s width align]
  (let [padding (max 0 (- width (count s)))
        spaces  (apply str (repeat padding \space))]
    (case align
      :right (str spaces s)
      :left  (str s spaces))))

(defn- truncate
  [s width]
  (if (<= (count s) width) s (subs s 0 width)))

(defn status-role
  "Resolve a ticket status string to a render role based on project config.
   Returns one of `:terminal` (status is in `terminal-statuses`),
   `:active` (status equals `active-status`),
   `:open` (status is the first entry in `statuses` that is neither active
   nor terminal — i.e. the project's intake/todo lane),
   `:other` (any other configured or unknown status).

   Roles, not literal status names, drive color choice in `ls-table` so
   projects with custom `:statuses` (e.g. \"active\" / \"review\") inherit
   the same visual contract as the default `:open`/`:in_progress`/`:closed`
   workflow."
  [status statuses terminal-statuses active-status]
  (let [terminal-set (set terminal-statuses)
        open-status  (->> statuses
                          (remove (fn [s]
                                    (or (= s active-status)
                                        (contains? terminal-set s))))
                          first)]
    (cond
      (contains? terminal-set status) :terminal
      (= status active-status)        :active
      (= status open-status)          :open
      :else                           :other)))

(def ^:private role->codes
  {:terminal [:dim]
   :active   [:yellow]
   :open     [:cyan]
   :other    []})

(def ^:private type->codes
  "Direct per-value color map for the TYPE column. Unknown types fall
   through to `:faint` via `get` default. `task` is intentionally plain
   (no SGR) so the most-common row stays uncolored and doesn't clash
   with the `:open` status :cyan."
  {"bug"     [:red]
   "feature" [:green]
   "task"    []
   "epic"    [:magenta]
   "chore"   [:faint]})

(def ^:private priority->codes
  "Direct ordinal color map for the PRI column. Priorities 3 and 4
   intentionally collapse to `:faint` — the ANSI :dim/:faint code is
   shared, and the eye-rank between low priorities doesn't warrant a
   distinct hue. `2` stays plain (no SGR) for the most-common row."
  {"0" [:red :bold]
   "1" [:yellow]
   "2" []
   "3" [:faint]
   "4" [:faint]})

(def ^:private mode-role->codes
  "Role-derived color map for the MODE column. Asymmetric with
   `type->codes` and `priority->codes` because `:afk-mode` is the only
   semantic config marker over a flat mode list — see `mode-role`."
  {:afk     [:blue]
   :default []
   :other   [:faint]})

(defn mode-role
  "Resolve a ticket mode string to a render role based on project config.
   Returns one of `:afk` (mode equals `afk-mode`),
   `:default` (mode equals `default-mode` and is not `afk-mode`),
   `:other` (configured in `modes` but neither, or unknown).

   When `afk-mode` is nil (per .knot.edn convention, disables the AFK
   preamble entirely) no mode resolves to `:afk`. Roles, not literal mode
   names, drive color choice so projects with custom `:modes` inherit the
   same visual contract as the default `afk`/`hitl` pair.

   The `modes` parameter is reserved for arity-symmetry with `status-role`;
   the resolution does not consult it because both \"configured-but-other\"
   and \"unknown\" map to `:other`."
  [mode _modes default-mode afk-mode]
  (cond
    (and (some? afk-mode) (= mode afk-mode)) :afk
    (= mode default-mode)                    :default
    :else                                    :other))

(defn- color-codes-for
  [k value render-ctx]
  (case k
    :status   (let [{:keys [statuses terminal-statuses active-status]} render-ctx]
                (role->codes (status-role value statuses terminal-statuses active-status)))
    :priority (get priority->codes value [])
    :mode     (let [{:keys [modes default-mode afk-mode]} render-ctx]
                (mode-role->codes (mode-role value modes default-mode afk-mode)))
    :type     (get type->codes value [:faint])
    []))

(defn- node-label
  "Format a single dep-tree node line: `<id>  [<status>]  <title>` (or
   `[missing]`), with a trailing ` ↑` for seen-before? leaves. The status
   marker is omitted when the node's frontmatter carries none."
  [{:keys [id ticket missing? seen-before?]}]
  (if missing?
    (str id "  [missing]")
    (str id "  " (status-marker ticket) (ticket-title ticket)
         (when seen-before? " ↑"))))

(defn- render-tree-lines
  "Recursively render a dep-tree node into a flat seq of strings using
   box-drawing characters. `prefix` is the cumulative whitespace/`│`
   stack that comes before the connector; `connector` is `├── `, `└── `,
   or `\"\"` for the root. `child-prefix` is what every descendant of
   this node will inherit (no connector yet)."
  [node prefix connector child-prefix]
  (let [head     (str prefix connector (node-label node))
        children (or (:children node) [])
        n        (count children)]
    (cons head
          (mapcat (fn [i c]
                    (let [last? (= i (dec n))
                          c-conn  (if last? "└── " "├── ")
                          c-cp    (if last? "    " "│   ")]
                      (render-tree-lines c child-prefix c-conn
                                         (str child-prefix c-cp))))
                  (range n)
                  children))))

(defn dep-tree-text
  "Render a dep-tree node (from `knot.query/dep-tree`) as ASCII text using
   box-drawing characters. Seen-before nodes are flagged with ` ↑`;
   missing referents render as `<id>  [missing]`."
  [tree]
  (str/join "\n" (render-tree-lines tree "" "" "")))

(defn- jsonify-tree-node
  "Project a dep-tree node into the JSON map shape: `{id, title?, status?,
   missing?, seen_before?, deps?}`. Title/status are derived from the
   embedded ticket and omitted when the node is `:missing?`. `:deps`
   recurses for normal nodes; omitted for missing or seen-before leaves."
  [{:keys [id ticket children missing? seen-before?]}]
  (cond-> {:id id}
    missing?
    (assoc :missing true)

    (and (not missing?) ticket)
    (merge {:title  (ticket-title ticket)
            :status (get-in ticket [:frontmatter :status])})

    seen-before?
    (assoc :seen_before true)

    (and (not missing?) (not seen-before?))
    (assoc :deps (mapv jsonify-tree-node (or children [])))))

(defn dep-tree-json
  "Render a dep-tree node wrapped in the v0.3 success envelope. The
   nested tree sits under `:data`. Each node carries `id`; non-missing
   nodes also carry `title` and `status`; non-leaf nodes carry a `deps`
   array of children. Missing referents add `missing:true` and stop.
   Seen-before? nodes add `seen_before:true` and stop.

   Asymmetry note vs `show-json`: an unknown root id yields
   `{ok:true, data:{id, missing:true}}` here, not a `not_found` error
   envelope. Dep tree is intentionally tolerant of missing roots so
   consumers can discover broken `:deps` refs *via* the parent that
   links to them — the missing leaf is information, not error. JSON
   consumers should branch on `data.missing` distinctly from `ok:false`."
  [tree]
  (envelope-str (jsonify-tree-node tree)))

(defn ls-table
  "Render `tickets` as a fixed-width text table with the columns
     ID  STATUS  PRI  MODE  TYPE  ASSIGNEE  TITLE
   PRI is right-aligned. TITLE is full-width when piped (`:tty? false`)
   and truncated to fit `:width` (default 80) when `:tty? true`.
   Pass `:color? true` to apply ANSI color to data rows; the header row
   is always plain text.

   Status colors are role-based (terminal → :dim, active → :yellow,
   intake/open lane → :cyan). The role is resolved per ticket from
   `:statuses`, `:terminal-statuses`, and `:active-status` so projects
   with custom `:statuses` get matching colors. Mode colors are likewise
   role-derived from `:modes`, `:default-mode`, and `:afk-mode`. Type
   and priority colors use direct per-value maps. When any context key
   is missing from `opts`, the fallback comes from `config/defaults` —
   the single source of truth for the v0 schema."
  [tickets {:keys [color? tty? width
                   statuses terminal-statuses active-status
                   modes default-mode afk-mode]
            :or {color? false tty? false width 80}
            :as opts}]
  (let [defaults         (config/defaults)
        render-ctx       {:statuses          (or statuses          (:statuses defaults))
                          :terminal-statuses (or terminal-statuses (:terminal-statuses defaults))
                          :active-status     (or active-status     (:active-status defaults))
                          :modes             (or modes             (:modes defaults))
                          :default-mode      (or default-mode      (:default-mode defaults))
                          :afk-mode          (if (contains? opts :afk-mode)
                                               afk-mode
                                               (:afk-mode defaults))}
        ls-columns       (ls-columns-for tickets)
        non-title        (vec (butlast ls-columns))
        title-col        (last ls-columns)
        non-title-widths (mapv (fn [{:keys [key header]}]
                                 (apply max (count header)
                                        (map #(count (value-of % key)) tickets)))
                               non-title)
        prefix-width     (+ (apply + non-title-widths)
                            (* col-sep-len (count non-title)))
        natural-title    (apply max (count (:header title-col))
                                (map #(count (value-of % :title)) tickets))
        title-budget     (if tty?
                           (max 0 (- width prefix-width))
                           natural-title)
        widths           (conj non-title-widths title-budget)
        format-cell      (fn [col w v color-on?]
                           (let [t (truncate v w)
                                 p (pad t w (:align col))]
                             (if color-on?
                               (colorize color?
                                         (color-codes-for (:key col) t render-ctx)
                                         p)
                               p)))
        format-row       (fn [color-on? raw-row]
                           (str/join col-sep
                                     (map (fn [col w v]
                                            (format-cell col w v color-on?))
                                          ls-columns widths raw-row)))
        header-row (format-row false (mapv :header ls-columns))
        data-rows  (map (fn [t]
                          (format-row true
                                      (mapv #(value-of t (:key %)) ls-columns)))
                        tickets)]
    (str/join "\n" (cons header-row data-rows))))

(def ^:private check-columns
  "Canonical column order for the human-readable `knot check` table."
  [{:key :severity :header "SEVERITY" :align :left}
   {:key :code     :header "CODE"     :align :left}
   {:key :ids      :header "IDS"      :align :left}
   {:key :message  :header "MESSAGE"  :align :left}])

(defn- issue-cell
  [issue {:keys [key]}]
  (case key
    :severity (name (:severity issue))
    :code     (name (:code     issue))
    :ids      (if (seq (:ids issue))
                (str/join "," (:ids issue))
                "—")
    :message  (let [{:keys [message path field value]} issue
                    parts (cond-> [message]
                            field (conj (str "field=" (name field)
                                             " value=" (pr-str value)))
                            path  (conj (str "path=" path)))]
                (str/join " | " parts))))

(defn check-table-text
  "Render the `knot check` issues table. Columns: SEVERITY CODE IDS MESSAGE.
   `:path`, `:field`, and `:value` are folded into the message cell so
   the table stays narrow. Empty `:ids` (path-only / global issues)
   render as `—`. Returns an empty string when `issues` is empty so the
   caller can collapse table+footer to footer-only."
  [issues]
  (if (empty? issues)
    ""
    (let [rows       (mapv (fn [issue]
                             (mapv #(issue-cell issue %) check-columns))
                           issues)
          header-row (mapv :header check-columns)
          all-rows   (cons header-row rows)
          col-count  (count check-columns)
          col-widths (mapv (fn [i] (apply max 0 (map #(count (nth % i))
                                                     all-rows)))
                           (range col-count))
          fmt-row    (fn [row]
                       (str/join "  " (map (fn [{:keys [align]} w cell]
                                             (pad cell w align))
                                           check-columns col-widths row)))]
      (str/join "\n" (map fmt-row all-rows)))))

(defn check-summary-footer
  "One-line footer summarizing a `knot check` run: counts of
   errors/warnings + scanned counts. Always emitted (table or no table)."
  [issues {:keys [live archive docs]}]
  (let [errs   (count (filter #(= :error   (:severity %)) issues))
        warns  (count (filter #(= :warning (:severity %)) issues))
        total  (+ errs warns)
        ;; `docs` is omitted when the project has none, so a project not
        ;; using documents reads the same footer it always did.
        suffix (str " — scanned: live=" live " archive=" archive
                    (when (and docs (pos? docs)) (str " docs=" docs)))]
    (if (zero? total)
      (str "knot check: ok" suffix)
      (str total " issues (" errs " errors, " warns " warnings)" suffix))))

;; Both preambles are the *push* surface: always loaded, every turn, in every
;; project that runs the SessionStart hook. They carry only what an agent
;; can't recover on its own — the routing rule, the three irrecoverable
;; commands, and live state. Anything derivable from the CLI belongs to the
;; *pull* surface (`knot --help`), judgment to the *pointer* surface (the
;; skill). See docs/adr/0017-three-context-surfaces-pull-push-pointer.md.

(def ^:private prime-preamble-found
  "Use the `knot` CLI for all ticket reads and writes in this project — don't `cat`, `grep`, or hand-edit files under `.tickets/`. `knot` resolves partial ids across live+archive and keeps frontmatter consistent.

  \"what's next?\"       → `knot ready`
  \"show me <id>\"       → `knot show <id>` (partial ids resolve; reads the archive too)
  \"let's close this\"   → `knot close <id> --summary \"...\"` (the summary is the ticket's record — write it)

`knot --help` lists every other command; `knot <cmd> --help` has its flags.")

(def ^:private prime-preamble-afk
  "You are an autonomous agent picking up unblocked work in this project. Use the `knot` CLI for all ticket reads and writes — don't `cat`, `grep`, or hand-edit files under `.tickets/`.

Autonomous flow:

  knot ready --mode afk --json                   enumerate unblocked agent-runnable candidates
  knot show <id>                                 confirm scope before claiming
  knot start <id>                                claim
  knot add-note <id> \"<progress>\"                log progress on long runs
  knot update <id> --priority 0 --tags p0,auth   patch frontmatter or named body sections, non-interactively
  knot close <id> --summary \"...\"                ship — the summary lands in the ticket as a note

Don't pick up `hitl` tickets — those need a human in the loop. The `mode` field is the contract.")

;; The closing pointer is the one live part of the preamble: it names the
;; judgment branches push declined to cover, then routes to wherever that
;; judgment actually is on this machine — the installed skill, or the
;; bundled `knot help` topics when no skill is installed. The two branch
;; lists stay disjoint from the skill description's trigger list (ADR 0017)
;; and from each other: hitl names autonomous mode, afk is already in it.

(def ^:private prime-pointer-branches-hitl
  "lifecycle gates, deps vs links, driving decisions off `--json`, autonomous mode")

(def ^:private prime-pointer-branches-afk
  "lifecycle gates, deps vs links, driving decisions off `--json`")

(defn- prime-pointer
  "The preamble's closing paragraph for `branches`. With the skill
   installed, the agent is told to invoke it; without, the same judgment
   is reachable through `knot help topics`, plus a line naming the
   command that installs the skill. A stale installed skill adds `notice`
   on the line under the pointer."
  [branches installed? notice]
  (if installed?
    (cond-> (str "For the judgment the help text can't carry (" branches
                 "), invoke the `knot` skill.")
      notice (str "\n" notice))
    (str "For the judgment the help text can't carry (" branches
         "), run `knot help topics`.\n\n"
         "No `knot` skill is installed here — `knot skill install` writes one.")))

(def ^:private prime-preamble-no-project
  "No Knot project was discovered from the current directory. Run `knot init`
in the project root to create a `.knot.edn` config and `.tickets/` directory
before issuing other Knot commands.")

(defn- prime-preamble-config-error
  "Return the preamble for a project whose `.knot.edn` failed to load."
  [message]
  (str "Knot found a project here, but its .knot.edn failed to load:\n\n"
       message "\n\n"
       "Run `knot check` to see the error, fix .knot.edn, then run `knot prime` again."))

(def ^:private prime-in-progress-nudge-hitl
  "Resume here if the user picks up mid-stream.")

(def ^:private prime-in-progress-nudge-afk
  "Finish your in-progress work before grabbing new tickets.")

(def ^:private prime-ready-nudge-hitl
  "If asked \"what's next\", recommend the top entry and confirm before `knot start`.")

(def ^:private prime-ready-to-close-nudge-hitl
  "All acceptance criteria are checked — close with `knot close <id> --summary \"...\"`.")

(def ^:private prime-ready-to-close-nudge-afk
  "Close these before grabbing new tickets.")

(defn format-age-days
  "Render an integer day-count as a relative-age string for the prime
   `## In Progress` age column. Buckets:
     <14 days  → `Nd`  (e.g. `0d`, `13d`)
     14d–42d   → `Nw`  (floor: 15d → `2w`)
     >42d      → `Nm`  (floor by 30: 100d → `3m`)
   `nil` (missing :updated, unparseable timestamp) renders as `-` so
   columns stay aligned. Pure: callers pre-compute the day delta from
   `:updated` and `now-iso` and pass it in."
  [days]
  (cond
    (nil? days) "-"
    (< days 14) (str days "d")
    (<= days 42) (str (quot days 7) "w")
    :else (str (quot days 30) "m")))

(defn- ac-cell
  "Render the AC progress cell for a prime row: `d/t` for tickets with
   acceptance, `-` for tickets without. Used only when the surrounding
   section has at least one AC-bearing ticket (i.e., the slot is shown);
   otherwise this never runs."
  [ticket]
  (let [ac (get-in ticket [:frontmatter :acceptance])]
    (if (seq ac)
      (let [[d t] (acceptance/progress ac)]
        (str d "/" t))
      "-")))

(defn- section-has-docs?
  "True when at least one ticket in the section owns a document — the
   trigger for showing the DOCS slot in the line shape, mirroring how the
   AC slot appears."
  [tickets]
  (boolean (some #(seq (:doc-types %)) tickets)))

(defn- docs-cell
  "The document-types cell: comma-separated types, `-` when the ticket
   owns none."
  [ticket]
  (if-let [ts (seq (:doc-types ticket))] (str/join "," ts) "-"))

(defn- section-has-ac?
  "True when at least one ticket in the section carries acceptance —
   the trigger for showing the AC slot in the line shape."
  [tickets]
  (boolean (some (fn [t] (seq (get-in t [:frontmatter :acceptance]))) tickets)))

(defn- prime-columns
  "The optional columns a prime section renders, as a set. A column appears
   when some ticket in the section has something to put in it. A set rather
   than one boolean per column: the line renderers had reached two
   positional flags, where a caller can silently swap them and the third
   would have made it worse."
  [tickets]
  (cond-> #{}
    (section-has-ac? tickets)   (conj :ac)
    (section-has-docs? tickets) (conj :docs)))

(defn- prime-in-progress-line
  "Format an in-progress ticket as `id  type  mode  pri  age  [ac]  [docs]
   title`. The bracketed slots appear when `cols` holds `:ac` or `:docs`
   (see `prime-columns`). Missing fields render
   as `-` so columns stay aligned. The age column comes from
   `:age-days` (set by the cli pipeline from `:updated` and `now-iso`,
   via the helper shared with list / ready / blocked / closed); see
   `format-age-days` for the bucketing rules. The `:prime-stale?` flag
   remains on the ticket map for the JSON projection but no longer
   affects the text output — the age column carries the staleness
   signal in human-readable form. The renderer is whitespace-only — no
   ANSI codes — because prime output is consumed by AI agents and
   downstream tools."
  [ticket cols]
  (let [fm    (:frontmatter ticket)
        id    (or (:id fm) "")
        type- (or (:type fm) "-")
        mode  (or (:mode fm) "-")
        pri   (let [p (:priority fm)] (if (some? p) (str p) "-"))
        age   (format-age-days (:age-days ticket))
        title (ticket-title ticket)
        ac    (when (:ac cols)   (str (ac-cell ticket) "  "))
        docs  (when (:docs cols) (str (docs-cell ticket) "  "))]
    (str id "  " type- "  " mode "  " pri "  " age "  "
         (or ac "") (or docs "") title)))

(defn- prime-ready-line
  "Format a ready ticket as `id  type  mode  pri  [ac]  [docs]  title`. The
   bracketed slots appear when `cols` holds `:ac` or `:docs` (see
   `prime-columns`). Missing fields render as `-` so columns stay aligned. Whitespace-only
   — no ANSI codes — because prime output is consumed by AI agents."
  [ticket cols]
  (let [fm    (:frontmatter ticket)
        id    (or (:id fm) "")
        type- (or (:type fm) "-")
        mode  (or (:mode fm) "-")
        pri   (let [p (:priority fm)] (if (some? p) (str p) "-"))
        title (ticket-title ticket)
        ac    (when (:ac cols)   (str (ac-cell ticket) "  "))
        docs  (when (:docs cols) (str (docs-cell ticket) "  "))]
    (str id "  " type- "  " mode "  " pri "  " (or ac "") (or docs "") title)))

(defn- prime-section
  "Render a `## <header>` section: heading, optional one-line behavioral
   nudge (blank-line separated), the ticket lines (formatted by
   `row-fn`), and an optional trailing footer block. Empty ticket
   sequences still emit the heading and nudge so the directive is
   visible even on a quiet project."
  [header nudge tickets footer row-fn]
  (let [nudge-block (if (str/blank? nudge) "" (str nudge "\n\n"))
        lines (mapv row-fn tickets)
        body  (if (seq lines) (str (str/join "\n" lines) "\n") "")
        foot  (if (str/blank? footer) "" (str footer "\n"))]
    (str "## " header "\n\n" nudge-block body foot)))

(defn- prime-recently-closed-line
  "Render a single recently-closed entry as one line: `id  title`. The
   section orients the agent — *this was just done, don't redo it* — which
   a title satisfies; `knot show <id>` carries the rest, archive included.
   Summaries stay off the push surface deliberately: a summary long enough
   to need truncating is one the agent would act on half of. JSON callers
   (`jsonify-recently-closed`) emit the full string."
  [{:keys [id title]}]
  (str (or id "") "  " (or title "")))

(defn- prime-recently-closed-section
  "Render the `## Recently Closed` section. Returns `\"\"` when entries is
   empty or nil so the caller can concatenate unconditionally."
  [entries]
  (if (empty? entries)
    ""
    (str "## Recently Closed\n\n"
         (str/join "\n" (map prime-recently-closed-line entries))
         "\n\n")))

(defn- prime-project-section
  "Render the `## Project` metadata section. Always shows prefix and
   live/archive counts; the `name` line appears only when supplied, and
   the `deferred` line only when the project has a deferred status."
  [{:keys [prefix name live-count archive-count deferred-count]}]
  (let [name-line (when (and name (not (str/blank? name)))
                    (str "name: " name "\n"))]
    (str "## Project\n\n"
         "prefix: " (or prefix "") "\n"
         (or name-line "")
         "live: " (or live-count 0) "\n"
         (if (some? deferred-count) (str "deferred: " deferred-count "\n") "")
         "archive: " (or archive-count 0) "\n")))

(defn- prime-parse-errors-section
  "Render the notice for ticket files that did not parse, one line per file
   with the first line of its parse message, or \"\" when every file parsed."
  [parse-errors]
  (if (empty? parse-errors)
    ""
    (str "## Unparseable tickets\n\n"
         "These files did not parse and are left out of this primer. "
         "Run `knot check` for the full errors.\n\n"
         (apply str (for [{:keys [path message]} parse-errors]
                      (str "- " path ": " (first (str/split-lines (str message))) "\n")))
         "\n")))

(defn prime-text
  "Render the directive markdown primer for the `prime` command:
     1. Directive preamble (or `knot init` directive when no project found,
        or the load error when `.knot.edn` failed to load)
     2. `## Project` metadata, then `## Unparseable tickets` naming each
        ticket file that did not parse (omitted when every file parsed)
     3. `## In Progress` ticket lines (omitted entirely when no tickets are
        in the project's active lane — empty heading is dead weight on
        every quiet session)
     4. `## Ready to close` ticket lines (omitted when empty — surfaces
        active-status tickets where every AC is checked, the natural
        call-to-action prompt that pairs with the close-gate)
     5. `## Ready` ticket lines (with behavioral nudge and optional footer)
     6. `## Recently Closed` (omitted when no entries are supplied — gives
        agents a 'what shipped lately' view without scrolling the archive)
   Ready rows are `id  type  mode  pri  [ac]  [docs]  title`; In Progress
   and Ready-to-close rows add `age` after `pri`. Each section shows the
   AC or DOCS slot when any of its tickets has acceptance criteria or
   documents. Caller controls sort and limit — this function does not
   reorder or truncate."
  [{:keys [project in-progress ready-to-close ready ready-truncated? ready-remaining
           recently-closed mode afk-mode skill-installed? skill-notice]
    :or {afk-mode (:afk-mode (config/defaults))}}]
  (let [config-error (:config-error project)
        found?       (and (:found? project) (not config-error))
        ;; Coerce mode through name+lower-case+trim so keywords (`:afk`),
        ;; uppercase (`"AFK"`), and stray whitespace all reach the same
        ;; preamble. Stringly-typed dispatch is a future trap otherwise.
        normalize (fn [v] (some-> v (cond-> (keyword? v) name)
                                  str str/trim str/lower-case))
        mode-norm (normalize mode)
        afk-norm  (normalize afk-mode)
        afk?  (and (some? afk-norm) (= mode-norm afk-norm))
        preamble (cond
                   config-error (prime-preamble-config-error config-error)
                   (not found?) prime-preamble-no-project
                   afk?         (str prime-preamble-afk "\n\n"
                                     (prime-pointer prime-pointer-branches-afk
                                                    skill-installed? skill-notice))
                   :else        (str prime-preamble-found "\n\n"
                                     (prime-pointer prime-pointer-branches-hitl
                                                    skill-installed? skill-notice)))
        ip-nudge    (when found? (if afk?
                                   prime-in-progress-nudge-afk
                                   prime-in-progress-nudge-hitl))
        rtc-nudge   (when found? (if afk?
                                   prime-ready-to-close-nudge-afk
                                   prime-ready-to-close-nudge-hitl))
        ;; afk's preamble flow checklist already handles next-ticket
        ;; selection, so the Ready nudge would be redundant noise; only
        ;; hitl mode renders it.
        ready-nudge (when (and found? (not afk?)) prime-ready-nudge-hitl)
        ready-footer (when ready-truncated?
                       (str "... +" (or ready-remaining 0)
                            " more (run `knot ready`)"))
        ip-cols      (prime-columns in-progress)
        rtc-cols     (prime-columns ready-to-close)
        rd-cols      (prime-columns ready)
        in-progress-block (when (seq in-progress)
                            (str (prime-section "In Progress"
                                                ip-nudge
                                                in-progress
                                                nil
                                                #(prime-in-progress-line % ip-cols))
                                 "\n"))
        ready-to-close-block (when (seq ready-to-close)
                               (str (prime-section "Ready to close"
                                                   rtc-nudge
                                                   ready-to-close
                                                   nil
                                                   #(prime-in-progress-line % rtc-cols))
                                    "\n"))
        recently-closed-block (prime-recently-closed-section recently-closed)]
    (str preamble "\n\n"
         (prime-project-section project) "\n"
         (prime-parse-errors-section (:parse-errors project))
         in-progress-block
         ready-to-close-block
         (prime-section "Ready"
                        ready-nudge
                        ready
                        ready-footer
                        #(prime-ready-line % rd-cols)) "\n"
         recently-closed-block)))

(defn- jsonify-prime-ticket
  "Project a ticket into the compact shape used in prime JSON arrays:
   `{id, status, type, priority, mode, assignee, title}`, plus `doc_types`
   on a ticket that owns documents. Body is omitted
   to keep payloads tight; consumers needing the body call `knot show
   <id> --json`. When `:prime-stale?` is truthy on the ticket map, adds
   `\"stale\":true` so JSON consumers can flag forgotten work without
   re-deriving the threshold."
  [ticket]
  (let [fm (:frontmatter ticket)]
    (cond-> {:id (:id fm)
             :title (ticket-title ticket)}
      (:status fm)   (assoc :status (:status fm))
      (:type fm)     (assoc :type (:type fm))
      (some? (:priority fm)) (assoc :priority (:priority fm))
      (:mode fm)     (assoc :mode (:mode fm))
      (:assignee fm) (assoc :assignee (:assignee fm))
      (:updated fm)  (assoc :updated (:updated fm))
      (:created fm)  (assoc :created (:created fm))
      (:prime-stale? ticket) (assoc :stale true)
      (seq (:doc-types ticket)) (assoc :doc_types (vec (:doc-types ticket))))))

(defn- jsonify-prime-project
  "Project the project metadata into a JSON-friendly map with snake_case
   keys. `:name` is omitted when not provided or blank; `:deferred_count` is omitted
   when the project has no deferred status. `:parse_errors` lists each
   ticket file that did not parse as `{:path :message}`; it is present
   whenever the project was found and its config loaded. `:config_error`
   carries the message of a `.knot.edn` that failed to load."
  [{:keys [found? prefix name live-count archive-count deferred-count parse-errors
           config-error]}]
  (cond-> {:found       (boolean found?)
           :prefix      (or prefix "")
           :live_count  (or live-count 0)
           :archive_count (or archive-count 0)}
    (and name (not (str/blank? name))) (assoc :name name)
    (some? deferred-count)             (assoc :deferred_count deferred-count)
    config-error                       (assoc :config_error config-error)
    (and found? (not config-error))    (assoc :parse_errors (mapv (fn [{:keys [path message]}]
                                                                    {:path    (fs/unixify path)
                                                                     :message message})
                                                                  parse-errors))))

(defn- jsonify-recently-closed
  "Project a recently-closed entry (already in `{:id :title :closed
   :summary}` shape) into the snake_case JSON form. Drops `:summary`
   when absent so the JSON shape stays compact."
  [{:keys [id title closed summary]}]
  (cond-> {:id (or id "") :title (or title "")}
    closed                        (assoc :closed closed)
    (and summary
         (not (str/blank? summary))) (assoc :summary summary)))

(defn prime-json
  "Render the actionable subset of prime data wrapped in the v0.3 success
   envelope. Inside `:data`, keys are snake_case: `project`,
   `in_progress`, `ready_to_close`, `ready`, `ready_truncated`,
   `ready_remaining`, `recently_closed`, `skill_installed`,
   `skill_dir` (the directory whose `SKILL.md` was found, or null),
   `skill_stale` and `skill_version` (that `SKILL.md`'s stamp, or null).
   The preamble and command
   cheatsheet are omitted — JSON consumers are tools that know the
   schema by definition. `ready_to_close` shares the per-ticket shape
   used by `in_progress` and `ready`; raw `:acceptance` is intentionally
   omitted from the prime projection (callers needing it use
   `ls --json` or `show --json`)."
  [{:keys [project in-progress ready-to-close ready ready-truncated? ready-remaining
           recently-closed skill-installed? skill-dir skill-stale? skill-version]}]
  (envelope-str
   {:project          (jsonify-prime-project project)
    :in_progress      (mapv jsonify-prime-ticket in-progress)
    :ready_to_close   (mapv jsonify-prime-ticket (or ready-to-close []))
    :ready            (mapv jsonify-prime-ticket ready)
    :ready_truncated  (boolean ready-truncated?)
    :ready_remaining  (or ready-remaining 0)
    :recently_closed  (mapv jsonify-recently-closed (or recently-closed []))
    :skill_installed  (boolean skill-installed?)
    :skill_dir        skill-dir
    :skill_stale      (boolean skill-stale?)
    :skill_version    skill-version}))

(defn- info-scalar
  "Format a scalar value for `info-text`: nil → `(none)`, anything else →
   its `str` form. Boolean values are not auto-mapped to yes/no — the
   caller renders `config_present` explicitly."
  [v]
  (if (nil? v) "(none)" (str v)))

(defn- info-list
  "Format a list value as a single comma-separated line preserving order.
   Empty/nil → `(none)`."
  [xs]
  (if (empty? xs) "(none)" (str/join ", " xs)))

(defn- info-yes-no [b] (if b "yes" "no"))

(defn- info-section
  "Render one section as `## <heading>\\n\\n<body>\\n` where `body` is the
   already-joined `Label: value` lines."
  [heading body]
  (str "## " heading "\n\n" body "\n"))

(defn info-text
  "Render the `knot info` payload as plain text (no ANSI). Five fixed
   sections; each value renders on its own `Label: value` line. Unset
   scalars render as `(none)`; `config_present` as `yes`/`no`; lists as
   one-line comma-separated values preserving order."
  [{:keys [project paths defaults allowed_values counts]}]
  (let [{:keys [knot_version name prefix config_present]} project
        {:keys [cwd project_root config_path tickets_dir
                tickets_path archive_path docs_path skill_dir skill_path]} paths
        {:keys [default_assignee effective_create_assignee
                default_type default_priority default_mode
                default_doc_type]} defaults
        {:keys [statuses active_status terminal_statuses deferred_status types
                modes afk_mode priority_range doc_types required_docs]} allowed_values
        {:keys [live_count archive_count total_count doc_count]} counts
        project-block  (str/join "\n"
                                 [(str "Knot version: "   (info-scalar knot_version))
                                  (str "Name: "           (info-scalar name))
                                  (str "Prefix: "         (info-scalar prefix))
                                  (str "Config present: " (info-yes-no config_present))])
        paths-block    (str/join "\n"
                                 [(str "CWD: "           (info-scalar cwd))
                                  (str "Project root: "  (info-scalar project_root))
                                  (str "Config path: "   (info-scalar config_path))
                                  (str "Tickets dir: "   (info-scalar tickets_dir))
                                  (str "Tickets path: "  (info-scalar tickets_path))
                                  (str "Archive path: "  (info-scalar archive_path))
                                  (str "Docs path: "     (info-scalar docs_path))
                                  (str "Skill dir: "     (info-scalar skill_dir))
                                  (str "Skill path: "    (info-scalar skill_path))])
        defaults-block (str/join "\n"
                                 [(str "Default assignee: "          (info-scalar default_assignee))
                                  (str "Effective create assignee: " (info-scalar effective_create_assignee))
                                  (str "Default type: "              (info-scalar default_type))
                                  (str "Default priority: "          (info-scalar default_priority))
                                  (str "Default mode: "              (info-scalar default_mode))
                                  (str "Default doc type: "          (info-scalar default_doc_type))])
        allowed-block  (str/join "\n"
                                 [(str "Statuses: "          (info-list statuses))
                                  (str "Active status: "     (info-scalar active_status))
                                  (str "Terminal statuses: " (info-list terminal_statuses))
                                  (str "Deferred status: "   (or deferred_status "off"))
                                  (str "Types: "             (info-list types))
                                  (str "Modes: "             (info-list modes))
                                  (str "Doc types: "         (info-list doc_types))
                                  (str "Required docs: "     (if (seq required_docs)
                                                               (str/join "; "
                                                                         (for [[status types] (sort-by key required_docs)]
                                                                           (str (clojure.core/name status) ": "
                                                                                (str/join ", " types))))
                                                               "(none)"))
                                  (str "Afk mode: "          (info-scalar afk_mode))
                                  (str "Priority range: "    (:min priority_range) "-" (:max priority_range))])
        counts-block   (str/join "\n"
                                 [(str "Live count: "    (info-scalar live_count))
                                  (str "Archive count: " (info-scalar archive_count))
                                  (str "Total count: "   (info-scalar total_count))
                                  (str "Doc count: "     (info-scalar doc_count))])]
    (str (info-section "Project"        project-block) "\n"
         (info-section "Paths"          paths-block) "\n"
         (info-section "Defaults"       defaults-block) "\n"
         (info-section "Allowed Values" allowed-block) "\n"
         (info-section "Counts"         counts-block))))

(defn skill-install-text
  "Render a `skill install` result as the target directory followed by one
   indented line per written file."
  [{:keys [dir files]}]
  (str/join "\n" (cons (str "Installed the knot skill to " dir)
                       (map #(str "  " %) files))))

(defn skill-install-json
  "Wrap a `skill install` result — `{dir, files}` — in the success envelope."
  [data]
  (envelope-str data))

(defn info-json
  "Wrap the `knot info` payload in the v0.3 success envelope with the
   data map nested per section."
  [data]
  (envelope-str data))
