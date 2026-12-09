(ns knot.acceptance-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.acceptance :as acceptance]))

(deftest render-section-test
  (testing "empty/nil acceptance returns empty string (no header)"
    (is (= "" (acceptance/render-section nil)))
    (is (= "" (acceptance/render-section []))))

  (testing "renders a numbered `N. [ ] / N. [x]` checklist with leading blank-line separator"
    (is (= (str "\n## Acceptance Criteria\n"
                "<!-- from frontmatter acceptance; edit with --add-ac / --ac -->"
                "\n\n1. [ ] foo\n2. [x] bar\n")
           (acceptance/render-section [{:title "foo" :done false}
                                       {:title "bar" :done true}]))))

  (testing "the ordinal is the 1-based number --ac and --remove-ac accept"
    (let [out (acceptance/render-section [{:title "a" :done false}
                                          {:title "b" :done false}
                                          {:title "c" :done false}])]
      (is (str/includes? out "3. [ ] c")))))

(deftest from-titles-test
  (testing "lifts a vector of titles into structured entries with done:false"
    (is (= [{:title "a" :done false}
            {:title "b" :done false}]
           (acceptance/from-titles ["a" "b"]))))

  (testing "trims whitespace and drops blank/nil entries"
    (is (= [{:title "x" :done false}]
           (acceptance/from-titles ["  x  " "" nil "   "]))))

  (testing "returns nil when the seq has no usable titles"
    (is (nil? (acceptance/from-titles [])))
    (is (nil? (acceptance/from-titles nil)))
    (is (nil? (acceptance/from-titles ["" "  "])))))

(deftest parse-body-section-test
  (testing "returns nil when the body has no `## Acceptance Criteria` section"
    (is (nil? (acceptance/parse-body-section "")))
    (is (nil? (acceptance/parse-body-section "## Description\n\nfoo\n"))))

  (testing "extracts `- [ ]` / `- [x]` items as structured entries"
    (let [body "## Description\n\nDesc.\n\n## Acceptance Criteria\n\n- [ ] first\n- [x] second\n- [ ] third\n"]
      (is (= [{:title "first"  :done false}
              {:title "second" :done true}
              {:title "third"  :done false}]
             (acceptance/parse-body-section body)))))

  (testing "handles uppercase X and trims surrounding whitespace from titles"
    (let [body "## Acceptance Criteria\n\n- [X] DONE\n- [ ]   spaced  \n"]
      (is (= [{:title "DONE"   :done true}
              {:title "spaced" :done false}]
             (acceptance/parse-body-section body)))))

  (testing "lifts plain `- title` bullets as undone criteria"
    (let [body "## Acceptance Criteria\n\n- A real criterion in plain-bullet form\n- Another one\n"]
      (is (= [{:title "A real criterion in plain-bullet form" :done false}
              {:title "Another one"                            :done false}]
             (acceptance/parse-body-section body)))))

  (testing "ignores non-bullet prose lines inside the AC section"
    (let [body "## Acceptance Criteria\n\n- [ ] valid checkbox\nstray prose line\nNo bullet here\n- [x] also valid\n"]
      (is (= [{:title "valid checkbox" :done false}
              {:title "also valid"     :done true}]
             (acceptance/parse-body-section body)))))

  (testing "stops at the next `## ` section heading"
    (let [body "## Acceptance Criteria\n\n- [ ] in scope\n\n## Notes\n\n- [ ] out of scope\n"]
      (is (= [{:title "in scope" :done false}]
             (acceptance/parse-body-section body)))))

  (testing "a fenced ## line inside the section does not end it"
    (let [body "## Acceptance Criteria\n\n```\n## X\n```\n- [ ] after the fence\n"]
      (is (= [{:title "after the fence" :done false}]
             (acceptance/parse-body-section body)))))

  (testing "AC section with no checkbox items returns nil (nothing to migrate)"
    (let [body "## Acceptance Criteria\n\n(none yet)\n"]
      (is (nil? (acceptance/parse-body-section body))))))

