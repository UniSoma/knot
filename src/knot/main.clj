(ns knot.main
  "Entry point. Routes via babashka.cli/parse-args, sets exit codes.
   stdout = data; stderr = warnings/errors."
  (:require [babashka.cli :as bcli]
            [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [knot.cli :as cli]
            [knot.config :as config]
            [knot.doc :as doc]
            [knot.help :as help]
            [knot.output :as output]
            [knot.store :as store]
            [knot.ticket :as ticket]
            [knot.version :as version]))

(defn- spec
  "Look up a registry entry by id and derive its babashka.cli :spec map.
   This is the single bridge between the help registry (source of truth
   for flags) and the parser."
  [cmd-key]
  (help/derive-spec (get help/registry cmd-key)))

(defn- discover-ctx
  "Build a command context: walk up from cwd to find the project root, load
   `.knot.edn` (when present), and derive the prefix from config (when set)
   or from the project directory name. Falls back to cwd + defaults when no
   project marker is found anywhere up the tree. `:project-found?` records
   whether the walk-up actually hit a marker so commands like `prime` can
   render a fallback preamble without conditional fall-throughs."
  []
  (let [;; Canonicalize cwd so the fallback agrees with config/discover's
        ;; walk-up (which canonicalizes start-dir via fs/canonicalize). On
        ;; Windows this resolves 8.3 short names (e.g. RUNNER~1) to long
        ;; names (runneradmin), so paths emitted by `knot create` (no marker
        ;; yet → fallback) match those emitted by later commands (marker
        ;; found → canonical).
        cwd       (str (fs/canonicalize (fs/cwd)))
        discovered (config/discover cwd)
        root      (or (:project-root discovered) cwd)
        cfg       (or (:config discovered) (config/defaults))
        prefix    (or (:prefix cfg)
                      (ticket/derive-prefix (str (fs/file-name root))))]
    (merge cfg
           {:project-root   root
            :prefix         prefix
            :project-found? (some? discovered)})))

(defn- die
  "Print `msg` to stderr and exit 1."
  [msg]
  (binding [*out* *err*] (println msg))
  (System/exit 1))

(defn- dash-leading-value-mishap?
  "Detect babashka.cli's signature for a dash-leading value-position
   token. The parser (cli.cljc:344-367) treats any argv element starting
   with `-` as a flag name — including the post-`=` portion of
   `--flag=value` — so a value like `- text` makes the legitimate flag
   collapse to implicit `true` and the dash-leading token gets reparsed
   as short-option chars. Defensive fallback only: kno-01kr0129m0y9
   pre-extracts every registered value-bearing string flag, so this
   signature should not fire on the documented commands; left in place
   for edge cases (e.g. a missing-value tail token at end-of-argv).
   The smoking-gun ex-data signal: a flag listed in `:spec` (so it is
   a real value-bearing flag, not `:coerce :boolean`) appears in `:opts`
   with a `true` / `[true]` value. See kno-01kqxd0amhnb."
  [data]
  (and (= :org.babashka/cli (:type data))
       (= :restrict (:cause data))
       (let [spec (:spec data)
             opts (:opts data)]
         (boolean
          (some (fn [[k v]]
                  (let [s (get spec k)]
                    (and s
                         (not= :boolean (:coerce s))
                         (or (true? v) (= [true] v)))))
                opts)))))

(defn- missing-value-coerce-mishap?
  "Detect babashka.cli's signature for a value-bearing flag whose value
   position is occupied by another flag-shaped token (or end-of-argv),
   so the parser binds the flag to implicit boolean `true` and coerce
   then fails. bb-cli reports this with `:cause :coerce` and embeds the
   string `(implicit) ` in `:msg` — that marker distinguishes the
   missing-value case from a legit-but-unparseable value (which bb-cli
   formats as `input \"...\"`). Unlike the dash-leading case, bb-cli
   already names the failing flag in `:option`, so the catch can name
   it back to the user directly. See kno-01kqys6tvsdr."
  [data]
  (and (= :org.babashka/cli (:type data))
       (= :coerce (:cause data))
       (string? (:msg data))
       (str/includes? (:msg data) "(implicit) ")))

;; Body-section flags (`--description / --design / --acceptance`, plus the
;; `-d` alias) are pre-extracted from argv by `extract-body-flags` before
;; delegating to `babashka.cli`. They live in `knot.help/registry` with
;; `:body? true`, which causes `derive-spec` to skip them — so they never
;; appear in the parser spec, only in help output. The reason for the
;; pre-extraction: bb-cli splits a value on whitespace before binding, so
;; a value like `"- [ ] item"` makes it interpret `-`/`[`/`]`/`item` as
;; flags and either crashes coercion (`--priority`) or writes garbage
;; into other spec entries.

(def ^:private create-body-flags
  "Body-section flag tokens for `knot create` (long form, `=` form
   prefix, and short alias) mapped to the opts key that `cli/create-cmd`
   expects. `--body` is intentionally absent — that is `knot update`'s
   whole-body-replace flag and would silently swallow the value here.
   `--acceptance` is intentionally absent — under the v0.3 schema it
   is a structured frontmatter list, parsed as a repeatable string by
   babashka.cli."
  {"--description" :description
   "-d"            :description
   "--design"      :design})

(def ^:private update-body-flags
  "Body flags for `knot update`: the create set plus `--body` for
   whole-body replace."
  (assoc create-body-flags "--body" :body))

(def ^:private body-flag->key
  "Union of every command's body-extraction flags. Used by
   `help-requested?` so a literal `--help` inside any command's body
   string never triggers help (the per-command body-extract maps are
   too narrow for that — help detection is command-agnostic)."
  update-body-flags)

(defn- extract-body-flags
  "Walk argv and pull body-section flag tokens (long form, `=` form
   prefix, and short aliases — see `create-body-flags` /
   `update-body-flags`) out before babashka.cli sees them. Supports
   both the `--flag value` and `--flag=value` shapes; values are
   consumed verbatim so dash-prefixed bodies like `\"- [ ] item\"`
   survive intact. `flag-map` scopes which flags get extracted — pass
   `create-body-flags` from `create-handler`, `update-body-flags` from
   `update-handler`, `body-flag->key` from `help-requested?` (the
   union, since help detection is command-agnostic). A body flag followed
   by nothing, or by one of `tokens`, is refused. Returns
   `{:body-opts {kw value} :argv [...]}` where `:argv` is argv with
   the consumed tokens removed."
  [argv flag-map tokens]
  (loop [in argv, out [], opts {}]
    (if (empty? in)
      {:body-opts opts :argv out}
      (let [[head & tail] in
            eq-idx        (when (and (string? head) (str/starts-with? head "--"))
                            (str/index-of head "="))
            eq-flag       (when eq-idx (subs head 0 eq-idx))]
        (cond
          (and eq-flag (contains? flag-map eq-flag))
          (recur tail out
                 (assoc opts (flag-map eq-flag) (subs head (inc eq-idx))))

          (and (contains? flag-map head) (seq tail) (not (tokens (first tail))))
          (recur (rest tail) out
                 (assoc opts (flag-map head) (first tail)))

          (contains? flag-map head)
          (throw (ex-info (str head " needs a value")
                          {:kind :invalid-argument :field (flag-map head)}))

          :else
          (recur tail (conj out head) opts))))))

