(ns knot.ticket
  "Pure module: frontmatter parse↔render, ID generation, slug derivation,
   prefix derivation, schema validation. No I/O."
  (:require [clj-yaml.core :as yaml]
            [clojure.string :as str]))

(def ^:private crockford-alphabet
  "Crockford base32, lowercase. I L O U are excluded."
  "0123456789abcdefghjkmnpqrstvwxyz")

(def ^:private timestamp-chars 10)
(def ^:private random-chars 2)

(defn- encode-base32
  "Encode `n` as `width` lowercase Crockford-base32 chars, MSB first."
  [n width]
  (loop [remaining n
         left      width
         acc       ()]
    (if (zero? left)
      (apply str acc)
      (recur (bit-shift-right remaining 5)
             (dec left)
             (cons (.charAt crockford-alphabet (bit-and remaining 0x1f)) acc)))))

(defn- encode-timestamp
  "Encode a millisecond timestamp as a 10-char Crockford-base32 string."
  [millis]
  (encode-base32 millis timestamp-chars))

(def ^:private random-space
  "Number of distinct values representable in `random-chars` (2) chars of
   Crockford base32 — 32^2 = 1024."
  (long (Math/pow 32 random-chars)))

(defn- format-id
  "Format `[ts rand]` as `<prefix>-<10ts><2rand>` in lowercase Crockford."
  [prefix ts rand-val]
  (str prefix "-" (encode-timestamp ts) (encode-base32 rand-val random-chars)))

(defn- advance-id-state
  "Pure ULID-monotonic state transition. Given the prior `state`
   (`{:ts <ms> :rand <0..1023>}` or nil), the current `now-ms`, an
   externally-supplied `fresh-rand` in `[0, 1024)`, and a `prefix`,
   return `[new-state id]`.

   Rules (matches the standard ULID monotonic spec):
     - nil state, or `now-ms > last.ts`: emit `(now-ms, fresh-rand)`.
     - `now-ms ≤ last.ts` (same-ms or backward clock skew): reuse
       `last.ts`, emit `last.rand + 1`. Ignores `fresh-rand`.
     - On rand-space overflow (`last.rand = 1023`), bump ts by 1 and
       reset rand to 0.

   Pure: takes randomness as input; no clock or atom access."
  [state now-ms fresh-rand prefix]
  (let [{:keys [ts rand]} state
        [ts* rand*] (cond
                      (nil? state)     [now-ms fresh-rand]
                      (> now-ms ts)    [now-ms fresh-rand]
                      (< (inc rand) random-space) [ts (inc rand)]
                      :else            [(inc ts) 0])]
    [{:ts ts* :rand rand*} (format-id prefix ts* rand*)]))

(defonce ^:private id-state
  ;; Holds the last `(ts, rand)` emitted by `generate-id`. `defonce` keeps
  ;; state stable across REPL reloads so the monotonic invariant survives
  ;; recompilation.
  (atom nil))