(deftest strip-body-section-test
  (testing "removes the `## Acceptance Criteria` section in place"
    (let [body "## Description\n\nDesc.\n\n## Acceptance Criteria\n\n- [ ] item\n\n## Notes\n\nNote.\n"
          out  (acceptance/strip-body-section body)]
      (is (str/includes? out "## Description"))
      (is (str/includes? out "## Notes"))
      (is (not (str/includes? out "## Acceptance Criteria")))
      (is (not (str/includes? out "- [ ] item")))))

  (testing "no-op when the body has no AC section"
    (let [body "## Description\n\nDesc.\n"]
      (is (= body (acceptance/strip-body-section body)))))

  (testing "AC section is the only content -> body becomes empty-ish"
    (let [body "## Acceptance Criteria\n\n- [ ] item\n"
          out  (acceptance/strip-body-section body)]
      (is (not (str/includes? out "## Acceptance Criteria")))
      (is (not (str/includes? out "item")))))

  (testing "is idempotent: stripping twice yields the same result"
    (let [body "## Description\n\nD.\n\n## Acceptance Criteria\n\n- [ ] x\n"
          once (acceptance/strip-body-section body)
          twice (acceptance/strip-body-section once)]
      (is (= once twice)))))

(deftest complete?-test
  (testing "vacuously true on empty/nil"
    (is (true? (acceptance/complete? nil)))
    (is (true? (acceptance/complete? []))))

  (testing "true when every entry is :done"
    (is (true? (acceptance/complete? [{:title "a" :done true}
                                      {:title "b" :done true}]))))

  (testing "false when at least one entry is undone"
    (is (false? (acceptance/complete? [{:title "a" :done true}
                                       {:title "b" :done false}])))
    (is (false? (acceptance/complete? [{:title "a" :done false}])))))

(deftest progress-test
  (testing "[0 0] on empty/nil"
    (is (= [0 0] (acceptance/progress nil)))
    (is (= [0 0] (acceptance/progress []))))

  (testing "[done total] counts"
    (is (= [0 1] (acceptance/progress [{:title "a" :done false}])))
    (is (= [1 1] (acceptance/progress [{:title "a" :done true}])))
    (is (= [1 3] (acceptance/progress [{:title "a" :done true}
                                       {:title "b" :done false}
                                       {:title "c" :done false}])))
    (is (= [3 3] (acceptance/progress [{:title "a" :done true}
                                       {:title "b" :done true}
                                       {:title "c" :done true}])))))

(deftest open-titles-test
  (testing "empty seq on empty/nil"
    (is (= [] (acceptance/open-titles nil)))
    (is (= [] (acceptance/open-titles []))))

  (testing "returns titles of unchecked entries in original order"
    (is (= ["b" "d"]
           (acceptance/open-titles [{:title "a" :done true}
                                    {:title "b" :done false}
                                    {:title "c" :done true}
                                    {:title "d" :done false}]))))

  (testing "empty seq when all entries are done"
    (is (= []
           (acceptance/open-titles [{:title "a" :done true}
                                    {:title "b" :done true}])))))