(def ^:private excluded-value-coerce
  "Flag :coerce shapes that extract-value-flags must skip. Boolean and
   long flags don't take dash-leading values; the long shapes are
   already safe under babashka.cli."
  #{:boolean :long [:long]})

(defn- value-flag-map
  "Derive the per-command value-flag extraction map from a registry entry.
   Selects every flag where `:coerce` is not boolean/long and `:body?`
   is not true. For each selected flag, emit `\"--<name>\" -> {:key
   <name-kw> :repeat? <true if :coerce []>}` and (when `:alias` is set)
   the short-form `\"-<alias>\" -> ...`. Aliases derive from `:alias`
   so newly added aliased string flags get picked up automatically.
   `:repeat?` tells `extract-value-flags` to accumulate into a vector
   (matching babashka.cli's `:coerce []` semantics) vs. last-wins
   replace."
  [{:keys [flags]}]
  (reduce
   (fn [acc {flag-name :name :keys [alias coerce body?]}]
     (if (or body? (contains? excluded-value-coerce coerce))
       acc
       (let [entry      {:key flag-name :repeat? (= coerce [])}
             long-form  (str "--" (name flag-name))
             short-form (when alias (str "-" (name alias)))]
         (cond-> (assoc acc long-form entry)
           short-form (assoc short-form entry)))))
   {}
   flags))

(defn- flag-tokens
  "Every flag token `entry` accepts, value or boolean, plus the global help flags."
  [{:keys [flags]}]
  (into #{"--help" "-h"}
        (mapcat (fn [{flag-name :name :keys [alias]}]
                  (cond-> [(str "--" (name flag-name))]
                    alias (conj (str "-" (name alias))))))
        flags))

(defn- extract-value-flags
  "Walk argv and pull value-bearing string flag tokens out before
   babashka.cli sees them, so dash-leading values like `\"- text\"` or
   `\"--foo\"` land verbatim instead of being reparsed as flag tokens
   (babashka.cli cli.cljc:344-367 treats any dash-leading argv token
   as a flag name, including after `=`). Same loop shape as
   `extract-body-flags`: handles both `--flag value` and `--flag=value`.
   For `:coerce []` flags (`:repeat? true` in `flag-map`), accumulates
   into a vector; otherwise last-wins (matching babashka.cli semantics).
   A value flag followed by nothing, or by another of this command's flags,
   is refused rather than bound to `true` or to that flag's name. Returns
   `{:value-opts {kw value-or-vec} :argv [...]}` where `:argv` is argv
   with the consumed tokens removed. See kno-01kr0129m0y9."
  [argv entry]
  (let [flag-map (value-flag-map entry)
        tokens   (flag-tokens entry)
        add (fn [opts {:keys [key repeat?]} v]
              (if repeat?
                (update opts key (fnil conj []) v)
                (assoc opts key v)))]
    (loop [in argv, out [], opts {}]
      (if (empty? in)
        {:value-opts opts :argv out}
        (let [[head & tail] in
              eq-idx        (when (and (string? head) (str/starts-with? head "--"))
                              (str/index-of head "="))
              eq-flag       (when eq-idx (subs head 0 eq-idx))]
          (cond
            (and eq-flag (contains? flag-map eq-flag))
            (recur tail out
                   (add opts (flag-map eq-flag) (subs head (inc eq-idx))))

            (and (contains? flag-map head) (seq tail) (not (tokens (first tail))))
            (recur (rest tail) out
                   (add opts (flag-map head) (first tail)))

            (contains? flag-map head)
            (throw (ex-info (str head " needs a value")
                            {:kind :invalid-argument :field (:key (flag-map head))}))

            :else
            (recur tail (conj out head) opts)))))))

(defn- split-tags
  "Split a `--tags` value on commas, trimming whitespace and dropping empties."
  [s]
  (when (string? s)
    (->> (str/split s #",")
         (map str/trim)
         (remove str/blank?)
         vec)))

(defn- normalize-delta-values
  "Normalize a vector of repeated flag values — the AC deltas and the
   external-ref deltas, which share a shape: trim surrounding whitespace
   and reject blanks. Unlike tag deltas, comma characters are allowed
   (AC titles legitimately contain commas, and neither flag has a
   comma-list replace form to round-trip against). Throws
   `ex-info` so `update-handler`'s catch surfaces the error as `die`
   (stderr + exit 1) or `{ok:false, error:{code:\"invalid_argument\", …}}`
   under `--json`."
  [flag-key vs]
  (vec
   (for [v vs
         :let [trimmed (str/trim v)]]
     (if (str/blank? trimmed)
       (throw (ex-info (str "--" (name flag-key) " value must not be blank")
                       {:offending flag-key}))
       trimmed))))

(defn- normalize-tag-delta-values
  "Normalize a vector of values from `--add-tag` / `--remove-tag`: trim
   surrounding whitespace, reject blanks, reject comma-bearing values.
   Throws `ex-info` with the offending flag named so `update-handler`'s
   existing catch surfaces the error as `die` (stderr + exit 1) or
   `{ok:false, error:{code:\"invalid_argument\", …}}` under `--json`.
   The comma-rejection preserves the round-trip invariant that every
   tag value can be expressed via `--tags <comma-list>`."
  [flag-key vs]
  (vec
   (for [v vs
         :let [trimmed (str/trim v)]]
     (cond
       (str/blank? trimmed)
       (throw (ex-info (str "--" (name flag-key) " value must not be blank")
                       {:offending flag-key}))

       (str/includes? trimmed ",")
       (throw (ex-info (str "--" (name flag-key) " value must not contain "
                            "',' (use a repeated --" (name flag-key)
                            " flag instead): " (pr-str v))
                       {:offending flag-key :value v}))

       :else trimmed))))

(defn- println-out
  "Print a string to stdout. Adds a trailing newline only when `s` does
   not already end in one — keeps `>/dev/null` clean and ensures the
   terminal moves to a fresh line for interactive use."
  [s]
  (if (str/ends-with? s "\n")
    (print s)
    (print (str s "\n")))
  (flush))

(defn- no-ticket-msg
  "`no ticket matching <id>`, with a pointer at the document command when `id`
   is document-shaped. Shared by every ticket command that takes an id."
  [id]
  (str "no ticket matching " id (doc/wrong-corpus-hint id)))

(defn- emit-not-found-envelope!
  "Print a v0.3 not_found error envelope to stdout and exit 1."
  [id]
  (println-out (output/error-envelope-str
                {:code    "not_found"
                 :message (no-ticket-msg id)}))
  (System/exit 1))

(defn- emit-ambiguous-envelope!
  "Print a v0.3 ambiguous_id error envelope to stdout and exit 1.
   `data` is the `ex-data` map carrying `:input` and `:candidates`.
   `:candidates` is already a vector by construction in `knot.store/ambiguous!`."
  [^Exception e data]
  (println-out (output/error-envelope-str
                {:code       "ambiguous_id"
                 :message    (.getMessage e)
                 :candidates (:candidates data)}))
  (System/exit 1))

(defn- emit-error-envelope!
  "Print a v0.3 error envelope to stdout and exit 1. `error` is the map
   passed straight to `output/error-envelope-str` (must include `:code`
   and `:message`; extra keys pass through unchanged)."
  [error]
  (println-out (output/error-envelope-str error))
  (System/exit 1))

(defn- die-missing-arg
  "Refuse a missing required positional: an `invalid_argument` envelope
   under `--json`, else `knot <cmd-name>: <msg>` on stderr. Exits 1."
  [cmd-name json? msg]
  (if json?
    (emit-error-envelope! {:code "invalid_argument" :message msg})
    (die (str "knot " cmd-name ": " msg))))

(defn- emit-json-failure!
  "Route a command failure to its `--json` error envelope (every branch
   exits 1): the ambiguous_id and not_found envelopes for those two
   ex-data kinds, `invalid_argument` for anything else. Callers guard on
   `--json` and keep their own plain-text policy for the other path."
  [^Exception e data]
  (cond
    (= :ambiguous (:kind data)) (emit-ambiguous-envelope! e data)
    (= :not-found (:kind data)) (emit-error-envelope! {:code    "not_found"
                                                       :message (.getMessage e)})
    :else                       (emit-error-envelope! {:code    "invalid_argument"
                                                       :message (.getMessage e)})))

(defn- emit-gate-failure!
  "Emit a gate refusal in both output modes and exit 1. Under `--json`,
   the v0.3 error envelope for `code` carrying `extra`'s fields; otherwise
   the gate's plain-text stderr form — a `knot <cmd-name>: <msg>` header,
   one indented line per offending item, and the footer telling the caller
   how to get past the gate. One `case` on `code` yields all three; `extra`
   holds the code-specific fields already shaped for JSON and the stderr
   branch reads them back, so the two modes can never drift apart. `:gate`
   (`:start` or `:close`, `open_children` only) picks the footer and never
   reaches the envelope."
  [cmd-name json? code msg extra]
  (if json?
    (emit-error-envelope! (merge {:code code :message msg} (dissoc extra :gate)))
    (binding [*out* *err*]
      (let [[suffix items footer]
            (case code
              "acceptance_incomplete"
              [nil (map :title (:open_acceptance extra))
               (str "use 'knot update <id> --ac \"<title>\" --done' for each one, "
                    "or --force --summary \"<reason>\" to override.")]
              "already_assigned" ["; nothing was written." nil nil]
              "missing_required_docs"
              [nil (:missing_doc_types extra)
               (str "attach each one with `knot document add <id> --type <type>`, "
                    "or pass --force to proceed without them.")]
              "open_children"
              [nil (:open_children extra)
               (case (:gate extra)
                 :close (str "close each child first, or pass --force --summary "
                             "\"<reason>\" to ship the umbrella as-is.")
                 :start (str "close each child first, or pass --force "
                             "to start the umbrella anyway."))]
              ;; rows arrive JSON-stringified; `name` passes a string through
              "has_incoming_refs"
              [nil (concat (map (fn [{:keys [id field]}] (str id " " (name field)))
                                (:referrers extra))
                           (map (fn [doc-id] (str doc-id " document")) (:documents extra)))
               (str "drop each reference first "
                    "(`knot undep`, `knot unlink`, "
                    "or `knot update <id> --parent \"\"`), "
                    "remove each document (`knot document delete`), "
                    "and re-run — or pass --cascade.")])]
        (println (str "knot " cmd-name ": " msg suffix))
        (doseq [item items]
          (println (str "  - " item)))
        (when footer (println footer)))
      (System/exit 1))))

(defn- extract-rel-order
  "Walk argv and return [[:dep input] [:link input] ...] in CLI occurrence
   order. Used by `create-handler` to honour AC9 (first failing strict
   relationship input wins, left-to-right) — `babashka.cli` parsing
   collects `:dep` and `:link` into separate vectors and loses the
   interleaving. Recognises both `--flag value` and `--flag=value` forms."
  [argv]
  (loop [a argv, acc []]
    (if (empty? a)
      acc
      (let [token (first a)]
        (cond
          (= "--dep" token)
          (recur (drop 2 a) (conj acc [:dep (second a)]))
          (str/starts-with? token "--dep=")
          (recur (rest a) (conj acc [:dep (subs token (count "--dep="))]))
          (= "--link" token)
          (recur (drop 2 a) (conj acc [:link (second a)]))
          (str/starts-with? token "--link=")
          (recur (rest a) (conj acc [:link (subs token (count "--link="))]))
          :else
          (recur (rest a) acc))))))

(defn- create-handler [argv]
  (let [{:keys [body-opts argv]}   (extract-body-flags
                                    argv create-body-flags
                                    (flag-tokens (get help/registry :create)))
        rel-order                  (extract-rel-order argv)
        {:keys [value-opts argv]}  (extract-value-flags
                                    argv
                                    (get help/registry :create))
        {:keys [opts args]}        (bcli/parse-args argv (spec :create))
        title (first args)
        json? (boolean (:json opts))]
    (when (or (nil? title) (str/blank? title))
      (die-missing-arg "create" json? "a title is required"))
    (let [opts (-> opts
                   (merge body-opts)
                   (merge value-opts)
                   (assoc :title title)
                   (assoc :json? json?)
                   (assoc :rel-order rel-order))
          opts (cond-> opts
                 (:tags opts) (update :tags split-tags))]
      (try
        (let [out (cli/create-cmd (discover-ctx) opts)]
          (println-out (str out)))
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (cond
              (and json? (= :ambiguous (:kind data)))
              (emit-ambiguous-envelope! e data)

              (and json? (= :not-found (:kind data)))
              (emit-error-envelope! {:code "not_found" :message (.getMessage e)})

              json?
              (emit-error-envelope! {:code "invalid_argument" :message (.getMessage e)})

              :else (die (str "knot create: " (or (.getMessage e) (.toString e)))))))))))

