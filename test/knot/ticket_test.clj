(ns knot.ticket-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.ticket :as ticket]))

(def crockford-base32-lower
  "Crockford base32, lowercase, with I L O U excluded."
  "0123456789abcdefghjkmnpqrstvwxyz")

(deftest generate-id-test
  (testing "id has the form <prefix>-<12 lowercase Crockford-base32 chars>"
    (let [id (ticket/generate-id "kno")
          alphabet (set crockford-base32-lower)]
      (is (re-matches #"kno-[0-9a-z]{12}" id))
      (is (every? alphabet (subs id 4)))
      (is (= 16 (count id)))))
  (testing "the alphabet excludes I, L, O, U (Crockford property)"
    (let [ids   (repeatedly 50 #(ticket/generate-id "p"))
          chars (set (mapcat #(seq (subs % 2)) ids))]
      (is (not-any? chars [\i \l \o \u]))))
  (testing "ids generated across millisecond boundaries are unique and sortable"
    (let [a (ticket/generate-id "p")
          _ (Thread/sleep 2)
          b (ticket/generate-id "p")
          _ (Thread/sleep 2)
          c (ticket/generate-id "p")]
      (is (= 3 (count (distinct [a b c]))))
      (is (neg? (compare a b)))
      (is (neg? (compare b c)))))
  (testing "the random suffix is not constant across calls"
    (let [last-two #(subs % (- (count %) 2))
          randoms  (set (map last-two (repeatedly 50 #(ticket/generate-id "p"))))]
      (is (> (count randoms) 1)
          "with 50 samples, the 2-char random suffix should produce more than one distinct value")))
  (testing "consecutive same-ms calls within a single process are collision-free"
    ;; Burst 200 ids back-to-back; same-ms collisions used to flake at 5+.
    (let [ids (vec (repeatedly 200 #(ticket/generate-id "p")))]
      (is (= 200 (count (distinct ids)))
          "monotonic factory must guarantee no intra-process same-ms collisions")
      ;; Sortability holds even within the same ms (rand bumps preserve order).
      (is (= ids (sort ids))
          "same-ms ids must remain monotonically sortable"))))

(deftest advance-id-state-test
  (let [advance @#'ticket/advance-id-state]
    (testing "nil last-state: emit fresh-rand at now-ms"
      (let [[new-state id] (advance nil 1000 7 "kno")]
        (is (= {:ts 1000 :rand 7} new-state))
        (is (re-matches #"kno-[0-9a-z]{12}" id))))

    (testing "now-ms > last.ts: emit fresh-rand at now-ms (random NOT carried)"
      (let [last-state     {:ts 1000 :rand 42}
            [new-state id] (advance last-state 2000 9 "kno")]
        (is (= {:ts 2000 :rand 9} new-state))
        (is (re-matches #"kno-[0-9a-z]{12}" id))))

    (testing "same-ms call bumps rand by 1 — fresh-rand parameter is ignored"
      (let [last-state {:ts 1000 :rand 5}
            [new-state _] (advance last-state 1000 999 "kno")]
        (is (= {:ts 1000 :rand 6} new-state)
            "rand must increment from last.rand, NOT replace with fresh-rand")))

    (testing "now-ms < last.ts (clock skew): treats as same-ms — bumps rand at last.ts"
      ;; Clocks can go backwards (NTP, daylight savings on misconfigured hosts).
      ;; Spec: "if now-ms ≤ last-ts, reuse last-ts and emit last-rand + 1".
      (let [last-state {:ts 5000 :rand 5}
            [new-state _] (advance last-state 1000 999 "kno")]
        (is (= {:ts 5000 :rand 6} new-state)
            "backward-clock case must reuse last.ts, not now-ms")))

    (testing "rand overflow: same-ms with last.rand=1023 bumps ts by 1, resets rand to 0"
      (let [last-state {:ts 1000 :rand 1023}
            [new-state _] (advance last-state 1000 42 "kno")]
        (is (= {:ts 1001 :rand 0} new-state))))

    (testing "overflow when ts already > now-ms (drift accumulated): keeps bumping"
      ;; Successive overflows under sustained same-ms burst — ts marches forward
      ;; relative to wall clock until wall clock catches up.
      (let [last-state {:ts 5000 :rand 1023}
            [new-state _] (advance last-state 1000 0 "kno")]
        (is (= {:ts 5001 :rand 0} new-state))))

    (testing "id format encodes (ts, rand) as <prefix>-<10ts><2rand>, lowercase Crockford"
      (let [[_ id] (advance nil 1 0 "kno")]
        (is (= "kno-000000000100" id)
            "ts=1, rand=0 → 10-char ts '0000000001' + 2-char rand '00'")))))

(deftest parse-test
  (testing "parses a file into :frontmatter and :body"
    (let [content "---\nid: kno-01abcdef0123\nstatus: open\n---\n\n# Title\n\nBody text.\n"
          {:keys [frontmatter body]} (ticket/parse content)]
      (is (= "kno-01abcdef0123" (:id frontmatter)))
      (is (= "open" (:status frontmatter)))
      (is (= "# Title\n\nBody text.\n" body)))))

(deftest render-test
  (testing "renders a ticket map back into a frontmatter+body string"
    (let [m {:frontmatter {:id "kno-01abcdef0123" :status "open"}
             :body "# Title\n\nBody text.\n"}
          s (ticket/render m)]
      (is (str/starts-with? s "---\n"))
      (is (str/includes? s "id: kno-01abcdef0123"))
      (is (str/includes? s "status: open"))
      (is (str/ends-with? s "# Title\n\nBody text.\n")))))

(deftest round-trip-preserves-unknown-keys-test
  (testing "unknown frontmatter keys survive parse → render → parse"
    (let [content (str "---\n"
                       "id: kno-01abcdef0123\n"
                       "status: open\n"
                       "experimental_field: hello\n"
                       "another_unknown: 42\n"
                       "---\n\n"
                       "# Title\n\n"
                       "Body text.\n")
          parsed (ticket/parse content)
          re-parsed (ticket/parse (ticket/render parsed))]
      (is (= "hello" (get-in re-parsed [:frontmatter :experimental_field])))
      (is (= 42 (get-in re-parsed [:frontmatter :another_unknown])))
      (is (= (:body parsed) (:body re-parsed))))))

(deftest round-trip-preserves-known-keys-test
  (testing "round-tripping a fully populated ticket preserves all keys"
    (let [original {:frontmatter {:id "kno-01abcdef0123"
                                  :title "Fully populated ticket"
                                  :status "open"
                                  :type "task"
                                  :priority 2
                                  :assignee "alice"
                                  :tags ["a" "b"]
                                  :deps ["kno-other"]
                                  :links []
                                  :created "2026-04-28T10:00:00Z"
                                  :updated "2026-04-28T10:00:00Z"
                                  :mode "hitl"}
                    :body "Description.\n"}
          rendered (ticket/render original)
          re-parsed (ticket/parse rendered)]
      (is (= (:body original) (:body re-parsed)))
      (doseq [k [:id :title :status :type :priority :assignee :tags :deps :links :created :updated :mode]]
        (is (= (get-in original [:frontmatter k])
               (get-in re-parsed [:frontmatter k]))
            (str "key " k " round-tripped"))))))

(deftest derive-slug-test
  (testing "basic title slugifies with hyphens between words"
    (is (= "fix-login-bug" (ticket/derive-slug "Fix login bug"))))
  (testing "punctuation maps to hyphens"
    (is (= "hello-world" (ticket/derive-slug "Hello, World!"))))
  (testing "runs of non-alphanumerics collapse to a single hyphen"
    (is (= "foo-bar" (ticket/derive-slug "foo---bar")))
    (is (= "a-b" (ticket/derive-slug "a !! b"))))
  (testing "leading and trailing non-alphanumerics are trimmed"
    (is (= "trim-me" (ticket/derive-slug "  trim me  ")))
    (is (= "edge" (ticket/derive-slug "---edge---"))))
  (testing "empty or all-stripped titles produce empty string"
    (is (= "" (ticket/derive-slug "")))
    (is (= "" (ticket/derive-slug "   ")))
    (is (= "" (ticket/derive-slug "!@#$%")))
    (is (= "" (ticket/derive-slug nil))))
  (testing "Unicode characters are stripped, not transliterated"
    (is (= "caf" (ticket/derive-slug "café")))
    (is (= "rsum" (ticket/derive-slug "résumé"))))
  (testing "numbers are preserved"
    (is (= "issue-123" (ticket/derive-slug "Issue 123"))))
  (testing "long titles truncate at the last hyphen ≤ 50"
    (let [title "this is a fairly long title that exceeds fifty characters in length"
          slug  (ticket/derive-slug title)]
      (is (<= (count slug) 50))
      (is (not (str/ends-with? slug "-")))
      (is (str/starts-with? slug "this-is-a-fairly-long-title")))))

(deftest derive-prefix-test
  (testing "multi-segment project name uses first letter of each segment"
    (is (= "mp" (ticket/derive-prefix "my-project"))))
  (testing "single-segment short name falls back to first 3 chars"
    (is (= "kno" (ticket/derive-prefix "knot"))))
  (testing "underscore acts as a segment separator"
    (is (= "abc" (ticket/derive-prefix "a_b_c"))))
  (testing "mixed dash/underscore separators"
    (is (= "fbb" (ticket/derive-prefix "foo-bar_baz"))))
  (testing "uppercase letters are lowercased"
    (is (= "hw" (ticket/derive-prefix "Hello-World"))))
  (testing "names shorter than 3 chars stay as-is"
    (is (= "ab" (ticket/derive-prefix "ab")))
    (is (= "x" (ticket/derive-prefix "x"))))
  (testing "spaces are treated as segment separators"
    (is (= "mp" (ticket/derive-prefix "My Project"))))
  (testing "leading/trailing whitespace yields a clean single-segment prefix"
    (is (= "foo" (ticket/derive-prefix " foo "))))
  (testing "empty string falls back to the literal default"
    (is (= "knot" (ticket/derive-prefix ""))))
  (testing "whitespace-only input falls back to the literal default"
    (is (= "knot" (ticket/derive-prefix "   "))))
  (testing "pure punctuation falls back to the literal default"
    (is (= "knot" (ticket/derive-prefix "!!!"))))
  (testing "non-ASCII chars act as separators (no transliteration)"
    (is (= "ca" (ticket/derive-prefix "café-app"))))
  (testing "result never contains hyphens or whitespace"
    (doseq [in ["My Project" " foo " "Hello-World" "a-b-c-d"]]
      (let [out (ticket/derive-prefix in)]
        (is (re-matches #"[a-z0-9]+" out)
            (str "expected [a-z0-9]+ for input " (pr-str in) ", got " (pr-str out)))))))

(deftest append-note-test
  (testing "appends a timestamped note block under an existing ## Notes section"
    (let [body  "# Title\n\n## Notes\n"
          out   (ticket/append-note body "2026-04-28T10:00:00Z" "First note.")]
      (is (str/includes? out "## Notes"))
      (is (str/includes? out "**2026-04-28T10:00:00Z**"))
      (is (str/includes? out "First note."))
      (is (str/ends-with? out "\n"))))

  (testing "creates ## Notes section at end of body when missing"
    (let [body "# Title\n\n## Description\n\nSome text.\n"
          out  (ticket/append-note body "2026-04-28T10:00:00Z" "First note.")]
      (is (str/includes? out "## Notes"))
      (is (str/includes? out "**2026-04-28T10:00:00Z**"))
      (is (str/includes? out "First note."))
      (is (str/includes? out "## Description"))
      (is (str/includes? out "Some text."))
      ;; original section preserved before Notes
      (is (< (str/index-of out "## Description") (str/index-of out "## Notes")))))

  (testing "appends multiple notes chronologically, preserving prior notes"
    (let [body "# Title\n\n## Notes\n"
          one  (ticket/append-note body "2026-04-28T10:00:00Z" "First.")
          two  (ticket/append-note one  "2026-04-28T11:00:00Z" "Second.")]
      (is (str/includes? two "**2026-04-28T10:00:00Z**"))
      (is (str/includes? two "**2026-04-28T11:00:00Z**"))
      (is (str/includes? two "First."))
      (is (str/includes? two "Second."))
      (is (< (str/index-of two "10:00:00") (str/index-of two "11:00:00"))
          "older note comes before the newer one")))

  (testing "leaves prior body content above Notes intact"
    (let [body "# Title\n\n## Description\n\nDesc.\n\n## Notes\n\n**2026-01-01T00:00:00Z**\n\nOlder.\n"
          out  (ticket/append-note body "2026-04-28T10:00:00Z" "Newer.")]
      (is (str/includes? out "Desc."))
      (is (str/includes? out "Older."))
      (is (str/includes? out "Newer."))
      (is (< (str/index-of out "Older.") (str/index-of out "Newer.")))))

  (testing "note content with internal newlines is preserved verbatim"
    (let [body "# Title\n\n## Notes\n"
          out  (ticket/append-note body "2026-04-28T10:00:00Z" "Line one.\nLine two.")]
      (is (str/includes? out "Line one.\nLine two."))))

  (testing "## NotesAndStuff is not treated as a Notes heading"
    ;; A heading whose label starts with `Notes` but continues with more
    ;; text must not be a false-positive. The append should create a
    ;; brand-new `## Notes` section instead of reusing the lookalike.
    (let [body "# Title\n\n## NotesAndStuff\n\nUnrelated.\n"
          out  (ticket/append-note body "2026-04-28T10:00:00Z" "New.")]
      (is (str/includes? out "## NotesAndStuff"))
      (is (str/includes? out "## Notes\n\n"))
      (is (< (str/index-of out "## NotesAndStuff")
             (str/index-of out "\n## Notes\n"))
          "the lookalike heading is preserved; a fresh ## Notes section is appended after it")))

  (testing "new note lands inside ## Notes even when later sections follow it"
    ;; A user may hand-edit a ticket so that some other `## ...` section
    ;; comes after Notes. The new note must still land inside Notes,
    ;; not after the trailing section.
    (let [body "# Title\n\n## Notes\n\nA.\n\n## Other\n\nLast.\n"
          out  (ticket/append-note body "2026-04-28T10:00:00Z" "NEW.")
          notes-pos (str/index-of out "## Notes")
          new-pos   (str/index-of out "NEW.")
          other-pos (str/index-of out "## Other")
          last-pos  (str/index-of out "Last.")]
      (is (and notes-pos new-pos other-pos last-pos)
          "all anchors should still be present")
      (is (< notes-pos new-pos other-pos last-pos)
          "order: Notes heading → new note → ## Other → Last."))))

(deftest latest-note-content-test
  (testing "returns nil when body is nil or has no Notes section"
    (is (nil? (ticket/latest-note-content nil)))
    (is (nil? (ticket/latest-note-content "")))
    (is (nil? (ticket/latest-note-content "## Description\n\nNo notes here.\n"))))

  (testing "returns the content of a single note"
    (let [body (ticket/append-note "" "2026-04-29T10:00:00Z" "shipped in #482")]
      (is (= "shipped in #482" (ticket/latest-note-content body)))))

  (testing "returns the content of the most recent note when multiple notes exist"
    (let [body (-> ""
                   (ticket/append-note "2026-04-28T10:00:00Z" "first note")
                   (ticket/append-note "2026-04-29T10:00:00Z" "second note")
                   (ticket/append-note "2026-04-30T10:00:00Z" "latest note"))]
      (is (= "latest note" (ticket/latest-note-content body)))))

  (testing "ignores `## ` headings that follow the Notes section"
    (let [body (str (ticket/append-note "" "2026-04-30T10:00:00Z" "summary text")
                    "\n## Other\n\nSome other content.\n")]
      (is (= "summary text" (ticket/latest-note-content body)))))

  (testing "returns nil when the Notes section exists but has no `**iso**` block"
    (is (nil? (ticket/latest-note-content "## Notes\n\nfree-form text without a stamp.\n"))))

  (testing "bold-only lines inside note content (e.g. **Caveat:**) are NOT mistaken for note headers"
    (let [body (ticket/append-note ""
                                   "2026-04-30T10:00:00Z"
                                   "Closed because it duplicates kno-xyz.\n\n**Caveat:**\n\nWatch the rollback case.")]
      (is (= "Closed because it duplicates kno-xyz.\n\n**Caveat:**\n\nWatch the rollback case."
             (ticket/latest-note-content body))
          "the timestamp regex must require ISO shape, not just any **...** line")))

  (testing "only ISO-8601 timestamps qualify as note headers"
    (let [body "## Notes\n\n**Not a date**\n\nbody for the bogus header\n\n**2026-04-30T10:00:00Z**\n\nreal close summary\n"]
      (is (= "real close summary" (ticket/latest-note-content body))
          "non-ISO bold strings are ignored; the real timestamp wins"))))

(deftest body-sections-test
  (testing "each `## ` heading becomes a slug key holding the markdown below it"
    (let [body "## Description\n\nWhat it does.\n\n## Design\n\nHow it does it.\n"]
      (is (= {"description" "\n\nWhat it does.\n\n"
              "design"      "\n\nHow it does it.\n"}
             (ticket/body-sections body)))))
  (testing "headings slugify like titles do"
    (let [body "## User Stories\n\n- one\n"]
      (is (= ["user-stories"] (keys (ticket/body-sections body))))))
  (testing "preamble before the first heading lands under the empty-string key"
    (let [body "Intro line.\n\n## Notes\n\nA note.\n"]
      (is (= {""      "Intro line.\n\n"
              "notes" "\n\nA note.\n"}
             (ticket/body-sections body)))))
  (testing "a body with no headings is all preamble"
    (is (= {"" "Just prose.\n"} (ticket/body-sections "Just prose.\n"))))
  (testing "a blank preamble is omitted rather than emitted empty"
    (is (= ["description"]
           (keys (ticket/body-sections "## Description\n\nX.\n")))))
  (testing "empty and nil bodies produce an empty map"
    (is (= {} (ticket/body-sections "")))
    (is (= {} (ticket/body-sections nil))))
  (testing "`### ` subheadings stay inside their parent section"
    (let [body "## Design\n\n### Step one\n\nDo it.\n"]
      (is (= {"design" "\n\n### Step one\n\nDo it.\n"}
             (ticket/body-sections body)))))
  (testing "repeated headings concatenate rather than clobber"
    (let [body "## Notes\n\nfirst\n\n## Notes\n\nsecond\n"]
      (is (= {"notes" "\n\nfirst\n\n\n\nsecond\n"}
             (ticket/body-sections body)))))
  (testing "sections keep body order"
    (let [body "## Zed\n\nz\n\n## Alpha\n\na\n"]
      (is (= ["zed" "alpha"] (keys (ticket/body-sections body))))))
  (testing "a heading with no slug-able characters folds into the preamble key"
    (let [body "## !!!\n\nstray\n"]
      (is (= {"" "\n\nstray\n"} (ticket/body-sections body))))))

(deftest reserved-section-owners-test
  (testing "the table lists every reserved heading in render order"
    (is (= ["Acceptance Criteria" "Blockers" "Blocking" "Children" "Linked" "Documents"]
           (mapv :heading ticket/reserved-section-owners)))
    (is (= ticket/reserved-section-names
           (mapv :heading ticket/reserved-section-owners))))
  (testing "reserved-section-owner looks a heading up; unknown headings are nil"
    (is (= "deps" (:field (ticket/reserved-section-owner "Blockers"))))
    (is (nil? (ticket/reserved-section-owner "Description"))))
  (testing "source names the field a stored section comes from, or the inverse it is read from"
    (is (= "the deps field" (ticket/reserved-section-source "Blockers")))
    (is (= "other tickets' deps" (ticket/reserved-section-source "Blocking")))
    (is (= "other tickets' parent" (ticket/reserved-section-source "Children")))
    (is (= "the links field" (ticket/reserved-section-source "Linked")))
    (is (= "the acceptance field" (ticket/reserved-section-source "Acceptance Criteria")))
    (is (= "each document's ticket field" (ticket/reserved-section-source "Documents"))
        "the one inverse whose other side is not a ticket supplies its own phrase"))
  (testing "provenance is the comment show prints under each derived heading"
    (is (= "<!-- from frontmatter acceptance; edit with --add-ac / --ac -->"
           (ticket/reserved-section-provenance "Acceptance Criteria")))
    (is (= "<!-- from frontmatter deps; edit with knot dep -->"
           (ticket/reserved-section-provenance "Blockers")))
    (is (= "<!-- inverse of other tickets' deps; edit with knot dep on the blocked ticket -->"
           (ticket/reserved-section-provenance "Blocking")))
    (is (= "<!-- inverse of other tickets' parent; edit with --parent on the child -->"
           (ticket/reserved-section-provenance "Children")))
    (is (= "<!-- from frontmatter links; edit with knot link -->"
           (ticket/reserved-section-provenance "Linked")))
    (is (= "<!-- derived from each document's ticket field; edit with knot document add -->"
           (ticket/reserved-section-provenance "Documents")))))

(deftest section-breaking-heading-test
  (testing "the first H1 or H2 line, trailing whitespace trimmed"
    (is (= "## Problem" (ticket/section-breaking-heading "Intro\n\n## Problem  \n\nIt broke.\n")))
    (is (= "# Title" (ticket/section-breaking-heading "# Title\n## Later\n"))))
  (testing "### and deeper never end a section; neither does a heading mid-line"
    (is (nil? (ticket/section-breaking-heading "### Step one\n\nDo it.\n")))
    (is (nil? (ticket/section-breaking-heading "see ## Problem above"))))
  (testing "nil and empty fragments carry no heading"
    (is (nil? (ticket/section-breaking-heading nil)))
    (is (nil? (ticket/section-breaking-heading "")))))

(deftest reserved-sections-test
  (testing "a bare reserved heading is found, in table order"
    (is (= ["Blockers" "Children"]
           (ticket/reserved-sections "## Children\n\n- a\n\n## Blockers\n\n- b\n"))))
  (testing "show's (d/t) progress suffix on Children is stripped before matching"
    (is (= ["Children"]
           (ticket/reserved-sections "## Children (2/3)\n\n- a\n")))
    (is (= ["Children"]
           (ticket/reserved-sections "## Children (0/12)  \n\n- a\n"))))
  (testing "a heading merely containing a reserved name is not reserved"
    (is (= [] (ticket/reserved-sections "## Children of the revolution\n\ntext\n")))
    (is (= [] (ticket/reserved-sections "## Known Blockers\n\ntext\n")))
    (is (= [] (ticket/reserved-sections "## Children (draft)\n\ntext\n"))))
  (testing "### and deeper never start a section, so they are not reserved"
    (is (= [] (ticket/reserved-sections "## Design\n\n### Children\n\n- a\n"))))
  (testing "nil and empty bodies carry nothing"
    (is (= [] (ticket/reserved-sections nil)))
    (is (= [] (ticket/reserved-sections "")))))

(deftest duplicate-sections-test
  (testing "a heading repeated verbatim is reported once, in first-appearance order"
    (is (= ["Design" "Description"]
           (ticket/duplicate-sections
            "## Design\n\na\n\n## Description\n\nb\n\n## Design\n\nc\n\n## Description\n\nd\n"))))
  (testing "headings that slugify alike are duplicates: body-sections concatenates them"
    (is (= ["Description"]
           (ticket/duplicate-sections "## Description\n\na\n\n## description\n\nb\n")))
    (is (= ["User Stories"]
           (ticket/duplicate-sections "## User Stories\n\na\n\n## User  stories\n\nb\n")))
    (is (= ["User Stories"]
           (ticket/duplicate-sections "## User Stories\n\na\n\n## User-Stories\n\nb\n"))))
  (testing "headings that slugify differently are not duplicates"
    (is (= [] (ticket/duplicate-sections "## Design\n\na\n\n## Design notes\n\nb\n"))))
  (testing "a heading repeated at ### or deeper never started a section"
    (is (= [] (ticket/duplicate-sections "## Design\n\n### Notes\n\na\n\n### Notes\n\nb\n"))))
  (testing "nil and empty bodies carry nothing"
    (is (= [] (ticket/duplicate-sections nil)))
    (is (= [] (ticket/duplicate-sections "")))))

(deftest fenced-code-block-test
  (testing "an H1 or H2 line inside a fenced code block does not break the section"
    (is (nil? (ticket/section-breaking-heading "```sh\n# a shell comment\necho hi\n```\n")))
    (is (nil? (ticket/section-breaking-heading "~~~\n## Project\n~~~\n")))
    (is (nil? (ticket/section-breaking-heading "   ```\n## Project\n   ```\n"))
        "a fence may be indented up to three spaces"))
  (testing "a fence closes only on a run of its own character, at least as long"
    (is (nil? (ticket/section-breaking-heading "````\n```\n## X\n````\n")))
    (is (nil? (ticket/section-breaking-heading "```\n~~~\n## X\n```\n")))
    (is (nil? (ticket/section-breaking-heading "```\n``` not a close\n## X\n```\n"))))
  (testing "a heading after the fence closes is found"
    (is (= "## B" (ticket/section-breaking-heading "```\n## A\n```\n## B\n"))))
  (testing "lines that are not fences open nothing"
    (is (= "## X" (ticket/section-breaking-heading "    ```\n## X\n"))
        "four spaces of indent is an indented code line, not a fence")
    (is (= "## X" (ticket/section-breaking-heading "``` a`b\n## X\n"))
        "a backtick fence's info string holds no backtick")
    (is (= "## X" (ticket/section-breaking-heading "``\n## X\n``\n"))
        "two backticks are not a fence"))
  (testing "body-sections keeps a fenced ## line inside its section"
    (is (= {"description" "\n\n```\n## Project\nfoo\n```\n\ntail\n\n"
            "notes"       "\n\nn\n"}
           (ticket/body-sections
            "## Description\n\n```\n## Project\nfoo\n```\n\ntail\n\n## Notes\n\nn\n"))))
  (testing "reserved-sections and duplicate-sections skip fenced lines"
    (is (= [] (ticket/reserved-sections "## Description\n\n```\n## Children\n```\n")))
    (is (= [] (ticket/duplicate-sections
               "## Description\n\n~~~\n## Description\n~~~\n"))))
  (testing "append-note finds the real Notes section and lands after a fence inside it"
    (is (= (str "## Description\n\n```\n## Notes\n```\n\n"
                "## Notes\n\n**t1**\n\n```\n## X\n```\n\n**t2**\n\nnew\n")
           (ticket/append-note
            "## Description\n\n```\n## Notes\n```\n\n## Notes\n\n**t1**\n\n```\n## X\n```\n"
            "t2" "new")))))

(deftest fenced-scanner-edges-test
  (testing "a lone \\r, U+0085 or U+2028 ends a line, as the multiline regexes read it"
    (is (= "## Notes" (ticket/section-breaking-heading "x\r## Notes\ry")))
    (is (= "## Notes" (ticket/section-breaking-heading "## Notes\u0085x")))
    (is (= "## Notes" (ticket/section-breaking-heading "x\u2028## Notes")))
    (is (= "## B" (ticket/section-breaking-heading "```\r\n## A\r\n```\r\n## B\r\n"))))
  (testing "section-region ends a section only at a line body-sections calls a heading"
    (let [body "## Description\n\nold\n\n## \n\ntail\n\n## Design\n\nd\n"]
      (is (= {:start 0 :end (str/index-of body "## Design")}
             (ticket/section-region body "Description"))))))

(deftest open-fence-test
  (testing "the line that opened a fence left open at the end, trailing space trimmed"
    (is (= "```sh" (ticket/open-fence "```sh  \necho hi\n")))
    (is (= "````" (ticket/open-fence "````\n```\n")))
    (is (= "~~~" (ticket/open-fence "```\nx\n```\n~~~\n"))))
  (testing "nil when every fence closes, or there is none"
    (is (nil? (ticket/open-fence "```\n## X\n```\n")))
    (is (nil? (ticket/open-fence "plain text")))
    (is (nil? (ticket/open-fence "")))
    (is (nil? (ticket/open-fence nil)))))

(deftest remove-unfenced-lines-test
  (let [comment? #(str/starts-with? % "#")]
    (testing "drops each matching line outside a fence, terminator included"
      (is (= "keep\nalso\n" (ticket/remove-unfenced-lines comment? "# a\nkeep\n# b\nalso\n")))
      (is (= "keep\n" (ticket/remove-unfenced-lines comment? "keep\n# last")))
      (is (= "x\r\ny" (ticket/remove-unfenced-lines comment? "# a\r\nx\r\ny"))))
    (testing "keeps a matching line inside a fence"
      (is (= "```sh\n# shell comment\necho hi\n```\n"
             (ticket/remove-unfenced-lines comment? "# header\n```sh\n# shell comment\necho hi\n```\n# after\n"))))
    (testing "a fence left open keeps every line after its opener"
      (is (= "```\n# kept\n" (ticket/remove-unfenced-lines comment? "# h\n```\n# kept\n"))))
    (testing "nil reads as the empty string"
      (is (= "" (ticket/remove-unfenced-lines comment? nil))))))
