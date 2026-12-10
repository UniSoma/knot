(ns knot.store
  "Filesystem boundary: load-all/load-one/save!. Centralizes
   :updated/:closed timestamping, archive auto-move, symmetric link
   maintenance."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [flatland.ordered.map :as om]
            [knot.doc :as doc]
            [knot.ticket :as ticket])
  (:import (java.nio.file CopyOption FileAlreadyExistsException Files
                          OpenOption Path StandardCopyOption
                          StandardOpenOption)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util UUID)))

(def archive-subdir "archive")

(defn ticket-path
  "Compute the live-directory path of a ticket from its id and slug.
   Returns `<project-root>/<tickets-dir>/<id>--<slug>.md`, or
   `<project-root>/<tickets-dir>/<id>.md` when the slug is blank."
  [project-root tickets-dir id slug]
  (let [filename (if (str/blank? slug)
                   (str id ".md")
                   (str id "--" slug ".md"))]
    (str (fs/path project-root tickets-dir filename))))

(defn- archive-path
  "Compute the archive-directory path of a ticket from its id and slug."
  [project-root tickets-dir id slug]
  (let [filename (if (str/blank? slug)
                   (str id ".md")
                   (str id "--" slug ".md"))]
    (str (fs/path project-root tickets-dir archive-subdir filename))))