(defn- ->set
  "Coerce an opt value to a non-empty set, or nil. babashka.cli with
   `:coerce []` always returns a vector even for a single occurrence; a
   bare string is also tolerated. A bare boolean (e.g. from
   `--acceptance-complete=false`) is wrapped in a singleton set. Empty
   inputs become nil so the cli primitive treats the dimension as
   unfiltered."
  [v]
  (cond
    (nil? v)         nil
    (boolean? v)     #{v}
    (string? v)      #{v}
    (sequential? v)  (when (seq v) (set v))
    :else            nil))

(defn- validate-priority-filter!
  "Reject `--priority` values outside the 0..4 enum at parse time. Unlike
   `--type` or `--status` (open enums in the config), priority is a closed
   integer range enforced across `config.clj`/`check.clj`; a silent
   zero-row result for `--priority 5` would just confuse the user."
  [opts]
  (when-let [vs (seq (:priority opts))]
    (when-let [bad (some #(when-not (<= 0 % 4) %) vs)]
      (die (str "knot: --priority must be 0..4; got " bad)))))

(defn- filter-opts-from-cli
  "Project the parsed CLI `opts` map onto the keyword-set shape that
   the listing commands expect for `query/filter-tickets`. Used by every
   listing handler (`ls`, `ready`, `closed`, `blocked`, and — modulo
   `:mode`, which `prime-cmd` keeps as a scalar — `prime`)."
  [opts]
  (reduce (fn [acc k]
            (if-let [s (->set (get opts k))]
              (assoc acc k s)
              acc))
          {}
          [:status :assignee :tag :type :mode :priority :acceptance-complete
           :parent]))

(defn- resolve-ids
  "Resolve every raw id string in `raws` to its canonical full id via the
   standard partial-id resolution (live+archive), returning the vector of
   resolved ids. The first value that does not resolve throws
   `store/resolve-id`'s ex-info — the caller owns the failure policy."
  [ctx raws]
  (mapv (fn [v]
          (get-in (store/resolve-id (:project-root ctx) (:tickets-dir ctx) v)
                  [:frontmatter :id]))
        raws))

(defn- resolve-id-list!
  "`resolve-ids` under the listing commands' exit policy: a value that
   does not resolve fails loudly — under `--json` it emits the same
   not_found / ambiguous_id error envelopes as `show` (exit 1); otherwise
   it dies on stderr (exit 1). Shared by the `--parent` and `--closure`
   list filters."
  [ctx raws json?]
  (try
    (resolve-ids ctx raws)
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (cond
          (and json? (= :ambiguous (:kind data)))
          (emit-ambiguous-envelope! e data)
          (and json? (= :not-found (:kind data)))
          (emit-not-found-envelope! (:input data))
          :else (die (str "knot: " (.getMessage e))))))))

(defn- resolve-parent-filter!
  "Resolve every `--parent` value in `opts` to its canonical full id,
   returning `opts` with `:parent` replaced by the vector of resolved ids.
   This filter's values resolve, so it happens in the handler before
   `filter-opts-from-cli` projection. No-op when no `--parent` was given."
  [ctx opts json?]
  (if-let [vs (seq (:parent opts))]
    (assoc opts :parent (resolve-id-list! ctx vs json?))
    opts))

(def ^:private closure-axes
  "The relationship axes `--closure` can walk; also the legal `--via` values."
  #{"parent" "deps" "links"})

(defn- resolve-closure-filter!
  "When `--closure` is present in `opts`, resolve its (comma-split,
   repeatable) seed ids to canonical full ids and parse `--via` into the
   axis-keyword set the closure walk uses (default: all three). Returns
   `opts` with `:closure` replaced by the resolved id vector and `:via`
   set to the axis-keyword set. Rejects an empty seed list at parse and
   dies on an unknown `--via` axis. No-op when `--closure` was not given."
  [ctx opts json?]
  (if (contains? opts :closure)
    (let [seeds    (mapcat split-tags (:closure opts))
          _        (when (empty? seeds)
                     (die "knot: --closure requires at least one id"))
          axes-raw (mapcat split-tags (:via opts))
          bad      (seq (remove closure-axes axes-raw))
          _        (when bad
                     (die (str "knot: --via must be any of parent,deps,links; got "
                               (str/join "," bad))))
          axes     (if (seq axes-raw)
                     (into #{} (map keyword) axes-raw)
                     #{:parent :deps :links})]
      (assoc opts
             :closure (resolve-id-list! ctx (vec seeds) json?)
             :via     axes))
    opts))

(defn- resolve-component-filter!
  "When `--component` is present, resolve its single (partial) seed id to
   its canonical full id, returning `opts` with `:component` replaced by
   the resolved id (mirrors `resolve-closure-filter!`'s id resolution, but
   single-seed). Rejects `--component` together with `--closure` — they
   compute over different graphs (ADR 0014), so their intersection answers
   nothing coherent — and rejects a blank seed at parse. An ordinal is not
   special-cased: a bare integer fails the normal partial-id resolution.
   No-op when `--component` was not given."
  [ctx opts json?]
  (if (contains? opts :component)
    (let [seed (:component opts)]
      (when (contains? opts :closure)
        (die "knot: --component and --closure cannot be combined"))
      (when (or (nil? seed) (str/blank? seed))
        (die "knot: --component requires an id"))
      (assoc opts :component (first (resolve-id-list! ctx [seed] json?))))
    opts))

(defn- show-handler [argv]
  (let [{:keys [opts args]} (bcli/parse-args argv (spec :show))
        id (first args)
        json? (boolean (:json opts))]
    (when (or (nil? id) (str/blank? id))
      (die-missing-arg "show" json? "an id is required"))
    (try
      (let [out (cli/show-cmd (discover-ctx) {:id id :json? json?})]
        (cond
          out   (println-out out)
          json? (emit-not-found-envelope! id)
          :else (die (str "knot show: " (no-ticket-msg id)))))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (if (and json? (= :ambiguous (:kind data)))
            (emit-ambiguous-envelope! e data)
            (throw e)))))))

(defn- init-handler [argv]
  (let [{:keys [value-opts argv]} (extract-value-flags
                                   argv
                                   (get help/registry :init))
        {:keys [opts]}            (bcli/parse-args argv (spec :init))
        opts                      (merge opts value-opts)
        ;; init runs in cwd by design — it's how you create a project root
        ctx  {:project-root (str (fs/cwd))}
        path (cli/init-cmd ctx opts)]
    (println-out path)))

(defn- transition-handler
  "Run a single-id status-mutation command (`status`/`start`/`close`/`reopen`)
   via `transition-fn`. `arg-count` is the number of positional args
   consumed (1 for start/close/reopen, 2 for status). `cmd-name` is
   used in error messages. The handler prints the new path on stdout
   (or a JSON envelope under `--json`). `--summary <text>` is threaded
   through; the cli layer rejects it on transitions to non-terminal
   statuses. `--force` bypasses the acceptance gate (requires a
   non-blank `--summary`). Under `--json`, not-found, ambiguous-id, and
   `acceptance_incomplete` failures and a missing positional route to the
   v0.3 error envelope; other arg-parsing errors stay on stderr."
  [cmd-name cmd-key arg-count transition-fn argv]
  (let [{:keys [value-opts argv]} (extract-value-flags
                                   argv
                                   (get help/registry cmd-key))
        {:keys [args opts]}       (bcli/parse-args argv (spec cmd-key))
        merged                    (merge opts value-opts)
        json?                     (boolean (:json opts))]
    (when (< (count args) arg-count)
      (die-missing-arg cmd-name json?
                       (case arg-count
                         1 "an id is required"
                         2 "an id and new status are required")))
    (let [id    (first args)
          base  (if (= arg-count 2)
                  {:id id :status (second args)}
                  {:id id})]
      (try
        ;; opts* is built inside the `try` so the blank-reject throw from
        ;; `normalize-delta-values` reaches the catch below and surfaces
        ;; as the `invalid_argument` envelope under `--json`, the same
        ;; way `update --add-external-ref ""` reports it.
        (let [opts* (cond-> (assoc base :json? json?)
                      (contains? merged :summary) (assoc :summary (:summary merged))
                      (contains? merged :assignee) (assoc :assignee (:assignee merged))
                      (contains? merged :external-ref)
                      (assoc :external-ref
                             (normalize-delta-values
                              :external-ref (:external-ref merged)))
                      (:if-unassigned opts)       (assoc :if-unassigned? true)
                      (:force opts)               (assoc :force? true))
              out   (transition-fn (discover-ctx) opts*)]
          (cond
            out   (println-out (str out))
            json? (emit-not-found-envelope! id)
            :else (die (str "knot " cmd-name ": " (no-ticket-msg id)))))
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (cond
              (and json? (= :ambiguous (:kind data)))
              (emit-ambiguous-envelope! e data)

              (:acceptance-incomplete data)
              (emit-gate-failure!
               cmd-name json? "acceptance_incomplete" (.getMessage e)
               {:open_acceptance (mapv (fn [t] {:title t}) (:open-titles data))})

              (:open-children data)
              (emit-gate-failure!
               cmd-name json? "open_children" (.getMessage e)
               {:open_children (vec (:open-child-ids data)) :gate (:gate data)})

              (:missing-required-docs data)
              (emit-gate-failure!
               cmd-name json? "missing_required_docs" (.getMessage e)
               {:missing_doc_types (vec (:missing-doc-types data))
                :target            (:target data)})

              (:already-assigned data)
              (emit-gate-failure!
               cmd-name json? "already_assigned" (.getMessage e)
               {:current_assignee (:current-assignee data)})

              json?
              (emit-error-envelope! {:code    "invalid_argument"
                                     :message (.getMessage e)})

              :else (throw e))))))))