(defn id-shaped?
  "True when `s` looks like a full ticket id: `<prefix>-<12 Crockford base32>`.

   Exposed so the DOCUMENT resolver can recognise a wrong-corpus selector and
   point at `knot show`, without copying this grammar into `knot.store`. The
   mirror of `doc/owner-of`, which does the same in the other direction."
  [s]
  (boolean (and (string? s) (re-matches #"[a-z0-9]+-[0-9a-z]{12}" s))))

(defn random-suffix
  "`width` lowercase Crockford-base32 chars, drawn at random.

   Exposed for the document id, whose suffix is random where a ticket's is
   monotonic. A counter would collide when two agents add a document to one
   ticket at once, and again when two branches each add one and git merges them
   with no conflict. Random suffixes are why ticket ids do not have that
   problem, and documents inherit it."
  [width]
  (encode-base32 (long (rand (Math/pow 32 width))) width))

(defn generate-id
  "Generate a new ticket id of the form `<prefix>-<10 timestamp + 2 random>`.
   Within a single process the factory is monotonic (ULID spec): same-ms
   bursts are deterministically collision-free by incrementing the random
   tail rather than redrawing it."
  [prefix]
  (let [now   (System/currentTimeMillis)
        fresh (rand-int random-space)
        ;; advance-id-state is pure, so running it inside swap! is safe
        ;; even when CAS retries.
        {:keys [ts rand]} (swap! id-state
                                 (fn [s]
                                   (first (advance-id-state s now fresh prefix))))]
    (format-id prefix ts rand)))

(def ^:private fence "---")
(def ^:private fence-open "---\n")
(def ^:private fence-close "\n---\n")

(defn- parse-frontmatter
  "Parse a YAML frontmatter block, already stripped of its fences, into a
   map. Key order from the source is preserved."
  [yaml-text]
  (or (yaml/parse-string yaml-text) {}))

(defn frontmatter-complete?
  "True when `s` already holds the whole frontmatter region, so parsing `s`
   yields the same `:frontmatter` as parsing the full file `s` is a prefix
   of. Lets a reader stop early without restating the fence rules — a
   second implementation of them drifts, and the drift is silent: the
   permissive reader reports frontmatter the rest of the tool cannot see."
  [s]
  (or (not (str/starts-with? s fence-open))
      (some? (str/index-of s fence-close (count fence-open)))))

(defn parse
  "Parse the contents of a ticket file into `{:frontmatter <map> :body <string>}`.
   The file is expected to start with `---\\n`, contain YAML frontmatter, then a
   line `---`, then the markdown body. If the file does not start with `---`,
   the entire content is treated as body. The frontmatter map preserves the
   key order from the source YAML."
  [s]
  (if-not (str/starts-with? s fence-open)
    {:frontmatter {} :body s}
    (let [after-open (subs s (count fence-open))
          close-idx  (str/index-of after-open fence-close)]
      (if (nil? close-idx)
        {:frontmatter {} :body s}
        (let [yaml-text (subs after-open 0 close-idx)
              body      (subs after-open (+ close-idx (count fence-close)))
              body      (cond-> body
                          (str/starts-with? body "\n") (subs 1))
              fm        (parse-frontmatter yaml-text)]
          {:frontmatter fm
           :body        body})))))

(defn render
  "Render a `{:frontmatter <map> :body <string>}` ticket back to file contents.
   Frontmatter is YAML; body is appended verbatim after the closing `---`."
  [{:keys [frontmatter body]}]
  (let [yaml-text (yaml/generate-string frontmatter
                                        :dumper-options {:flow-style :block})]
    (str fence "\n" yaml-text fence "\n\n" body)))

(def ^:private slug-max-len 50)

(defn derive-slug
  "Derive a filename slug from a ticket title.
   Steps: lowercase → strip non-ASCII (no transliteration) →
   non-alphanumerics → single hyphen → collapse hyphen runs →
   trim edges → truncate to ≤50 chars at the last hyphen-boundary.
   Returns \"\" on empty or all-stripped input."
  [title]
  (if (or (nil? title) (str/blank? title))
    ""
    (let [ascii   (str/replace (str/lower-case title) #"[^\x00-\x7f]+" "")
          hyphen  (str/replace ascii #"[^a-z0-9]+" "-")
          trimmed (-> hyphen
                      (str/replace #"^-+" "")
                      (str/replace #"-+$" ""))]
      (if (<= (count trimmed) slug-max-len)
        trimmed
        (let [head (subs trimmed 0 slug-max-len)
              cut  (str/last-index-of head "-")]
          (if cut
            (subs head 0 cut)
            head))))))

(defn- fence-opener
  "The fence `line` opens, as `[char run-length]`, or nil when it opens
   none. CommonMark's rule: three or more backticks or tildes, indented
   at most three spaces; a backtick fence's info string holds no backtick."
  [line]
  (when-let [[_ run info] (re-matches #" {0,3}(`{3,}|~{3,})(.*)" line)]
    (when-not (and (= \` (first run)) (str/includes? info "`"))
      [(first run) (count run)])))

(defn- closes-fence?
  "Whether `line` closes the fence `[ch n]` opened: a run of `ch` at least
   `n` long, indented at most three spaces, with only whitespace after."
  [[ch n] line]
  (when-let [[_ run] (re-matches #" {0,3}(`{3,}|~{3,})[ \t]*" line)]
    (and (= ch (first run)) (>= (count run) n))))

(defn- scan-fences
  "Walk `s` line by line under CommonMark's fenced-code-block rule.
   Returns `{:unfenced [{:start :end :line} ...] :open-fence <line or nil>}`:
   every line outside a fence with the offset it starts at and the offset
   past its line terminator (the end of `s` for a last line without one),
   and the line that opened a fence still open at the end of `s`. Fence
   delimiter lines count as fenced. A line ends where a `(?m)` regex says
   one does: at `\\r\\n`, `\\n`, `\\r`, U+0085, U+2028 or U+2029."
  [s]
  (let [m (re-matcher #"\r\n|[\n\r\u0085\u2028\u2029]" s)]
    (loop [pos 0 fence nil opener nil out []]
      (if (> pos (count s))
        {:unfenced out :open-fence opener}
        (let [found? (.find m pos)
              line   (subs s pos (if found? (.start m) (count s)))
              next   (if found? (.end m) (inc (count s)))]
          (cond
            (and fence (closes-fence? fence line)) (recur next nil nil out)
            fence                                  (recur next fence opener out)
            :else (if-let [f (fence-opener line)]
                    (recur next f line out)
                    (recur next nil nil (conj out {:start pos :end (min next (count s)) :line line})))))))))

(defn open-fence
  "The line that opened a fenced code block `fragment` leaves open at its
   end, trailing whitespace trimmed, or nil when every fence closes."
  [fragment]
  (some-> (:open-fence (scan-fences (or fragment ""))) str/trimr))

(defn remove-unfenced-lines
  "`s` without each line outside a fenced code block whose text `pred`
   matches, each removed with its line terminator. Lines and fences are
   the ones `scan-fences` reads, so a fence left open keeps every line
   after its opener."
  [pred s]
  (let [s    (or s "")
        cuts (filter (comp pred :line) (:unfenced (scan-fences s)))]
    (apply str (map #(subs s %1 %2)
                    (cons 0 (map :end cuts))
                    (concat (map :start cuts) [(count s)])))))

(def ^:private body-heading-pat
  ;; A `## ` heading line: group 1 is the heading text, trailing
  ;; whitespace excluded. `### ` does not match, so subheadings stay
  ;; inside their parent section.
  #"## +(.+?)[ \t]*")

(defn- body-headings
  "The `## ` heading lines of `body` outside fenced code blocks, in body
   order, each `{:start :end :text}`: the line's offsets and its
   `body-heading-pat` heading text."
  [body]
  (keep (fn [{:keys [start line]}]
          (when-let [[_ text] (re-matches body-heading-pat line)]
            {:start start :end (+ start (count line)) :text text}))
        (:unfenced (scan-fences body))))

(defn section-region
  "Locate the first `## <heading>` line of `body` outside a fenced code
   block, `heading` matched verbatim with only horizontal whitespace
   after it. Returns `{:start :end}`, where `:end` is the start of the
   next heading `body-sections` splits on, or `(count body)`; nil when no
   line matches."
  [body heading]
  (let [pat (re-pattern (str "## " (java.util.regex.Pattern/quote heading) "[ \\t]*"))
        h2s (filter #(re-matches body-heading-pat (:line %))
                    (:unfenced (scan-fences body)))
        [hit & more] (drop-while #(not (re-matches pat (:line %))) h2s)]
    (when hit
      {:start (:start hit) :end (or (:start (first more)) (count body))})))

(defn body-sections
  "Split a ticket `body` into a map of section slug -> the raw markdown
   below that section's `## ` heading, in body order. Slugs come from
   `derive-slug`, so `## User Stories` keys `\"user-stories\"`. Any text
   before the first heading lands under `\"\"`; a blank preamble is
   omitted. Values are the raw substring between the heading line and
   the next `## ` heading; nothing is trimmed or normalized. A `## ` line
   inside a fenced code block is not a heading. Repeated headings (and
   headings that slugify to `\"\"`) concatenate rather than clobber.
   Empty/nil bodies give `{}`."
  [body]
  (let [body*    (or body "")
        add      (fn [m k s] (update m k #(if % (str % s) s)))
        [acc k pos] (reduce (fn [[acc k pos] {:keys [start end text]}]
                              [(add acc k (subs body* pos start))
                               (derive-slug text)
                               end])
                            [(array-map) "" 0]
                            (body-headings body*))
        sections (add acc k (subs body* pos))]
    (cond-> sections
      (str/blank? (get sections "")) (dissoc ""))))

(def reserved-section-owners
  "The `## ` headings `show` synthesizes rather than reads, in render
   order, each with the flag that writes it. A row names where `show`
   reads it from in one of two ways: `:field`, plus `:inverse?` on the two
   read backwards from other tickets' fields — `Blocking` is other
   tickets' deps, `Children` other tickets' parent; or `:source`, a
   ready-made phrase, for the one row whose other side is not a ticket at
   all. A body that carries one of these headings duplicates what it names
   and drifts from it, so the write surface refuses them and `check` flags
   the ones already stored. Every message about a reserved section formats
   from this table."
  [{:heading "Acceptance Criteria" :field "acceptance" :writer "--add-ac / --ac"}
   {:heading "Blockers"  :field "deps"   :writer "knot dep"}
   {:heading "Blocking"  :field "deps"   :writer "knot dep on the blocked ticket" :inverse? true}
   {:heading "Children"  :field "parent" :writer "--parent on the child"         :inverse? true}
   {:heading "Linked"    :field "links"  :writer "knot link"}
   ;; `:field`/`:inverse?` are absent rather than unread: both describe a
   ;; TICKET's frontmatter field, and this section is derived from another
   ;; corpus entirely. `:source` says so directly, where the generic
   ;; phrasing would have produced "other tickets' ticket".
   {:heading "Documents" :writer "knot document add"
    :source "each document's ticket field"}])

(def reserved-section-names
  "The `:heading` column of `reserved-section-owners`, in its order."
  (mapv :heading reserved-section-owners))

(defn reserved-section-owner
  "The `reserved-section-owners` row for `heading`, nil when it is not
   reserved."
  [heading]
  (some #(when (= heading (:heading %)) %) reserved-section-owners))

(defn reserved-section-source
  "Where `show` reads the reserved `heading` from, as a noun phrase:
   `the deps field` for a stored field, `other tickets' deps` for an
   inverse. A row carrying `:source` supplies the phrase itself, for the
   inverse whose other side is not a ticket."
  [heading]
  (let [{:keys [field inverse? source]} (reserved-section-owner heading)]
    (cond
      source   source
      inverse? (str "other tickets' " field)
      :else    (str "the " field " field"))))

(defn reserved-section-provenance
  "The HTML comment `show` prints under the reserved `heading`: the
   section is derived, not stored, and the comment says so where an
   agent reads the render while staying invisible where a human views
   the markdown."
  [heading]
  (let [{:keys [field inverse? writer source]} (reserved-section-owner heading)]
    (str "<!-- "
         (if source
           (str "derived from " source)
           (str (if inverse? "inverse of other tickets' " "from frontmatter ")
                field))
         "; edit with " writer " -->")))

(def ^:private children-progress-suffix-pat
  ;; The ` (d/t)` rollup `show` appends to `## Children`. Stripped before
  ;; a heading is compared with the reserved names, so the rendered form
  ;; an agent pastes back is caught along with the bare one.
  #" \(\d+/\d+\)$")

(defn reserved-sections
  "The `reserved-section-names` `body` carries as `## ` headings, in
   `reserved-section-names` order. Compares the heading text exactly —
   not its slug — after stripping the ` (d/t)` progress suffix `show`
   renders on `Children`, so `## Children (2/3)` is reserved and
   `## Children of X` is not. `body-sections` keys on the slug of the
   full text instead; the two agree for every reserved name and differ
   only on case, punctuation and that suffix."
  [body]
  (let [present (into #{}
                      (map #(str/replace (:text %) children-progress-suffix-pat ""))
                      (body-headings (or body "")))]
    (filterv present reserved-section-names)))

(def ^:private section-breaking-heading-pat
  ;; An H1 or H2 line, matched against lines outside a fence. `## ` opens
  ;; the sections `body-sections` splits on; H1 joins it so the rule stays
  ;; one sentence: the title is the ticket's H1, knot's sections are its H2s.
  #"#{1,2} .*")

(defn section-breaking-heading
  "The first line of `fragment` that would end the section it is written
   into, an H1 or H2 heading outside a fenced code block with trailing
   whitespace trimmed, or nil when every heading outside a fence is
   `### ` or deeper. The sectional write paths refuse through this
   before touching a file."
  [fragment]
  (some->> (:unfenced (scan-fences (or fragment "")))
           (some #(re-matches section-breaking-heading-pat (:line %)))
           str/trimr))

(defn duplicate-sections
  "The `## ` headings `body` carries more than once, in first-appearance
   order, each reported by its first spelling. Compares `derive-slug` of
   the heading text — the key `body-sections` files each section under —
   so `## Description` and `## description` are one duplicated section:
   `body-sections` concatenates them rather than clobbering, which is
   what makes the duplication invisible downstream. A heading repeated at
   `### ` or deeper is not one: it never started a section."
  [body]
  (let [headings (mapv :text (body-headings (or body "")))
        freqs    (frequencies (map derive-slug headings))]
    (second
     (reduce (fn [[seen out :as acc] heading]
               (let [slug (derive-slug heading)]
                 (if (or (seen slug) (= 1 (freqs slug)))
                   acc
                   [(conj seen slug) (conj out heading)])))
             [#{} []]
             headings))))

(def ^:private notes-heading "## Notes")

(defn- note-block
  "Format a note as a `**<iso>**\\n\\n<content>` block (no trailing newline)."
  [iso content]
  (str "**" iso "**\n\n" content))

(defn- notes-region
  "Locate the `## Notes` section in `body` through `section-region`.
   Returns `{:start <heading-start> :end <section-end>}` or nil when no
   heading matches. Only horizontal whitespace may follow `Notes`, so it
   never matches `## NotesAndStuff` or `### Notes`."
  [body]
  (section-region body "Notes"))

(defn append-note
  "Append a timestamped note (`**<iso>**\\n\\n<content>`) under the body's
   `## Notes` section. Creates the section at the end of the body when
   missing. The note always lands inside the Notes section even when
   other `## ...` sections follow it. The returned body always ends with
   a single trailing newline."
  [body iso content]
  (let [body* (or body "")
        block (note-block iso content)]
    (if-let [{:keys [start end]} (notes-region body*)]
      (let [head     (subs body* 0 start)
            section  (subs body* start end)
            tail     (subs body* end)
            ;; trim trailing whitespace from the section so the new block
            ;; has a predictable separator regardless of how the existing
            ;; section ended (`## Notes\n`, `## Notes\n\n`, or with prior
            ;; notes).
            section* (str/replace section #"\s+$" "")
            ;; one trailing newline when Notes is the last section; a
            ;; blank-line separator before the next section otherwise.
            sep-tail (if (str/blank? tail) "\n" "\n\n")]
        (str head section* "\n\n" block sep-tail tail))
      (let [head (str/replace body* #"\s+$" "")
            sep  (if (str/blank? head) "" "\n\n")]
        (str head sep notes-heading "\n\n" block "\n")))))

(defn latest-note-content
  "Extract the content of the most recent note under `## Notes` in `body`.
   Returns nil when there is no `## Notes` section or no `**<iso>**`
   block within it. Notes are stored as `**<iso>**\\n\\n<content>` and
   appended in chronological order, so the last block is the newest.
   The returned string is whitespace-trimmed.

   The header regex requires an ISO-8601 timestamp (`YYYY-MM-DDT...`) so
   that standalone bold lines inside note content (e.g. `**Caveat:**`,
   `**TODO:**`) are not misread as note headers — the append-note format
   always emits an ISO timestamp, so this matches the actual contract."
  [body]
  (when-let [{:keys [start end]} (notes-region (or body ""))]
    (let [section (subs body start end)
          m       (re-matcher #"(?m)^\*\*(\d{4}-\d{2}-\d{2}T[^*\n]+)\*\*\s*$" section)
          last-after (loop [last-end nil]
                       (if (.find m)
                         (recur (.end m))
                         last-end))]
      (when last-after
        (let [content (subs section last-after)
              trimmed (str/trim content)]
          (when (seq trimmed) trimmed))))))

(def ^:private prefix-fallback
  "Literal default used when a directory name yields no alphanumeric content
   (empty, whitespace-only, or pure punctuation)."
  "knot")

(defn derive-prefix
  "Derive a project shortcode from a directory name.
   Splits on any run of non-alphanumerics and takes the first letter of
   each segment, lowercased. With a single segment, falls back to the
   first 3 chars. With no alphanumeric content (empty, whitespace, or
   pure punctuation), falls back to the literal `prefix-fallback`.
   Always returns a non-empty `[a-z0-9]+` string — guarantees IDs and
   filenames never start with `-` or contain a space."
  [dir-name]
  (let [lower    (some-> dir-name str/lower-case)
        segments (when lower
                   (->> (str/split lower #"[^a-z0-9]+")
                        (remove empty?)))]
    (cond
      (empty? segments)      prefix-fallback
      (= 1 (count segments)) (let [s (first segments)]
                               (subs s 0 (min 3 (count s))))
      :else                  (apply str (map first segments)))))