(defn- terminal? [terminal-statuses status]
  (contains? (or terminal-statuses #{}) status))

(defn- parse-file
  "Parse the ticket or document file at `path`. Throws when its
   frontmatter does not parse or holds no keys. A file with CRLF line
   endings, a byte-order mark, a leading blank line or no content has no
   fence `ticket/parse` recognises, so it holds no keys and throws too.
   Read without the throw, such a file is a ticket or document with every
   field missing, and a guard passes over it."
  [path]
  (let [parsed (ticket/parse (slurp (str path)))
        fm     (:frontmatter parsed)]
    (when-not (and (map? fm) (seq fm))
      (throw (ex-info (str "no frontmatter keys found: the file must open with a --- line,"
                           " hold YAML keys, close with another --- line,"
                           " and use LF line endings with no byte-order mark")
                      {:path (str path)})))
    parsed))

(defn- ticket-files
  "Every ticket file across the live tickets directory and its `archive/`
   subdirectory, sorted by filename: the non-hidden `*.md` entries, less
   any document misfiled there, which is not a ticket. Lists each
   directory rather than globbing it, because `resolve-id` pays for this
   listing on every call."
  [project-root tickets-dir]
  (let [live    (fs/path project-root tickets-dir)
        archive (fs/path project-root tickets-dir archive-subdir)]
    (->> (concat (when (fs/directory? live)    (fs/list-dir live))
                 (when (fs/directory? archive) (fs/list-dir archive)))
         (keep (fn [p]
                 (let [n (str (fs/file-name p))]
                   (when (and (str/ends-with? n ".md")
                              (not (str/starts-with? n "."))
                              (not (doc/id-of n)))
                     [n p]))))
         (sort-by first)
         (mapv second))))

(defn filename-id
  "The `<id>` part of a ticket filename, `<id>--<slug>.md` or `<id>.md`,
   or nil for a name of neither form. The part need not be shaped like a
   knot id: a hand-renamed `notes.md` gives `notes`."
  [fname]
  (second (re-matches #"(.+?)(?:--.+)?\.md" (str fname))))

(defn- holding-paths
  "Every ticket file holding `id`, as path strings. A file named for `id`
   holds it when its frontmatter id is `id`, missing, or unreadable; a
   file not named for an id-shaped id holds it when its frontmatter id is
   `id`. Only files with those two kinds of name are parsed first.
   When either kind holds `id`, every file named for `id` is returned
   with them, including one that holds another readable id, so
   `ticket-file` refuses with `:duplicate-id` instead of a write
   replacing that file. A copy under another id's name is then missed.
   When neither kind holds `id`, every file is parsed and those whose
   frontmatter id is `id` are returned, which finds a ticket renamed to
   another id's name, such as two tickets whose file names were swapped.
   When no file holds `id`, the files named for it are returned, so
   `knot.cli/edit-cmd` re-saves in place a file whose id line the editor
   changed.
   A file not named for `id` that does not parse holds nothing here."
  [project-root tickets-dir id]
  (let [files   (ticket-files project-root tickets-dir)
        file-id (memoize (fn [p] (try (get-in (parse-file p) [:frontmatter :id])
                                      (catch Exception _ ::unreadable))))
        holds?  (fn [p] (= id (file-id p)))
        named?  (fn [p] (= id (filename-id (fs/file-name p))))
        holder? (fn [p]
                  (if (named? p)
                    (contains? #{id nil ::unreadable} (file-id p))
                    (and (not (ticket/id-shaped? (filename-id (fs/file-name p))))
                         (holds? p))))]
    (mapv str (cond (some holder? files) (filter #(or (named? %) (holder? %)) files)
                    (some holds? files)  (filter holds? files)
                    :else                (filter named? files)))))

(defn ticket-file
  "The one file holding ticket `id`, live or archive, or nil when no file
   holds it. Throws `ex-info` with `:kind :misnamed-ticket-file` and
   `:path` when that file is not named for `id`, and with
   `:kind :duplicate-id` and `:paths` when more than one file holds it.
   Every ticket write locates its file here, so no write creates a second
   file for an id."
  [project-root tickets-dir id]
  (let [paths (holding-paths project-root tickets-dir id)]
    (case (count paths)
      0 nil
      1 (let [p (first paths)]
          (if (= id (filename-id (fs/file-name p)))
            p
            (throw (ex-info (str "ticket " id " is in " p ", which is not named for its id; "
                                 "rename it to " id "--<slug>.md")
                            {:kind :misnamed-ticket-file :id id :path p}))))
      (throw (ex-info (str "ticket " id " is held by " (count paths) " files: "
                           (str/join ", " paths) "; keep one and remove the others")
                      {:kind :duplicate-id :id id :paths paths})))))

(defn- assoc-ordered
  "Like `assoc`, but inserts the key at the end of an ordered map when
   absent, preserving canonical ordering provided by the caller."
  [m k v]
  (if (contains? m k)
    (assoc m k v)
    (assoc (or m (om/ordered-map)) k v)))

(defn- assoc-after
  "Insert `[k v]` into ordered map `m` immediately after `after-k`. If
   `k` already exists, update in place. If `after-k` is missing, append."
  [m after-k k v]
  (cond
    (contains? m k)             (assoc m k v)
    (not (contains? m after-k)) (assoc-ordered m k v)
    :else
    (reduce (fn [acc [k* v*]]
              (let [acc (assoc acc k* v*)]
                (if (= k* after-k) (assoc acc k v) acc)))
            (om/ordered-map)
            m)))

(defn- now-iso []
  (str (Instant/now)))

(defn- stamp-timestamps
  "Return an updated frontmatter map with :updated bumped to `now`, and
   :closed set/cleared based on the new vs prior status. When :closed is
   stamped fresh, it is inserted immediately after :updated for stable
   human-readable ordering."
  [fm new-status prior-status* now terminal-statuses]
  (let [bumped          (assoc-ordered fm :updated now)
        new-terminal?   (terminal? terminal-statuses new-status)
        prior-terminal? (and prior-status* (terminal? terminal-statuses prior-status*))
        same-terminal?  (and new-terminal? prior-terminal? (= new-status prior-status*))]
    (cond
      ;; Crossing into terminal, or same-terminal but :closed somehow missing
      ;; (defensive: terminal status implies :closed is set).
      (and new-terminal?
           (or (not same-terminal?) (not (contains? bumped :closed))))
      (assoc-after bumped :updated :closed now)

      (not new-terminal?)
      (dissoc bumped :closed)

      :else bumped)))

(defn- slug-of-filename
  "Extract the slug suffix from a `<id>--<slug>.md` filename, or nil for a
   bare `<id>.md`."
  [fname]
  (when fname
    (second (re-matches #".+--(.+)\.md" (str fname)))))

(def ^:private atomic-move-options
  "CopyOption[] for `Files/move`. ATOMIC_MOVE asks the kernel to honor
   POSIX `rename(2)` semantics — the destination flips from old contents
   to new in a single filesystem step, with no observer-visible window
   where the file is missing or partial. REPLACE_EXISTING permits the
   destination to pre-exist (the rename overwrites it atomically)."
  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                          StandardCopyOption/REPLACE_EXISTING]))

(def ^:private write-create-new-options
  (into-array OpenOption [StandardOpenOption/CREATE_NEW
                          StandardOpenOption/WRITE]))

(defn- atomic-write!
  "Atomically replace (or create) the file at `path` with `bytes`. Writes
   to a sibling temp file first, then renames into place via ATOMIC_MOVE.
   A crash at any point leaves either the prior file contents or the new
   contents at `path` — never a partial or empty file."
  [^Path path ^bytes bytes]
  (let [parent  (.getParent path)
        tmp-fn  (str ".tmp-" (UUID/randomUUID) "-" (.getFileName path))
        tmp     ^Path (fs/path parent tmp-fn)]
    (Files/write tmp bytes write-create-new-options)
    (try
      (Files/move tmp path atomic-move-options)
      (catch Throwable t
        (Files/deleteIfExists tmp)
        (throw t)))))

(defn- atomic-move!
  "Atomically rename `src` to `dst` via `rename(2)`. The single-syscall
   semantics guarantee that `src` disappears and `dst` takes its content
   in one observable step — no window where the file lives in both places
   or in neither. A named fn rather than an inline call so tests can
   redefine it to simulate filesystem failures — `with-redefs` reaches a
   private var, so naming it does not require widening it."
  [^Path src ^Path dst]
  (Files/move src dst atomic-move-options))

(defn save!
  "Render `ticket` and write it to its target on-disk path under
   `<project-root>/<tickets-dir>/`. Centralizes timestamping and archive
   maintenance:
     - :updated is set to `(:now opts)` (or wall-clock now) on every save.
     - :closed is set when the new status is in `:terminal-statuses` and
       the prior status was not (or was a different terminal); cleared
       when the new status is non-terminal.
     - Files of terminal-status tickets live under `<tickets-dir>/archive/`;
       non-terminal under `<tickets-dir>/`. A file found at the wrong
       location is moved (file-location self-healing).
   The file is located by `ticket-file`, so a save refuses, writing
   nothing, when the file holding `id` is not named for it or when more
   than one file holds it.
   When `slug` is nil, the slug is recovered from the existing on-disk
   filename — keeping the slug stable across status transitions without
   the caller having to track it.

   **Atomicity** (kno-01kqgqafcxvv): the write is structured so a crash
   at any observable point leaves the ticket file in *exactly one*
   on-disk location — never in two places, never in none. For
   cross-directory transitions (close: live → archive, reopen:
   archive → live) the new content is first written atomically at the
   source path, then a single `rename(2)` moves the source into the
   target — the source's removal piggybacks on the rename's atomicity.
   For same-path saves (no transition) the content is replaced in place
   via temp-and-rename.

   Returns the written path. `opts` is `{:now <iso-string?> :terminal-statuses <set?>}`."
  [project-root tickets-dir id slug ticket {:keys [now terminal-statuses]}]
  (let [now*           (or now (now-iso))
        new-st         (get-in ticket [:frontmatter :status])
        existing       (ticket-file project-root tickets-dir id)
        prior-st       (when existing
                         (get-in (ticket/parse (slurp existing)) [:frontmatter :status]))
        slug*          (or slug
                           (slug-of-filename (some-> existing fs/file-name))
                           "")
        target         (if (terminal? terminal-statuses new-st)
                         (archive-path project-root tickets-dir id slug*)
                         (ticket-path project-root tickets-dir id slug*))
        fm*            (stamp-timestamps (:frontmatter ticket) new-st prior-st now* terminal-statuses)
        ticket*        (assoc ticket :frontmatter fm*)
        rendered-bytes (.getBytes ^String (ticket/render ticket*) StandardCharsets/UTF_8)
        target-path    ^Path (fs/path target)]
    (fs/create-dirs (.getParent target-path))
    (cond
      ;; Fresh ticket — atomic write straight to target.
      (nil? existing)
      (atomic-write! target-path rendered-bytes)

      ;; Same-location save — replace contents in place via temp-and-rename.
      (= existing target)
      (atomic-write! target-path rendered-bytes)

      ;; Cross-directory transition (close or reopen). Stage the new
      ;; content at the source path with an atomic content swap, then
      ;; rename source → target as a single fs op. At every observable
      ;; moment the file lives in exactly one location.
      :else
      (let [source-path ^Path (fs/path existing)]
        (atomic-write! source-path rendered-bytes)
        (atomic-move! source-path target-path)))
    target))

(def ^:private create-new-options
  "OpenOption[] for `Files/write`. `CREATE_NEW` makes the open atomic
   and exclusive (POSIX `O_CREAT|O_EXCL`) so a racing writer at the
   same path observes `FileAlreadyExistsException`."
  (into-array OpenOption [StandardOpenOption/CREATE_NEW
                          StandardOpenOption/WRITE]))

(defn write-new!
  "Create `path` exclusively and write `bytes`, creating parent directories
   first. Returns the written path as a string on success, and `::collision`
   when something already occupies `path`. The open is atomic (POSIX
   `O_CREAT|O_EXCL`), so two racing writers see exactly one success.

   Only an occupied path is reported as a collision; every other IO failure
   of the open propagates. That distinction is what makes a retry loop over
   this fn safe — a caller retrying a genuine filesystem fault would burn
   its whole retry budget and then misreport the cause.

   Shared by the ticket and document paths; the routing policy that chooses
   `path` is each corpus's own."
  [^Path path ^bytes bytes]
  (fs/create-dirs (fs/parent path))
  (try
    (Files/write path bytes create-new-options)
    (str path)
    (catch FileAlreadyExistsException _ ::collision)))

(defn save-new!
  "Atomically create a new ticket on disk. Per attempt: call `(gen-id-fn)`
   to mint a fresh id, call `(build-fn id)` to assemble
   `{:slug s :ticket {:frontmatter ... :body ...}}`, route to live or
   archive based on the ticket's status (matching `save!`), stamp
   `:updated` and `:closed`, then write via
   `java.nio.file.Files/write` with `CREATE_NEW` — the open-side is
   atomic (POSIX `O_CREAT|O_EXCL`), so two writers racing on the same
   path see exactly one success and one `FileAlreadyExistsException`.

   On filesystem-level collision the call regenerates a fresh id and
   retries, bounded at `:max-retries` (default 10) attempts. On
   exhaustion throws `ex-info` with
   `{:kind :id-collision-exhausted :attempts <n> :last-id <id>}`.

   Caveat: `CREATE_NEW` only catches collisions at the *exact target
   path*. Cross-process races where two processes mint the same id but
   build different slugs (different titles) produce two on-disk files
   with the same id; `resolve-id` will then surface the duplicate as
   ambiguous, `save!` refuses to write that id, and `knot check` reports
   it as `duplicate_id`.

   Returns the written path on success. `opts` is
   `{:now <iso-string?> :terminal-statuses <set?> :max-retries <int?>}`."
  [project-root tickets-dir gen-id-fn build-fn
   {:keys [now terminal-statuses max-retries]
    :or   {max-retries 10}}]
  (let [now* (or now (now-iso))]
    (loop [attempts 0
           last-id  nil]
      (if (>= attempts max-retries)
        (throw (ex-info "id collision retry exhausted"
                        {:kind     :id-collision-exhausted
                         :attempts attempts
                         :last-id  last-id}))
        (let [id        (gen-id-fn)
              {:keys [slug ticket]} (build-fn id)
              new-st    (get-in ticket [:frontmatter :status])
              target    (if (terminal? terminal-statuses new-st)
                          (archive-path project-root tickets-dir id slug)
                          (ticket-path project-root tickets-dir id slug))
              ;; Fresh ticket → no prior status to compare against.
              fm*       (stamp-timestamps (:frontmatter ticket) new-st nil now* terminal-statuses)
              ticket*   (assoc ticket :frontmatter fm*)
              rendered  (.getBytes ^String (ticket/render ticket*)
                                   StandardCharsets/UTF_8)
              target-path ^Path (fs/path target)
              result    (write-new! target-path rendered)]
          (if (= ::collision result)
            (recur (inc attempts) id)
            result))))))

(defn load-one
  "Load and parse ticket `id` from the one file `ticket-file` locates,
   live or archive. Returns the parsed `{:frontmatter ... :body ...}` map,
   or nil when no file holds it; throws as `ticket-file` does when that
   file is not named for `id` or more than one file holds it."
  [project-root tickets-dir id]
  (some-> (ticket-file project-root tickets-dir id) parse-file))

(defn map-in-parallel
  "Apply `f` to every item of `xs` in parallel chunks and return the
   results as a vector in `xs`'s order. Every chunk but the last holds at
   least 64 items, so a collection of 64 or fewer runs on one thread.
   Whatever `f` throws reaches the caller unwrapped, not inside the
   `ExecutionException` that `pmap` adds."
  [f xs]
  (let [xs   (vec xs)
        size (max 64 (quot (count xs) (.availableProcessors (Runtime/getRuntime))))]
    (try
      (into [] cat (pmap #(mapv f %) (partition-all size xs)))
      (catch java.util.concurrent.ExecutionException e
        (throw (or (ex-cause e) e))))))

(defn parse-file-reporting
  "Parse the ticket or document file at `path` without throwing:
   `{:ticket t}`, or `{:error {:path s :message s}}` when it does not parse."
  [path]
  (try {:ticket (parse-file path)}
       (catch Exception e
         {:error {:path    (str path)
                  :message (or (.getMessage e) (str e))}})))

(def ^:private warned-paths
  "The unparseable files this process has already warned about."
  (atom #{}))

(def ^:dynamic *warn-unparseable?*
  "Whether `parse-all-reporting` warns on stderr about each file that
   does not parse.
   `knot prime` binds it false: it names each unparseable file in its
   own output, so the warning would say it twice."
  true)

(defn- parse-all-reporting
  "The `parse-file-reporting` result for each of `paths`, in order,
   parsed in parallel.
   Unless `*warn-unparseable?*` is false, prints one stderr warning per
   file that did not parse, once per process, so a command that reads the
   corpus twice names each file once."
  [paths]
  (let [results (map-in-parallel parse-file-reporting paths)]
    (when *warn-unparseable?*
      (doseq [{:keys [path]} (keep :error results)]
        (let [[before _] (swap-vals! warned-paths conj path)]
          (when-not (contains? before path)
            (binding [*out* *err*]
              (println (str "knot: skipped unparseable ticket file " path
                            "; run knot check for details")))))))
    results))

(defn- parse-skipping
  "The tickets of `paths` that parse, in order, warning about the rest as
   `parse-all-reporting` does."
  [paths]
  (into [] (keep :ticket) (parse-all-reporting paths)))

(defn load-all
  "Load and parse every ticket file across both the live tickets directory
   and its `archive/` subdirectory. Returns a vector of
   `{:frontmatter ... :body ...}` maps, sorted by filename for stable
   order, or an empty vector when neither directory exists or both are
   empty. An unparseable ticket file is left out and warned about as
   `parse-skipping` says."
  [project-root tickets-dir]
  (parse-skipping (ticket-files project-root tickets-dir)))

(defn load-all-reporting
  "Load every ticket file as `load-all` does, but report each unparseable
   file instead of warning about it. Returns
   `{:tickets [...] :parse-errors [{:path s :message s}]}`, each vector in
   filename order."
  [project-root tickets-dir]
  (let [results (map-in-parallel
                 parse-file-reporting
                 (ticket-files project-root tickets-dir))]
    {:tickets      (into [] (keep :ticket) results)
     :parse-errors (into [] (keep :error) results)}))

(defn load-all-strict
  "Load every ticket file as `load-all` does, for a check that must see
   every ticket: throws `ex-info` with `:kind :unparseable-tickets` and
   `:paths` when any file does not parse, instead of skipping it, and
   warns about none."
  [project-root tickets-dir]
  (let [{:keys [tickets parse-errors]} (load-all-reporting project-root tickets-dir)
        paths                          (mapv :path parse-errors)
        n                              (count paths)]
    (when (pos? n)
      (throw (ex-info (str n " ticket file" (if (= 1 n) " fails" "s fail")
                           " to parse, so this command can't check every ticket: "
                           (str/join ", " paths) "; run knot check for details")
                      {:kind :unparseable-tickets :paths paths})))
    tickets))

(defn- id-suffix
  "Return the post-prefix ULID portion of a ticket id (everything after
   the first `-`), or nil when the id is malformed/missing."
  [id]
  (when (string? id)
    (when-let [i (str/index-of id "-")]
      (subs id (inc i)))))

(defn- ambiguous!
  "Throw an `ex-info` reporting `input` matched each of `matches`, tickets
   or documents. The message lists each candidate id once so the caller can
   pick a longer prefix, says when several files hold one id, which no
   prefix fixes, and names the path of each candidate that is an
   unparseable file (one carrying `::unparseable`) as a `noun` file,
   \"ticket\" by default."
  ([input matches] (ambiguous! input matches "ticket"))
  ([input matches noun]
   (let [ids  (mapv #(get-in % [:frontmatter :id]) matches)
         uniq (vec (distinct ids))
         held (for [id uniq
                    :let [n (count (filter #{id} ids))]
                    :when (< 1 n)]
                (str n " files hold " id))
         bad  (keep ::unparseable matches)]
     (throw (ex-info (str "ambiguous id " input ": "
                          (str/join ", " uniq)
                          (when (seq held)
                            (str " (" (str/join ", " held) "; knot check lists them)"))
                          (when (seq bad)
                            (str "; unparseable " noun " file " (str/join ", " bad)
                                 "; run knot check for details")))
                     {:kind :ambiguous :input input :candidates uniq})))))

(defn- not-found!
  "Throw an `ex-info` reporting that no ticket matched `input`. The message
   format is the AC-mandated `ticket not found: <input>`.

   When `input` is document-shaped the message names the document command
   instead of leaving the caller to guess: a document id handed to `show` is a
   wrong-corpus call, not a missing ticket. The shape test lives in `knot.doc`,
   which owns it — this resolver does not carry a second copy of that grammar."
  [input]
  (throw (ex-info (str "ticket not found: " input (doc/wrong-corpus-hint input))
                  {:kind :not-found :input input})))

(defn- winning-layer
  "The items of `items` (ids read by `id-of`) that `resolve-id`'s winning
   layer matches against `input`: one item is a unique match, none is not
   found, several are ambiguous."
  [items id-of input]
  (let [match (fn [pred] (filterv #(pred (id-of %)) items))
        exact (match #(= % input))]
    (if (= 1 (count exact))
      exact
      (let [pre-full (match #(and % (str/starts-with? % input)))]
        (if (seq pre-full)
          pre-full
          (match #(when-let [s (id-suffix %)]
                    (str/starts-with? s input))))))))

(defn- resolve-from-filenames
  "The ticket `input` resolves to, read from `paths`' filenames and parsed
   alone, or nil when the filenames cannot answer: some file is not named
   for an id, the winning layer holds no file or several, or the matched
   file's frontmatter id differs from its filename."
  [paths input]
  (let [named (mapv (fn [p] [(filename-id (fs/file-name p)) p]) paths)]
    (when (every? (comp ticket/id-shaped? first) named)
      (let [hits (winning-layer named first input)]
        (when (= 1 (count hits))
          (let [[fid path] (first hits)
                t          (parse-file path)]
            (when (= fid (get-in t [:frontmatter :id]))
              t)))))))

(defn resolve-id
  "Resolve `input` (a possibly-partial ticket id) to a unique full ticket
   across both live and archive directories. Layered matching:
     1. exact full-ID match wins;
     2. else a unique prefix match against the full ID (`mp-01jq8p`);
     3. else a unique prefix match against the post-prefix ULID portion
        (`01jq8p` — works without retyping the project prefix).
   Layer ordering is strict: a non-empty layer never falls through, so an
   ambiguous layer-2 match throws rather than continuing to layer 3.

   Filenames answer first: when every ticket file is named for an
   id-shaped id and exactly one matches at the winning layer, only that
   file is parsed, and it is returned if its frontmatter `:id` agrees
   with its filename. Anything else falls back to matching the
   frontmatter `:id` of every ticket, which is canonical, so a file
   renamed to a name not shaped like an id still resolves or makes a match
   ambiguous. That scan warns on stderr about each unparseable file, and
   counts one named for an id-shaped id as a candidate under that id: with
   other matches at the winning layer the input is ambiguous, and as the only match it throws
   the file's parse error. An unparseable file with any other name is
   skipped. A file renamed to another id-shaped name can hide from the
   filename match; `knot check` reports it as `filename_id_mismatch`.

   Returns the parsed ticket map `{:frontmatter ... :body ...}` on a
   unique match. Throws `ex-info` with `:kind :not-found` (message:
   `\"ticket not found: <input>\"`) when no ticket matches; with
   `:kind :ambiguous` and `:candidates [<full-ids>]` when more than one
   matches at the winning layer; and the parse error of an unparseable
   file that is the only match."
  [project-root tickets-dir input]
  (let [paths (ticket-files project-root tickets-dir)]
    (or (resolve-from-filenames paths input)
        (let [items (keep (fn [{:keys [ticket error]}]
                            (or ticket
                                (let [fid (filename-id (fs/file-name (:path error)))]
                                  (when (ticket/id-shaped? fid)
                                    {:frontmatter {:id fid} ::unparseable (:path error)}))))
                          (parse-all-reporting paths))
              hits  (winning-layer items #(get-in % [:frontmatter :id]) input)]
          (case (count hits)
            1 (if-let [bad (::unparseable (first hits))]
                (parse-file bad)
                (first hits))
            0 (not-found! input)
            (ambiguous! input hits))))))

(defn try-resolve-id
  "Like `resolve-id` but returns the canonical full id *string* on a
   unique match, returns `input` unchanged on no match (so callers that
   tolerate broken refs — `dep`, `undep`, `unlink` `to`, `dep tree` root
   — can keep storing the user's literal input), and still throws on
   ambiguous matches."
  [project-root tickets-dir input]
  (try
    (get-in (resolve-id project-root tickets-dir input) [:frontmatter :id])
    (catch clojure.lang.ExceptionInfo e
      (if (= :not-found (:kind (ex-data e)))
        input
        (throw e)))))

(defn delete!
  "Unlink the on-disk file at `path` and return the path string. Caller
   resolves the id first; this is a thin wrapper so the boundary stays
   in `store`."
  [path]
  (fs/delete path)
  (str path))

;; A document is a markdown file with YAML frontmatter, exactly as a ticket
;; is, filed under `<tickets-dir>/docs/<owning-ticket-id>/`. The owner is a
;; directory, not a filename segment, because the store finds a record's file
;; by its leading segment, which is correct only while that segment uniquely
;; identifies one record's files. An owner is not unique across a ticket's
;; documents.
;;
;; Nothing here is visible to the ticket corpus: `load-all` globs `*.md`
;; non-recursively over the tickets directory and over `archive/`, so a
;; document under a subdirectory can never be parsed as a ticket.

(def docs-subdir "docs")

(defn docs-root
  "The document corpus root. `docs-dir` is `.knot.edn`'s `:docs-dir`: nil
   means `<tickets-dir>/docs`, so renaming the tickets directory carries the
   corpus with it. A string resolves against the project root and expands
   `~`, matching how `:skill-dir` is treated, which lets a project file this
   writing wherever it already files long-form writing. `knot.config` refuses
   a value that resolves outside the project before this is reached."
  [project-root tickets-dir docs-dir]
  (if (str/blank? docs-dir)
    (str (fs/path project-root tickets-dir docs-subdir))
    (let [expanded (fs/expand-home docs-dir)]
      (str (fs/normalize (if (fs/absolute? expanded)
                           (fs/path expanded)
                           (fs/path project-root expanded)))))))

(defn owner-dir
  "The directory holding `ticket-id`'s documents, under an already-resolved
   `docs-root`."
  [docs-root ticket-id]
  (str (fs/path docs-root ticket-id)))

(defn load-docs-for
  "Every document owned by `ticket-id`, ordered by filename, each annotated
   with its `:path`. An absent directory and an empty one are the same
   answer: no documents. Throws when a document file's frontmatter does
   not parse or holds no keys, as `parse-file` does.

   `:owner-dir` is deliberately absent, unlike `load-all-docs`: here the
   owner directory is the query, so it carries no information a caller
   could check anything against."
  [docs-root ticket-id]
  (let [d (owner-dir docs-root ticket-id)]
    (if-not (fs/directory? d)
      []
      (->> (fs/glob d "*.md")
           (sort-by (comp str fs/file-name))
           (mapv (fn [p]
                   (assoc (parse-file p) :path (str p))))))))

(def corpus-glob
  "Every document file one owner directory down. The `--` slug separator
   every knot filename carries keeps other markdown sharing the directory,
   such as ADRs, out of the corpus. Filtering on the full document-id shape
   instead would also hide a document with a mangled id from `check`."
  "*/*--*.md")

(defn- parse-or-skip
  "`(f)`, or nil when the file it parses is malformed. The whole-corpus
   loaders skip such a file so one bad document cannot break commands about
   other ones; `knot check` is what reports it."
  [f]
  (try (f) (catch Exception _ nil)))

(defn load-all-docs
  "Every document across every owner directory, for whole-project checks.
   Each is annotated with `:path` and `:owner-dir` — `check` reports the
   file it found a fault in, and compares the directory it was filed under
   against the `ticket` its own frontmatter claims."
  [docs-root]
  (let [root (fs/path docs-root)]
    (if-not (fs/directory? root)
      []
      (->> (fs/glob root corpus-glob)
           (sort-by str)
           (into [] (keep (fn [p]
                            (when-let [d (parse-or-skip #(ticket/parse (slurp (str p))))]
                              (assoc d
                                     :path      (str p)
                                     :owner-dir (str (fs/file-name (fs/parent p))))))))))))

(defn- read-frontmatter-head
  "The leading slice of `path` that is guaranteed to contain the whole
   frontmatter region, read a chunk at a time and stopped as soon as
   `ticket/frontmatter-complete?` says so. Reading a prefix and handing it
   to `ticket/parse` is what makes the metadata reader agree with the full
   one by construction: there is one implementation of the fence rules, not
   two that must be kept in step."
  [path]
  (with-open [rdr (io/reader (fs/file path))]
    (let [buf (char-array 8192)
          sb  (StringBuilder.)]
      (loop []
        (let [n (.read rdr buf)]
          (if (neg? n)
            (str sb)
            (do (.append sb buf 0 n)
                (if (ticket/frontmatter-complete? (str sb))
                  (str sb)
                  (recur)))))))))

(defn load-all-docs-meta
  "Every document's frontmatter and path, without its body. Reads each file
   only as far as the closing frontmatter fence, so a listing that needs a
   document's type does not pay for the prose underneath it — which on this
   corpus is the whole point, since documents exist to hold the material
   that was too big for a ticket body.

   Returns `{:frontmatter ... :path ... :owner-dir ...}` maps, deliberately
   without `:body`: a caller that needs one should say so by reaching for
   `load-all-docs` or `load-docs-for`."
  [docs-root]
  (let [root (fs/path docs-root)]
    (if-not (fs/directory? root)
      []
      (->> (fs/glob root corpus-glob)
           (sort-by str)
           (into [] (keep (fn [p]
                            (when-let [d (parse-or-skip #(ticket/parse (read-frontmatter-head p)))]
                              {:frontmatter (:frontmatter d)
                               :path        (str p)
                               :owner-dir   (str (fs/file-name (fs/parent p)))}))))))))

(defn load-docs-meta-for
  "One ticket's documents, frontmatter and path only, ordered by filename.
   The metadata sibling of `load-docs-for`, for a caller that needs a
   document's type and nothing else. The transition gates are that caller:
   they run on the write path, where parsing every body of a ticket's
   documents to read one field is the cost documents exist to avoid."
  [docs-root ticket-id]
  (let [d (owner-dir docs-root ticket-id)]
    (if-not (fs/directory? d)
      []
      (->> (fs/glob d "*.md")
           (sort-by fs/file-name)
           (mapv (fn [p]
                   {:frontmatter (:frontmatter (ticket/parse (read-frontmatter-head p)))
                    :path        (str p)}))))))

(defn- find-doc-path-anywhere
  "Any on-disk path carrying document `id`, under ANY owner directory. The
   document corpus is the whole `docs/` tree, so uniqueness has to be checked
   across it, as `ticket-file` spans live AND archive for tickets. A check
   scoped to one owner directory cannot see a same-id collision filed under
   a different owning ticket."
  [docs-root id]
  (let [root (fs/path docs-root)]
    (when (fs/directory? root)
      (first (map str (fs/glob root (str "*/" id "--*.md")))))))

(defn- validate-doc!
  "Refuse to write a document missing any required frontmatter field. The
   store is the boundary every write passes through, so the invariant holds
   here whether the caller is the CLI or a future one — `document add`
   checks `:type` but not `:title`, and a titleless document is addressable
   by nothing and names itself in no listing."
  [doc]
  (when-not (doc/valid? doc)
    (let [fm      (:frontmatter doc)
          missing (remove #(let [v (get fm %)]
                             (and (string? v) (not (str/blank? v))))
                          doc/required-fields)]
      (throw (ex-info (str "document is missing required frontmatter: "
                           (str/join ", " (map name missing)))
                      {:kind :invalid-document :missing (vec missing)})))))

(defn save-new-doc!
  "Create a document exclusively. Per attempt: mint an id via `(gen-id-fn)`,
   assemble `{:doc {:frontmatter ... :body ...}}` via `(build-fn id)`, reject
   the id if any owner directory already carries it, then open with
   `CREATE_NEW`. On either collision signal, regenerate and retry, bounded by
   `:max-retries` (default 10); on exhaustion throws `ex-info` with
   `{:kind :id-collision-exhausted}`, matching `save-new!`.

   Two guards, because they catch different things: the corpus-wide check
   catches a same-id document under a different owner, which `CREATE_NEW`
   cannot see because the target path differs; and `CREATE_NEW` catches the
   same-path race the check cannot, being time-of-check-to-time-of-use.
   Neither alone is sufficient.

   The corpus-wide check is the one deliberately unscoped cost here. It does
   not weaken the per-owner read invariant that governs the hot path (`show`,
   `document list`) — a create is not that path, and the check is one
   filename-only glob with no parsing.

   Returns the written path. `opts` is `{:now <iso-string?>
   :max-retries <int?>}`."
  [docs-root gen-id-fn build-fn {:keys [now max-retries]
                                 :or   {max-retries 10}}]
  (let [now* (or now (now-iso))]
    (loop [attempts 0
           last-id  nil]
      (if (>= attempts max-retries)
        (throw (ex-info "document id collision retry exhausted"
                        {:kind     :id-collision-exhausted
                         :attempts attempts
                         :last-id  last-id}))
        (let [id     (gen-id-fn)
              {:keys [doc]} (build-fn id)
              fm     (assoc (:frontmatter doc) :created now* :updated now*)
              target ^Path (fs/path (owner-dir docs-root (:ticket fm))
                                    (doc/filename id (:title fm)))
              doc*   (assoc doc :frontmatter fm)
              _      (validate-doc! doc*)
              bytes  (.getBytes ^String (ticket/render doc*)
                                StandardCharsets/UTF_8)]
          (if (or (find-doc-path-anywhere docs-root id)
                  (= ::collision (write-new! target bytes)))
            (recur (inc attempts) id)
            (str target)))))))

(defn- find-existing-doc-path
  "The on-disk path of document `id` under `ticket-id`, or nil."
  [docs-root ticket-id id]
  (let [d (owner-dir docs-root ticket-id)]
    (when (fs/directory? d)
      (first (map str (fs/glob d (str id "--*.md")))))))

(defn save-doc!
  "Replace a document that already exists. Refuses when no file carries `id`
   — creation is `save-new-doc!`, and an update that silently created would
   let a mistyped id produce a second document whose replaced body looks
   correct. The slug is recovered from the existing filename, so a retitle
   never renames and a replace stays one atomic write. `:created` is
   preserved; only `:updated` moves.

   The file written is `doc`'s own `:path` when it carries one — every
   loader annotates it, and `resolve-doc` therefore hands one back. Only
   when it does not is the path recomputed from the owning ticket. That
   order matters for a MISPLACED document: recomputing first treats the
   directory as authoritative, which inverts the rule that the `ticket`
   field is authoritative and the directory a mere locator, and makes a
   replace fail `not-found` on a document that plainly exists. Writing in
   place also keeps the replace to one operation — it does not quietly
   relocate the file, exactly as a retitle does not quietly rename it, so
   `check` goes on reporting the misplacement until someone moves it
   deliberately.

   Returns the written path. `opts` is `{:now <iso-string?>}`."
  [docs-root doc {:keys [now]}]
  (let [fm       (:frontmatter doc)
        {:keys [id ticket]} fm
        existing (or (:path doc)
                     (find-existing-doc-path docs-root ticket id))]
    (when-not existing
      (throw (ex-info (str "document not found: " id)
                      {:kind :not-found :input id})))
    (let [now*  (or now (now-iso))
          prior (:frontmatter (ticket/parse (slurp existing)))
          fm*   (assoc fm :created (:created prior) :updated now*)
          doc*  (assoc doc :frontmatter fm*)
          _     (validate-doc! doc*)
          bytes (.getBytes ^String (ticket/render doc*)
                           StandardCharsets/UTF_8)]
      (atomic-write! (fs/path existing) bytes)
      existing)))

(defn- doc-not-found!
  "Throw an `ex-info` reporting that no document matched `input`. Separate
   from `not-found!` only because that one's message names a ticket.

   When `input` is a full ticket id the message names the ticket command. That
   case is reachable precisely because a ticket id is no longer a document
   selector: nesting made it a prefix of every document the ticket owns, and
   resolving it to one of them would have been a guess. The shape test lives in
   `knot.ticket`, which owns it."
  [input]
  (throw (ex-info (if (ticket/id-shaped? input)
                    (str "document not found: " input
                         " — that is a ticket id; use `knot show " input "`")
                    (str "document not found: " input))
                  {:kind :not-found :input input})))

(defn- doc-id-prefix-match?
  "True when `input` is a segment-wise prefix of document id `did`.

   A document id is `<prefix>-<ticket-suffix>-d<tail>`, so a partial selector
   may truncate the owner AND the tail — `kp-01m2s4ec-d7f` for
   `kp-01m2s4ecygyc-d7f3k`. A plain string prefix cannot express that, because
   truncating the owner makes the rest of the string diverge, so the comparison
   is segment by segment.

   An input with anything other than three segments never matches. Two segments
   is a ticket id, and a ticket id is not a partial document id: it is a
   wrong-corpus call, and resolving it to that ticket's only document would be
   guessing on the caller's behalf."
  [input did]
  (let [in (str/split input #"-")
        d  (str/split (or did "") #"-")]
    (and (= 3 (count in))
         (= 3 (count d))
         (every? true? (map str/starts-with? d in)))))

(defn resolve-doc
  "Resolve `input` to a unique document. Three layers, named explicitly
   and not inherited: exact id, segment-wise id prefix, then
   owning-ticket-plus-title.
   `resolve-id`'s final layer splits on the first hyphen to recover a bare
   ULID and would mis-split a document id, so it is not reused.

   The third layer takes an optional owning ticket: with one, an exact title
   match within that ticket resolves, and two documents sharing a title there
   are ambiguous rather than first-match. Without one a title is not a
   selector at all: a title is unique to nothing on its own.

   An unparseable document file, one whose frontmatter does not parse or
   holds no keys, still competes at the id layers under the document id
   its filename carries: with other matches the input is ambiguous, and as
   the only match it throws the file's parse error. One whose filename
   carries no document id is skipped, and none competes at the title layer.

   Throws `ex-info` with `:kind :not-found` or `:kind :ambiguous`, or the
   parse error of an unparseable file that is the only match."
  ([docs-root input]
   (resolve-doc docs-root input nil))
  ([docs-root input ticket-id]
   (let [root  (fs/path docs-root)
         all   (if-not (fs/directory? root)
                 []
                 (->> (fs/glob root corpus-glob)
                      (sort-by str)
                      (into [] (keep (fn [p]
                                       (let [{d :ticket} (parse-file-reporting p)
                                             fid         (doc/id-of (str (fs/file-name p)))]
                                         (cond
                                           d   (assoc d
                                                      :path      (str p)
                                                      :owner-dir (str (fs/file-name (fs/parent p))))
                                           fid {:frontmatter {:id fid} ::unparseable (str p)})))))))
         by    (fn [pred] (vec (filter pred all)))
         id-of (fn [d] (get-in d [:frontmatter :id]))
         one   (fn [d] (if-let [bad (::unparseable d)] (parse-file bad) d))
         exact (by #(= input (id-of %)))]
     (if (= 1 (count exact))
       (one (first exact))
       (let [pre (by #(doc-id-prefix-match? input (id-of %)))]
         (case (count pre)
           1 (one (first pre))
           0 (let [by-title (if ticket-id
                              (by #(and (= ticket-id (get-in % [:frontmatter :ticket]))
                                        (= input (get-in % [:frontmatter :title]))))
                              [])]
               (case (count by-title)
                 1 (first by-title)
                 0 (doc-not-found! input)
                 (ambiguous! input by-title "document")))
           (ambiguous! input pre "document")))))))

(defn resolve-doc-by-type
  "Resolve the single document of `type` owned by `owner-id`.

   The fourth document selector, and the only one whose input is the OWNING
   TICKET rather than the document: it answers \"show me the spec of <ticket>\",
   which otherwise takes a list, an id read back by eye, and a second command.

   Resolves on exactly one match. Refuses with the candidates named on several,
   like every other ambiguous selector. On none it names the types the ticket
   DOES own, so the caller corrects in one step instead of listing to find out.

   Throws `ex-info` with `:kind :not-found` or `:kind :ambiguous`."
  [docs-root owner-id type]
  ;; Scoped like `show` and `document list`, so all three agree on ownership.
  (let [owned (filterv #(= owner-id (get-in % [:frontmatter :ticket]))
                       (load-docs-for docs-root owner-id))
        hits  (filterv #(= type (get-in % [:frontmatter :type])) owned)]
    (case (count hits)
      1 (first hits)
      0 (throw (ex-info (str "no " type " document on " owner-id
                             (if (seq owned)
                               (str "; it owns: "
                                    (str/join ", " (sort (distinct (keep #(get-in % [:frontmatter :type])
                                                                         owned)))))
                               "; it owns no documents"))
                        {:kind :not-found :input owner-id :type type}))
      (let [ids (mapv #(get-in % [:frontmatter :id]) hits)]
        (throw (ex-info (str "ambiguous: " (count ids) " " type " documents on " owner-id ": "
                             (str/join ", " ids))
                        {:kind :ambiguous :input owner-id :candidates ids}))))))

(defn delete-doc!
  "Unlink the document file at `path` and return the path string. A sibling
   of `delete!` and not a call to it: `delete!` is the ticket boundary,
   and the cascade tests redefine this one to inject a mid-cascade failure
   without also disarming ticket deletion."
  [path]
  (fs/delete path)
  (str path))