(defn- deferral-handler
  "Run `knot defer` / `knot undefer` over one or more ids via `cmd-fn`.
   Prints each saved path on its own stdout line, or one JSON envelope
   under `--json`. `--summary` (declared on defer only) is passed through
   as the note text. A refusal writes nothing and exits 1: a
   required-documents refusal as its gate failure; anything else as the
   not_found, ambiguous_id or invalid_argument envelope under `--json`,
   else as a `knot <cmd>: <msg>` line on stderr."
  [cmd-name cmd-key cmd-fn argv]
  (let [{:keys [value-opts argv]} (extract-value-flags
                                   argv
                                   (get help/registry cmd-key))
        {:keys [args opts]}       (bcli/parse-args argv (spec cmd-key))
        merged                    (merge opts value-opts)
        json?                     (boolean (:json opts))]
    (when (empty? args)
      (die-missing-arg cmd-name json? "one or more ticket ids are required"))
    (try
      (let [out (cmd-fn (discover-ctx)
                        (cond-> {:ids (vec args) :json? json?}
                          (contains? merged :summary)
                          (assoc :summary (:summary merged))))]
        (if json?
          (println-out (str out))
          (doseq [path out]
            (println-out (str path)))))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (cond
            (:missing-required-docs data)
            (emit-gate-failure!
             cmd-name json? "missing_required_docs" (.getMessage e)
             {:missing_doc_types (vec (:missing-doc-types data))
              :target            (:target data)})

            json? (emit-json-failure! e data)

            :else (die (str "knot " cmd-name ": " (.getMessage e)))))))))

(defn- edge-handler
  "Run `dep` or `undep`: `knot <cmd> <from> <to>`. On cycle rejection
   (only possible for `dep`), prints the offending path to stderr and
   exits 1 — or emits a `cycle` error envelope under `--json`."
  [cmd-name cmd-key edge-fn argv]
  (let [{:keys [args opts]} (bcli/parse-args argv (spec cmd-key))
        json?               (boolean (:json opts))]
    (when (< (count args) 2)
      (die-missing-arg cmd-name json? "<from> and <to> ids are required"))
    (let [[from to] args]
      (try
        (let [out (edge-fn (discover-ctx) {:from from :to to :json? json?})]
          (cond
            out   (println-out (str out))
            json? (emit-not-found-envelope! from)
            :else (die (str "knot " cmd-name ": " (no-ticket-msg from)))))
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (cond
              (and json? (= :ambiguous (:kind data)))
              (emit-ambiguous-envelope! e data)

              (and json? (:cycle data))
              (emit-error-envelope! {:code    "cycle"
                                     :message (.getMessage e)
                                     :cycle   (:cycle data)})

              (:cycle data)
              (die (str "knot " cmd-name ": " (.getMessage e)))

              :else (throw e))))))))

(defn- dep-tree-handler [argv]
  (let [{:keys [opts args]} (bcli/parse-args argv (spec :dep/tree))
        id    (first args)
        json? (boolean (:json opts))]
    (when (or (nil? id) (str/blank? id))
      (die-missing-arg "dep tree" json? "an id is required"))
    (try
      (let [out (cli/dep-tree-cmd (discover-ctx)
                                  {:id    id
                                   :json? json?
                                   :full? (boolean (:full opts))})]
        (println-out out))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (if (and json? (= :ambiguous (:kind data)))
            (emit-ambiguous-envelope! e data)
            (throw e)))))))

(defn- dep-handler
  "Route `knot dep ...`. `dep tree <id>` is nested; otherwise it's the
   edge form `dep <from> <to>`."
  [argv]
  (case (first argv)
    "tree" (dep-tree-handler (rest argv))
    (edge-handler "dep" :dep cli/dep-cmd argv)))

(defn- list-handler
  "Run a non-mutating list command that shares the `ls`-like output
   shape: `--json`, `--no-color`, `--limit`, and the unified six-flag
   filter set (`--status --assignee --tag --type --mode`). `cmd-key`
   selects the per-command `spec` from the help registry — every
   listing spec carries the full filter set, so the difference is
   purely the view source `cli/view-cmd` starts from. Filters that
   survive parsing apply BEFORE `--limit` truncation."
  [cmd-key argv]
  (let [{:keys [value-opts argv]} (extract-value-flags
                                   argv
                                   (get help/registry cmd-key))
        {:keys [opts]}            (bcli/parse-args argv (spec cmd-key))
        opts                      (merge opts value-opts)
        _        (validate-priority-filter! opts)
        json?    (boolean (:json opts))
        ctx      (discover-ctx)
        opts     (resolve-parent-filter! ctx opts json?)
        opts     (resolve-closure-filter! ctx opts json?)
        opts     (resolve-component-filter! ctx opts json?)
        tty?     (output/tty?)
        color?   (output/color-enabled?
                  {:tty?         tty?
                   :no-color?    (boolean (:no-color opts))
                   :no-color-env (System/getenv "NO_COLOR")})
        cmd-opts (cond-> (merge (filter-opts-from-cli opts)
                                {:json?  json?
                                 :tty?   tty?
                                 :color? color?})
                   (:limit opts)     (assoc :limit (:limit opts))
                   (:closure opts)   (assoc :closure (:closure opts) :via (:via opts))
                   (:component opts) (assoc :component (:component opts))
                   tty?              (assoc :width (output/terminal-width)))
        out      (cli/view-cmd cmd-key ctx cmd-opts)]
    (println-out out)))

(defn- link-handler
  "Run `knot link <a> <b> [<c> ...]`: requires at least two ids; writes
   symmetric `:links` across every pair. Prints each saved path on its
   own stdout line, or a single JSON envelope under `--json`. Note the
   intentional asymmetry: the non-json path keeps the existing stderr
   `die` message for ambiguous/not-found, while `--json` upgrades those
   to the structured error envelope on stdout."
  [argv]
  (let [{:keys [args opts]} (bcli/parse-args argv (spec :link))
        json?               (boolean (:json opts))]
    (when (< (count args) 2)
      (die-missing-arg "link" json? "two or more ticket ids are required"))
    (try
      (let [out (cli/link-cmd (discover-ctx) {:ids (vec args) :json? json?})]
        (if json?
          (println-out (str out))
          (doseq [path out]
            (println-out (str path)))))
      (catch clojure.lang.ExceptionInfo e
        (when json? (emit-json-failure! e (ex-data e))) ; each branch exits 1
        (die (str "knot link: " (or (.getMessage e) (.toString e)))))
      (catch Exception e
        (die (str "knot link: " (or (.getMessage e) (.toString e))))))))

(defn- unlink-handler
  "Run `knot unlink <from> <to>`: removes the symmetric link between the
   two ids. Prints each saved path on its own stdout line, or a single
   JSON envelope under `--json`. Same asymmetry as `link-handler`:
   `--json` upgrades ambiguous/not-found to structured envelopes; the
   non-json path keeps the existing stderr `die` message."
  [argv]
  (let [{:keys [args opts]} (bcli/parse-args argv (spec :unlink))
        json?               (boolean (:json opts))]
    (when (< (count args) 2)
      (die-missing-arg "unlink" json? "<from> and <to> ids are required"))
    (try
      (let [out (cli/unlink-cmd (discover-ctx)
                                {:from (first args) :to (second args)
                                 :json? json?})]
        (if json?
          (println-out (str out))
          (doseq [path out]
            (println-out (str path)))))
      (catch clojure.lang.ExceptionInfo e
        (when json? (emit-json-failure! e (ex-data e))) ; each branch exits 1
        (die (str "knot unlink: " (or (.getMessage e) (.toString e)))))
      (catch Exception e
        (die (str "knot unlink: " (or (.getMessage e) (.toString e))))))))

(defn- emit-cleaned-audit!
  "Write one stderr line per cleaned referrer in the same alphabetical
   order they were processed: `knot delete: cleaned <id> (:f1, :f2)`.
   The `:`-prefixed field names match the keyword vocabulary used in
   the refusal output and in ADR-0008."
  [cleaned]
  (binding [*out* *err*]
    (doseq [{:keys [id fields]} cleaned]
      (println (str "knot delete: cleaned " id
                    " ("
                    (str/join ", " (map (fn [f] (str ":" (name f))) fields))
                    ")")))))