(deftest migrate-ticket-test
  (testing "lifts body AC into frontmatter and strips the section"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"}
                  :body        "## Description\n\nD.\n\n## Acceptance Criteria\n\n- [ ] foo\n- [x] bar\n"}
          out    (acceptance/migrate-ticket ticket)]
      (is (= [{:title "foo" :done false}
              {:title "bar" :done true}]
             (get-in out [:frontmatter :acceptance])))
      (is (not (str/includes? (:body out) "## Acceptance Criteria")))
      (is (str/includes? (:body out) "## Description"))))

  (testing "returns the input unchanged when there is no AC section to migrate (idempotent)"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"}
                  :body        "## Description\n\nD.\n"}]
      (is (= ticket (acceptance/migrate-ticket ticket)))))

  (testing "already-migrated ticket (frontmatter has :acceptance, body has no section) is unchanged"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"
                                :acceptance [{:title "x" :done true}]}
                  :body        "## Description\n\nD.\n"}]
      (is (= ticket (acceptance/migrate-ticket ticket)))))

  (testing "appends legacy entries after the frontmatter criteria, each keeping its done state"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"
                                :acceptance [{:title "keep" :done true}]}
                  :body        "## Acceptance Criteria\n\n- [ ] one\n- [x] two\n"}
          out    (acceptance/migrate-ticket ticket)]
      (is (= [{:title "keep" :done true}
              {:title "one" :done false}
              {:title "two" :done true}]
             (get-in out [:frontmatter :acceptance])))
      (is (not (str/includes? (:body out) "## Acceptance Criteria")))))

  (testing "skips a legacy entry whose title a frontmatter criterion already carries, keeping that criterion's done state"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"
                                :acceptance [{:title "same" :done false}]}
                  :body        "## Acceptance Criteria\n\n- [x] same\n- [ ] new\n"}
          out    (acceptance/migrate-ticket ticket)]
      (is (= [{:title "same" :done false}
              {:title "new" :done false}]
             (get-in out [:frontmatter :acceptance])))))

  (testing "keeps repeated legacy titles when the frontmatter holds no criteria"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"}
                  :body        "## Acceptance Criteria\n\n- [ ] dup\n- [x] dup\n"}]
      (is (= [{:title "dup" :done false}
              {:title "dup" :done true}]
             (get-in (acceptance/migrate-ticket ticket) [:frontmatter :acceptance])))))

  (testing "leaves a body untouched when a code fence opened in the section is never closed"
    (let [ticket {:frontmatter {:id "kno-A" :title "T"}
                  :body        (str "## Acceptance Criteria\n\n- [ ] one\n\n~~~\nopen\n\n"
                                    "## Design\n\nkeep me\n")}]
      (is (= ticket (acceptance/migrate-ticket ticket))))))

(deftest resolve-index-test
  (testing "an all-digits argument is a 1-based ordinal"
    (let [ac [{:title "a" :done false}
              {:title "b" :done false}
              {:title "c" :done false}]]
      (is (= 0 (acceptance/resolve-index ac "1")))
      (is (= 2 (acceptance/resolve-index ac "3")))))

  (testing "anything else is an exact, case-sensitive title match"
    (let [ac [{:title "Foo" :done false}
              {:title "bar" :done false}]]
      (is (= 1 (acceptance/resolve-index ac "bar")))
      (is (nil? (acceptance/resolve-index ac "foo")))
      (is (nil? (acceptance/resolve-index ac "ghost")))))

  (testing "an out-of-range ordinal resolves to nothing"
    (let [ac [{:title "a" :done false}]]
      (is (nil? (acceptance/resolve-index ac "2")))
      (is (nil? (acceptance/resolve-index ac "0")))))

  (testing "an all-digits title is unreachable by title — the ordinal wins"
    (let [ac [{:title "2" :done false}
              {:title "b" :done false}]]
      (is (= 1 (acceptance/resolve-index ac "2"))
          "\"2\" addresses the second entry, not the entry titled \"2\"")
      (is (= 0 (acceptance/resolve-index ac "1"))
          "the digit-titled entry is still reachable by its own ordinal")))

  (testing "empty/nil acceptance resolves nothing"
    (is (nil? (acceptance/resolve-index nil "1")))
    (is (nil? (acceptance/resolve-index [] "anything")))))

(deftest resolve-indices-test
  (let [ac [{:title "dup" :done false}
            {:title "b" :done false}
            {:title "dup" :done true}]]
    (testing "a title names every entry carrying it, in list order"
      (is (= [0 2] (acceptance/resolve-indices ac "dup")))
      (is (= [1] (acceptance/resolve-indices ac "b"))))
    (testing "an ordinal names at most one entry"
      (is (= [2] (acceptance/resolve-indices ac "3")))
      (is (= [] (acceptance/resolve-indices ac "4"))))
    (testing "nothing matched is empty, not nil"
      (is (= [] (acceptance/resolve-indices ac "ghost")))
      (is (= [] (acceptance/resolve-indices nil "1"))))))