(defn- delete-handler
  "Run `knot delete <id>` (`--cascade` opts into reference cleanup
   across live + archive). Without `--cascade`, refuses when any other
   ticket references the target via `:parent`/`:deps`/`:links` and
   enumerates each referrer + field on stderr (exit 1). With
   `--cascade`, rewrites every referrer first (drop `:deps`/`:links`
   entries, dissoc `:parent` when it pointed at the target) and emits
   one `knot delete: cleaned <id> (:field, ...)` line per referrer on
   stderr before unlinking the target. Stdout always carries the
   removed path on its own line; under `--json`, the v0.3 success
   envelope (or `has_incoming_refs` error envelope on refusal)."
  [argv]
  (let [{:keys [args opts]} (bcli/parse-args argv (spec :delete))
        id                  (first args)
        json?               (boolean (:json opts))
        cascade?            (boolean (:cascade opts))]
    (when (or (nil? id) (str/blank? id))
      (die-missing-arg "delete" json? "an id is required"))
    (try
      (let [out (cli/delete-cmd (discover-ctx)
                                {:id id :json? json? :cascade? cascade?})]
        (if json?
          (println-out (str out))
          (let [{:keys [path cleaned]} out]
            (when (seq cleaned) (emit-cleaned-audit! cleaned))
            (println-out (str path)))))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (cond
            (= :has-incoming-refs (:kind data))
            (emit-gate-failure!
             "delete" json? "has_incoming_refs" (.getMessage e)
             {:referrers (mapv (fn [r] (update r :field name)) (:referrers data))
              :documents (vec (:documents data))})

            (and json? (= :ambiguous (:kind data)))
            (emit-ambiguous-envelope! e data)

            (and json? (= :not-found (:kind data)))
            (emit-error-envelope! {:code "not_found" :message (.getMessage e)})

            (= :not-found (:kind data))
            (die (str "knot delete: " (.getMessage e)))

            :else (throw e)))))))

(def ^:private editor-header
  "# Lines starting with '#' outside a code fence will be ignored.\n")

(defn- strip-editor-comments
  "Remove lines beginning with `#` outside a fenced code block (per the
   editor header convention), joining what is left with `\\n` and no
   trailing newline."
  [s]
  (->> (ticket/remove-unfenced-lines #(str/starts-with? % "#") s)
       str/split-lines
       (str/join "\n")))

(defn- spawn-editor!
  "Run `editor` on `path` with inherited stdio, blocking until the editor
   exits. Throws when the editor process exits non-zero."
  [editor path]
  (let [{:keys [exit]} @(process/process [editor (str path)] {:inherit true})]
    (when-not (zero? exit)
      (throw (ex-info (str "editor exited with status " exit)
                      {:editor editor :exit exit})))))

(defn- edit-temp-file!
  "Write `initial` to a new temp `.md` file named with `prefix`, run the
   resolved editor on it and return the text it saved. The temp file is
   deleted whatever the editor's exit status."
  [prefix initial]
  (let [editor (cli/resolve-editor (System/getenv))
        tmp    (fs/create-temp-file {:prefix prefix :suffix ".md"})]
    (try
      (spit (str tmp) initial)
      (spawn-editor! editor (str tmp))
      (slurp (str tmp))
      (finally (fs/delete-if-exists tmp)))))

(defn- editor-fn-for-note
  "Return an editor-fn that opens a temp file pre-filled with the editor
   header and a context line, lets the user edit, then returns the file
   contents with comment lines stripped."
  []
  (fn [ctx-line]
    (strip-editor-comments
     (edit-temp-file! "knot-note-" (str editor-header "# " ctx-line "\n\n")))))

(def ^:private document-editor-header
  "# knot removes these two lines if left unchanged; everything below them is the document body.")

(defn- remove-header-lines
  "Return `s` without `lines` at its start and up to one blank line after
   them, when `s` starts with each line as written (`\\n` or `\\r\\n`
   endings); otherwise return `s` whole."
  [lines s]
  (str/replace-first
   s
   (re-pattern (str "\\A" (str/join "\\r?\\n" (map #(java.util.regex.Pattern/quote %) lines))
                    "(?:\\r?\\n|\\z)(?:\\r?\\n)?"))
   ""))

(defn- editor-fn-for-document
  "Return an editor-fn for a document body: it opens a temp file headed by
   two lines (a notice and the context line) and a blank line, and returns
   everything the user saved below them, or the whole file when the user
   edited a header line. A document body is opaque, so no other line is
   read as a comment."
  []
  (fn [ctx-line]
    (let [header [document-editor-header (str "# " ctx-line)]]
      (remove-header-lines
       header
       (edit-temp-file! "knot-doc-" (str (str/join "\n" header) "\n\n"))))))

(defn- editor-fn-for-edit
  "Return an editor-fn that opens an existing file in the resolved editor."
  []
  (fn [path]
    (let [editor (cli/resolve-editor (System/getenv))]
      (spawn-editor! editor path))))

(defn- add-note-handler
  "Handle `knot add-note <id> [text]`. Layered input: text arg wins;
   else stdin if not a TTY; else editor. With `--json`, emits a v0.3
   envelope for the post-mutation ticket on success or an error
   envelope (`not_found`, `ambiguous_id`) on resolver failure,
   `invalid_argument` when the note text carries a `#`/`##` heading
   outside a fenced code block or leaves a fence open."
  [argv]
  (let [{:keys [args opts]} (bcli/parse-args argv (spec :add-note))
        json? (boolean (:json opts))
        id    (first args)
        text  (when (>= (count args) 2)
                (str/join " " (rest args)))]
    (when (or (nil? id) (str/blank? id))
      (die-missing-arg "add-note" json? "an id is required"))
    ;; (System/console) returns nil when *either* stdin or stdout is
    ;; redirected. That handles the common shapes correctly (piped stdin
    ;; reads stdin; pure-interactive opens the editor). The unusual shape
    ;; `knot add-note id > out.txt` (stdout redirected, stdin still a
    ;; TTY) is treated as non-TTY and slurps stdin — typically empty,
    ;; which cleanly cancels. A precise stdin-isatty probe needs JNI or
    ;; a shell-out and is parked.
    (let [ctx  (discover-ctx)
          tty? (some? (System/console))]
      (try
        (let [out (cli/add-note-cmd
                   ctx
                   {:id              id
                    :text            text
                    :json?           json?
                    :stdin-tty?      tty?
                    :stdin-reader-fn (fn [] (slurp *in*))
                    :editor-fn       (editor-fn-for-note)})]
          (if out
            (println-out (str out))
            ;; nil from add-note-cmd is either "id missing" or "empty
            ;; content cancelled". Disambiguate by running the same
            ;; resolver. Partial ids must round-trip here too so an
            ;; empty-content cancel on `knot add-note 01abc` doesn't get
            ;; misread as a missing id.
            (if (try
                  (store/resolve-id (:project-root ctx) (:tickets-dir ctx) id)
                  true
                  (catch clojure.lang.ExceptionInfo e
                    (if (= :not-found (:kind (ex-data e)))
                      false
                      (throw e))))
              ;; resolver succeeds → empty content cancellation; exit 0
              ;; quietly (no JSON envelope — the contract documents this).
              (System/exit 0)
              (if json?
                (emit-not-found-envelope! id)
                (die (str "knot add-note: " (no-ticket-msg id)))))))
        (catch clojure.lang.ExceptionInfo e
          (let [data (ex-data e)]
            (cond
              (and json? (= :ambiguous (:kind data)))
              (emit-ambiguous-envelope! e data)

              (and json? (or (:offending-heading data) (:open-fence data)))
              (emit-error-envelope! {:code    "invalid_argument"
                                     :message (.getMessage e)})

              (or (:offending-heading data) (:open-fence data))
              (die (str "knot add-note: " (.getMessage e)))

              :else (throw e))))))))

(defn- update-handler
  "Handle `knot update <id> [flags...]`. Frontmatter flags route through
   the parser; body flags (`--description / --design / --body`) are
   pre-extracted before babashka.cli sees them so dash-prefixed values
   survive intact. The `--ac`/`--done`/`--undone` triple flips a single
   frontmatter `acceptance` entry. With `--json`, not-found and
   ambiguous-id failures route to the v0.3 error envelope on stdout;
   conflicting body flags emit `invalid_argument`. Tag splitting mirrors
   `create-handler` so the on-disk `:tags` field stays a YAML list."
  [argv]
  (let [{:keys [body-opts argv]}  (extract-body-flags
                                   argv update-body-flags
                                   (flag-tokens (get help/registry :update)))
        {:keys [value-opts argv]} (extract-value-flags
                                   argv
                                   (get help/registry :update))
        {:keys [opts args]}       (bcli/parse-args argv (spec :update))
        json? (boolean (:json opts))
        id    (first args)]
    (when (or (nil? id) (str/blank? id))
      (die-missing-arg "update" json? "an id is required"))
    (try
      (let [merged (-> opts
                       (merge body-opts)
                       (merge value-opts)
                       (dissoc :json :force)
                       (assoc :id id :json? json?))
            opts* (cond-> merged
                    (:force opts)
                    (assoc :force? true)

                    (contains? merged :if-unassigned)
                    (-> (dissoc :if-unassigned)
                        (assoc :if-unassigned? (boolean (:if-unassigned opts))))

                    (contains? merged :tags)
                    (assoc :tags (split-tags (:tags merged)))

                    ;; `--external-ref ""` from the CLI yields [""] from
                    ;; babashka.cli's `:coerce []`. (empty? [""]) is
                    ;; false, so the cli-layer dissoc-on-empty branch
                    ;; would never fire and the user would end up with a
                    ;; literal blank ref instead of a cleared field.
                    ;; Normalize blanks to drop them (mirrors split-tags).
                    (contains? merged :external-ref)
                    (assoc :external-ref
                           (vec (remove str/blank? (:external-ref merged))))

                    ;; Tag-delta normalization throws on blank or
                    ;; comma-bearing values; the throw must reach the
                    ;; ex-info catch below so `--json` callers get the
                    ;; `invalid_argument` envelope, hence the let lives
                    ;; inside the `try`.
                    (contains? merged :add-tag)
                    (assoc :add-tag (normalize-tag-delta-values
                                     :add-tag (:add-tag merged)))

                    (contains? merged :remove-tag)
                    (assoc :remove-tag (normalize-tag-delta-values
                                        :remove-tag (:remove-tag merged)))

                    ;; External-ref deltas: blank-reject only. Refs are
                    ;; repeated single values, never a comma-list, so
                    ;; there is no round-trip to protect as with tags.
                    (contains? merged :add-external-ref)
                    (assoc :add-external-ref
                           (normalize-delta-values
                            :add-external-ref (:add-external-ref merged)))

                    (contains? merged :remove-external-ref)
                    (assoc :remove-external-ref
                           (normalize-delta-values
                            :remove-external-ref (:remove-external-ref merged)))

                    ;; AC-delta normalization: blank-reject only (no
                    ;; comma-reject — AC titles can contain commas, and
                    ;; there is no comma-list replace flag to round-trip).
                    (contains? merged :ac)
                    (assoc :ac (normalize-delta-values :ac (:ac merged)))

                    (contains? merged :add-ac)
                    (assoc :add-ac (normalize-delta-values
                                    :add-ac (:add-ac merged)))

                    (contains? merged :remove-ac)
                    (assoc :remove-ac (normalize-delta-values
                                       :remove-ac (:remove-ac merged))))
            out   (cli/update-cmd (discover-ctx) opts*)]
        (cond
          out   (println-out (str out))
          json? (emit-not-found-envelope! id)
          :else (die (str "knot update: " (no-ticket-msg id)))))
      (catch clojure.lang.ExceptionInfo e
        (let [data (ex-data e)]
          (cond
            (and json? (= :ambiguous (:kind data)))
            (emit-ambiguous-envelope! e data)

            (:acceptance-incomplete data)
            (emit-gate-failure!
             "update" json? "acceptance_incomplete" (.getMessage e)
             {:open_acceptance (mapv (fn [t] {:title t}) (:open-titles data))})

            (:open-children data)
            (emit-gate-failure!
             "update" json? "open_children" (.getMessage e)
             {:open_children (vec (:open-child-ids data)) :gate (:gate data)})

            (:missing-required-docs data)
            (emit-gate-failure!
             "update" json? "missing_required_docs" (.getMessage e)
             {:missing_doc_types (vec (:missing-doc-types data))
              :target            (:target data)})

            (:already-assigned data)
            (emit-gate-failure!
             "update" json? "already_assigned" (.getMessage e)
             {:current_assignee (:current-assignee data)})

            json?
            (emit-error-envelope! {:code    "invalid_argument"
                                   :message (.getMessage e)})

            (= :ambiguous (:kind data)) (throw e)

            :else (die (str "knot update: " (.getMessage e)))))))))

(defn- migrate-ac-handler
  "Handle `knot migrate-ac`. One-shot v0.3 migration: lifts every
   ticket's body `## Acceptance Criteria` section into a frontmatter
   `:acceptance` list and strips the section. Idempotent — running it
   again on a migrated project is a no-op. A ticket left untouched
   because its body ends inside an open code fence is named on stderr, and
   the run exits 1 (`ok: false` beside `data` under `--json`). Hidden from `knot help`
   (not present in `command-order`); discoverable via `knot help
   migrate-ac` or release notes."
  [argv]
  (let [{:keys [opts]} (bcli/parse-args argv (spec :migrate-ac))
        json? (boolean (:json opts))
        {:keys [migrated unchanged total skipped]}
        (cli/migrate-ac-cmd (discover-ctx) {})]
    (if json?
      (println-out (output/envelope-str
                    (array-map :migrated  migrated
                               :unchanged unchanged
                               :total     total
                               :skipped   (mapv :id skipped))
                    {:ok? (empty? skipped)}))
      (println-out (str "Migrated " migrated " ticket"
                        (when-not (= 1 migrated) "s")
                        " (" unchanged " unchanged, " total " total).")))
    (doseq [{:keys [id fence]} skipped]
      (binding [*out* *err*]
        (println (str "knot migrate-ac: left " id " untouched: code fence opened at '"
                      fence "' is never closed, so stripping its '## Acceptance "
                      "Criteria' section could delete the sections after the fence; "
                      "close the fence with `knot update --body` or `knot edit`, "
                      "then re-run"))))
    (when (seq skipped) (System/exit 1))))

(defn- edit-handler
  "Handle `knot edit <id>`."
  [argv]
  (let [{:keys [args]} (bcli/parse-args argv (spec :edit))
        id (first args)]
    (when (or (nil? id) (str/blank? id))
      (die "knot edit: an id is required"))
    (let [path (cli/edit-cmd (discover-ctx)
                             {:id id :editor-fn (editor-fn-for-edit)})]
      (if path
        (println-out (str path))
        (die (str "knot edit: " (no-ticket-msg id)))))))

(defn- emit-check-result!
  "Apply a `cli/check-cmd` result map to stdout/stderr and exit with its
   `:exit` code. `:stdout`/`:stderr` may each be nil to skip that channel."
  [{:keys [exit stdout stderr]}]
  (when (some? stdout) (println-out stdout))
  (when (some? stderr)
    (binding [*out* *err*] (println stderr)))
  (System/exit exit))

(defn- check-cannot-scan!
  "Emit the cannot-scan exit-2 envelope (json) or stderr message and exit 2.
   Used when project discovery fails or `.knot.edn` is invalid."
  [json? code message]
  (if json?
    (do (println-out (output/error-envelope-str
                      {:code code :message message}))
        (System/exit 2))
    (do (binding [*out* *err*]
          (println (str "knot check: " message)))
        (System/exit 2))))

(defn- check-handler
  "Run `knot check`. Discovers the project (exit 2 on cannot-scan) and
   delegates to `cli/check-cmd`, which returns `{:exit :stdout :stderr}`.
   Argument-parse errors land on stderr with exit 2 (per the
   arg-parsing-stays-on-stderr policy from the JSON-envelope ticket)."
  [argv]
  (let [parsed (try
                 (let [{:keys [value-opts argv]} (extract-value-flags
                                                  argv
                                                  (get help/registry :check))]
                   (-> (bcli/parse-args argv (spec :check))
                       (update :opts merge value-opts)))
                 (catch Exception e e))]
    (if (instance? Exception parsed)
      (check-cannot-scan! false "invalid_argument" (.getMessage ^Exception parsed))
      (let [{:keys [opts args]} parsed
            json?      (boolean (:json opts))
            cwd        (str (fs/cwd))
            discovered (try (config/discover cwd)
                            (catch Exception e e))]
        (cond
          (instance? Exception discovered)
          (check-cannot-scan! json? "config_invalid"
                              (.getMessage ^Exception discovered))

          (nil? discovered)
          (check-cannot-scan! json? "no_project"
                              (str "no project found at or above " cwd))

          :else
          (let [project-root (:project-root discovered)
                cfg          (:config discovered)
                ctx          (merge cfg
                                    {:project-root   project-root
                                     :prefix         (or (:prefix cfg)
                                                         (ticket/derive-prefix
                                                          (str (fs/file-name project-root))))
                                     :project-found? true})]
            (emit-check-result!
             (cli/check-cmd ctx
                            {:json?    json?
                             :severity (:severity opts)
                             :code     (:code opts)
                             :ids      (vec args)}))))))))

(defn- info-emit-error!
  "Emit the cannot-discover error path for `knot info`. Plain stderr +
   exit 1 by default; with `--json`, a v0.3 error envelope on stdout
   (so JSON consumers can parse it) + exit 1. Reuses the `no_project`
   and `config_invalid` codes from `check`'s exit-2 contract — `info`
   stays on the ordinary 0/1 path because it's a runtime-facts
   command, not a health verdict."
  [json? code message]
  (if json?
    (do (println-out (output/error-envelope-str
                      {:code code :message message}))
        (System/exit 1))
    (do (binding [*out* *err*]
          (println (str "knot info: " message)))
        (System/exit 1))))

(defn- info-handler
  "Run `knot info`. Discovery is strict (no degrade): a missing project
   or invalid `.knot.edn` exits 1 with `no_project` / `config_invalid`
   error envelopes (under `--json`) or stderr (plain). On success, builds
   the same kind of ctx `discover-ctx` produces but adds `:cwd` and
   `:config-present?` so `cli/info-cmd` can report runtime-vs-config
   distinctions."
  [argv]
  (let [parsed (try
                 (bcli/parse-args argv (spec :info))
                 (catch Exception e e))]
    (if (instance? Exception parsed)
      ;; Parse-args failed, so `(:json opts)` is not available — sniff
      ;; `--json` directly from argv to keep the v0.3 envelope contract.
      (info-emit-error! (boolean (some #{"--json"} argv))
                        "invalid_argument" (.getMessage ^Exception parsed))
      (let [{:keys [opts]} parsed
            json?      (boolean (:json opts))
            cwd        (str (fs/cwd))
            discovered (try (config/discover cwd)
                            (catch Exception e e))]
        (cond
          (instance? Exception discovered)
          (info-emit-error! json? "config_invalid"
                            (.getMessage ^Exception discovered))

          (nil? discovered)
          (info-emit-error! json? "no_project"
                            (str "no project found at or above " cwd))

          :else
          (let [project-root (:project-root discovered)
                cfg          (:config discovered)
                cfg-present? (fs/exists? (fs/path project-root ".knot.edn"))
                ctx          (merge cfg
                                    {:project-root     project-root
                                     :cwd              cwd
                                     :prefix           (or (:prefix cfg)
                                                           (ticket/derive-prefix
                                                            (str (fs/file-name project-root))))
                                     :config-present?  cfg-present?
                                     :project-found?   true})]
            (println-out (cli/info-cmd ctx {:json? json?}))))))))

(defn- schema-handler
  "Run `knot schema`. Same discovery contract as `info-handler`: a
   missing project or invalid `.knot.edn` exits 1 with a stderr error;
   on success, emits the JSON Schema string to stdout. Output is
   deterministic for a given project + knot version."
  [argv]
  (let [parsed (try (bcli/parse-args argv (spec :schema))
                    (catch Exception e e))]
    (if (instance? Exception parsed)
      (do (binding [*out* *err*]
            (println (str "knot schema: "
                          (.getMessage ^Exception parsed))))
          (System/exit 1))
      (let [cwd        (str (fs/cwd))
            discovered (try (config/discover cwd)
                            (catch Exception e e))]
        (cond
          (instance? Exception discovered)
          (do (binding [*out* *err*]
                (println (str "knot schema: "
                              (.getMessage ^Exception discovered))))
              (System/exit 1))

          (nil? discovered)
          (do (binding [*out* *err*]
                (println (str "knot schema: no project found at or above " cwd)))
              (System/exit 1))

          :else
          (let [project-root (:project-root discovered)
                cfg          (:config discovered)
                cfg-present? (fs/exists? (fs/path project-root ".knot.edn"))
                ctx          (merge cfg
                                    {:project-root     project-root
                                     :cwd              cwd
                                     :prefix           (or (:prefix cfg)
                                                           (ticket/derive-prefix
                                                            (str (fs/file-name project-root))))
                                     :config-present?  cfg-present?
                                     :project-found?   true})]
            (print (cli/schema-cmd ctx))
            (flush)))))))

(defn- prime-handler
  "Run `knot prime`. Always exits 0. In a directory with no Knot project
   the renderer emits a fallback preamble pointing at `knot init`; in a
   project whose `.knot.edn` fails to load the preamble gives the
   loader's message instead. Argument-parsing errors, and an unresolvable
   `--parent`, fall back to a minimal primer so the command stays safe to
   wire into a global SessionStart hook. That fallback is JSON whenever
   argv holds `--json`, read before any parsing that can throw."
  [argv]
  (let [json? (boolean (some #{"--json"} argv))
        out (binding [store/*warn-unparseable?* false]
              (try
                (let [{:keys [value-opts argv]} (extract-value-flags
                                                 argv
                                                 (get help/registry :prime))
                      {:keys [opts]}            (bcli/parse-args argv (spec :prime))
                      opts                      (merge opts value-opts)
                      _            (validate-priority-filter! opts)
                      ctx          (try (discover-ctx)
                                        ;; discover-ctx throws only from loading
                                        ;; .knot.edn, after the walk-up found a
                                        ;; marker, so the project counts as found.
                                        (catch Exception e
                                          {:project-found? true
                                           :project-root   (config/find-project-root
                                                            (str (fs/canonicalize (fs/cwd))))
                                           :config-error   (.getMessage e)}))
                      opts         (cond-> opts
                                     (and (seq (:parent opts)) (not (:config-error ctx)))
                                     (assoc :parent (resolve-ids ctx (:parent opts))))
                      filter-opts  (dissoc (filter-opts-from-cli opts) :mode)]
                  (cli/prime-cmd ctx
                                 (merge filter-opts
                                        {:json? (boolean (:json opts))
                                         :mode  (:mode opts)
                                         :limit (:limit opts)})))
                (catch Exception _
                  ;; Argument-parsing or unexpected failure: degrade to a
                  ;; no-project primer rather than exit non-zero. SessionStart
                  ;; safety is the contract — never break the agent's session.
                  (cli/prime-cmd {:project-found? false} {:json? json?}))))]
    (println-out out)))

(defn- usage
  "One-line hint pointing the caller at `knot --help`. Used for bare
   `knot` invocation and as the trailing line on the unknown-command
   error path. The full grouped help lives behind `--help`."
  []
  (binding [*out* *err*]
    (println "Usage: knot <command> [args...]. Run `knot --help` for the full list.")))

(defn- color-enabled-on-stdout? []
  (output/color-enabled? {:tty?         (output/tty?)
                          :no-color-env (System/getenv "NO_COLOR")}))

(defn- print-top-level-help []
  (println-out (help/top-level-help-text help/registry
                                         {:color? (color-enabled-on-stdout?)})))

(defn- skill-install-handler
  "Run `knot skill install [dir]`. Without `dir` the target comes from the
   project's `:skill-dir` (or the `.claude/skills/knot` default), so a
   missing project is a hard error; with an explicit `dir` — the global
   install — no project is required."
  [argv]
  (let [{:keys [opts args]} (bcli/parse-args argv (spec :skill/install))
        json? (boolean (:json opts))
        dir   (first args)
        ;; Canonicalized like `discover-ctx` does, so an explicit dir that
        ;; *is* the effective skill dir compares equal to it (macOS
        ;; /var → /private/var, Windows 8.3 names) and draws no hint.
        ctx   (assoc (discover-ctx) :cwd (str (fs/canonicalize (fs/cwd))))]
    (when (and (nil? dir) (not (:project-found? ctx)))
      (if json?
        (emit-error-envelope!
         {:code "no_project"
          :message (str "no project found at or above " (:cwd ctx)
                        " — pass a directory to install anyway")})
        (die (str "knot skill install: no project found at or above " (:cwd ctx)
                  "\n      Pass a directory to install anyway."))))
    ;; The hint echoes `dir` as typed, not its absolute form: `.knot.edn`
    ;; is committed, and a project-relative or `~`-prefixed :skill-dir is
    ;; the portable spelling.
    (when (and dir
               (:project-found? ctx)
               (not= (cli/resolve-skill-dir ctx dir) (cli/effective-skill-dir ctx)))
      (binding [*out* *err*]
        (println (str "knot: hint: add :skill-dir \"" dir "\" to .knot.edn"
                      " so later installs default there"))))
    (println-out (cli/skill-install-cmd ctx {:dir dir :json? json?}))))

(defn- resolve-cmd-key
  "Look at the first one or two non-flag tokens of `argv` and return the
   matching registry key, preferring the two-token form when both match.
   Returns nil when no token sequence matches. Single-token names are
   resolved through `help/resolve-key` so command aliases (e.g. `ls` →
   `:list`) route to the canonical help entry."
  [argv]
  (let [[a b] argv]
    (cond
      (and a b (contains? help/registry (keyword a b))) (keyword a b)
      (some? a)                                         (help/resolve-key help/registry a))))

(defn- print-command-help [k]
  (println-out (help/command-help-text (help/key->cmd-name k)
                                       (get help/registry k)
                                       {:color?   (color-enabled-on-stdout?)
                                        :registry help/registry})))

(defn- skill-handler
  "Route `knot skill ...`. `install` is the only subcommand; bare `knot
   skill` prints the group help and exits 1, like an argument-less knot."
  [argv]
  (case (first argv)
    "install" (skill-install-handler (rest argv))
    nil       (do (print-command-help :skill) (System/exit 1))
    (die (str "knot skill: unknown subcommand: " (first argv)))))

(defn- emit-document-failure!
  "Route a `knot document` failure to its `--json` error envelope (every
   branch exits 1). The document corpus gets its own codes: `not_found` on
   a document selector would send the reader looking for a ticket."
  [^Exception e data]
  (case (:kind data)
    :doc-not-found    (emit-error-envelope! {:code    "doc_not_found"
                                             :message (.getMessage e)})
    :ambiguous-doc    (emit-error-envelope! {:code       "ambiguous_doc"
                                             :message    (.getMessage e)
                                             :candidates (:candidates data)})
    :invalid-doc-type (emit-error-envelope! {:code    "invalid_doc_type"
                                             :message (.getMessage e)
                                             :value   (:value data)
                                             :allowed (:allowed data)})
    (emit-json-failure! e data)))

(defn- run-document!
  "Run one `knot document` subcommand, printing its result. On failure,
   emits the document error envelope under `--json` and a
   `knot document <sub>: <message>` stderr line otherwise."
  [sub json? f]
  (try
    (println-out (str (f)))
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if json?
          (emit-document-failure! e data)
          (die (str "knot document " sub ": " (.getMessage e))))))))

(defn- parse-document-args
  "`bcli/parse-args` for document subcommand `k`, with value flags
   pre-extracted as every other command does. A refusal goes through
   `run-document!`, so `--json` still gets the document envelope."
  [argv k]
  (try
    (let [{:keys [value-opts argv]} (extract-value-flags argv (get help/registry k))]
      (update (bcli/parse-args argv (spec k)) :opts merge value-opts))
    (catch clojure.lang.ExceptionInfo e
      (run-document! (name k) (boolean (some #{"--json"} argv)) #(throw e)))))

(defn- require-opt!
  "Throw the `:invalid-argument` ex-info `run-document!` knows how to
   route. A `die` here would bypass the `--json` envelope. The message
   carries no command prefix: `run-document!` adds it, and both would
   print."
  [flag value]
  (when (str/blank? value)
    (throw (ex-info (str flag " is required")
                    {:kind :invalid-argument :field flag}))))

(defn- document-body-opts
  "The layered body input every document write shares: the same three
   layers `add-note` uses, with the document editor in place of the note
   editor."
  [text]
  {:text            text
   :stdin-tty?      (some? (System/console))
   :stdin-reader-fn (fn [] (slurp *in*))
   :editor-fn       (editor-fn-for-document)})

(defn- variadic-text
  "Join the trailing positional words into one body string, or nil when
   there are none — nil is what makes the input fall through to stdin or
   the editor."
  [args]
  (when (>= (count args) 2) (str/join " " (rest args))))

(defn- document-add-handler [argv]
  (let [{:keys [args opts]} (parse-document-args argv :document/add)
        json? (boolean (:json opts))
        tid   (first args)]
    (when (or (nil? tid) (str/blank? tid))
      (die-missing-arg "document add" json? "a ticket id is required"))
    (run-document!
     "add" json?
     #(let [title (:title opts)]
        (require-opt! "--title" title)
        (cli/document-add-cmd
         (discover-ctx)
         (merge (document-body-opts (variadic-text args))
                {:ticket tid :title title :type (:type opts)
                 :json?  json?}))))))

(defn- document-show-handler [argv]
  (let [{:keys [args opts]} (parse-document-args argv :document/show)
        json?    (boolean (:json opts))
        selector (first args)]
    (when (or (nil? selector) (str/blank? selector))
      (die-missing-arg "document show" json? "a selector is required"))
    (run-document!
     "show" json?
     #(cli/document-show-cmd (discover-ctx)
                             {:id selector :ticket (:ticket opts)
                              :type (:type opts) :json? json?}))))

(defn- document-replace-handler [argv]
  (let [{:keys [args opts]} (parse-document-args argv :document/replace)
        json?    (boolean (:json opts))
        selector (first args)]
    (when (or (nil? selector) (str/blank? selector))
      (die-missing-arg "document replace" json? "a selector is required"))
    (run-document!
     "replace" json?
     #(cli/document-replace-cmd
       (discover-ctx)
       (merge (document-body-opts (variadic-text args))
              {:id     selector :ticket (:ticket opts)
               :title  (:title opts) :type (:type opts)
               :json?  json?})))))

(defn- document-delete-handler [argv]
  (let [{:keys [args opts]} (parse-document-args argv :document/delete)
        json?    (boolean (:json opts))
        selector (first args)]
    (when (or (nil? selector) (str/blank? selector))
      (die-missing-arg "document delete" json? "a selector is required"))
    (run-document!
     "delete" json?
     #(cli/document-delete-cmd (discover-ctx)
                               {:id selector :ticket (:ticket opts) :json? json?}))))

(defn- document-list-handler [argv]
  (let [{:keys [args opts]} (parse-document-args argv :document/list)
        json? (boolean (:json opts))
        tid   (first args)]
    (when (or (nil? tid) (str/blank? tid))
      (die-missing-arg "document list" json? "a ticket id is required"))
    (run-document!
     "list" json? #(cli/document-list-cmd (discover-ctx) {:ticket tid :json? json?}))))

(defn- document-handler
  "Route `knot document ...`. Five subcommands; bare `knot document`
   prints the group help and exits 1, like `knot skill`."
  [argv]
  (case (first argv)
    "add"     (document-add-handler     (rest argv))
    "show"    (document-show-handler    (rest argv))
    "replace" (document-replace-handler (rest argv))
    "delete"  (document-delete-handler  (rest argv))
    "list"    (document-list-handler    (rest argv))
    nil       (do (print-command-help :document) (System/exit 1))
    (die (str "knot document: unknown subcommand: " (first argv)))))

(defn- help-requested?
  "True when `argv` (after body-flag extraction) contains `--help` or
   `-h`. Body extraction keeps a literal `--help` inside a body string
   from triggering a false positive."
  [argv]
  ;; Drop a trailing valueless body flag so extraction can't refuse it before help is seen.
  (let [argv (cond-> argv (body-flag->key (last argv)) butlast)]
    (boolean (some #{"--help" "-h"} (:argv (extract-body-flags argv body-flag->key #{}))))))

(defn -main [& argv]
  (try
    (let [[cmd & rest-argv] argv]
      ;; `--version` short-circuits everything else: print bare version
      ;; and exit 0. `-v` is intentionally NOT wired — that slot is
      ;; reserved for a future `--verbose`.
      (when (= "--version" cmd)
        (println-out version/version)
        (System/exit 0))

      ;; Top-level / per-command help. `knot help`, `knot --help`, `knot -h`
      ;; (alone or chained with other help tokens like `knot help help`,
      ;; `knot --help -h`) all collapse to top-level help. With a trailing
      ;; non-help token, the remainder is resolved as a per-command help
      ;; target, then as a bundled concept guide (`knot help topics`
      ;; lists them) — commands, aliases and subcommands win over topic
      ;; names. Unknown target → stderr, exit 1.
      (when (#{"--help" "-h" "help"} cmd)
        (let [tail (drop-while #{"help" "--help" "-h"} rest-argv)]
          (cond
            (empty? tail)
            (do (print-top-level-help) (System/exit 0))

            :else
            (let [target (str/join " " tail)]
              (if-let [k (resolve-cmd-key tail)]
                (do (print-command-help k) (System/exit 0))
                (if-let [text (if (= "topics" target)
                                (help/topics-list-text {:color? (color-enabled-on-stdout?)})
                                (help/topic-text target))]
                  (do (println-out text) (System/exit 0))
                  (die (str "knot help: unknown command: " target
                            "\nRun `knot help topics` for the bundled concept guides."))))))))

      ;; Per-command `--help` / `-h` anywhere in argv: pre-scan after
      ;; extracting body flags so a literal `--help` inside a body value
      ;; does not trigger help. Falls through if `cmd` is unknown so the
      ;; existing case dispatch produces the unknown-command error.
      (when (and cmd (help-requested? rest-argv))
        (when-let [k (resolve-cmd-key (cons cmd rest-argv))]
          (print-command-help k)
          (System/exit 0)))

      (case cmd
        "init"   (init-handler rest-argv)
        "prime"  (prime-handler rest-argv)
        "info"   (info-handler rest-argv)
        "schema" (schema-handler rest-argv)
        "check"  (check-handler rest-argv)
        "create" (create-handler rest-argv)
        "show"   (show-handler rest-argv)
        ("list" "ls") (list-handler :list rest-argv)
        "status"  (transition-handler "status" :status 2 cli/status-cmd rest-argv)
        "start"   (transition-handler "start"  :start  1 cli/start-cmd  rest-argv)
        "close"   (transition-handler "close"  :close  1 cli/close-cmd  rest-argv)
        "reopen"  (transition-handler "reopen" :reopen 1 cli/reopen-cmd rest-argv)
        "defer"   (deferral-handler "defer"   :defer   cli/defer-cmd   rest-argv)
        "undefer" (deferral-handler "undefer" :undefer cli/undefer-cmd rest-argv)
        "delete"  (delete-handler rest-argv)
        "dep"      (dep-handler rest-argv)
        "undep"    (edge-handler "undep" :undep cli/undep-cmd rest-argv)
        "link"     (link-handler   rest-argv)
        "unlink"   (unlink-handler rest-argv)
        "ready"    (list-handler :ready   rest-argv)
        "blocked"  (list-handler :blocked rest-argv)
        "closed"   (list-handler :closed  rest-argv)
        "add-note" (add-note-handler rest-argv)
        "edit"     (edit-handler rest-argv)
        "update"   (update-handler rest-argv)
        "migrate-ac" (migrate-ac-handler rest-argv)
        "skill"   (skill-handler rest-argv)
        "document" (document-handler rest-argv)
        nil      (do (usage) (System/exit 1))
        (do (binding [*out* *err*]
              (println (str "knot: unknown command: " cmd)))
            (usage)
            (System/exit 1))))
    (catch Exception e
      (let [d (ex-data e)]
        (binding [*out* *err*]
          (cond
            (dash-leading-value-mishap? d)
            (do (println "knot: a value starting with `-` was passed to a flag, but")
                (println "      babashka.cli classifies argv tokens starting with `-` as flag")
                (println "      names. Registered value-bearing string flags are pre-extracted")
                (println "      and accept dash-leading values directly; if you see this on a")
                (println "      registered flag, please file a bug. Tracked: kno-01kqxd0amhnb,")
                (println "      kno-01kr0129m0y9."))

            (missing-value-coerce-mishap? d)
            (let [flag   (some-> (:option d) name)
                  coerce (some-> (get-in d [:spec (:option d) :coerce]) name)]
              (println (str "knot: --" flag " requires a " coerce
                            " value but none was provided"))
              (println "      (the next argv token looked like a flag, so babashka.cli")
              (println (str "      bound --" flag " to implicit `true`)."))
              (println (str "      Pass a value: `--" flag " <" coerce ">`.")))

            :else
            (println (str "knot: " (or (.getMessage e) (.toString e)))))))
      (System/exit 1))))
