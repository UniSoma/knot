(ns knot.cli-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as cheshire]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.check :as check]
            [knot.cli :as cli]
            [knot.config :as config]
            [knot.git :as git]
            [knot.store :as store]
            [knot.test-support :refer [with-tmp]]
            [knot.ticket :as ticket]
            [knot.version :as version]))

(defn- ctx [project-root]
  (merge (config/defaults)
         {:project-root project-root
          :prefix       "kno"
          :now          "2026-04-28T10:00:00Z"
          :assignee     nil}))

(defn- droot
  "The default document corpus root for a sandbox project. `:docs-dir` is
   nil in these tests, so this is what `store/docs-root` resolves to."
  [tmp]
  (store/docs-root tmp ".tickets" nil))

(deftest create-cmd-test
  (testing "create with a title writes a ticket file under .tickets/"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Fix login bug"})]
        (is (fs/exists? path))
        (is (str/includes? path ".tickets"))
        (is (str/ends-with? path "--fix-login-bug.md")))))

  (testing "the new ticket has the expected frontmatter"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Fix login bug"})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--fix-login-bug\.md")
                        second)
            loaded (store/load-one tmp ".tickets" id)
            fm     (:frontmatter loaded)]
        (is (= id (:id fm)))
        (is (= "open" (:status fm)))
        (is (= "task" (:type fm)))
        (is (= 2 (:priority fm)))
        (is (= "hitl" (:mode fm)))
        (is (= "2026-04-28T10:00:00Z" (:created fm)))
        (is (= "2026-04-28T10:00:00Z" (:updated fm))))))

  (testing "the title is in frontmatter and the body has no empty section placeholders"
    (with-tmp tmp
      (let [path    (cli/create-cmd (ctx tmp) {:title "Fix login bug"})
            content (slurp path)]
        (is (str/includes? content "title: Fix login bug"))
        (is (not (str/includes? content "## Description")))
        (is (not (str/includes? content "## Design")))
        (is (not (str/includes? content "## Acceptance Criteria"))))))

  (testing "supplied --description writes a ## Description section"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "T" :description "Some text."})
            body (slurp path)]
        (is (str/includes? body "## Description"))
        (is (str/includes? body "Some text.")))))

  (testing "supplied --design writes its body section"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp)
                                 {:title       "T"
                                  :design      "Design notes."})
            body (slurp path)]
        (is (str/includes? body "## Design"))
        (is (str/includes? body "Design notes.")))))

  (testing "--acceptance writes the frontmatter list (NOT a body section)"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp)
                                   {:title      "T"
                                    :acceptance ["First criterion"
                                                 "Second criterion"]})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--t\.md")
                        second)
            loaded (store/load-one tmp ".tickets" id)
            fm     (:frontmatter loaded)
            body   (:body loaded)]
        (is (= [{:title "First criterion"  :done false}
                {:title "Second criterion" :done false}]
               (:acceptance fm))
            "frontmatter carries the structured list, each entry done:false")
        (is (not (str/includes? body "## Acceptance Criteria"))
            "the body never carries an Acceptance Criteria section"))))

  (testing "--acceptance synthesizes the section under `knot show`"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp)
                                   {:title      "T"
                                    :acceptance ["Ship it"]})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--t\.md")
                        second)
            shown  (cli/show-cmd (ctx tmp) {:id id})]
        (is (str/includes? shown "## Acceptance Criteria"))
        (is (str/includes? shown "1. [ ] Ship it")))))

  (testing "explicit --type/--priority/--assignee/--parent/--tags/--external-ref are stored"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp)
                                   {:title         "Hello"
                                    :type          "bug"
                                    :priority      0
                                    :assignee      "alice"
                                    :parent        "kno-other"
                                    :tags          ["a" "b"]
                                    :external-ref  ["JIRA-1" "JIRA-2"]})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--hello\.md")
                        second)
            loaded (store/load-one tmp ".tickets" id)
            fm     (:frontmatter loaded)]
        (is (= "bug" (:type fm)))
        (is (= 0 (:priority fm)))
        (is (= "alice" (:assignee fm)))
        (is (= "kno-other" (:parent fm)))
        (is (= ["a" "b"] (vec (:tags fm))))
        (is (= ["JIRA-1" "JIRA-2"] (vec (:external_refs fm)))))))

  (testing "empty title produces a bare <id>.md filename"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title ""})]
        (is (some #{".tickets"} (map str (fs/components path))))
        (is (re-matches #"kno-[0-9a-z]{12}\.md" (str (fs/file-name path)))))))

  (testing "rendered frontmatter has stable, human-readable key order (id first, title second)"
    (with-tmp tmp
      (let [path  (cli/create-cmd (ctx tmp) {:title "T"
                                             :assignee "alice"
                                             :tags ["a"]
                                             :parent "kno-other"
                                             :external-ref ["X"]})
            lines (str/split-lines (slurp path))
            ;; first line is the opening fence; second line is the first key
            first-keys (->> lines
                            (drop 1)
                            (take-while #(not= "---" %))
                            (map #(re-find #"^[a-z_]+" %))
                            vec)]
        (is (= "id" (first first-keys)))
        (is (= ["id" "title" "status" "type" "priority" "mode" "created" "updated"]
               (vec (take 8 first-keys))))))))

(deftest create-cmd-json-test
  (testing "create-cmd with :json? returns a v0.3 success-envelope JSON string for the new ticket"
    (with-tmp tmp
      (let [out    (cli/create-cmd (ctx tmp) {:title "Fix login bug" :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (string? (get-in parsed [:data :id])))
        (is (str/starts-with? (get-in parsed [:data :id]) "kno-"))
        (is (= "Fix login bug" (get-in parsed [:data :title])))
        (is (= "open" (get-in parsed [:data :status])))
        (is (contains? (:data parsed) :body)
            "single-ticket envelope includes the body")
        (is (not (contains? parsed :meta))
            "create emits no :meta slot")))))

(defn- create-id [path slug-pat]
  (->> (fs/file-name path)
       (re-matches (re-pattern (str "(.+)--" slug-pat "\\.md")))
       second))

(deftest create-cmd-deps-test
  (testing "--deps with a full existing id stores the canonical id in :deps"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (create-id target-path "target")
            new-path    (cli/create-cmd (ctx tmp)
                                        {:title "New" :dep [target-id]})
            new-id      (create-id new-path "new")
            loaded      (store/load-one tmp ".tickets" new-id)]
        (is (= [target-id] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "--deps with a missing id preserves it verbatim (lenient forward ref)"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp)
                                   {:title "New" :dep ["kno-ghost"]})
            new-id (create-id path "new")
            loaded (store/load-one tmp ".tickets" new-id)]
        (is (= ["kno-ghost"] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "--deps canonicalizes resolved ids and preserves unresolved verbatim"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (create-id target-path "target")
            ;; partial id (post-prefix ULID prefix) should resolve
            partial     (subs target-id (count "kno-") (+ (count "kno-") 6))
            path        (cli/create-cmd
                         (ctx tmp)
                         {:title "New" :dep [partial "kno-ghost"]})
            new-id      (create-id path "new")
            loaded      (store/load-one tmp ".tickets" new-id)]
        (is (= [target-id "kno-ghost"]
               (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "--deps with full + partial id resolving to same ticket dedupes (first wins)"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (create-id target-path "target")
            partial     (subs target-id (count "kno-") (+ (count "kno-") 6))
            path        (cli/create-cmd
                         (ctx tmp)
                         {:title "New" :dep [target-id partial target-id]})
            new-id      (create-id path "new")
            loaded      (store/load-one tmp ".tickets" new-id)]
        (is (= [target-id]
               (vec (get-in loaded [:frontmatter :deps]))))))))

(deftest create-cmd-links-test
  (testing "--links writes the canonical id on the new ticket and reciprocates on the target"
    (with-tmp tmp
      (let [a-path (cli/create-cmd (ctx tmp) {:title "A"})
            b-path (cli/create-cmd (ctx tmp) {:title "B"})
            a-id   (create-id a-path "a")
            b-id   (create-id b-path "b")
            new-path (cli/create-cmd (ctx tmp)
                                     {:title "New" :link [a-id b-id]})
            new-id (create-id new-path "new")
            loaded-new (store/load-one tmp ".tickets" new-id)
            loaded-a   (store/load-one tmp ".tickets" a-id)
            loaded-b   (store/load-one tmp ".tickets" b-id)]
        (is (= [a-id b-id]
               (vec (get-in loaded-new [:frontmatter :links])))
            "new ticket carries both link targets")
        (is (= [new-id]
               (vec (get-in loaded-a [:frontmatter :links])))
            "target A links back to the new ticket")
        (is (= [new-id]
               (vec (get-in loaded-b [:frontmatter :links])))
            "target B links back to the new ticket"))))

  (testing "--links with a missing target throws :not-found and writes no file"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [before (set (fs/list-dir (fs/path tmp ".tickets")))]
        (try
          (cli/create-cmd (ctx tmp) {:title "New" :link ["kno-ghost"]})
          (is false "expected :not-found ex-info")
          (catch clojure.lang.ExceptionInfo e
            (is (= :not-found (:kind (ex-data e))))))
        (is (= before (set (fs/list-dir (fs/path tmp ".tickets"))))
            "no ticket file was written"))))

  (testing "--links with an ambiguous partial throws :ambiguous and writes no file"
    (with-tmp tmp
      ;; deliberately seed two tickets so a short partial is ambiguous
      (let [_ (cli/create-cmd (ctx tmp) {:title "A"})
            _ (cli/create-cmd (ctx tmp) {:title "B"})
            before (set (fs/list-dir (fs/path tmp ".tickets")))]
        (try
          ;; bare prefix with no characters → matches every ticket
          (cli/create-cmd (ctx tmp) {:title "New" :link ["kno-"]})
          (is false "expected :ambiguous ex-info")
          (catch clojure.lang.ExceptionInfo e
            (is (= :ambiguous (:kind (ex-data e))))))
        (is (= before (set (fs/list-dir (fs/path tmp ".tickets"))))
            "no ticket file was written"))))

  (testing "--deps X --links X records both relationships against the same ticket"
    (with-tmp tmp
      (let [t-path  (cli/create-cmd (ctx tmp) {:title "Target"})
            t-id    (create-id t-path "target")
            new-path (cli/create-cmd (ctx tmp)
                                     {:title "New"
                                      :dep  [t-id]
                                      :link [t-id]})
            new-id  (create-id new-path "new")
            loaded-new (store/load-one tmp ".tickets" new-id)
            loaded-t   (store/load-one tmp ".tickets" t-id)]
        (is (= [t-id] (vec (get-in loaded-new [:frontmatter :deps]))))
        (is (= [t-id] (vec (get-in loaded-new [:frontmatter :links]))))
        (is (= [new-id] (vec (get-in loaded-t [:frontmatter :links])))
            "target reciprocates the link only (not also a dep)")
        (is (nil? (get-in loaded-t [:frontmatter :deps]))
            "target dep list is unchanged"))))

  (testing "--links with full + partial id resolving to same ticket dedupes (first wins)"
    (with-tmp tmp
      (let [t-path (cli/create-cmd (ctx tmp) {:title "Target"})
            t-id   (create-id t-path "target")
            partial (subs t-id (count "kno-") (+ (count "kno-") 6))
            new-path (cli/create-cmd (ctx tmp)
                                     {:title "New"
                                      :link [t-id partial t-id]})
            new-id (create-id new-path "new")
            loaded-new (store/load-one tmp ".tickets" new-id)
            loaded-t   (store/load-one tmp ".tickets" t-id)]
        (is (= [t-id] (vec (get-in loaded-new [:frontmatter :links]))))
        (is (= [new-id] (vec (get-in loaded-t [:frontmatter :links])))
            "target reciprocates exactly once, regardless of dupes on input"))))

  (testing "--link to an archived target reciprocates without unarchiving"
    (with-tmp tmp
      (let [t-path     (cli/create-cmd (ctx tmp) {:title "Target"})
            t-id       (create-id t-path "target")
            closed-path (cli/close-cmd (ctx tmp) {:id t-id})
            _ (assert (some #{"archive"} (map str (fs/components closed-path)))
                      "precondition: target was archived on close")
            new-path   (cli/create-cmd (ctx tmp) {:title "Linker" :link [t-id]})
            new-id     (create-id new-path "linker")
            t-after    (store/load-one tmp ".tickets" t-id)]
        (is (= [new-id] (vec (get-in t-after [:frontmatter :links])))
            "archived target gets the reciprocal link")
        (is (= "closed" (get-in t-after [:frontmatter :status]))
            "archived target keeps its terminal status (no reopen)")
        (let [archive-files (set (map (comp str fs/file-name)
                                      (fs/list-dir (fs/path tmp ".tickets" "archive"))))]
          (is (some #(str/includes? % t-id) archive-files)
              "archived target file remains under .tickets/archive/"))))))

(deftest create-cmd-rollback-on-recip-failure-test
  (testing "a reciprocal write failure rolls back: new ticket deleted, applied recip links reverted"
    (with-tmp tmp
      (let [a-path (cli/create-cmd (ctx tmp) {:title "A"})
            b-path (cli/create-cmd (ctx tmp) {:title "B"})
            a-id   (create-id a-path "a")
            b-id   (create-id b-path "b")
            before (set (fs/list-dir (fs/path tmp ".tickets")))
            ;; first save! is the recip to A, second is the recip to B
            recip-count (atom 0)
            orig-save store/save!]
        (with-redefs [store/save!
                      (fn [project-root tickets-dir id slug ticket save-opts]
                        (swap! recip-count inc)
                        (if (and (= 2 @recip-count)
                                 (= id b-id))
                          (throw (ex-info "simulated reciprocal write failure"
                                          {:simulated true}))
                          (orig-save project-root tickets-dir id slug ticket save-opts)))]
          (try
            (cli/create-cmd (ctx tmp)
                            {:title "New" :link [a-id b-id]})
            (is false "expected exception")
            (catch clojure.lang.ExceptionInfo e
              (is (:simulated (ex-data e))
                  "original failure propagates loudly"))))
        (is (= before (set (fs/list-dir (fs/path tmp ".tickets"))))
            "new ticket file deleted on rollback (no extra files)")
        (let [a-loaded (store/load-one tmp ".tickets" a-id)
              b-loaded (store/load-one tmp ".tickets" b-id)]
          (is (nil? (get-in a-loaded [:frontmatter :links]))
              "A's reciprocal link was reverted")
          (is (nil? (get-in b-loaded [:frontmatter :links]))
              "B never had a link to revert"))))))

(deftest create-cmd-deps-links-json-test
  (testing "create --json with --deps and --links returns final state, no :meta slot"
    (with-tmp tmp
      (let [a-path (cli/create-cmd (ctx tmp) {:title "A"})
            b-path (cli/create-cmd (ctx tmp) {:title "B"})
            a-id   (create-id a-path "a")
            b-id   (create-id b-path "b")
            out    (cli/create-cmd
                    (ctx tmp)
                    {:title "New"
                     :dep   [a-id]
                     :link  [b-id]
                     :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (not (contains? parsed :meta))
            "create still emits no :meta slot, even with deps/links")
        (is (= [a-id] (get-in parsed [:data :deps]))
            ":data.deps reflects the resolved dep")
        (is (= [b-id] (get-in parsed [:data :links]))
            ":data.links reflects the resolved link")))))

(deftest create-cmd-rel-order-test
  (testing ":rel-order drives strict-failure left-to-right across --dep and --link"
    (with-tmp tmp
      ;; seed two tickets so a bare prefix is ambiguous
      (let [_ (cli/create-cmd (ctx tmp) {:title "A"})
            _ (cli/create-cmd (ctx tmp) {:title "B"})]
        (testing "link-missing before dep-ambiguous → :not-found wins"
          (try
            (cli/create-cmd (ctx tmp)
                            {:title     "N"
                             :rel-order [[:link "kno-ghost"] [:dep "kno-"]]})
            (is false "expected ex-info")
            (catch clojure.lang.ExceptionInfo e
              (is (= :not-found (:kind (ex-data e)))))))
        (testing "dep-ambiguous before link-missing → :ambiguous wins"
          (try
            (cli/create-cmd (ctx tmp)
                            {:title     "N"
                             :rel-order [[:dep "kno-"] [:link "kno-ghost"]]})
            (is false "expected ex-info")
            (catch clojure.lang.ExceptionInfo e
              (is (= :ambiguous (:kind (ex-data e)))))))
        (testing "no file is written for either failed call"
          (let [files (->> (fs/list-dir (fs/path tmp ".tickets"))
                           (map (comp str fs/file-name)))]
            (is (= 2 (count files))
                "still only the two seed tickets")))))))

(deftest create-cmd-title-in-frontmatter-test
  (testing "title is written into frontmatter (not just into the body H1)"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Fix login bug"})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--fix-login-bug\.md")
                        second)
            loaded (store/load-one tmp ".tickets" id)]
        (is (= "Fix login bug" (:title (:frontmatter loaded)))))))

  (testing "title appears in frontmatter at position 2 (right after id)"
    (with-tmp tmp
      (let [path  (cli/create-cmd (ctx tmp) {:title "Hello"})
            lines (str/split-lines (slurp path))
            first-keys (->> lines
                            (drop 1)
                            (take-while #(not= "---" %))
                            (map #(re-find #"^[a-z_]+" %))
                            vec)]
        (is (= "id"    (nth first-keys 0)))
        (is (= "title" (nth first-keys 1)))))))

(deftest create-cmd-body-no-h1-test
  (testing "body does NOT contain a synthesized `# <title>` H1 line"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Fix login bug"})
            body (:body (ticket/parse (slurp path)))]
        (is (not (str/includes? body "# Fix login bug"))
            "no H1 in the body — title lives in frontmatter only"))))

  (testing "with no section flags, the body is empty (no synthesized header)"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Solo"})
            body (:body (ticket/parse (slurp path)))]
        (is (= "" body)
            "body is empty when no sections supplied"))))

  (testing "with --description, the body is sections-only (no H1)"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "T"
                                            :description "Desc."})
            body (:body (ticket/parse (slurp path)))]
        (is (not (str/includes? body "# T")))
        (is (str/starts-with? body "## Description"))))))

(deftest create-cmd-default-assignee-from-git-test
  ;; Wiring test for issue 0001 AC: `git config user.name` is the default
  ;; assignee. The other create-cmd tests pass a ctx with `:assignee nil`
  ;; (explicit override), which bypasses the git-defaulting branch in
  ;; resolve-ctx — these tests dissoc :assignee so the branch fires.
  (testing "with :assignee absent from ctx and no opt override, defaults to git/user-name"
    (with-redefs [git/user-name (fn [] "git-configured-user")]
      (with-tmp tmp
        (let [ctx-no-assignee (dissoc (ctx tmp) :assignee)
              path   (cli/create-cmd ctx-no-assignee {:title "Hello"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (= "git-configured-user" (:assignee (:frontmatter loaded))))))))

  (testing "an explicit --assignee opt takes precedence over git/user-name"
    (with-redefs [git/user-name (fn [] "git-configured-user")]
      (with-tmp tmp
        (let [ctx-no-assignee (dissoc (ctx tmp) :assignee)
              path   (cli/create-cmd ctx-no-assignee
                                     {:title "Hello" :assignee "explicit"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (= "explicit" (:assignee (:frontmatter loaded))))))))

  (testing "when git/user-name returns nil, no :assignee key is written"
    (with-redefs [git/user-name (fn [] nil)]
      (with-tmp tmp
        (let [ctx-no-assignee (dissoc (ctx tmp) :assignee)
              path   (cli/create-cmd ctx-no-assignee {:title "Hello"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (not (contains? (:frontmatter loaded) :assignee))))))))

(deftest create-cmd-default-assignee-config-authoritative-test
  ;; `:default-assignee` is authoritative: when the key is present in ctx
  ;; (loaded from `.knot.edn`), it wins over `git config user.name`. This
  ;; lets users set a project-wide default OR opt out of auto-assignment
  ;; entirely (by setting `:default-assignee nil`).
  (testing ":default-assignee string in ctx wins over git/user-name"
    (with-redefs [git/user-name (fn [] "git-configured-user")]
      (with-tmp tmp
        (let [ctx*   (-> (ctx tmp)
                         (dissoc :assignee)
                         (assoc :default-assignee "alice"))
              path   (cli/create-cmd ctx* {:title "Hello"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (= "alice" (:assignee (:frontmatter loaded))))))))

  (testing ":default-assignee nil in ctx suppresses git/user-name fallback"
    (with-redefs [git/user-name (fn [] "git-configured-user")]
      (with-tmp tmp
        (let [ctx*   (-> (ctx tmp)
                         (dissoc :assignee)
                         (assoc :default-assignee nil))
              path   (cli/create-cmd ctx* {:title "Hello"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (not (contains? (:frontmatter loaded) :assignee))
              "no :assignee key should be written when :default-assignee is nil")))))

  (testing "explicit --assignee opt still wins over :default-assignee"
    (with-redefs [git/user-name (fn [] "git-configured-user")]
      (with-tmp tmp
        (let [ctx*   (-> (ctx tmp)
                         (dissoc :assignee)
                         (assoc :default-assignee "alice"))
              path   (cli/create-cmd ctx* {:title "Hello" :assignee "bob"})
              id     (->> (fs/file-name path)
                          (re-matches #"(.+)--hello\.md")
                          second)
              loaded (store/load-one tmp ".tickets" id)]
          (is (= "bob" (:assignee (:frontmatter loaded)))))))))

(defmacro ^:private with-err-str
  "Capture writes to *err* during `body`, returning the captured string."
  [& body]
  `(let [sw# (java.io.StringWriter.)]
     (binding [*err* sw#]
       ~@body
       (str sw#))))

(deftest show-cmd-test
  (testing "show returns the rendered ticket content for a known id"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Hello"})
            id   (->> (fs/file-name path)
                      (re-matches #"(.+)--hello\.md")
                      second)
            out  (cli/show-cmd (ctx tmp) {:id id})]
        (is (string? out))
        (is (str/includes? out (str "id: " id)))
        (is (str/includes? out "title: Hello")))))

  (testing "show returns nil when no ticket matches the id"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/show-cmd (ctx tmp) {:id "nope-x"})))))

  (testing "show with :json? true returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Hello"})
            id   (->> (fs/file-name path)
                      (re-matches #"(.+)--hello\.md")
                      second)
            out  (cli/show-cmd (ctx tmp) {:id id :json? true})]
        (is (string? out))
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out (str "\"id\":\"" id "\"")))
        (is (str/includes? out "\"status\":\"open\""))
        (is (str/includes? out "\"body\""))
        (is (not (str/includes? out "---\n")))))))

(deftest ls-cmd-test
  (testing "ls returns a table string with column headers"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "First ticket"})
      (cli/create-cmd (ctx tmp) {:title "Second ticket"})
      (let [out (cli/view-cmd :list (ctx tmp) {:tty? false :color? false})]
        (is (string? out))
        (is (str/includes? out "ID"))
        (is (str/includes? out "STATUS"))
        (is (str/includes? out "TITLE"))
        (is (str/includes? out "First ticket"))
        (is (str/includes? out "Second ticket")))))

  (testing "ls with :json? true returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "First"})
      (cli/create-cmd (ctx tmp) {:title "Second"})
      (let [out (cli/view-cmd :list (ctx tmp) {:json? true})]
        (is (string? out))
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":["))
        (is (str/includes? out "\"status\":\"open\"")))))

  (testing "ls excludes terminal-status tickets by default"
    ;; create three tickets, then bypass cli/create to drop one as 'closed'
    ;; via store directly
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live one"})
      (cli/create-cmd (ctx tmp) {:title "Live two"})
      ;; manually save a closed ticket
      (require 'knot.store)
      (let [save! (resolve 'knot.store/save!)]
        (save! tmp ".tickets" "kno-closedid001" "closed-ticket"
               {:frontmatter {:id "kno-closedid001" :title "Closed ticket"
                              :status "closed" :type "task" :priority 2
                              :mode "hitl"}
                :body        ""}
               {:now "2026-04-28T10:00:00Z" :terminal-statuses #{"closed"}}))
      (let [out (cli/view-cmd :list (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "Live one"))
        (is (str/includes? out "Live two"))
        (is (not (str/includes? out "Closed ticket"))
            "default ls should hide terminal-status tickets"))))

  (testing "ls returns an empty-table (header only) when there are no live tickets"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/view-cmd :list (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "ID"))
        (is (str/includes? out "TITLE"))))))

(deftest ls-cmd-filter-test
  (testing "ls --mode afk filters out hitl tickets"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Afk task"  :mode "afk"})
      (cli/create-cmd (ctx tmp) {:title "Hitl task" :mode "hitl"})
      (let [out (cli/view-cmd :list (ctx tmp)
                              {:tty? false :color? false :mode #{"afk"}})]
        (is (str/includes? out "Afk task"))
        (is (not (str/includes? out "Hitl task"))))))

  (testing "ls --type bug filters by type"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "A bug"     :type "bug"})
      (cli/create-cmd (ctx tmp) {:title "A feature" :type "feature"})
      (let [out (cli/view-cmd :list (ctx tmp)
                              {:tty? false :color? false :type #{"bug"}})]
        (is (str/includes? out "A bug"))
        (is (not (str/includes? out "A feature"))))))

  (testing "ls --assignee filters by assignee"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "For alice" :assignee "alice"})
      (cli/create-cmd (ctx tmp) {:title "For bob"   :assignee "bob"})
      (let [out (cli/view-cmd :list (ctx tmp)
                              {:tty? false :color? false :assignee #{"alice"}})]
        (is (str/includes? out "For alice"))
        (is (not (str/includes? out "For bob"))))))

  (testing "ls --tag filters by tag overlap"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Urgent one" :tags ["urgent"]})
      (cli/create-cmd (ctx tmp) {:title "Other one"  :tags ["calm"]})
      (let [out (cli/view-cmd :list (ctx tmp)
                              {:tty? false :color? false :tag #{"urgent"}})]
        (is (str/includes? out "Urgent one"))
        (is (not (str/includes? out "Other one"))))))

  (testing "ls --status open --mode afk ANDs the filters"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Afk open"  :mode "afk"})
            b (cli/create-cmd (ctx tmp) {:title "Hitl open" :mode "hitl"})
            _ b
            _ a
            out (cli/view-cmd :list (ctx tmp)
                              {:tty? false :color? false
                               :status #{"open"} :mode #{"afk"}})]
        (is (str/includes? out "Afk open"))
        (is (not (str/includes? out "Hitl open"))))))

  (testing "ls --status closed surfaces terminal tickets (overrides default live filter)"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live one"})
      (let [a-path (cli/create-cmd (ctx tmp) {:title "Will close"})
            a-id   (->> (fs/file-name a-path)
                        (re-matches #"(.+)--will-close\.md")
                        second)
            _      (cli/close-cmd (ctx tmp) {:id a-id})
            out    (cli/view-cmd :list (ctx tmp)
                                 {:tty? false :color? false :status #{"closed"}})]
        (is (str/includes? out "Will close"))
        (is (not (str/includes? out "Live one")))))))

(deftest ls-cmd-custom-statuses-color-test
  (testing "ls-cmd colors the active lane yellow under a custom :statuses ctx"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["open" "active" "review" "closed"]
                              :terminal-statuses #{"closed"}
                              :active-status     "active")
            a-path (cli/create-cmd custom-ctx {:title "Custom-active ticket"})
            a-id   (->> (fs/file-name a-path)
                        (re-matches #"(.+)--custom-active-ticket\.md")
                        second)
            b-path (cli/create-cmd custom-ctx {:title "Custom-review ticket"})
            b-id   (->> (fs/file-name b-path)
                        (re-matches #"(.+)--custom-review-ticket\.md")
                        second)
            _      (cli/start-cmd custom-ctx {:id a-id})
            _      (cli/status-cmd custom-ctx {:id b-id :status "review"})
            out    (cli/view-cmd :list custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[33mactive" out)
            "active-status lane (\"active\") wraps in :yellow SGR (33)")
        (is (not (re-find #"\[33min_progress" out))
            "literal in_progress is not colored — config-driven, not literal-driven")
        (is (not (re-find #"\[[0-9;]+mreview" out))
            "non-special status (\"review\") receives no SGR end-to-end through the CLI")))))

(deftest list-cmds-thread-status-context-test
  ;; ls-cmd is covered in ls-cmd-custom-statuses-color-test; this test pins the
  ;; symmetric wiring for ready-cmd, closed-cmd, and blocked-cmd so a future
  ;; refactor that drops :statuses/:active-status from any one of those four
  ;; sites is caught by tests rather than by users with custom :statuses.
  (testing "ready-cmd threads the active-status ctx (active lane → yellow)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["open" "active" "review" "closed"]
                              :terminal-statuses #{"closed"}
                              :active-status     "active")
            a-path (cli/create-cmd custom-ctx {:title "Ready-active ticket"})
            a-id   (->> (fs/file-name a-path)
                        (re-matches #"(.+)--ready-active-ticket\.md")
                        second)
            _      (cli/start-cmd custom-ctx {:id a-id})
            out    (cli/view-cmd :ready custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[33mactive" out)
            "ready-cmd colors the :active-status row yellow")
        (is (not (re-find #"\[33min_progress" out))
            "ready-cmd does not color a literal in_progress"))))

  (testing "closed-cmd threads the terminal-statuses ctx (custom terminal lane → dim)"
    ;; Use a non-default terminal-status name ("done") so this test would
    ;; catch a wiring drop: under the v0 fallback (#{"closed"}), "done"
    ;; would not be recognized as terminal and would render uncolored.
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["open" "active" "done"]
                              :terminal-statuses #{"done"}
                              :active-status     "active")
            a-path (cli/create-cmd custom-ctx {:title "Done ticket"})
            a-id   (->> (fs/file-name a-path)
                        (re-matches #"(.+)--done-ticket\.md")
                        second)
            _      (cli/close-cmd custom-ctx {:id a-id})
            out    (cli/view-cmd :closed custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[2mdone" out)
            "closed-cmd colors a custom terminal status (\"done\") dim"))))

  (testing "blocked-cmd threads the active-status ctx (active lane → yellow)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["open" "active" "review" "closed"]
                              :terminal-statuses #{"closed"}
                              :active-status     "active")
            a-path (cli/create-cmd custom-ctx {:title "Blocker ticket"})
            b-path (cli/create-cmd custom-ctx {:title "Blocked-active ticket"})
            a-id   (->> (fs/file-name a-path)
                        (re-matches #"(.+)--blocker-ticket\.md")
                        second)
            b-id   (->> (fs/file-name b-path)
                        (re-matches #"(.+)--blocked-active-ticket\.md")
                        second)
            _      (cli/dep-cmd custom-ctx {:from b-id :to a-id})
            _      (cli/start-cmd custom-ctx {:id b-id})
            out    (cli/view-cmd :blocked custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[33mactive" out)
            "blocked-cmd colors the :active-status row yellow")
        (is (not (re-find #"\[33min_progress" out))
            "blocked-cmd does not color a literal in_progress")))))

(deftest list-cmds-thread-mode-context-test
  ;; Pin the symmetric wiring for :modes / :default-mode / :afk-mode across
  ;; ls-cmd, ready-cmd, closed-cmd, and blocked-cmd. Each uses a custom-modes
  ;; ctx so the v0 fallback (:afk-mode "afk") would NOT color the custom
  ;; :afk-mode ("agent") blue.
  (testing "ls-cmd threads the afk-mode ctx (custom :afk-mode → blue)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :modes        ["agent" "human" "review"]
                              :default-mode "human"
                              :afk-mode     "agent")
            _ (cli/create-cmd custom-ctx {:title "Agent ticket" :mode "agent"})
            out (cli/view-cmd :list custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[34magent" out)
            "ls-cmd colors a custom :afk-mode (\"agent\") row blue")
        (is (not (re-find #"\[2magent" out))
            "ls-cmd does not render a custom :afk-mode row faint"))))

  (testing "ready-cmd threads the afk-mode ctx (custom :afk-mode → blue)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :modes        ["agent" "human" "review"]
                              :default-mode "human"
                              :afk-mode     "agent")
            _ (cli/create-cmd custom-ctx {:title "Agent ticket" :mode "agent"})
            out (cli/view-cmd :ready custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[34magent" out)
            "ready-cmd colors a custom :afk-mode (\"agent\") row blue"))))

  (testing "closed-cmd threads the afk-mode ctx (custom :afk-mode → blue)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :modes        ["agent" "human" "review"]
                              :default-mode "human"
                              :afk-mode     "agent")
            path (cli/create-cmd custom-ctx {:title "Agent ticket" :mode "agent"})
            id   (->> (fs/file-name path)
                      (re-matches #"(.+)--agent-ticket\.md")
                      second)
            _    (cli/close-cmd custom-ctx {:id id})
            out  (cli/view-cmd :closed custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[34magent" out)
            "closed-cmd colors a custom :afk-mode (\"agent\") row blue"))))

  (testing "blocked-cmd threads the afk-mode ctx (custom :afk-mode → blue)"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :modes        ["agent" "human" "review"]
                              :default-mode "human"
                              :afk-mode     "agent")
            a-path (cli/create-cmd custom-ctx {:title "Blocker"     :mode "agent"})
            b-path (cli/create-cmd custom-ctx {:title "Agent blocked" :mode "agent"})
            a-id (->> (fs/file-name a-path)
                      (re-matches #"(.+)--blocker\.md")
                      second)
            b-id (->> (fs/file-name b-path)
                      (re-matches #"(.+)--agent-blocked\.md")
                      second)
            _ (cli/dep-cmd custom-ctx {:from b-id :to a-id})
            out (cli/view-cmd :blocked custom-ctx {:tty? false :color? true :width 200})]
        (is (re-find #"\[34magent" out)
            "blocked-cmd colors a custom :afk-mode (\"agent\") row blue")))))

(defn- id-of-created [path slug-pat]
  (->> (fs/file-name path)
       (re-matches (re-pattern (str "(.+)--" slug-pat "\\.md")))
       second))

(deftest show-cmd-broken-refs-warn-test
  (testing "show-cmd does not warn when refs all resolve"
    (with-tmp tmp
      (let [from (cli/create-cmd (ctx tmp) {:title "From"})
            to   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id (id-of-created from "from")
            to-id   (id-of-created to "to")
            _       (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            err     (with-err-str (cli/show-cmd (ctx tmp) {:id from-id}))]
        (is (= "" err)))))

  (testing "show-cmd warns to stderr on a broken :deps reference"
    (with-tmp tmp
      (let [from    (cli/create-cmd (ctx tmp) {:title "From"})
            from-id (id-of-created from "from")
            _       (cli/dep-cmd (ctx tmp) {:from from-id :to "kno-ghost"})
            err     (with-err-str (cli/show-cmd (ctx tmp) {:id from-id}))]
        (is (str/includes? err "kno-ghost"))
        (is (str/includes? err "missing")))))

  (testing "show-cmd warns to stderr on a broken :parent reference"
    (with-tmp tmp
      (let [t   (cli/create-cmd (ctx tmp) {:title "Hello" :parent "kno-ghost"})
            id  (id-of-created t "hello")
            err (with-err-str (cli/show-cmd (ctx tmp) {:id id}))]
        (is (str/includes? err "kno-ghost"))
        (is (str/includes? err "missing")))))

  (testing "show-cmd still returns the rendered ticket despite broken refs"
    (with-tmp tmp
      (let [from    (cli/create-cmd (ctx tmp) {:title "From"})
            from-id (id-of-created from "from")
            _       (cli/dep-cmd (ctx tmp) {:from from-id :to "kno-ghost"})
            out     (binding [*err* (java.io.StringWriter.)]
                      (cli/show-cmd (ctx tmp) {:id from-id}))]
        (is (str/includes? out "From"))
        (is (str/includes? out "kno-ghost")
            "raw :deps field including the broken id is in show output")))))

(deftest show-cmd-inverses-test
  (testing "show text includes ## Blockers when this ticket has :deps"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id a-id}))]
        (is (str/includes? out "## Blockers"))
        (is (str/includes? out (str "- " b-id "  [open]  Beta"))))))

  (testing "show text includes ## Blocking on the dep target"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id b-id}))]
        (is (str/includes? out "## Blocking"))
        (is (str/includes? out (str "- " a-id "  [open]  Alpha"))))))

  (testing "show text includes ## Children when other tickets parent into this"
    (with-tmp tmp
      (let [p (cli/create-cmd (ctx tmp) {:title "Parent"})
            p-id (id-of-created p "parent")
            c (cli/create-cmd (ctx tmp) {:title "Child" :parent p-id})
            c-id (id-of-created c "child")
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id p-id}))]
        (is (str/includes? out "## Children"))
        (is (str/includes? out (str "- " c-id "  [open]  Child"))))))

  (testing "computed sections are omitted when empty"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Solo"})
            a-id (id-of-created a "solo")
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id a-id}))]
        (is (not (str/includes? out "## Blockers")))
        (is (not (str/includes? out "## Blocking")))
        (is (not (str/includes? out "## Children")))
        (is (not (str/includes? out "## Linked"))))))

  (testing "broken :deps refs render with [missing] in the Blockers section"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id (id-of-created a "alpha")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to "kno-ghost"})
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id a-id}))]
        (is (str/includes? out "## Blockers"))
        (is (str/includes? out "- kno-ghost  [missing]")))))

  (testing "show --json includes blockers/blocking/children/linked top-level fields"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id (id-of-created a "alpha")
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id a-id :json? true}))]
        (is (str/includes? out "\"blockers\":[]"))
        (is (str/includes? out "\"blocking\":[]"))
        (is (str/includes? out "\"children\":[]"))
        (is (str/includes? out "\"linked\":[]")))))

  (testing "show --json populates the inverse fields with resolved entries"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (binding [*err* (java.io.StringWriter.)]
                   (cli/show-cmd (ctx tmp) {:id a-id :json? true}))]
        (is (str/includes? out (str "\"id\":\"" b-id "\"")))
        (is (str/includes? out "\"title\":\"Beta\""))))))

(deftest status-cmd-test
  (testing "status-cmd transitions a ticket to the given status"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-01T00:00:00Z")
            _       (cli/status-cmd later {:id id :status "in_progress"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "in_progress" (get-in loaded [:frontmatter :status])))
        (is (= "2026-05-01T00:00:00Z" (get-in loaded [:frontmatter :updated]))))))

  (testing "status-cmd transitioning to a terminal status sets :closed and archives"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-02T00:00:00Z")
            new-path (cli/status-cmd later {:id id :status "closed"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (= "2026-05-02T00:00:00Z" (get-in loaded [:frontmatter :closed])))
        ;; fs/components returns Path segments, not strings — (map str ...)
        ;; coerces them so "archive" membership compares correctly. The
        ;; structural claim survives platform separators (\ on Windows, / on
        ;; POSIX); see docs/agents/testing.md "Cross-platform considerations".
        (is (some #{"archive"} (map str (fs/components new-path))))
        (is (not (fs/exists? created))
            "live-directory file should be removed by archive auto-move"))))

  (testing "status-cmd and update-cmd refuse a target not in :statuses and write nothing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (doseq [[label f] [["status" #(cli/status-cmd (ctx tmp) {:id id :status "review"})]
                           ["update --status" #(cli/update-cmd (ctx tmp) {:id id :status "review"})]]]
          (let [e (try (f) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= :unknown-status (:invalid-argument (ex-data e))) label)
            (is (str/includes? (str (ex-message e))
                               (pr-str ["open" "in_progress" "deferred" "closed"]))
                (str label ": the message names the allowed statuses"))))
        (is (= before (slurp created))))))

  (testing "a ticket in an unlisted status can move to a listed one"
    (with-tmp tmp
      (doseq [[label slug f] [["status" "a" #(cli/status-cmd (ctx tmp) {:id % :status "in_progress"})]
                              ["update --status" "b" #(cli/update-cmd (ctx tmp) {:id % :status "in_progress"})]]]
        (let [created (cli/create-cmd (ctx tmp) {:title slug})
              id      (id-of-created created slug)
              _       (spit created (str/replace (slurp created) "status: open" "status: review"))
              _       (f id)]
          (is (= "in_progress" (get-in (store/load-one tmp ".tickets" id) [:frontmatter :status]))
              label)))))

  (testing "status-cmd returns nil when no ticket matches the id"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/status-cmd (ctx tmp) {:id "nope-xx" :status "open"}))))))

(deftest status-cmd-json-test
  (testing "status-cmd with :json? returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/status-cmd (ctx tmp) {:id id :status "in_progress" :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (string? out))
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (= "in_progress" (get-in parsed [:data :status])))
        (is (contains? (:data parsed) :body)
            "single-ticket envelope includes the body")
        (is (not (contains? parsed :meta))
            "non-terminal transition emits no :meta slot"))))

  (testing "status-cmd transition to terminal status sets meta.archived_to"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/status-cmd (ctx tmp) {:id id :status "closed" :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= "closed" (get-in parsed [:data :status])))
        (is (string? (get-in parsed [:meta :archived_to])))
        (is (str/includes? (get-in parsed [:meta :archived_to]) "/archive/")
            "meta.archived_to points at the archive subdirectory"))))

  (testing "status-cmd with :json? returns nil when no ticket matches"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/status-cmd (ctx tmp) {:id "nope-xx" :status "open" :json? true}))
          "json? does not change the not-found contract; the handler emits the envelope"))))

(deftest start-cmd-test
  (testing "start-cmd transitions a ticket to in_progress"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))))))

  (testing "start-cmd transitions to a custom :active-status from config"
    (with-tmp tmp
      (let [ctx*    (assoc (ctx tmp)
                           :statuses          ["open" "active" "closed"]
                           :terminal-statuses #{"closed"}
                           :active-status     "active")
            created (cli/create-cmd ctx* {:title "T"})
            id      (id-of-created created "t")
            _       (cli/start-cmd ctx* {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "active" (get-in loaded [:frontmatter :status]))
            "start-cmd reads :active-status from ctx, not the literal in_progress")))))

(deftest if-unassigned-guard-test
  (testing "start-cmd --assignee --if-unassigned claims an unassigned ticket"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id             id
                                              :assignee       "agent-1"
                                              :if-unassigned? true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "in_progress" (get-in loaded [:frontmatter :status])))
        (is (= "agent-1" (get-in loaded [:frontmatter :assignee]))
            "the claim writes the status flip and the assignee in one save"))))

  (testing "start-cmd --if-unassigned refuses an assigned ticket without writing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :assignee "alice"})
            id      (id-of-created created "t")
            before  (slurp created)
            thrown  (try (cli/start-cmd (ctx tmp) {:id             id
                                                   :assignee       "agent-1"
                                                   :if-unassigned? true})
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (some? thrown) "an assigned ticket must not be claimed")
        (is (true? (:already-assigned (ex-data thrown))))
        (is (= "alice" (:current-assignee (ex-data thrown)))
            "the failure names the current assignee")
        (is (str/includes? (ex-message thrown) "alice"))
        (is (= before (slurp created)) "no write on a refused claim"))))

  (testing "update-cmd --if-unassigned claims an unassigned ticket"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id             id
                                               :assignee       "agent-1"
                                               :status         "in_progress"
                                               :if-unassigned? true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "agent-1" (get-in loaded [:frontmatter :assignee])))
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))))))

  (testing "update-cmd --if-unassigned refuses an assigned ticket without writing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :assignee "alice"})
            id      (id-of-created created "t")
            before  (slurp created)
            thrown  (try (cli/update-cmd (ctx tmp) {:id             id
                                                    :assignee       "agent-1"
                                                    :priority       0
                                                    :if-unassigned? true})
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (some? thrown))
        (is (true? (:already-assigned (ex-data thrown))))
        (is (= "alice" (:current-assignee (ex-data thrown))))
        (is (= before (slurp created))
            "not one byte changes — the other flags in the same call are dropped too"))))

  (testing "a blank on-disk assignee counts as unassigned"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :assignee ""})
            id      (id-of-created created "t")]
        (is (some? (cli/start-cmd (ctx tmp) {:id             id
                                             :assignee       "agent-1"
                                             :if-unassigned? true})))
        (is (= "agent-1" (get-in (store/load-one tmp ".tickets" id)
                                 [:frontmatter :assignee]))))))

  (testing "without --if-unassigned an assigned ticket is still claimable"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :assignee "alice"})
            id      (id-of-created created "t")]
        (is (some? (cli/start-cmd (ctx tmp) {:id id :assignee "agent-1"})))
        (is (= "agent-1" (get-in (store/load-one tmp ".tickets" id)
                                 [:frontmatter :assignee]))
            "the predicate is opt-in; the flagless path is unchanged")))))

(deftest start-cmd-json-test
  (testing "start-cmd with :json? threads through to the JSON envelope"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/start-cmd (ctx tmp) {:id id :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (= "in_progress" (get-in parsed [:data :status])))
        (is (not (contains? parsed :meta))
            "start never transitions to terminal — no :archived_to")))))

(deftest close-cmd-test
  (testing "close-cmd transitions to the first terminal status from :statuses"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            new-path (cli/close-cmd (ctx tmp) {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (some #{"archive"} (map str (fs/components new-path)))))))

  (testing "close-cmd respects a custom :statuses + :terminal-statuses ordering"
    (with-tmp tmp
      (let [;; If statuses order is open → review → done → wontfix and both
            ;; done & wontfix are terminal, close-cmd picks done (the first
            ;; terminal in :statuses ordering).
            ctx* (assoc (ctx tmp)
                        :statuses ["open" "review" "done" "wontfix"]
                        :terminal-statuses #{"done" "wontfix"})
            created (cli/create-cmd ctx* {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd ctx* {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "done" (get-in loaded [:frontmatter :status])))))))

(deftest close-cmd-json-test
  (testing "close-cmd with :json? returns an envelope with meta.archived_to"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/close-cmd (ctx tmp) {:id id :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (= "closed" (get-in parsed [:data :status])))
        (is (str/includes? (get-in parsed [:meta :archived_to]) "/archive/")
            "close emits meta.archived_to pointing at the archive dir")
        (is (some? (get-in parsed [:data :closed]))
            "post-mutation ticket has :closed timestamp populated"))))

  (testing "close-cmd --summary --json includes the summary note in :data.body"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/close-cmd (ctx tmp) {:id id :summary "Shipped." :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (str/includes? (get-in parsed [:data :body]) "Shipped.")
            "summary note is appended in the body of the JSON envelope")))))

(deftest close-cmd-external-ref-test
  (testing "--external-ref appends to existing refs and closes in one write"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp)
                                   {:id id
                                    :summary "Shipped."
                                    :external-ref ["git:abc123"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-1" "git:abc123"]
               (vec (get-in loaded [:frontmatter :external_refs])))
            "the new ref appends after the existing ones")
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (str/includes? (:body loaded) "Shipped.")
            "status, summary note and ref all land in the same saved file"))))

  (testing "--external-ref on a ticket with no refs creates the list"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp)
                                   {:id id :external-ref ["git:abc123"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["git:abc123"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "--external-ref is idempotent: an existing ref is not duplicated"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["git:abc123"]})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp)
                                   {:id id :external-ref ["git:abc123"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["git:abc123"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "repeated --external-ref values in one call dedupe, order preserved"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp)
                                   {:id id
                                    :external-ref ["git:a" "git:a" "git:b"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["git:a" "git:b"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "an empty --external-ref list leaves existing refs untouched"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp) {:id id :external-ref []})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-1"]
               (vec (get-in loaded [:frontmatter :external_refs])))
            "close never clears refs — it only appends"))))

  (testing "--external-ref reaches the --json envelope"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            out     (cli/close-cmd (ctx tmp)
                                   {:id id :external-ref ["git:abc123"]
                                    :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= ["git:abc123"] (vec (get-in parsed [:data :external_refs]))))))))

(deftest reopen-cmd-test
  (testing "reopen-cmd transitions a closed ticket to open and clears :closed"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp) {:id id})
            ;; sanity: it's closed and archived
            after-close (store/load-one tmp ".tickets" id)
            _       (is (= "closed" (get-in after-close [:frontmatter :status])))
            new-path (cli/reopen-cmd (ctx tmp) {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "open" (get-in loaded [:frontmatter :status])))
        (is (not (contains? (:frontmatter loaded) :closed))
            "reopen should clear :closed entirely")
        (is (not (some #{"archive"} (map str (fs/components new-path))))
            "reopened file should live in the live directory again")))))

(deftest reopen-cmd-json-test
  (testing "reopen-cmd with :json? returns an envelope with status=open and no :archived_to"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp) {:id id})
            out     (cli/reopen-cmd (ctx tmp) {:id id :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= "open" (get-in parsed [:data :status])))
        (is (not (contains? (:data parsed) :closed))
            "reopened ticket has no :closed in the JSON envelope")
        (is (not (contains? parsed :meta))
            "reopen never targets terminal — no :archived_to")))))

(deftest create-and-reopen-intake-status-from-config-test
  (testing "create-cmd derives the initial status from config (default → \"open\")"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Default intake"})
            id     (id-of-created path "default-intake")
            loaded (store/load-one tmp ".tickets" id)]
        (is (= "open" (get-in loaded [:frontmatter :status]))
            "default :statuses ⇒ first non-active, non-terminal is \"open\""))))

  (testing "create-cmd derives initial status from a custom :statuses lane"
    ;; Custom config with no "open" anywhere in :statuses — proves the
    ;; create-cmd path is config-driven and not coincidentally the literal "open".
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["todo" "active" "done"]
                              :terminal-statuses #{"done"}
                              :active-status     "active")
            path   (cli/create-cmd custom-ctx {:title "Custom intake"})
            id     (id-of-created path "custom-intake")
            loaded (store/load-one tmp ".tickets" id)]
        (is (= "todo" (get-in loaded [:frontmatter :status]))
            "custom :statuses ⇒ first non-active, non-terminal is \"todo\"")
        (is (not= "open" (get-in loaded [:frontmatter :status]))
            "the literal \"open\" must not leak through when not in :statuses"))))

  (testing "reopen-cmd restores the same config-derived intake under custom :statuses"
    (with-tmp tmp
      (let [custom-ctx (assoc (ctx tmp)
                              :statuses          ["todo" "active" "done"]
                              :terminal-statuses #{"done"}
                              :active-status     "active")
            path    (cli/create-cmd custom-ctx {:title "Reopen target"})
            id      (id-of-created path "reopen-target")
            _       (cli/close-cmd custom-ctx {:id id})
            after-close (store/load-one tmp ".tickets" id)
            _       (is (= "done" (get-in after-close [:frontmatter :status]))
                        "sanity: close lands on the configured terminal")
            _       (cli/reopen-cmd custom-ctx {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "todo" (get-in loaded [:frontmatter :status]))
            "reopen restores the config-derived intake, not literal \"open\"")
        (is (not (contains? (:frontmatter loaded) :closed))
            "reopen still clears :closed")))))

(deftest summary-on-close-test
  (testing "close --summary appends a closure note under ## Notes and closes"
    (with-tmp tmp
      (let [created  (cli/create-cmd (ctx tmp) {:title "T"})
            id       (id-of-created created "t")
            later    (assoc (ctx tmp) :now "2026-05-01T10:00:00Z")
            new-path (cli/close-cmd later
                                    {:id id :summary "fixed in deploy 42"})
            loaded   (store/load-one tmp ".tickets" id)
            body     (:body loaded)]
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (some #{"archive"} (map str (fs/components new-path))))
        (is (str/includes? body "## Notes"))
        (is (str/includes? body "**2026-05-01T10:00:00Z**"))
        (is (str/includes? body "fixed in deploy 42")))))

  (testing "close with empty --summary still closes but adds no note"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp) {:id id :summary ""})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (not (str/includes? (:body loaded) "## Notes"))
            "empty --summary should not create a Notes section"))))

  (testing "status <id> <terminal> --summary appends a note"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-02T10:00:00Z")
            _       (cli/status-cmd later
                                    {:id id :status "closed"
                                     :summary "shipped"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (str/includes? (:body loaded) "shipped"))
        (is (str/includes? (:body loaded) "**2026-05-02T10:00:00Z**")))))

  (testing "status <id> <non-terminal> --summary errors at command start"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg? Exception #"summary"
                              (cli/status-cmd (ctx tmp)
                                              {:id id :status "in_progress"
                                               :summary "should fail"})))
        (is (= before (slurp created))
            "no file change on rejected --summary"))))

  (testing "status <id> <non-terminal> --summary \"\" also errors (key-presence semantics)"
    ;; Validation triggers on (some? summary), not on (seq summary): an
    ;; empty-string summary on a non-terminal target is still a misuse.
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg? Exception #"summary"
                              (cli/status-cmd (ctx tmp)
                                              {:id id :status "in_progress" :summary ""})))
        (is (= before (slurp created))
            "no file change on rejected empty --summary"))))

  (testing "start --summary errors (start is always non-terminal)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? Exception #"summary"
                              (cli/start-cmd (ctx tmp)
                                             {:id id :summary "should fail"}))))))

  (testing "reopen --summary errors (reopen is always non-terminal)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp) {:id id})]
        (is (thrown-with-msg? Exception #"summary"
                              (cli/reopen-cmd (ctx tmp)
                                              {:id id :summary "should fail"}))))))

  (testing "summary persists across reopen — historical journal"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd (ctx tmp)
                                   {:id id :summary "closure note"})
            _       (cli/reopen-cmd (ctx tmp) {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "open" (get-in loaded [:frontmatter :status])))
        (is (str/includes? (:body loaded) "closure note")
            "closure note remains in body after reopen"))))

  (testing "close --summary on a custom :statuses + :terminal-statuses still works"
    (with-tmp tmp
      (let [ctx*    (assoc (ctx tmp)
                           :statuses ["open" "review" "done" "wontfix"]
                           :terminal-statuses #{"done" "wontfix"})
            created (cli/create-cmd ctx* {:title "T"})
            id      (id-of-created created "t")
            _       (cli/close-cmd ctx* {:id id :summary "delivered"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "done" (get-in loaded [:frontmatter :status])))
        (is (str/includes? (:body loaded) "delivered"))))))

(deftest acceptance-gate-test
  (testing "reopen preserves AC; the second close attempt re-fires the gate"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            ;; First close uses --force --summary to land in archive with mixed AC
            _       (cli/close-cmd (ctx tmp)
                                   {:id id :force? true :summary "first close"})
            _       (cli/reopen-cmd (ctx tmp) {:id id})
            after-r (store/load-one tmp ".tickets" id)
            _       (cli/start-cmd (ctx tmp) {:id id})
            data    (try
                      (cli/close-cmd (ctx tmp) {:id id})
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= 2 (count (get-in after-r [:frontmatter :acceptance])))
            "reopen preserves AC entries")
        (is (true? (:acceptance-incomplete data))
            "second close re-fires the gate"))))

  (testing "close --force is a silent no-op when AC is empty (no gate to bypass, no --summary requirement)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            saved   (atom nil)
            err     (with-err-str
                      (reset! saved
                              (cli/close-cmd (ctx tmp) {:id id :force? true})))]
        (is (some #{"archive"} (map str (fs/components @saved))))
        (is (= "" err) "no warning when the gate would not fire"))))

  (testing "close --force is a silent no-op when AC is all done"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["a"] :done true})
            saved   (atom nil)
            err     (with-err-str
                      (reset! saved
                              (cli/close-cmd (ctx tmp) {:id id :force? true})))]
        (is (some #{"archive"} (map str (fs/components @saved))))
        (is (= "" err) "complete AC → gate skipped → --force silent"))))

  (testing "close --force --summary bypasses gate, warns, appends summary as note"
    (with-tmp tmp
      (let [later   (assoc (ctx tmp) :now "2026-05-03T10:00:00Z")
            created (cli/create-cmd later
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd later {:id id})
            saved   (atom nil)
            err     (with-err-str
                      (reset! saved
                              (cli/close-cmd later
                                             {:id id
                                              :force? true
                                              :summary "wontfix: outdated"})))
            loaded  (store/load-one tmp ".tickets" id)]
        (is (string? @saved))
        (is (some #{"archive"} (map str (fs/components @saved))))
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (str/includes? err "forcing transition")
            "warns on stderr before the success path")
        (is (str/includes? err "2 unchecked")
            "warning includes the unchecked count")
        (is (str/includes? (:body loaded) "wontfix: outdated")
            "summary appended via Notes")
        (is (str/includes? (:body loaded) "**2026-05-03T10:00:00Z**")))))

  (testing "close --force without --summary fails invalid_argument when gate would fire"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            data    (try
                      (cli/close-cmd (ctx tmp) {:id id :force? true})
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :force-summary (:invalid-argument data))))))

  (testing "close --force --summary \"\" (blank) fails invalid_argument when gate would fire"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            data    (try
                      (cli/close-cmd (ctx tmp)
                                     {:id id :force? true :summary "   "})
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= :force-summary (:invalid-argument data))))))

  (testing "update --status terminal fires gate when AC has unchecked entries"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            data    (try
                      (cli/update-cmd (ctx tmp) {:id id :status "closed"})
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:acceptance-incomplete data)))
        (is (= ["a" "b"] (:open-titles data)))
        (is (= "in_progress"
               (get-in (store/load-one tmp ".tickets" id) [:frontmatter :status]))))))

  (testing "update --ac --done + --status closed in one call: AC mutation applies before gate"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            saved   (cli/update-cmd (ctx tmp)
                                    {:id id :ac ["a"] :done true :status "closed"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (string? saved))
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (true? (:done (first (get-in loaded [:frontmatter :acceptance])))))
        (is (= "a" (:title (first (get-in loaded [:frontmatter :acceptance]))))))))

  (testing "gate skips when AC is empty/nil — close from in_progress succeeds"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            saved   (cli/close-cmd (ctx tmp) {:id id})]
        (is (some #{"archive"} (map str (fs/components saved)))
            "no AC entries → gate must not fire"))))

  (testing "gate skips on open→closed (intake→terminal): no work was started"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            saved   (cli/close-cmd (ctx tmp) {:id id})]
        (is (some #{"archive"} (map str (fs/components saved)))
            "open status is not :active-status → gate must not fire"))))

  (testing "gate skips on terminal→terminal reclassification"
    (with-tmp tmp
      (let [ctx*    (assoc (ctx tmp)
                           :statuses ["open" "in_progress" "closed" "wontfix"]
                           :terminal-statuses #{"closed" "wontfix"})
            created (cli/create-cmd ctx* {:title "T"
                                          :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/close-cmd ctx* {:id id})
            saved   (cli/status-cmd ctx* {:id id :status "wontfix"})]
        (is (string? saved) "terminal→terminal must not fire the gate"))))

  (testing "gate skips when AC is complete — close from in_progress succeeds"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["a"] :done true})
            saved   (cli/close-cmd (ctx tmp) {:id id})]
        (is (some #{"archive"} (map str (fs/components saved)))))))

  (testing "status <id> <terminal> fires gate from in_progress with mixed AC"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["a"] :done true})
            data    (try
                      (cli/status-cmd (ctx tmp) {:id id :status "closed"})
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:acceptance-incomplete data)))
        (is (= ["b" "c"] (:open-titles data)))
        (is (= [1 3] (:progress data))))))

  (testing "close fires gate when in_progress ticket has any unchecked AC"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/start-cmd (ctx tmp) {:id id})
            before  (slurp created)]
        (let [thrown (try
                       (cli/close-cmd (ctx tmp) {:id id})
                       nil
                       (catch clojure.lang.ExceptionInfo e e))]
          (is (some? thrown) "close should throw on incomplete AC")
          (let [data (ex-data thrown)]
            (is (true? (:acceptance-incomplete data)))
            (is (= ["a" "b"] (:open-titles data)))
            (is (= [0 2] (:progress data)))))
        (is (= "in_progress"
               (get-in (store/load-one tmp ".tickets" id) [:frontmatter :status]))
            "no status change on gate firing")
        (is (= before (slurp created))
            "no file write on gate firing")))))

(deftest open-children-gate-test
  (testing "close on an in_progress parent with a non-terminal child fires the gate"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/start-cmd (ctx tmp) {:id pid :force? true})
            data   (try
                     (cli/close-cmd (ctx tmp) {:id pid})
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:open-children data))
            "ex-data carries :open-children true")
        (is (= [cid] (:open-child-ids data))
            "ex-data lists the open child id")
        (is (= "in_progress"
               (get-in (store/load-one tmp ".tickets" pid) [:frontmatter :status]))
            "no status change on gate firing"))))

  (testing "close succeeds when the only child is already terminal"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/start-cmd (ctx tmp) {:id pid :force? true})
            _      (cli/close-cmd (ctx tmp) {:id cid})
            saved  (cli/close-cmd (ctx tmp) {:id pid})]
        (is (some #{"archive"} (map str (fs/components saved)))
            "parent closes cleanly when its only child is terminal"))))

  (testing "close succeeds when the parent has no children"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            _      (cli/start-cmd (ctx tmp) {:id pid})
            saved  (cli/close-cmd (ctx tmp) {:id pid})]
        (is (some #{"archive"} (map str (fs/components saved)))
            "no children → gate must not fire"))))

  (testing "close --force --summary bypasses open-children, warns, appends summary as note"
    (with-tmp tmp
      (let [later  (assoc (ctx tmp) :now "2026-05-03T10:00:00Z")
            parent (cli/create-cmd later {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd later {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/start-cmd later {:id pid :force? true})
            saved  (atom nil)
            err    (with-err-str
                     (reset! saved
                             (cli/close-cmd later
                                            {:id pid
                                             :force? true
                                             :summary "shipping umbrella"})))
            loaded (store/load-one tmp ".tickets" pid)]
        (is (string? @saved))
        (is (some #{"archive"} (map str (fs/components @saved))))
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (str/includes? err "forcing close past")
            "warns on stderr before the success path")
        (is (str/includes? err "1 open child")
            "warning includes the open child count")
        (is (str/includes? err cid)
            "warning enumerates the open child id")
        (is (str/includes? (:body loaded) "shipping umbrella")
            "summary appended via Notes")
        (is (str/includes? (:body loaded) "**2026-05-03T10:00:00Z**")))))

  (testing "update --status closed fires the same gate (parity with close)"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/start-cmd (ctx tmp) {:id pid :force? true})
            data   (try
                     (cli/update-cmd (ctx tmp) {:id pid :status "closed"})
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:open-children data)))
        (is (= [cid] (:open-child-ids data)))
        (is (= "in_progress"
               (get-in (store/load-one tmp ".tickets" pid) [:frontmatter :status]))
            "no status change on gate firing"))))

  (testing "single --force bypasses both AC and open-children gates; stderr lists both"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp)
                                   {:title "Parent" :acceptance ["a" "b"]})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/start-cmd (ctx tmp) {:id pid :force? true})
            saved  (atom nil)
            err    (with-err-str
                     (reset! saved
                             (cli/close-cmd (ctx tmp)
                                            {:id pid
                                             :force? true
                                             :summary "umbrella ships"})))
            loaded (store/load-one tmp ".tickets" pid)]
        (is (string? @saved))
        (is (= "closed" (get-in loaded [:frontmatter :status])))
        (is (str/includes? err "unchecked acceptance criteria")
            "stderr lists the AC bypass")
        (is (str/includes? err "open child")
            "stderr lists the open-children bypass")
        (is (str/includes? err cid)
            "stderr enumerates the open child id")))))

(deftest open-children-gate-at-start-test
  (testing "start on a parent with a non-terminal child fires the gate"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            data   (try
                     (cli/start-cmd (ctx tmp) {:id pid})
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:open-children data))
            "ex-data carries :open-children true")
        (is (= [cid] (:open-child-ids data))
            "ex-data lists the open child id")
        (is (= :start (:gate data))
            "ex-data tags the firing transition")
        (is (= "open"
               (get-in (store/load-one tmp ".tickets" pid) [:frontmatter :status]))
            "no status change on gate firing"))))

  (testing "start --force bypasses open-children without --summary; warns on stderr"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            saved  (atom nil)
            err    (with-err-str
                     (reset! saved
                             (cli/start-cmd (ctx tmp)
                                            {:id pid :force? true})))
            loaded (store/load-one tmp ".tickets" pid)]
        (is (string? @saved)
            "start succeeds (returns saved path) under --force")
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))
            "parent transitions to active despite open child")
        (is (str/includes? err "forcing start past")
            "warns on stderr that start bypassed open children")
        (is (str/includes? err "1 open child")
            "warning includes the open child count")
        (is (str/includes? err cid)
            "warning enumerates the open child id")
        (is (not (str/includes? err "recorded in summary"))
            "start-side bypass does not claim a summary record"))))

  (testing "update --status <active> fires the same gate (parity with start)"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            data   (try
                     (cli/update-cmd (ctx tmp) {:id pid :status "in_progress"})
                     nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (true? (:open-children data)))
        (is (= [cid] (:open-child-ids data)))
        (is (= :start (:gate data)))
        (is (= "open"
               (get-in (store/load-one tmp ".tickets" pid) [:frontmatter :status]))
            "no status change on gate firing"))))

  (testing "start on a parent whose only child is terminal succeeds"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            child  (cli/create-cmd (ctx tmp) {:title "Child" :parent pid})
            cid    (id-of-created child "child")
            _      (cli/close-cmd (ctx tmp) {:id cid
                                             :force? true
                                             :summary "n/a"})
            saved  (cli/start-cmd (ctx tmp) {:id pid})
            loaded (store/load-one tmp ".tickets" pid)]
        (is (string? saved))
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))
            "all-terminal children → gate must not fire"))))

  (testing "start on a parent with zero children succeeds"
    (with-tmp tmp
      (let [parent (cli/create-cmd (ctx tmp) {:title "Parent"})
            pid    (id-of-created parent "parent")
            saved  (cli/start-cmd (ctx tmp) {:id pid})
            loaded (store/load-one tmp ".tickets" pid)]
        (is (string? saved))
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))
            "no children → gate must not fire")))))

(deftest init-cmd-test
  (testing "writes .knot.edn with all default keys present, each commented"
    (with-tmp tmp
      (let [path (cli/init-cmd {:project-root tmp} {})]
        (is (= (str (fs/path tmp ".knot.edn")) path))
        (is (fs/exists? path))
        (let [content (slurp path)]
          ;; every known key should appear in the stub
          (doseq [k [":tickets-dir" ":prefix" ":default-assignee"
                     ":default-type" ":default-priority" ":statuses"
                     ":terminal-statuses" ":active-status"
                     ":types" ":modes" ":default-mode" ":skill-dir"
                     ":doc-types" ":default-doc-type"]]
            (is (str/includes? content k)
                (str "stub should mention " k)))
          ;; The stub is the only destination with no structural guard, so
          ;; pin it against the registry, not against this list.
          (doseq [k config/known-keys]
            (is (str/includes? content (str k))
                (str "stub should mention every known key, missing " k)))
          ;; the stub should be self-documenting (contain comments)
          (is (str/includes? content ";")
              "stub should include EDN line comments")))))

  (testing "stub :active-status defaults to in_progress and is uncommented"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))
            active-line (some (fn [l] (when (re-find #"^\s*:active-status\b" l) l))
                              (str/split-lines content))]
        (is (some? active-line)
            "stub has an uncommented :active-status line")
        (is (str/includes? active-line "\"in_progress\"")
            ":active-status defaults to in_progress"))))

  (testing "stub explains the constraint linking :active-status to :statuses"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))
            ;; The comment block right above :active-status names both
            ;; consumers (knot start / prime In Progress) and the
            ;; constraint (must be a non-terminal :statuses member).
            active-idx (str/index-of content ":active-status")
            preceding  (subs content 0 active-idx)
            ;; tail of the file before the line, looking back for comments
            preceding-tail (last (str/split preceding #"\n\n"))]
        (is (re-find #";;" preceding-tail)
            "explanatory comment precedes :active-status")
        (is (or (re-find #"(?i)knot start" preceding-tail)
                (re-find #"(?i)in progress" preceding-tail)
                (re-find #"(?i)active lane" preceding-tail))
            "comment names at least one consumer of :active-status"))))

  (testing "stub :afk-mode defaults to afk and explains its purpose"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))
            afk-line (some (fn [l] (when (re-find #"^\s*:afk-mode\b" l) l))
                           (str/split-lines content))
            afk-idx  (str/index-of content ":afk-mode")
            preceding (subs content 0 afk-idx)
            preceding-tail (last (str/split preceding #"\n\n"))]
        (is (some? afk-line)
            "stub has an uncommented :afk-mode line")
        (is (str/includes? afk-line "\"afk\"")
            ":afk-mode defaults to \"afk\"")
        (is (re-find #";;" preceding-tail)
            "explanatory comment precedes :afk-mode")
        (is (or (re-find #"(?i)autonomous" preceding-tail)
                (re-find #"(?i)agent" preceding-tail)
                (re-find #"(?i)preamble" preceding-tail))
            "comment names what :afk-mode controls (agent / autonomous / preamble)"))))

  (testing "stub :modes block warns against per-mode shortcut flags"
    ;; --mode <value> is the only path on `knot create`. Adding per-mode
    ;; shortcut flags (--afk, --hitl) bakes canonical mode names into
    ;; CLI parsing — projects that customize :modes would expose
    ;; shortcuts for modes they don't have. The init stub documents this
    ;; as a project-template invariant so :modes growth doesn't tempt
    ;; future agents into the same trap.
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))
            modes-idx (str/index-of content ":modes")
            preceding (subs content 0 modes-idx)
            preceding-tail (last (str/split preceding #"\n\n"))]
        (is (re-find #";;" preceding-tail)
            "explanatory comment precedes :modes")
        (is (re-find #"--mode" preceding-tail)
            ":modes comment points at --mode <value> as the canonical entry")
        (is (re-find #"(?i)shortcut" preceding-tail)
            ":modes comment names the per-mode-shortcut anti-pattern"))))

  (testing "creates the tickets-dir if missing"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (is (fs/directory? (fs/path tmp ".tickets")))))

  (testing "--prefix sets the :prefix value"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {:prefix "abc"})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))]
        (is (str/includes? content ":prefix \"abc\"")))))

  (testing "--tickets-dir sets the :tickets-dir value AND creates that dir"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {:tickets-dir "tasks"})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))]
        (is (str/includes? content ":tickets-dir \"tasks\"")))
      (is (fs/directory? (fs/path tmp "tasks")))
      (is (not (fs/directory? (fs/path tmp ".tickets")))
          "default .tickets/ should NOT be created when overridden")))

  (testing "without --force, aborts on existing .knot.edn (throws)"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn")) "{:default-type \"feature\"}")
      (is (thrown-with-msg? Exception #"already exists"
                            (cli/init-cmd {:project-root tmp} {})))
      (is (= "{:default-type \"feature\"}"
             (slurp (str (fs/path tmp ".knot.edn"))))
          "existing config should be untouched on abort")))

  (testing "--force overwrites an existing .knot.edn"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn")) "{:default-type \"feature\"}")
      (cli/init-cmd {:project-root tmp} {:force true})
      (let [content (slurp (str (fs/path tmp ".knot.edn")))]
        (is (str/includes? content ":default-priority"))
        (is (not= "{:default-type \"feature\"}" content)
            "existing config should be overwritten with --force"))))

  (testing "the generated stub is itself a valid .knot.edn that load-config accepts"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {})
      (is (= (config/defaults) (config/load-config tmp))
          "round-trip: load-config of the stub equals the defaults")))

  (testing "the stub generated with --prefix round-trips through load-config"
    (with-tmp tmp
      (cli/init-cmd {:project-root tmp} {:prefix "abc"})
      (is (= "abc" (:prefix (config/load-config tmp))))))

  (testing "init refuses an invalid --prefix before writing"
    (with-tmp tmp
      (is (thrown-with-msg? Exception #"prefix"
                            (cli/init-cmd {:project-root tmp} {:prefix "BAD!"})))
      (is (not (fs/exists? (fs/path tmp ".knot.edn")))
          "no stub should have been written on validation failure")
      (is (not (fs/directory? (fs/path tmp ".tickets")))
          "no tickets dir should have been created on validation failure")))

  (testing "init refuses an invalid --tickets-dir before writing"
    (with-tmp tmp
      (is (thrown-with-msg? Exception #"tickets-dir"
                            (cli/init-cmd {:project-root tmp} {:tickets-dir ""})))
      (is (not (fs/exists? (fs/path tmp ".knot.edn")))))))

(deftest dep-cmd-test
  (testing "dep-cmd writes the target id to from's :deps"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (= [to-id] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "dep-cmd is idempotent: adding the same dep twice doesn't duplicate"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (= [to-id] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "dep-cmd rejects a self-loop with the offending path"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            from-id   (id-of-created from-path "from")]
        (is (thrown-with-msg? Exception #"cycle"
                              (cli/dep-cmd (ctx tmp) {:from from-id :to from-id}))))))

  (testing "dep-cmd rejects an edge that would close a cycle"
    (with-tmp tmp
      (let [a-path (cli/create-cmd (ctx tmp) {:title "A"})
            b-path (cli/create-cmd (ctx tmp) {:title "B"})
            a-id   (id-of-created a-path "a")
            b-id   (id-of-created b-path "b")
            _      (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})]
        ;; now adding b -> a would close a cycle
        (try
          (cli/dep-cmd (ctx tmp) {:from b-id :to a-id})
          (is false "expected an exception")
          (catch Exception e
            (let [data (ex-data e)]
              (is (contains? data :cycle))
              (is (vector? (:cycle data)))
              (is (= b-id (first (:cycle data))))
              (is (= b-id (last (:cycle data))))))))))

  (testing "dep-cmd allows a forward ref to a non-existent ticket (broken refs are lenient)"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            from-id   (id-of-created from-path "from")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to "kno-ghost"})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (= ["kno-ghost"] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "dep-cmd returns nil when from ticket does not exist"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/dep-cmd (ctx tmp) {:from "kno-nope" :to "kno-other"}))))))

(deftest dep-cmd-json-test
  (testing "dep-cmd with :json? returns the from ticket post-mutation, with updated :deps"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            out       (cli/dep-cmd (ctx tmp) {:from from-id :to to-id :json? true})
            parsed    (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= from-id (get-in parsed [:data :id])))
        (is (= [to-id] (get-in parsed [:data :deps]))
            "data is the from ticket with the new :deps array"))))

  (testing "dep-cmd with :json? on idempotent re-add still returns the from ticket"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            out       (cli/dep-cmd (ctx tmp) {:from from-id :to to-id :json? true})
            parsed    (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= [to-id] (get-in parsed [:data :deps]))
            "no duplicate entry on re-add")))))

(deftest undep-cmd-test
  (testing "undep-cmd removes the dep entry"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            _         (cli/undep-cmd (ctx tmp) {:from from-id :to to-id})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (not (contains? (:frontmatter loaded) :deps))
            "removing the last dep should drop the :deps key entirely"))))

  (testing "undep-cmd preserves other deps"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            b-path    (cli/create-cmd (ctx tmp) {:title "B"})
            c-path    (cli/create-cmd (ctx tmp) {:title "C"})
            from-id   (id-of-created from-path "from")
            b-id      (id-of-created b-path "b")
            c-id      (id-of-created c-path "c")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to b-id})
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to c-id})
            _         (cli/undep-cmd (ctx tmp) {:from from-id :to b-id})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (= [c-id] (vec (get-in loaded [:frontmatter :deps])))))))

  (testing "undep-cmd is idempotent: removing a non-existent dep is a no-op"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            from-id   (id-of-created from-path "from")
            ;; no dep added; undep-cmd should be a clean no-op
            _         (cli/undep-cmd (ctx tmp) {:from from-id :to "kno-other"})
            loaded    (store/load-one tmp ".tickets" from-id)]
        (is (not (contains? (:frontmatter loaded) :deps))))))

  (testing "undep-cmd returns nil when from ticket does not exist"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/undep-cmd (ctx tmp) {:from "kno-nope" :to "kno-other"}))))))

(deftest undep-cmd-json-test
  (testing "undep-cmd with :json? returns the from ticket post-mutation"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            b-path    (cli/create-cmd (ctx tmp) {:title "B"})
            c-path    (cli/create-cmd (ctx tmp) {:title "C"})
            from-id   (id-of-created from-path "from")
            b-id      (id-of-created b-path "b")
            c-id      (id-of-created c-path "c")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to b-id})
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to c-id})
            out       (cli/undep-cmd (ctx tmp) {:from from-id :to b-id :json? true})
            parsed    (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= from-id (get-in parsed [:data :id])))
        (is (= [c-id] (get-in parsed [:data :deps]))
            "data is the from ticket with the dep removed"))))

  (testing "undep-cmd with :json? on the last dep drops the :deps key entirely"
    (with-tmp tmp
      (let [from-path (cli/create-cmd (ctx tmp) {:title "From"})
            to-path   (cli/create-cmd (ctx tmp) {:title "To"})
            from-id   (id-of-created from-path "from")
            to-id     (id-of-created to-path "to")
            _         (cli/dep-cmd (ctx tmp) {:from from-id :to to-id})
            out       (cli/undep-cmd (ctx tmp) {:from from-id :to to-id :json? true})
            parsed    (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= [] (get-in parsed [:data :deps]))
            "removing the last dep emits :deps as [] in the JSON envelope (disk YAML still pruned)")))))

(deftest ready-cmd-test
  (testing "ready-cmd lists open tickets with all-terminal deps"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha task"})
            b (cli/create-cmd (ctx tmp) {:title "Beta task"})
            a-id (id-of-created a "alpha-task")
            b-id (id-of-created b "beta-task")
            ;; depend Alpha on Beta, then close Beta — Alpha becomes ready
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            _    (cli/close-cmd (ctx tmp) {:id b-id})
            out  (cli/view-cmd :ready (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "Alpha task")
            "ready ticket Alpha task appears in the table")
        (is (not (str/includes? out "Beta task"))
            "closed ticket Beta task does not appear"))))

  (testing "ready-cmd excludes blocked tickets"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha task"})
            b (cli/create-cmd (ctx tmp) {:title "Beta task"})
            a-id (id-of-created a "alpha-task")
            b-id (id-of-created b "beta-task")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            ;; Beta is open ⇒ Alpha is blocked
            out  (cli/view-cmd :ready (ctx tmp) {:tty? false :color? false})]
        (is (not (str/includes? out "Alpha task")) "blocked Alpha excluded")
        (is (str/includes? out "Beta task") "Beta has no deps, is ready"))))

  (testing "ready-cmd with :json? returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (let [out (cli/view-cmd :ready (ctx tmp) {:json? true})]
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":["))
        (is (str/includes? out "\"status\":\"open\"")))))

  (testing "ready-cmd --mode afk excludes hitl tickets"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Afk job"  :mode "afk"})
      (cli/create-cmd (ctx tmp) {:title "Hitl job" :mode "hitl"})
      (let [out (cli/view-cmd :ready (ctx tmp)
                              {:tty? false :color? false :mode #{"afk"}})]
        (is (str/includes? out "Afk job"))
        (is (not (str/includes? out "Hitl job"))))))

  (testing "ready-cmd applies :mode filter BEFORE :limit truncation"
    ;; Three afk + three hitl tickets, all ready (no deps).
    ;; --limit 2 with --mode afk must return up to 2 *afk* tickets,
    ;; not 2 from the unfiltered ready set (which would have included hitl).
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Hitl one"   :mode "hitl"})
      (cli/create-cmd (ctx tmp) {:title "Hitl two"   :mode "hitl"})
      (cli/create-cmd (ctx tmp) {:title "Hitl three" :mode "hitl"})
      (cli/create-cmd (ctx tmp) {:title "Afk one"    :mode "afk"})
      (cli/create-cmd (ctx tmp) {:title "Afk two"    :mode "afk"})
      (cli/create-cmd (ctx tmp) {:title "Afk three"  :mode "afk"})
      (let [out (cli/view-cmd :ready (ctx tmp)
                              {:tty? false :color? false
                               :mode #{"afk"} :limit 2})
            afk-hits (count (re-seq #"Afk " out))
            hitl-hits (count (re-seq #"Hitl " out))]
        (is (= 2 afk-hits)
            "exactly two afk rows after limit applied to afk-only ready set")
        (is (zero? hitl-hits)
            "no hitl rows leak through when --mode afk is set"))))

  (testing "ready-cmd --limit without :mode caps the unfiltered ready set"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Job alpha"})
      (cli/create-cmd (ctx tmp) {:title "Job beta"})
      (cli/create-cmd (ctx tmp) {:title "Job gamma"})
      (let [out (cli/view-cmd :ready (ctx tmp)
                              {:tty? false :color? false :limit 2})
            hits (count (re-seq #"Job " out))]
        (is (= 2 hits))))))

(deftest freeform-body-round-trip-test
  (testing "freeform body sections survive save! → load → save! unchanged"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Bug"})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--bug\.md")
                        second)
            ;; replace body with freeform sections that knot does NOT
            ;; produce by default; their survival proves there is no
            ;; section enforcement.
            custom "# Bug

## Reproduction Steps

1. Click foo
2. Observe bar

## Expected vs Actual

Expected: green
Actual: red

## Workaround

Restart the daemon.
"
            loaded (store/load-one tmp ".tickets" id)
            ticket {:frontmatter (:frontmatter loaded) :body custom}
            _      (store/save! tmp ".tickets" id nil ticket
                                {:now "2026-04-28T11:00:00Z"
                                 :terminal-statuses #{"closed"}})
            re-loaded (store/load-one tmp ".tickets" id)]
        (is (= custom (:body re-loaded))
            "custom freeform sections preserved verbatim across save/load"))))

  (testing "edit-cmd preserves freeform sections (no enforcement on reload)"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Bug"})
            id     (->> (fs/file-name path)
                        (re-matches #"(.+)--bug\.md")
                        second)
            custom "# Bug\n\n## Reproduction Steps\n\nstep 1\nstep 2\n"
            ;; simulate an editor session by rewriting the on-disk file
            edit-fn (fn [p]
                      (let [existing (slurp p)
                            parsed   (ticket/parse existing)
                            edited   (assoc parsed :body custom)]
                        (spit p (ticket/render edited))))
            _      (cli/edit-cmd (ctx tmp) {:id id :editor-fn edit-fn})
            after  (store/load-one tmp ".tickets" id)]
        (is (= custom (:body after))
            "edit-cmd reload+resave does not strip custom body sections")))))

(deftest closed-cmd-test
  (testing "closed-cmd returns terminal-status tickets sorted by :closed desc"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Alpha"})
            b (cli/create-cmd c {:title "Beta"})
            d (cli/create-cmd c {:title "Gamma"})
            _ a _ b _ d
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            d-id (id-of-created d "gamma")
            ;; close each at a distinct timestamp; gamma closed last → first
            _    (cli/close-cmd (assoc c :now "2026-04-28T11:00:00Z") {:id a-id})
            _    (cli/close-cmd (assoc c :now "2026-04-28T12:00:00Z") {:id b-id})
            _    (cli/close-cmd (assoc c :now "2026-04-28T13:00:00Z") {:id d-id})
            out  (cli/view-cmd :closed c {:tty? false :color? false})
            ;; Beta is alphabetically before alpha and gamma — title order
            ;; can't accidentally produce the right ordering, so the order
            ;; of titles in the rendered table proves the :closed sort.
            ai   (str/index-of out "Alpha")
            bi   (str/index-of out "Beta")
            gi   (str/index-of out "Gamma")]
        (is (and ai bi gi) "all three closed tickets present")
        (is (< gi bi ai)
            "rows ordered Gamma → Beta → Alpha by :closed desc"))))

  (testing "closed-cmd with :limit caps result count, taking newest first"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Alpha"})
            b (cli/create-cmd c {:title "Beta"})
            d (cli/create-cmd c {:title "Gamma"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            d-id (id-of-created d "gamma")
            _    (cli/close-cmd (assoc c :now "2026-04-28T11:00:00Z") {:id a-id})
            _    (cli/close-cmd (assoc c :now "2026-04-28T12:00:00Z") {:id b-id})
            _    (cli/close-cmd (assoc c :now "2026-04-28T13:00:00Z") {:id d-id})
            out  (cli/view-cmd :closed c {:tty? false :color? false :limit 2})]
        (is (str/includes? out "Gamma") "newest closed kept")
        (is (str/includes? out "Beta")  "second-newest kept")
        (is (not (str/includes? out "Alpha"))
            "oldest closed dropped beyond --limit"))))

  (testing "closed-cmd without :limit returns every closed ticket"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Alpha"})
            b (cli/create-cmd c {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/close-cmd c {:id a-id})
            _    (cli/close-cmd c {:id b-id})
            out  (cli/view-cmd :closed c {:tty? false :color? false})]
        (is (str/includes? out "Alpha"))
        (is (str/includes? out "Beta")))))

  (testing "closed-cmd excludes live tickets"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Live one"})
            b (cli/create-cmd c {:title "Will close"})
            _ a
            b-id (id-of-created b "will-close")
            _    (cli/close-cmd c {:id b-id})
            out  (cli/view-cmd :closed c {:tty? false :color? false})]
        (is (str/includes? out "Will close"))
        (is (not (str/includes? out "Live one"))))))

  (testing "closed-cmd with :json? true returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Alpha"})
            a-id (id-of-created a "alpha")
            _    (cli/close-cmd c {:id a-id})
            out  (cli/view-cmd :closed c {:json? true})]
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":["))
        (is (str/includes? out "\"status\":\"closed\"")))))

  (testing "closed-cmd returns an empty-table (header only) when none closed"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (cli/create-cmd (ctx tmp) {:title "Live"})
      (let [out (cli/view-cmd :closed (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "ID"))
        (is (not (str/includes? out "Live"))))))

  (testing "closed-cmd sorts tickets without a :closed stamp last"
    ;; Locks in the missing-:closed branch of by-closed-desc. Legacy
    ;; archive files predating the :closed stamp must still load, but
    ;; they have no timestamp to compare against — they must sort after
    ;; every stamped ticket regardless of input order. Exercising this
    ;; branch via close-cmd is impossible (it always stamps), so the
    ;; legacy file is hand-written.
    (with-tmp tmp
      (let [c        (ctx tmp)
            stamped  (cli/create-cmd c {:title "Stamped"})
            stamped-id (id-of-created stamped "stamped")
            _        (cli/close-cmd (assoc c :now "2026-04-28T11:00:00Z")
                                    {:id stamped-id})
            archive  (fs/path tmp ".tickets" "archive")
            _        (fs/create-dirs archive)
            ;; Hand-rolled archive ticket: status is terminal, so closed-cmd
            ;; must include it, but no :closed key — exercises the comparator
            ;; branch where ca is nil.
            legacy   (str (fs/path archive "kno-legacy0001--legacy.md"))
            _        (spit legacy
                           (str "---\n"
                                "id: kno-legacy0001\n"
                                "title: Legacy\n"
                                "status: closed\n"
                                "type: task\n"
                                "priority: 2\n"
                                "created: 2025-01-01T00:00:00Z\n"
                                "updated: 2025-01-01T00:00:00Z\n"
                                "---\n"))
            out      (cli/view-cmd :closed c {:tty? false :color? false})
            stamped-i (str/index-of out "Stamped")
            legacy-i  (str/index-of out "Legacy")]
        (is (and stamped-i legacy-i)
            "both stamped and legacy tickets present in output")
        (is (< stamped-i legacy-i)
            "stamped ticket sorts before unstamped legacy ticket"))))

  (testing "closed-cmd sorts unstamped tickets last regardless of input order"
    ;; Cover the symmetric branch (cb nil) — load-all sorts by filename,
    ;; so put the unstamped file first alphabetically. If by-closed-desc
    ;; were `(compare cb ca)` unconditionally, nil compare would throw.
    (with-tmp tmp
      (let [c        (ctx tmp)
            archive  (fs/path tmp ".tickets" "archive")
            _        (fs/create-dirs archive)
            _        (spit (str (fs/path archive "kno-aaa00001--aaa.md"))
                           (str "---\n"
                                "id: kno-aaa00001\n"
                                "title: Unstamped\n"
                                "status: closed\n"
                                "type: task\n"
                                "priority: 2\n"
                                "created: 2025-01-01T00:00:00Z\n"
                                "updated: 2025-01-01T00:00:00Z\n"
                                "---\n"))
            stamped  (cli/create-cmd c {:title "Zeta"})
            zeta-id  (id-of-created stamped "zeta")
            _        (cli/close-cmd (assoc c :now "2026-04-28T11:00:00Z")
                                    {:id zeta-id})
            out      (cli/view-cmd :closed c {:tty? false :color? false})
            zeta-i   (str/index-of out "Zeta")
            unst-i   (str/index-of out "Unstamped")]
        (is (and zeta-i unst-i))
        (is (< zeta-i unst-i)
            "Zeta (stamped) sorts before Unstamped regardless of filename order"))))

  (testing "closed-cmd / ready-cmd reject --limit 0 and negative limits"
    ;; nil limit (the no-flag case) is the only non-positive value that
    ;; means 'no limit'. An explicit 0 or negative is almost always a
    ;; mistake and should fail loudly rather than be silently ignored.
    (with-tmp tmp
      (let [c (ctx tmp)]
        (cli/create-cmd c {:title "Live"})
        (doseq [n [0 -1 -42]
                source [:closed :ready]]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"--limit must be a positive integer"
               (cli/view-cmd source c {:tty? false :color? false :limit n}))
              (str source " with limit " n " should throw"))))))

  (testing "closed-cmd / ready-cmd accept nil :limit (no-flag case)"
    ;; Sanity: the explicit-non-positive rejection above must not have
    ;; broken the common 'no --limit' code path.
    (with-tmp tmp
      (let [c (ctx tmp)
            _ (cli/create-cmd c {:title "Live"})]
        (is (string? (cli/view-cmd :closed c {:tty? false :color? false})))
        (is (string? (cli/view-cmd :ready c {:tty? false :color? false})))))))

(deftest blocked-cmd-test
  (testing "blocked-cmd lists tickets with non-terminal deps"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha task"})
            b (cli/create-cmd (ctx tmp) {:title "Beta task"})
            a-id (id-of-created a "alpha-task")
            b-id (id-of-created b "beta-task")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (cli/view-cmd :blocked (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "Alpha task") "blocked Alpha appears")
        (is (not (str/includes? out "Beta task")) "Beta has no deps, not blocked"))))

  (testing "blocked-cmd with :json? returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (cli/view-cmd :blocked (ctx tmp) {:json? true})]
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":["))))))

(deftest check-cmd-clean-test
  (testing "check-cmd on a clean project returns exit 0 with an ok footer"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (let [{:keys [exit stdout stderr]} (cli/check-cmd (ctx tmp) {})]
        (is (zero? exit))
        (is (str/blank? stderr))
        (is (str/includes? stdout "ok"))
        (is (str/includes? stdout "scanned"))
        (is (str/includes? stdout "live=1"))
        (is (str/includes? stdout "archive=0"))))))

(deftest check-cmd-errors-test
  (testing "check-cmd with a hand-edited dep cycle returns exit 1 and a row per issue"
    (with-tmp tmp
      (let [a    (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b    (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            b-loaded (store/load-one tmp ".tickets" b-id)
            _ (store/save! tmp ".tickets" b-id nil
                           (assoc b-loaded :frontmatter
                                  (assoc (:frontmatter b-loaded) :deps [a-id]))
                           {:now "2026-04-28T11:00:00Z"
                            :terminal-statuses #{"closed"}})
            {:keys [exit stdout stderr]} (cli/check-cmd (ctx tmp) {})]
        (is (= 1 exit))
        (is (str/blank? stderr))
        (is (str/includes? stdout "dep_cycle"))
        (is (str/includes? stdout "SEVERITY"))
        (is (str/includes? stdout "CODE"))))))

(deftest check-cmd-json-clean-test
  (testing "check-cmd --json on a clean project: ok:true envelope, exit 0"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (let [{:keys [exit stdout stderr]} (cli/check-cmd (ctx tmp) {:json? true})
            parsed (cheshire/parse-string stdout true)]
        (is (zero? exit))
        (is (str/blank? stderr))
        (is (= 1   (:schema_version parsed)))
        (is (true? (:ok parsed)))
        (is (= [] (get-in parsed [:data :issues])))
        (is (= {:live 1 :archive 0 :docs 0} (get-in parsed [:data :scanned])))))))

(deftest check-cmd-json-errors-test
  (testing "check-cmd --json with errors: ok:false coexists with :data, exit 1"
    (with-tmp tmp
      (let [a    (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b    (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            b-loaded (store/load-one tmp ".tickets" b-id)
            _ (store/save! tmp ".tickets" b-id nil
                           (assoc b-loaded :frontmatter
                                  (assoc (:frontmatter b-loaded) :deps [a-id]))
                           {:now "2026-04-28T11:00:00Z"
                            :terminal-statuses #{"closed"}})
            {:keys [exit stdout]} (cli/check-cmd (ctx tmp) {:json? true})
            parsed (cheshire/parse-string stdout true)]
        (is (= 1   exit))
        (is (false? (:ok parsed)))
        (is (vector? (get-in parsed [:data :issues])))
        (is (some #(= "dep_cycle" (:code %)) (get-in parsed [:data :issues])))
        (is (not (contains? parsed :error)) ":error slot reserved for cannot-scan")))))

(deftest check-cmd-unknown-severity-test
  (testing "check-cmd rejects unknown --severity values, exit 2 with stderr (no JSON)"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (let [{:keys [exit stdout stderr]}
            (cli/check-cmd (ctx tmp) {:severity #{:loud}})]
        (is (= 2 exit))
        (is (str/blank? stdout))
        (is (str/includes? stderr "severity"))
        (is (str/includes? stderr "loud")))))

  (testing "check-cmd --json + unknown severity: stderr in both modes (arg-parsing-stays-on-stderr), exit 2"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (let [{:keys [exit stdout stderr]}
            (cli/check-cmd (ctx tmp) {:severity #{:loud} :json? true})]
        (is (= 2 exit))
        (is (str/blank? stdout) "no stdout under --json for arg-parse failures")
        (is (str/includes? stderr "severity"))
        (is (str/includes? stderr "loud"))))))

(deftest check-cmd-filter-test
  (testing "--code filter narrows issues; exit code reflects filtered view (grep semantics)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            b-loaded (store/load-one tmp ".tickets" b-id)
            _ (store/save! tmp ".tickets" b-id nil
                           (assoc b-loaded :frontmatter
                                  (assoc (:frontmatter b-loaded)
                                         :deps  [a-id]
                                         :links ["ghost"]))
                           {:now "2026-04-28T11:00:00Z"
                            :terminal-statuses #{"closed"}})
            {full-exit :exit}                  (cli/check-cmd (ctx tmp) {})
            {filt-exit :exit filt-out :stdout} (cli/check-cmd (ctx tmp)
                                                              {:code #{:does_not_exist}
                                                               :json? true})
            parsed (cheshire/parse-string filt-out true)]
        (is (= 1 full-exit) "errors present without filter -> exit 1")
        (is (= 0 filt-exit) "filter matches nothing -> exit 0 (clean view)")
        (is (true? (:ok parsed)))
        (is (= [] (get-in parsed [:data :issues])))))))

(deftest dep-tree-cmd-test
  (testing "dep-tree-cmd renders the root id and its deps"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            out  (cli/dep-tree-cmd (ctx tmp) {:id a-id})]
        (is (string? out))
        (is (str/includes? out a-id))
        (is (str/includes? out "Alpha"))
        (is (str/includes? out b-id))
        (is (str/includes? out "Beta"))
        (is (str/includes? out "└──")))))

  (testing "dep-tree-cmd dedupes diamond branches by default (↑ on second occurrence)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            d (cli/create-cmd (ctx tmp) {:title "Delta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            d-id (id-of-created d "delta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to c-id})
            _    (cli/dep-cmd (ctx tmp) {:from b-id :to d-id})
            _    (cli/dep-cmd (ctx tmp) {:from c-id :to d-id})
            out  (cli/dep-tree-cmd (ctx tmp) {:id a-id})]
        (is (str/includes? out "↑")
            "the second occurrence of Delta should be marked with ↑"))))

  (testing "dep-tree-cmd --full expands diamond branches fully (no ↑)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            d (cli/create-cmd (ctx tmp) {:title "Delta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            d-id (id-of-created d "delta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to c-id})
            _    (cli/dep-cmd (ctx tmp) {:from b-id :to d-id})
            _    (cli/dep-cmd (ctx tmp) {:from c-id :to d-id})
            out  (cli/dep-tree-cmd (ctx tmp) {:id a-id :full? true})]
        (is (not (str/includes? out "↑"))
            "no ↑ markers in --full mode"))))

  (testing "dep-tree-cmd --json returns a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id (id-of-created a "alpha")
            out  (cli/dep-tree-cmd (ctx tmp) {:id a-id :json? true})]
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out (str "\"id\":\"" a-id "\""))))))

  (testing "dep-tree-cmd renders [missing] for an unknown root id"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/dep-tree-cmd (ctx tmp) {:id "kno-ghost"})]
        (is (str/includes? out "kno-ghost"))
        (is (str/includes? out "[missing]")))))

  (testing "dep-tree-cmd warns to stderr for broken refs in the rendered subtree"
    (with-tmp tmp
      (let [a       (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id    (id-of-created a "alpha")
            _       (cli/dep-cmd (ctx tmp) {:from a-id :to "kno-ghost"})
            err     (with-err-str (cli/dep-tree-cmd (ctx tmp) {:id a-id}))]
        (is (str/includes? err a-id) "stderr framing names the source ticket")
        (is (str/includes? err "kno-ghost"))
        (is (str/includes? err "missing")))))

  (testing "dep-tree-cmd does not warn when no refs are broken"
    (with-tmp tmp
      (let [a    (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b    (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            err  (with-err-str (cli/dep-tree-cmd (ctx tmp) {:id a-id}))]
        (is (= "" err))))))

(deftest link-cmd-test
  (testing "link-cmd writes a symmetric pair: each id appears in the other's :links"
    (with-tmp tmp
      (let [a-path (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b-path (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id   (id-of-created a-path "alpha")
            b-id   (id-of-created b-path "beta")
            _      (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            la     (store/load-one tmp ".tickets" a-id)
            lb     (store/load-one tmp ".tickets" b-id)]
        (is (= [b-id] (vec (get-in la [:frontmatter :links]))))
        (is (= [a-id] (vec (get-in lb [:frontmatter :links])))))))

  (testing "link-cmd with three ids creates symmetric links across every pair"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id c-id]})
            la   (store/load-one tmp ".tickets" a-id)
            lb   (store/load-one tmp ".tickets" b-id)
            lc   (store/load-one tmp ".tickets" c-id)]
        (is (= #{b-id c-id} (set (get-in la [:frontmatter :links]))))
        (is (= #{a-id c-id} (set (get-in lb [:frontmatter :links]))))
        (is (= #{a-id b-id} (set (get-in lc [:frontmatter :links])))))))

  (testing "link-cmd is idempotent: relinking does not duplicate"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            la   (store/load-one tmp ".tickets" a-id)
            lb   (store/load-one tmp ".tickets" b-id)]
        (is (= [b-id] (vec (get-in la [:frontmatter :links]))))
        (is (= [a-id] (vec (get-in lb [:frontmatter :links]))))
        (is (= 1 (count (get-in la [:frontmatter :links])))
            "no duplicate entries on relink"))))

  (testing "link-cmd refuses fewer than two ids"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (thrown-with-msg? Exception #"two or more"
                            (cli/link-cmd (ctx tmp) {:ids ["only-one"]})))
      (is (thrown-with-msg? Exception #"two or more"
                            (cli/link-cmd (ctx tmp) {:ids []})))))

  (testing "link-cmd returns a vector of all saved paths (one per ticket)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            paths (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})]
        (is (vector? paths))
        (is (= 2 (count paths)))
        (is (every? #(str/ends-with? % ".md") paths)))))

  (testing "link-cmd preserves links across additional sessions (stable order)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            _    (cli/link-cmd (ctx tmp) {:ids [a-id c-id]})
            la   (store/load-one tmp ".tickets" a-id)]
        (is (= [b-id c-id] (vec (get-in la [:frontmatter :links])))
            "subsequent links append; no reorder"))))

  (testing "link-cmd with :json? returns an array of post-mutation tickets"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            out  (cli/link-cmd (ctx tmp) {:ids [a-id b-id c-id] :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (vector? (:data parsed)))
        (is (= 3 (count (:data parsed))))
        (is (= #{a-id b-id c-id}
               (set (map :id (:data parsed))))
            "data array contains every touched ticket")
        (is (not (contains? (get-in parsed [:data 0]) :body))
            "body excluded from list-style envelope")
        (let [a-entry (first (filter #(= a-id (:id %)) (:data parsed)))]
          (is (= #{b-id c-id} (set (:links a-entry)))
              "each entry shows its post-mutation :links")))))

  (testing "link-cmd raises a clear error when an id does not resolve"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id (id-of-created a "alpha")]
        (is (thrown-with-msg? Exception #"kno-ghost"
                              (cli/link-cmd (ctx tmp) {:ids [a-id "kno-ghost"]})))
        (is (not (contains? (:frontmatter (store/load-one tmp ".tickets" a-id))
                            :links))
            "all-or-nothing: a-id's :links must not be written when any target id fails to resolve")))))

(deftest unlink-cmd-test
  (testing "unlink-cmd removes the link from both files"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/link-cmd   (ctx tmp) {:ids [a-id b-id]})
            _    (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id})
            la   (store/load-one tmp ".tickets" a-id)
            lb   (store/load-one tmp ".tickets" b-id)]
        (is (not (contains? (:frontmatter la) :links))
            "removing the only link should drop :links from a")
        (is (not (contains? (:frontmatter lb) :links))
            "removing the only link should drop :links from b"))))

  (testing "unlink-cmd preserves other links across the symmetric removal"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            c (cli/create-cmd (ctx tmp) {:title "Gamma"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            c-id (id-of-created c "gamma")
            ;; a↔b, a↔c, b↔c after link a b c
            _    (cli/link-cmd   (ctx tmp) {:ids [a-id b-id c-id]})
            _    (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id})
            la   (store/load-one tmp ".tickets" a-id)
            lb   (store/load-one tmp ".tickets" b-id)
            lc   (store/load-one tmp ".tickets" c-id)]
        (is (= [c-id] (vec (get-in la [:frontmatter :links])))
            "a-c link survives the a-b removal")
        (is (= [c-id] (vec (get-in lb [:frontmatter :links])))
            "b-c link survives the a-b removal")
        (is (= #{a-id b-id} (set (get-in lc [:frontmatter :links])))
            "c is unaffected by the a-b removal"))))

  (testing "unlink-cmd is idempotent: removing a non-existent link is a no-op"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            ;; never linked; unlink should be a clean no-op
            _    (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id})
            la   (store/load-one tmp ".tickets" a-id)
            lb   (store/load-one tmp ".tickets" b-id)]
        (is (not (contains? (:frontmatter la) :links)))
        (is (not (contains? (:frontmatter lb) :links))))))

  (testing "unlink-cmd raises a clear error when from does not resolve"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (thrown-with-msg? Exception #"kno-ghost"
                            (cli/unlink-cmd (ctx tmp) {:from "kno-ghost" :to "kno-other"})))))

  (testing "unlink-cmd returns a vector of saved paths"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            paths (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id})]
        (is (vector? paths))
        (is (= 2 (count paths)))))))

(deftest unlink-cmd-json-test
  (testing "unlink-cmd with :json? returns array of post-mutation tickets (both touched)"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            out  (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (vector? (:data parsed)))
        (is (= 2 (count (:data parsed))))
        (is (= #{a-id b-id} (set (map :id (:data parsed)))))
        (let [a-entry (first (filter #(= a-id (:id %)) (:data parsed)))]
          (is (= [] (:links a-entry))
              "removed last link emits :links as [] in envelope (disk YAML still pruned)")))))

  (testing "unlink-cmd with :json? returns just the from ticket when to does not exist"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Alpha"})
            b (cli/create-cmd (ctx tmp) {:title "Beta"})
            a-id (id-of-created a "alpha")
            b-id (id-of-created b "beta")
            _    (cli/link-cmd (ctx tmp) {:ids [a-id b-id]})
            ;; Delete b's file so only a survives
            b-path (store/ticket-file tmp ".tickets" b-id)
            _      (fs/delete b-path)
            out    (cli/unlink-cmd (ctx tmp) {:from a-id :to b-id :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= 1 (count (:data parsed)))
            "data is a 1-element array when :to does not resolve")
        (is (= a-id (get-in parsed [:data 0 :id])))))))

(deftest delete-cmd-leaf-test
  (testing "delete-cmd removes a live leaf ticket and returns {:path :cleaned []}"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Junk"})
            id     (id-of-created path "junk")
            before (fs/exists? path)
            out    (cli/delete-cmd (ctx tmp) {:id id})]
        (is before "precondition: ticket file exists before delete")
        (is (= (str path) (str (:path out)))
            "delete-cmd returns the removed path under :path")
        (is (= [] (:cleaned out))
            ":cleaned is [] for the leaf-only path")
        (is (not (fs/exists? path))
            "ticket file is gone from .tickets/ after delete"))))

  (testing "delete-cmd removes an archived leaf ticket"
    (with-tmp tmp
      (let [path     (cli/create-cmd (ctx tmp) {:title "Old"})
            id       (id-of-created path "old")
            _        (cli/close-cmd (ctx tmp) {:id id :summary "shipped"})
            archived (store/ticket-file tmp ".tickets" id)
            out      (cli/delete-cmd (ctx tmp) {:id id})]
        (is (str/includes? archived "archive")
            "precondition: closed ticket lives under .tickets/archive/")
        (is (= (str archived) (str (:path out)))
            "delete-cmd returns the archived path under :path")
        (is (= [] (:cleaned out))
            ":cleaned is [] for the leaf-only path")
        (is (not (fs/exists? archived))
            "archived file is gone after delete")))))

(deftest delete-cmd-refusal-test
  (testing "delete-cmd refuses (throws :has-incoming-refs) when a live ticket has the target in :deps"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            referrer-p  (cli/create-cmd (ctx tmp) {:title "Referrer"})
            referrer-id (id-of-created referrer-p "referrer")
            _           (cli/dep-cmd (ctx tmp) {:from referrer-id :to target-id})]
        (try
          (cli/delete-cmd (ctx tmp) {:id target-id})
          (is false "delete-cmd should throw when there is an incoming :deps reference")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :has-incoming-refs (:kind d))
                  "ex-info should carry :kind :has-incoming-refs")
              (is (= [{:id referrer-id :field :deps}] (:referrers d))
                  "referrers payload should enumerate the referrer + field")
              (is (fs/exists? target-path)
                  "target file must NOT be deleted when refusal fires")))))))

  (testing "delete-cmd refuses when a live ticket has the target as :parent"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Parent"})
            target-id   (id-of-created target-path "parent")
            child-path  (cli/create-cmd (ctx tmp) {:title "Child" :parent target-id})
            child-id    (id-of-created child-path "child")]
        (try
          (cli/delete-cmd (ctx tmp) {:id target-id})
          (is false "delete-cmd should throw when a child names the target as :parent")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :has-incoming-refs (:kind d)))
              (is (= [{:id child-id :field :parent}] (:referrers d)))
              (is (fs/exists? target-path))))))))

  (testing "delete-cmd refuses when a live ticket has the target in :links"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            peer-path   (cli/create-cmd (ctx tmp) {:title "Peer"})
            peer-id     (id-of-created peer-path "peer")
            _           (cli/link-cmd (ctx tmp) {:ids [target-id peer-id]})]
        (try
          (cli/delete-cmd (ctx tmp) {:id target-id})
          (is false "delete-cmd should throw when a peer has the target in :links")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :has-incoming-refs (:kind d)))
              (is (= [{:id peer-id :field :links}] (:referrers d)))
              (is (fs/exists? target-path))))))))

  (testing "delete-cmd refuses when an ARCHIVED ticket references the target"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            ref-path    (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id      (id-of-created ref-path "referrer")
            _           (cli/dep-cmd (ctx tmp) {:from ref-id :to target-id})
            ;; Close the referrer so its file moves to .tickets/archive/
            _           (cli/close-cmd (ctx tmp) {:id ref-id :summary "done"})
            archived    (store/ticket-file tmp ".tickets" ref-id)]
        (is (str/includes? archived "archive")
            "precondition: referrer is now archived")
        (try
          (cli/delete-cmd (ctx tmp) {:id target-id})
          (is false "delete-cmd should throw even when only an archived ticket references the target")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :has-incoming-refs (:kind d)))
              (is (= [{:id ref-id :field :deps}] (:referrers d)))
              (is (fs/exists? target-path))))))))

  (testing "delete-cmd referrer payload enumerates every referrer + field, sorted by id"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            a-path      (cli/create-cmd (ctx tmp) {:title "A"})
            a-id        (id-of-created a-path "a")
            b-path      (cli/create-cmd (ctx tmp) {:title "B" :parent target-id})
            b-id        (id-of-created b-path "b")
            _           (cli/dep-cmd  (ctx tmp) {:from a-id :to target-id})
            _           (cli/link-cmd (ctx tmp) {:ids [a-id target-id]})]
        (try
          (cli/delete-cmd (ctx tmp) {:id target-id})
          (is false "delete-cmd should throw with multiple referrers present")
          (catch clojure.lang.ExceptionInfo e
            (let [d         (ex-data e)
                  referrers (:referrers d)
                  expected  (vec (sort-by :id [{:id a-id :field :deps}
                                               {:id a-id :field :links}
                                               {:id b-id :field :parent}]))]
              (is (= :has-incoming-refs (:kind d)))
              (is (= expected referrers)
                  "every referrer×field row appears, sorted by referrer id")
              (is (= referrers (vec (sort-by :id referrers)))
                  "rows are sorted by :id for stable scripting"))))))))

(deftest delete-cmd-cascade-deps-test
  (testing "delete-cmd with :cascade? true drops the target from a referrer's :deps and unlinks the file"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            ref-path    (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id      (id-of-created ref-path "referrer")
            _           (cli/dep-cmd (ctx tmp) {:from ref-id :to target-id})
            out         (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})]
        (is (= (str target-path) (str (:path out)))
            "returned :path is the removed target's path")
        (is (= [{:id ref-id :fields [:deps]}] (:cleaned out))
            ":cleaned has one row naming the referrer + its dropped field")
        (is (not (fs/exists? target-path))
            "target file is unlinked after cascade")
        (let [ref-after (store/load-one tmp ".tickets" ref-id)]
          (is (not (contains? (:frontmatter ref-after) :deps))
              "referrer no longer carries a :deps key (dropped when list emptied)")))))

  (testing "cascade preserves a referrer's surviving :deps entries (only the target id is removed)"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            other-path  (cli/create-cmd (ctx tmp) {:title "Other"})
            other-id    (id-of-created other-path "other")
            ref-path    (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id      (id-of-created ref-path "referrer")
            _           (cli/dep-cmd (ctx tmp) {:from ref-id :to target-id})
            _           (cli/dep-cmd (ctx tmp) {:from ref-id :to other-id})
            _           (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})
            ref-after   (store/load-one tmp ".tickets" ref-id)]
        (is (= [other-id] (get-in ref-after [:frontmatter :deps]))
            ":deps keeps every non-target entry; key remains because list non-empty")))))

(deftest delete-cmd-cascade-links-test
  (testing "cascade drops the target from a referrer's :links"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            peer-path   (cli/create-cmd (ctx tmp) {:title "Peer"})
            peer-id     (id-of-created peer-path "peer")
            _           (cli/link-cmd (ctx tmp) {:ids [target-id peer-id]})
            out         (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})]
        (is (= [{:id peer-id :fields [:links]}] (:cleaned out)))
        (is (not (fs/exists? target-path)))
        (let [peer-after (store/load-one tmp ".tickets" peer-id)]
          (is (not (contains? (:frontmatter peer-after) :links))
              "peer no longer carries a :links key (dropped when list emptied)"))))))

(deftest delete-cmd-cascade-parent-test
  (testing "cascade dissocs a child's :parent when it pointed to the deleted target"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Parent"})
            target-id   (id-of-created target-path "parent")
            child-path  (cli/create-cmd (ctx tmp) {:title "Child" :parent target-id})
            child-id    (id-of-created child-path "child")
            out         (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})]
        (is (= [{:id child-id :fields [:parent]}] (:cleaned out)))
        (is (not (fs/exists? target-path)))
        (let [child-after (store/load-one tmp ".tickets" child-id)]
          (is (not (contains? (:frontmatter child-after) :parent))
              "child no longer carries a :parent key after cascade"))))))

(deftest delete-cmd-cascade-archived-referrer-test
  (testing "cascade rewrites archived referrers and bumps their :updated"
    (with-tmp tmp
      (let [target-path  (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id    (id-of-created target-path "target")
            ref-path     (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id       (id-of-created ref-path "referrer")
            _            (cli/dep-cmd (ctx tmp) {:from ref-id :to target-id})
            _            (cli/close-cmd (ctx tmp) {:id ref-id :summary "done"})
            archived     (store/ticket-file tmp ".tickets" ref-id)
            updated-pre  (get-in (store/load-one tmp ".tickets" ref-id)
                                 [:frontmatter :updated])
            ;; Delete the target using a context whose :now is later than
            ;; the archived referrer's :updated, so the bump is observable.
            later-ctx    (assoc (ctx tmp) :now "2026-04-29T11:00:00Z")
            out          (cli/delete-cmd later-ctx {:id target-id :cascade? true})]
        (is (str/includes? archived "archive")
            "precondition: referrer is archived")
        (is (= [{:id ref-id :fields [:deps]}] (:cleaned out))
            ":cleaned reports the archived referrer was rewritten")
        (let [ref-after  (store/load-one tmp ".tickets" ref-id)
              updated-post (get-in ref-after [:frontmatter :updated])]
          (is (not (contains? (:frontmatter ref-after) :deps))
              "archived referrer no longer has :deps")
          (is (not= updated-pre updated-post)
              ":updated is bumped on the archived referrer")
          (is (= "2026-04-29T11:00:00Z" updated-post)
              ":updated reflects the cascade's now")
          (is (str/includes? (store/ticket-file tmp ".tickets" ref-id)
                             "archive")
              "rewritten referrer stays under archive/ (status untouched)"))))))

(deftest delete-cmd-cascade-multi-field-referrer-test
  (testing "a referrer holding the target in :deps AND :links is cleaned in a single :cleaned row listing both fields"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            ref-path    (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id      (id-of-created ref-path "referrer")
            _           (cli/dep-cmd  (ctx tmp) {:from ref-id :to target-id})
            _           (cli/link-cmd (ctx tmp) {:ids [ref-id target-id]})
            out         (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})]
        (is (= [{:id ref-id :fields [:deps :links]}] (:cleaned out))
            "one :cleaned row per referrer, fields vector lists both keys")
        (let [ref-after (store/load-one tmp ".tickets" ref-id)
              fm        (:frontmatter ref-after)]
          (is (not (contains? fm :deps)))
          (is (not (contains? fm :links))
              "both fields are dropped in the same save"))))))

(deftest delete-cmd-cascade-on-leaf-test
  (testing "--cascade on a leaf ticket is a silent no-op: file removed, :cleaned []"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Junk"})
            id   (id-of-created path "junk")
            out  (cli/delete-cmd (ctx tmp) {:id id :cascade? true})]
        (is (= (str path) (str (:path out))))
        (is (= [] (:cleaned out))
            ":cleaned is [] when nothing referenced the target")
        (is (not (fs/exists? path)))))))

(deftest delete-cmd-cascade-json-success-test
  (testing "delete-cmd --cascade --json populates data.cleaned with [{id, fields:[...]}]"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            ref-path    (cli/create-cmd (ctx tmp) {:title "Referrer"})
            ref-id      (id-of-created ref-path "referrer")
            _           (cli/dep-cmd (ctx tmp) {:from ref-id :to target-id})
            out         (cli/delete-cmd (ctx tmp)
                                        {:id target-id :cascade? true :json? true})
            parsed      (cheshire/parse-string out true)]
        (is (= 1 (:schema_version parsed)))
        (is (true? (:ok parsed)))
        (is (= target-id (get-in parsed [:data :deleted :id])))
        (is (= [{:id ref-id :fields ["deps"]}]
               (get-in parsed [:data :cleaned]))
            "data.cleaned rows carry the referrer id + a string-typed fields array")
        (is (not (fs/exists? target-path))))))

  (testing "--cascade --json with multiple referrers sorts cleaned rows alphabetically by id"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            a-path      (cli/create-cmd (ctx tmp) {:title "A"})
            a-id        (id-of-created a-path "a")
            b-path      (cli/create-cmd (ctx tmp) {:title "B" :parent target-id})
            b-id        (id-of-created b-path "b")
            _           (cli/dep-cmd  (ctx tmp) {:from a-id :to target-id})
            _           (cli/link-cmd (ctx tmp) {:ids [a-id target-id]})
            out         (cli/delete-cmd (ctx tmp)
                                        {:id target-id :cascade? true :json? true})
            parsed      (cheshire/parse-string out true)
            cleaned     (get-in parsed [:data :cleaned])
            ids         (mapv :id cleaned)]
        (is (= (sort ids) ids) "cleaned rows sorted by :id")
        (is (= [{:id a-id :fields ["deps" "links"]}
                {:id b-id :fields ["parent"]}]
               cleaned)
            "each referrer appears once with every cleaned field"))))

  (testing "--cascade --json on a leaf emits data.cleaned: []"
    (with-tmp tmp
      (let [path (cli/create-cmd (ctx tmp) {:title "Junk"})
            id   (id-of-created path "junk")
            out  (cli/delete-cmd (ctx tmp) {:id id :cascade? true :json? true})
            parsed (cheshire/parse-string out true)]
        (is (true? (:ok parsed)))
        (is (= [] (get-in parsed [:data :cleaned])))))))

(deftest delete-cmd-cascade-partial-failure-test
  (testing "when a mid-batch referrer save throws, target survives and re-running --cascade is idempotent"
    (with-tmp tmp
      (let [target-path (cli/create-cmd (ctx tmp) {:title "Target"})
            target-id   (id-of-created target-path "target")
            a-path      (cli/create-cmd (ctx tmp) {:title "Alpha"})
            a-id        (id-of-created a-path "alpha")
            b-path      (cli/create-cmd (ctx tmp) {:title "Beta"})
            b-id        (id-of-created b-path "beta")
            _           (cli/dep-cmd (ctx tmp) {:from a-id :to target-id})
            _           (cli/dep-cmd (ctx tmp) {:from b-id :to target-id})
            real-save   store/save!
            ;; First referrer save succeeds; second throws.
            call-count  (atom 0)]
        (try
          (with-redefs [store/save!
                        (fn [& args]
                          (swap! call-count inc)
                          (if (= 2 @call-count)
                            (throw (ex-info "simulated mid-batch failure"
                                            {:kind ::simulated}))
                            (apply real-save args)))]
            (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})
            (is false "delete-cmd should re-throw on mid-batch failure"))
          (catch clojure.lang.ExceptionInfo e
            (is (= ::simulated (:kind (ex-data e)))
                "the original exception propagates out of delete-cmd")))
        (is (fs/exists? target-path)
            "target file is NOT unlinked when cascade fails mid-write")
        ;; One referrer was already cleaned, the other still references the target.
        (let [a-after  (store/load-one tmp ".tickets" a-id)
              b-after  (store/load-one tmp ".tickets" b-id)
              with-ref (filter (fn [t] (some #{target-id}
                                             (get-in t [:frontmatter :deps])))
                               [a-after b-after])]
          (is (= 1 (count with-ref))
              "exactly one referrer still has the target — the half-applied state"))
        ;; Idempotent re-run: now only one referrer remains; cascade succeeds.
        (let [out (cli/delete-cmd (ctx tmp) {:id target-id :cascade? true})]
          (is (not (fs/exists? target-path))
              "second cascade successfully unlinks the target")
          (is (= 1 (count (:cleaned out)))
              "only the still-referring ticket is cleaned on the re-run"))))))

(deftest delete-cmd-json-success-test
  (testing "delete-cmd with :json? true returns a success envelope wrapping deleted{id,path} and cleaned []"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp) {:title "Junk"})
            id     (id-of-created path "junk")
            out    (cli/delete-cmd (ctx tmp) {:id id :json? true})
            parsed (cheshire/parse-string out true)]
        (is (= 1 (:schema_version parsed)))
        (is (true? (:ok parsed)))
        (is (not (contains? parsed :error)))
        (is (= id (get-in parsed [:data :deleted :id]))
            "data.deleted.id is the resolved full id")
        (is (= [] (get-in parsed [:data :cleaned]))
            "data.cleaned is always [] for the leaf-only slice")
        (let [out-path (get-in parsed [:data :deleted :path])]
          (is (string? out-path))
          (is (str/includes? out-path ".tickets/")
              (str "data.deleted.path includes .tickets/, got " out-path))
          (is (str/ends-with? out-path "--junk.md"))
          (is (not (str/includes? out-path "\\"))
              "POSIX separators only (mirrors meta.archived_to from close --json)"))
        (is (not (fs/exists? path))
            "file still removed under --json"))))

  (testing "delete-cmd with :json? true on an archived ticket emits an archive path"
    (with-tmp tmp
      (let [path     (cli/create-cmd (ctx tmp) {:title "Old"})
            id       (id-of-created path "old")
            _        (cli/close-cmd (ctx tmp) {:id id :summary "shipped"})
            out      (cli/delete-cmd (ctx tmp) {:id id :json? true})
            parsed   (cheshire/parse-string out true)
            out-path (get-in parsed [:data :deleted :path])]
        (is (true? (:ok parsed)))
        (is (str/includes? out-path ".tickets/archive/")
            (str "archived path includes .tickets/archive/, got " out-path))))))

(deftest load-config-malformed-edn-test
  (testing "malformed EDN error includes the file path for context"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn")) "{:default-type \"task\"")  ;; missing }
      (is (thrown-with-msg? Exception #"\.knot\.edn at .* is not valid EDN"
                            (config/load-config tmp))))))

(deftest add-note-cmd-test
  (testing "explicit :text appends a timestamped note under ## Notes"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-01T10:00:00Z")
            path    (cli/add-note-cmd later {:id id :text "first note"})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (string? path))
        (is (str/includes? body "## Notes"))
        (is (str/includes? body "**2026-05-01T10:00:00Z**"))
        (is (str/includes? body "first note")))))

  (testing "explicit :text wins over stdin and editor"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/add-note-cmd (ctx tmp)
                                      {:id id :text "from-arg"
                                       :stdin-tty? false
                                       :stdin-reader-fn (fn [] "from-stdin")
                                       :editor-fn (fn [_] "from-editor")})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (str/includes? body "from-arg"))
        (is (not (str/includes? body "from-stdin")))
        (is (not (str/includes? body "from-editor"))))))

  (testing "stdin is read when :text is absent and stdin is not a TTY"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/add-note-cmd (ctx tmp)
                                      {:id id
                                       :stdin-tty? false
                                       :stdin-reader-fn (fn [] "piped note")
                                       :editor-fn (fn [_] "editor unused")})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (str/includes? body "piped note"))
        (is (not (str/includes? body "editor unused"))))))

  (testing "editor is opened when :text is absent and stdin is a TTY"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/add-note-cmd (ctx tmp)
                                      {:id id
                                       :stdin-tty? true
                                       :stdin-reader-fn (fn [] "stdin unused")
                                       :editor-fn (fn [_ctx-line] "edited content")})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (str/includes? body "edited content"))
        (is (not (str/includes? body "stdin unused"))))))

  (testing "empty :text cancels — file is not modified"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)
            result  (cli/add-note-cmd (ctx tmp) {:id id :text ""})
            after   (slurp created)]
        (is (nil? result))
        (is (= before after) "no file change on empty content")
        (is (not (str/includes? after "## Notes"))))))

  (testing "blank :text (whitespace only) cancels"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)
            _       (cli/add-note-cmd (ctx tmp) {:id id :text "   \n  "})
            after   (slurp created)]
        (is (= before after)))))

  (testing "blank stdin cancels"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)
            _       (cli/add-note-cmd (ctx tmp)
                                      {:id id
                                       :stdin-tty? false
                                       :stdin-reader-fn (fn [] "")})
            after   (slurp created)]
        (is (= before after)))))

  (testing "blank editor result cancels"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)
            _       (cli/add-note-cmd (ctx tmp)
                                      {:id id
                                       :stdin-tty? true
                                       :editor-fn (fn [_] "")})
            after   (slurp created)]
        (is (= before after)))))

  (testing "editor-fn that throws bubbles out and leaves the file untouched"
    ;; Pins the contract for the real spawn-editor! path: when the editor
    ;; exits non-zero (which knot.main turns into a thrown ex-info), the
    ;; exception propagates and no save runs.
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg? Exception #"editor crashed"
                              (cli/add-note-cmd (ctx tmp)
                                                {:id id
                                                 :stdin-tty? true
                                                 :editor-fn (fn [_]
                                                              (throw (ex-info "editor crashed" {})))})))
        (is (= before (slurp created))
            "no file change when editor-fn throws"))))

  (testing "appending a note bumps :updated"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-06-01T10:00:00Z")
            _       (cli/add-note-cmd later {:id id :text "x"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "2026-06-01T10:00:00Z" (get-in loaded [:frontmatter :updated]))))))

  (testing "leading and trailing newlines on note content are stripped"
    ;; Editor-mode pre-fill leaves leading blank lines after #-comments are
    ;; stripped; without trimming, the rendered note carries extra blanks
    ;; between the timestamp marker and the body.
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-10T10:00:00Z")
            _       (cli/add-note-cmd later
                                      {:id id :text "\n\nhello\n\n"})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (str/includes? body "**2026-05-10T10:00:00Z**\n\nhello\n"))
        (is (not (str/includes? body "**2026-05-10T10:00:00Z**\n\n\n"))
            "no triple-newline gap between timestamp and body"))))

  (testing "returns nil and does nothing when id is missing"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/add-note-cmd (ctx tmp) {:id "kno-nope" :text "x"}))))))

(deftest add-note-cmd-json-test
  (testing "add-note-cmd with :json? returns the post-mutation ticket including the appended note"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-01T10:00:00Z")
            out     (cli/add-note-cmd later {:id id :text "first note" :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (str/includes? (get-in parsed [:data :body]) "first note")
            "appended note appears in :data.body")
        (is (str/includes? (get-in parsed [:data :body]) "**2026-05-01T10:00:00Z**")))))

  (testing "add-note-cmd with :json? on empty content remains a no-op (returns nil)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            result  (cli/add-note-cmd (ctx tmp) {:id id :text "" :json? true})]
        (is (nil? result)
            "empty content cancellation does not emit an envelope; the handler decides"))))

  (testing "add-note-cmd with :json? returns nil when id is missing"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/add-note-cmd (ctx tmp) {:id "kno-nope" :text "x" :json? true}))))))

(deftest update-cmd-frontmatter-test
  (testing "update --title sets the title in frontmatter and bumps :updated"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "Original"})
            id      (id-of-created created "original")
            later   (assoc (ctx tmp) :now "2026-05-02T10:00:00Z")
            saved   (cli/update-cmd later {:id id :title "New Title"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (string? saved))
        (is (= "New Title" (get-in loaded [:frontmatter :title])))
        (is (= "2026-05-02T10:00:00Z" (get-in loaded [:frontmatter :updated])))
        (is (= created saved)
            "slug-stable: filename unchanged when only title changes"))))

  (testing "update --type, --priority, --mode, --assignee replace those keys"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :type "bug"
                                     :priority 0
                                     :mode "afk"
                                     :assignee "alice"})
            loaded  (store/load-one tmp ".tickets" id)
            fm      (:frontmatter loaded)]
        (is (= "bug" (:type fm)))
        (is (= 0 (:priority fm)))
        (is (= "afk" (:mode fm)))
        (is (= "alice" (:assignee fm))))))

  (testing "update --parent sets parent; --parent \"\" clears it"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :parent "kno-other"})
            after-1 (store/load-one tmp ".tickets" id)
            _       (cli/update-cmd (ctx tmp) {:id id :parent ""})
            after-2 (store/load-one tmp ".tickets" id)]
        (is (= "kno-other" (get-in after-1 [:frontmatter :parent])))
        (is (not (contains? (:frontmatter after-2) :parent))
            "blank --parent removes the key"))))

  (testing "update --assignee \"\" clears the assignee"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :assignee "alice"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :assignee ""})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (not (contains? (:frontmatter loaded) :assignee))))))

  (testing "update --tags replaces the tag list; empty list clears"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :tags ["x" "y" "z"]})
            after-1 (store/load-one tmp ".tickets" id)
            _       (cli/update-cmd (ctx tmp) {:id id :tags []})
            after-2 (store/load-one tmp ".tickets" id)]
        (is (= ["x" "y" "z"] (vec (get-in after-1 [:frontmatter :tags]))))
        (is (not (contains? (:frontmatter after-2) :tags))
            "empty --tags removes the key"))))

  (testing "update --external-ref replaces external_refs; empty list clears"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :external-ref ["JIRA-2" "JIRA-3"]})
            after-1 (store/load-one tmp ".tickets" id)
            _       (cli/update-cmd (ctx tmp) {:id id :external-ref []})
            after-2 (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-2" "JIRA-3"]
               (vec (get-in after-1 [:frontmatter :external_refs]))))
        (is (not (contains? (:frontmatter after-2) :external_refs))))))

  (testing "update with no flags still bumps :updated"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-03T00:00:00Z")
            _       (cli/update-cmd later {:id id})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "2026-05-03T00:00:00Z" (get-in loaded [:frontmatter :updated])))
        (is (= "T" (get-in loaded [:frontmatter :title]))
            "untouched fields stay put"))))

  (testing "update returns nil when no ticket matches"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/update-cmd (ctx tmp) {:id "kno-nope" :title "X"})))))

  (testing "update on an ambiguous partial id throws"
    (with-tmp tmp
      ;; create two tickets so a 1-char prefix is ambiguous
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (cli/create-cmd (ctx tmp) {:title "Beta"})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ambiguous id"
                            (cli/update-cmd (ctx tmp) {:id "kno-" :title "X"}))))))

(deftest update-cmd-tag-deltas-test
  (testing "--add-tag appends a new tag to the existing list in flag order"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-tag ["c"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["a" "b" "c"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--remove-tag drops in place, preserves remaining order"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-tag ["b"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["a" "c"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--add-tag is idempotent when the tag is already present"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-tag ["b"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["a" "b"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--remove-tag is idempotent when the tag is absent"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-tag ["z"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["a" "b"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--add-tag and --remove-tag compose: removes drop in place, adds append at end"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :add-tag ["c"] :remove-tag ["a"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["b" "c"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--remove-tag that empties the resulting set clears the :tags key"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-tag ["a"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (not (contains? (:frontmatter loaded) :tags))
            "empty resulting tag list should drop the YAML key"))))

  (testing "repeated values within a single direction silently dedupe"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-tag ["x" "x" "y"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["x" "y"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "same tag in --add-tag and --remove-tag throws ex-info (overlap)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--add-tag.*--remove-tag.*overlap|overlap.*--add-tag"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :add-tag ["x"] :remove-tag ["x"]}))))))

  (testing "--tags combined with --add-tag throws ex-info (mutex)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--tags.*mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :tags ["x"] :add-tag ["y"]}))))))

  (testing "--tags combined with --remove-tag throws ex-info (mutex)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--tags.*mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :tags ["x"] :remove-tag ["y"]}))))))

  (testing "no-op tag delta still saves and bumps :updated"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a"]})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-05-04T10:00:00Z")
            _       (cli/update-cmd later {:id id :add-tag ["a"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "2026-05-04T10:00:00Z" (get-in loaded [:frontmatter :updated]))
            "save! must bump :updated even when the tag set is unchanged")
        (is (= ["a"] (vec (get-in loaded [:frontmatter :tags])))))))

  (testing "--json envelope reflects post-mutation :tags"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :tags ["a" "b"]})
            id      (id-of-created created "t")
            out     (cli/update-cmd (ctx tmp)
                                    {:id id :add-tag ["c"] :remove-tag ["a"]
                                     :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= ["b" "c"] (vec (get-in parsed [:data :tags]))))))))

(deftest update-cmd-external-ref-deltas-test
  (testing "--add-external-ref appends in flag order"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :add-external-ref ["git:abc"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-1" "git:abc"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "--add-external-ref is idempotent when the ref is already present"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1" "git:abc"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :add-external-ref ["git:abc"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-1" "git:abc"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "--remove-external-ref drops in place and is idempotent when absent"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :external-ref ["JIRA-1" "git:abc" "JIRA-2"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :remove-external-ref ["git:abc"]})
            after-1 (store/load-one tmp ".tickets" id)
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :remove-external-ref ["git:abc"]})
            after-2 (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-1" "JIRA-2"]
               (vec (get-in after-1 [:frontmatter :external_refs]))))
        (is (= ["JIRA-1" "JIRA-2"]
               (vec (get-in after-2 [:frontmatter :external_refs])))
            "removing an absent ref is a no-op, not an error"))))

  (testing "a remove that empties the list clears the :external_refs key"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :remove-external-ref ["JIRA-1"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (not (contains? (:frontmatter loaded) :external_refs))))))

  (testing "adds and removes compose in one write"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1" "JIRA-2"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :add-external-ref ["git:abc"]
                                     :remove-external-ref ["JIRA-1"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= ["JIRA-2" "git:abc"]
               (vec (get-in loaded [:frontmatter :external_refs])))))))

  (testing "same value in both directions throws ex-info (overlap)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"--add-external-ref.*--remove-external-ref.*overlap"
             (cli/update-cmd (ctx tmp)
                             {:id id
                              :add-external-ref ["git:abc"]
                              :remove-external-ref ["git:abc"]}))))))

  (testing "--external-ref combined with --add-external-ref throws (mutex)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--external-ref.*mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id
                                               :external-ref ["x"]
                                               :add-external-ref ["y"]}))))))

  (testing "--external-ref combined with --remove-external-ref throws (mutex)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--external-ref.*mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id
                                               :external-ref ["x"]
                                               :remove-external-ref ["y"]}))))))

  (testing "--json envelope reflects the post-mutation external_refs"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :external-ref ["JIRA-1"]})
            id      (id-of-created created "t")
            out     (cli/update-cmd (ctx tmp)
                                    {:id id :add-external-ref ["git:abc"]
                                     :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= ["JIRA-1" "git:abc"]
               (vec (get-in parsed [:data :external_refs]))))))))

(deftest update-cmd-ac-deltas-test
  (testing "--add-ac appends a new criterion with done: false"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-ac ["A"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "A" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "--remove-ac drops the matching criterion in place"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-ac ["b"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "a" :done false}
                {:title "c" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "--add-ac is idempotent against an existing title (preserves done state and order)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["a"] :done true})
            _       (cli/update-cmd (ctx tmp) {:id id :add-ac ["a" "c"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "a" :done true}
                {:title "b" :done false}
                {:title "c" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))
            "existing 'a' must not be re-added or have its done flipped to false"))))

  (testing "--add-ac dedupes repeated values within one call"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-ac ["x" "x" "y"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "x" :done false}
                {:title "y" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "--remove-ac with no matching title throws instead of silently succeeding"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp) {:id id :remove-ac ["ghost"]})))
        (is (= [{:title "a" :done false}]
               (vec (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance])))
            "nothing is written when a removal does not match"))))

  (testing "--remove-ac that empties the list drops the YAML key"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-ac ["a"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (not (contains? (:frontmatter loaded) :acceptance))
            "empty resulting list should drop the YAML key"))))

  (testing "compose: --add-ac + --ac --done + --remove-ac apply in order add → flip → remove"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["keep" "drop"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :add-ac ["new"]
                                     :ac ["new"]
                                     :done true
                                     :remove-ac ["drop"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "keep" :done false}
                {:title "new"  :done true}]
               (vec (get-in loaded [:frontmatter :acceptance])))
            "add appended 'new'; flip toggled the just-added 'new' to done; remove dropped 'drop'"))))

  (testing "same title in --add-ac and --remove-ac throws ex-info (overlap)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"--add-ac.*--remove-ac.*overlap|overlap.*--add-ac"
                              (cli/update-cmd (ctx tmp)
                                              {:id id
                                               :add-ac ["x"]
                                               :remove-ac ["x"]}))))))

  (testing "--json envelope reflects post-mutation :acceptance"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            out     (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :add-ac ["b"]
                                     :remove-ac ["a"]
                                     :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (= [{:title "b" :done false}]
               (vec (get-in parsed [:data :acceptance]))))))))

(deftest update-cmd-ac-ordinal-test
  (testing "--ac <n> --done flips the nth frontmatter criterion (1-based)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["one" "two" "three"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["2"] :done true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "one"   :done false}
                {:title "two"   :done true}
                {:title "three" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "an out-of-range ordinal throws and writes nothing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a" "b" "c" "d"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["9"] :done true})))
        (is (every? (complement :done)
                    (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance]))))))

  (testing "--ac is repeatable: several ordinals flip in one write, sharing the direction"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["1" "3"] :done true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "a" :done true}
                {:title "b" :done false}
                {:title "c" :done true}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "--ac mixes ordinals and titles in one call"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["1" "c"] :done true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [true false true]
               (mapv :done (get-in loaded [:frontmatter :acceptance])))))))

  (testing "ordinals resolve against the list as it stands at the flip step (post-add)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["keep" "drop"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :add-ac ["new"] :ac ["3"] :done true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "keep" :done false}
                {:title "drop" :done false}
                {:title "new"  :done true}]
               (vec (get-in loaded [:frontmatter :acceptance])))
            "--ac 3 addresses the criterion --add-ac just appended"))))

  (testing "an all-digits title: the ordinal wins, and the digit-titled entry keeps its own ordinal"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["2" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["2"] :done true})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "2" :done false}
                {:title "b" :done true}]
               (vec (get-in loaded [:frontmatter :acceptance])))
            "\"2\" addressed the second entry, not the entry titled \"2\"")
        (cli/update-cmd (ctx tmp) {:id id :ac ["1"] :done true})
        (is (= [{:title "2" :done true}
                {:title "b" :done true}]
               (vec (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance])))
            "the digit-titled entry is reachable by its own ordinal"))))

  (testing "--remove-ac accepts an ordinal"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a" "b" "c"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :remove-ac ["2"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "a" :done false}
                {:title "c" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))

  (testing "--remove-ac with an out-of-range ordinal throws and writes nothing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a" "b"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp) {:id id :remove-ac ["5"]})))
        (is (= 2 (count (get-in (store/load-one tmp ".tickets" id)
                                [:frontmatter :acceptance])))))))

  (testing "--remove-ac ordinals resolve against the list as it stands at the remove step"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :add-ac ["b" "c"] :remove-ac ["2" "3"]})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "a" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))
            "both removals index the post-add list, and neither shifts the other")))))

(deftest update-cmd-body-sectional-test
  (testing "update --description replaces the Description section in place"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :description "Old description."})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :description "Brand new description."})
            loaded  (store/load-one tmp ".tickets" id)
            body    (:body loaded)]
        (is (str/includes? body "## Description"))
        (is (str/includes? body "Brand new description."))
        (is (not (str/includes? body "Old description."))))))

  (testing "update --description adds a new Description section when missing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :description "First description."})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (str/includes? (:body loaded) "## Description"))
        (is (str/includes? (:body loaded) "First description.")))))

  (testing "update --design replaces the Design section"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :design "Old."})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :design "New design."})
            loaded  (store/load-one tmp ".tickets" id)
            body    (:body loaded)]
        (is (str/includes? body "## Design"))
        (is (str/includes? body "New design."))
        (is (not (str/includes? body "Old."))))))

  (testing "sectional update preserves other body sections (including Notes) and frontmatter acceptance"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :description "Desc."
                                     :design "Design."
                                     :acceptance ["AC item"]})
            id      (id-of-created created "t")
            ;; add a note so body has all sections
            _       (cli/add-note-cmd (ctx tmp) {:id id :text "kept"})
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :description "Replaced desc."})
            loaded  (store/load-one tmp ".tickets" id)
            body    (:body loaded)
            fm      (:frontmatter loaded)]
        (is (str/includes? body "Replaced desc."))
        (is (str/includes? body "## Design"))
        (is (str/includes? body "Design."))
        (is (not (str/includes? body "## Acceptance Criteria"))
            "AC lives in frontmatter under v0.3; never stored in the body")
        (is (= [{:title "AC item" :done false}] (:acceptance fm))
            "frontmatter acceptance survives sectional update")
        (is (str/includes? body "## Notes"))
        (is (str/includes? body "kept")
            "previous notes survive a sectional update")))))

(deftest update-cmd-ac-retitle-test
  (testing "--ac <n> --retitle rewrites the title in place, keeping position and done state"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["one" "two" "three"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["2"] :done true})
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["2"] :retitle "TWO"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= [{:title "one"   :done false}
                {:title "TWO"   :done true}
                {:title "three" :done false}]
               (vec (get-in loaded [:frontmatter :acceptance])))))))
  (testing "the selector accepts an exact title, and --done applies in the same write"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["b"] :retitle "B" :done true})]
        (is (= [{:title "a" :done false} {:title "B" :done true}]
               (vec (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance])))))))

  (testing "--undone composes with --retitle"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["1"] :done true})
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["1"] :retitle "A" :undone true})]
        (is (= [{:title "A" :done false}]
               (vec (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance])))))))

  (testing "--retitle needs exactly one --ac"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a" "b"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one --ac"
                              (cli/update-cmd (ctx tmp) {:id id :retitle "x"})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly one --ac"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["1" "2"] :retitle "x"})))
        (is (= ["a" "b"] (mapv :title (get-in (store/load-one tmp ".tickets" id)
                                              [:frontmatter :acceptance])))))))

  (testing "a blank new title is refused"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"non-blank"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["1"] :retitle "  "}))))))

  (testing "retitling to another criterion's title is refused and writes nothing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a" "b"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already titled"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["1"] :retitle "b"})))
        (is (= ["a" "b"] (mapv :title (get-in (store/load-one tmp ".tickets" id)
                                              [:frontmatter :acceptance])))))))

  (testing "retitling to the criterion's own title changes nothing"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a" "b"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :ac ["a"] :retitle "a"})]
        (is (= [{:title "a" :done false} {:title "b" :done false}]
               (vec (get-in (store/load-one tmp ".tickets" id)
                            [:frontmatter :acceptance])))))))

  (testing "a title selector matching several criteria is refused"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            loaded  (store/load-one tmp ".tickets" id)
            _       (store/save! tmp ".tickets" id nil
                                 (assoc-in loaded [:frontmatter :acceptance]
                                           [{:title "dup" :done false}
                                            {:title "dup" :done false}])
                                 {})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"2 acceptance criteria match"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["dup"] :retitle "x"}))))))

  (testing "a retitle resolves after --add-ac and before --remove-ac"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :acceptance ["a"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :add-ac ["x"] :ac ["2"] :retitle "y"})]
        (is (= ["a" "y"] (mapv :title (get-in (store/load-one tmp ".tickets" id)
                                              [:frontmatter :acceptance]))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp) {:id id :ac ["y"] :retitle "z"
                                                         :remove-ac ["y"]}))
            "--remove-ac naming the old title finds nothing after the retitle")
        (is (= ["a" "y"] (mapv :title (get-in (store/load-one tmp ".tickets" id)
                                              [:frontmatter :acceptance]))))))))

(deftest update-cmd-body-replace-test
  (testing "update --body replaces the whole body"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :description "Old."
                                     :design "Old design."})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :body "Brand new freeform body.\n"})
            loaded  (store/load-one tmp ".tickets" id)
            body    (:body loaded)]
        (is (str/includes? body "Brand new freeform body."))
        (is (not (str/includes? body "## Description")))
        (is (not (str/includes? body "## Design"))))))

  (testing "update --body \"\" empties the body"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :description "Old."})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :body ""})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "" (:body loaded))))))

  (testing "update --body is mutually exclusive with --description / --design"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :body "x" :description "y"})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :body "x" :design "y"})))))))

(deftest section-heading-guard-test
  (testing "create --description refuses content carrying a `## ` heading, before any write"
    (with-tmp tmp
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"--description.*## Problem.*###.*--body"
           (cli/create-cmd (ctx tmp) {:title "T"
                                      :description "## Problem\n\nIt broke.\n"})))
      (is (empty? (fs/glob tmp ".tickets/*.md"))
          "refused before any write — no ticket file exists")))

  (testing "create --design refuses a `# ` heading too"
    (with-tmp tmp
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"--design.*# Title"
           (cli/create-cmd (ctx tmp) {:title "T" :design "# Title\n"})))
      (is (empty? (fs/glob tmp ".tickets/*.md")))))

  (testing "update --description / --design refuse, leaving the file untouched"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"--description.*## Problem.*###.*--body"
             (cli/update-cmd (ctx tmp) {:id id :description "## Problem\n"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"--design.*## Approach"
             (cli/update-cmd (ctx tmp) {:id id :design "## Approach\n"})))
        (is (= before (slurp created))
            "refused before any write"))))

  (testing "update --body is unguarded — H2 sections are what it is for"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :body "## Description\n\nD.\n"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "## Description\n\nD.\n" (:body loaded))))))

  (testing "content with only `### ` headings is accepted"
    (with-tmp tmp
      (let [path   (cli/create-cmd (ctx tmp)
                                   {:title "T"
                                    :description "### Step one\n\nDo it.\n"})
            loaded (ticket/parse (slurp path))]
        (is (str/includes? (:body loaded) "### Step one")))))

  (testing "add-note refuses a `## ` heading from the text arg, stdin, or the editor"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"note content.*## Findings.*###.*--body"
             (cli/add-note-cmd (ctx tmp) {:id id :text "## Findings"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"note content.*## Findings"
             (cli/add-note-cmd (ctx tmp)
                               {:id id
                                :stdin-tty? false
                                :stdin-reader-fn (fn [] "## Findings\n")})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"note content.*## Findings"
             (cli/add-note-cmd (ctx tmp)
                               {:id id
                                :stdin-tty? true
                                :editor-fn (fn [_] "## Findings\n")})))
        (is (= before (slurp created))
            "refused before any write")))))

(deftest fenced-section-heading-test
  (testing "a # or ## line inside a fence is accepted by create, update and add-note, verbatim"
    (with-tmp tmp
      (let [fenced  "```sh\n# a shell comment\n## Project\necho hi\n```"
            created (cli/create-cmd (ctx tmp) {:title "T" :description fenced :design fenced})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp) {:id id :design (str "Now.\n\n" fenced)})
            _       (cli/add-note-cmd (ctx tmp) {:id id :text fenced})
            body    (:body (store/load-one tmp ".tickets" id))]
        (is (str/includes? body (str "## Description\n\n" fenced "\n")))
        (is (str/includes? body (str "## Design\n\nNow.\n\n" fenced "\n")))
        (is (str/ends-with? body (str fenced "\n"))))))

  (testing "an unfenced ## line after a closed fence is refused"
    (with-tmp tmp
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"--description contains the heading \"## B\": a section ends at the next ## line"
           (cli/create-cmd (ctx tmp) {:title "T" :description "```\n## A\n```\n## B\n"})))))

  (testing "content ending with a fence still open is refused by every sectional write surface, before any write"
    (with-tmp tmp
      (let [open    "Intro.\n\n```sh\necho hi\n"
            msg     #"opens a code fence at \"```sh\" that it does not close"
            created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "--description " msg))
                              (cli/create-cmd (ctx tmp) {:title "U" :description open})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "--design " msg))
                              (cli/create-cmd (ctx tmp) {:title "U" :design open})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "--description " msg))
                              (cli/update-cmd (ctx tmp) {:id id :description open})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "--design " msg))
                              (cli/update-cmd (ctx tmp) {:id id :design open})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "note content " msg))
                              (cli/add-note-cmd (ctx tmp) {:id id :text open})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "note content " msg))
                              (cli/add-note-cmd (ctx tmp) {:id id :text "    ```sh\nfoo"}))
            "the check reads the trimmed text add-note writes")
        (is (= 1 (count (fs/glob tmp ".tickets/*.md"))) "no other ticket was created")
        (is (= before (slurp created)) "refused before any write"))))

  (testing "update --description and --design replace a section holding a fenced ## line whole"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :body (str "## Description\n\n```\n## Project\nfoo\n```\n\ntail line\n\n"
                                                "## Design\n\n~~~\n## Step\n~~~\n")})
            _       (cli/update-cmd (ctx tmp) {:id id :description "new desc"})
            _       (cli/update-cmd (ctx tmp) {:id id :design "new design"})]
        (is (= "## Description\n\nnew desc\n\n## Design\n\nnew design\n"
               (:body (store/load-one tmp ".tickets" id)))))))

  (testing "update --body accepts a reserved heading inside a fence"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            body    "## Description\n\n```\n## Children\n```\n"
            _       (cli/update-cmd (ctx tmp) {:id id :body body})]
        (is (= body (:body (store/load-one tmp ".tickets" id))))))))

(deftest reserved-section-guard-test
  (testing "update --body refuses each reserved heading, naming the field that owns it"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Acceptance Criteria.*acceptance field.*--add-ac"
             (cli/update-cmd (ctx tmp)
                             {:id id :body "## Acceptance Criteria\n\n1. [ ] x\n"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Blockers.*deps field.*knot dep"
             (cli/update-cmd (ctx tmp) {:id id :body "## Blockers\n\n- kno-1\n"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Blocking.*deps.*knot dep"
             (cli/update-cmd (ctx tmp) {:id id :body "## Blocking\n\n- kno-1\n"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Children.*other tickets' parent.*--parent"
             (cli/update-cmd (ctx tmp) {:id id :body "## Children\n\n- kno-1\n"})))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Linked.*links field.*knot link"
             (cli/update-cmd (ctx tmp) {:id id :body "## Linked\n\n- kno-1\n"})))
        (is (= before (slurp created))
            "refused before any write"))))

  (testing "a reserved heading below other sections is refused too"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"## Linked"
             (cli/update-cmd (ctx tmp)
                             {:id id
                              :body "## Description\n\nD.\n\n## Linked\n\n- kno-1\n"}))))))

  (testing "an unreserved H2 section is still what --body is for"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :body "## Description\n\nD.\n\n## Design\n\nX.\n"})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (str/includes? (:body loaded) "## Design"))))))

(deftest update-cmd-ac-flip-test
  (testing "update --ac \"<title>\" --done flips the matching entry to done"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["one" "two" "three"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :ac ["two"] :done true})
            loaded  (store/load-one tmp ".tickets" id)
            ac      (get-in loaded [:frontmatter :acceptance])]
        (is (= [{:title "one"   :done false}
                {:title "two"   :done true}
                {:title "three" :done false}]
               ac)
            "only the matching entry is flipped; order and other entries preserved"))))

  (testing "update --ac \"<title>\" --undone flips the matching entry to not done"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["only"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :ac ["only"] :done true})
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :ac ["only"] :undone true})
            loaded  (store/load-one tmp ".tickets" id)
            ac      (get-in loaded [:frontmatter :acceptance])]
        (is (= [{:title "only" :done false}] ac)))))

  (testing "update --ac matches by exact title (case-sensitive)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["ship it"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :ac ["Ship It"] :done true}))
            "case mismatch is treated as no match"))))

  (testing "update --ac with a non-existent title throws an :ac-not-found error"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :acceptance ["one"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no acceptance criterion"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :ac ["ghost"] :done true}))))))

  (testing "update --done and --undone are mutually exclusive"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["x"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"mutually exclusive"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :ac ["x"]
                                               :done true :undone true}))))))

  (testing "update --ac requires --done, --undone or --retitle"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["x"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires --done, --undone or --retitle"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :ac ["x"]}))))))

  (testing "update --done without --ac is an error"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :acceptance ["x"]})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--done.*requires --ac"
                              (cli/update-cmd (ctx tmp)
                                              {:id id :done true}))))))

  (testing "update --ac flip preserves untouched frontmatter and body"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T"
                                     :description "Body desc."
                                     :tags ["a" "b"]
                                     :acceptance ["x" "y"]})
            id      (id-of-created created "t")
            _       (cli/update-cmd (ctx tmp)
                                    {:id id :ac ["y"] :done true})
            loaded  (store/load-one tmp ".tickets" id)
            fm      (:frontmatter loaded)]
        (is (= "T" (:title fm)))
        (is (= ["a" "b"] (:tags fm)))
        (is (str/includes? (:body loaded) "Body desc."))))))

(deftest update-cmd-json-test
  (testing "update --json returns a v0.3 envelope wrapping the post-mutation ticket"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "Original"})
            id      (id-of-created created "original")
            out     (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :title "New"
                                     :priority 1
                                     :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (string? out))
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (= "New" (get-in parsed [:data :title])))
        (is (= 1 (get-in parsed [:data :priority])))
        (is (contains? (:data parsed) :body)
            "single-ticket envelope includes the body")
        (is (not (contains? parsed :meta))
            "resulting status is non-terminal — no :meta slot"))))

  (testing "update --json with sectional body update reflects the new body"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp)
                                    {:title "T" :description "Old."})
            id      (id-of-created created "t")
            out     (cli/update-cmd (ctx tmp)
                                    {:id id
                                     :description "Brand new desc."
                                     :json? true})
            parsed  (cheshire/parse-string out true)]
        (is (= true (:ok parsed)))
        (is (str/includes? (get-in parsed [:data :body]) "Brand new desc.")))))

  (testing "update --json returns nil when no ticket matches"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/update-cmd (ctx tmp) {:id "kno-nope" :title "X" :json? true}))
          "json? does not change the not-found contract; the handler emits the envelope"))))

(deftest edit-cmd-test
  (testing "a hand-renamed ticket is refused before the editor opens"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            renamed (str (fs/path tmp ".tickets" "renamed.md"))
            _       (fs/move created renamed)
            opened  (atom false)
            e       (try (cli/edit-cmd (ctx tmp) {:id id :editor-fn (fn [_] (reset! opened true))})
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= :misnamed-ticket-file (:kind (ex-data e))))
        (is (false? @opened))
        (is (= [renamed] (mapv str (fs/glob (fs/path tmp ".tickets") "*.md")))))))

  (testing "invokes the editor-fn with the ticket file path"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            seen    (atom nil)
            _       (cli/edit-cmd (ctx tmp)
                                  {:id id
                                   :editor-fn (fn [p] (reset! seen (str p)))})]
        (is (= created @seen)))))

  (testing "after the editor returns, the file is reloaded and saved (bumps :updated)"
    (with-tmp tmp
      (let [created  (cli/create-cmd (ctx tmp) {:title "T"})
            id       (id-of-created created "t")
            ;; mutate the file to add a body line, simulating an editor session
            _        (let [original (slurp created)]
                       (spit created (str original "\nNew line.\n")))
            later    (assoc (ctx tmp) :now "2026-06-15T10:00:00Z")
            new-path (cli/edit-cmd later {:id id :editor-fn (fn [_] nil)})
            loaded   (store/load-one tmp ".tickets" id)]
        (is (= "2026-06-15T10:00:00Z"
               (get-in loaded [:frontmatter :updated])))
        (is (str/includes? (:body loaded) "New line."))
        (is (= created new-path) "slug-stable: filename unchanged"))))

  (testing "no-op edit still bumps :updated (acceptable per PRD)"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            later   (assoc (ctx tmp) :now "2026-07-01T10:00:00Z")
            _       (cli/edit-cmd later {:id id :editor-fn (fn [_] nil)})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= "2026-07-01T10:00:00Z"
               (get-in loaded [:frontmatter :updated]))))))

  (testing "returns nil when id is missing"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/edit-cmd (ctx tmp)
                              {:id "kno-nope" :editor-fn (fn [_] nil)})))))

  (testing "filename is preserved even when the title (and would-be slug) changes"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "Alpha"})
            id      (id-of-created created "alpha")
            ;; edit body to change title — slug must remain "alpha"
            _       (let [original (slurp created)]
                      (spit created (str/replace original "# Alpha" "# Bravo")))
            new-path (cli/edit-cmd (ctx tmp) {:id id :editor-fn (fn [_] nil)})]
        (is (= created new-path))
        (is (str/ends-with? new-path "--alpha.md")))))

  (testing "editor-fn that throws bubbles out and leaves the file untouched"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg? Exception #"editor crashed"
                              (cli/edit-cmd (ctx tmp)
                                            {:id id
                                             :editor-fn (fn [_]
                                                          (throw (ex-info "editor crashed" {})))})))
        (is (= before (slurp created))
            "no save runs when editor-fn throws")))))

(deftest resolve-editor-test
  (testing "VISUAL wins when set"
    (is (= "code -w" (cli/resolve-editor {"VISUAL" "code -w" "EDITOR" "vim"}))))
  (testing "EDITOR is used when VISUAL is unset"
    (is (= "vim" (cli/resolve-editor {"EDITOR" "vim"}))))
  (testing "blank VISUAL falls through to EDITOR"
    (is (= "vim" (cli/resolve-editor {"VISUAL" "" "EDITOR" "vim"}))))
  (testing "falls back to nano when both env vars are unset and nano is on PATH"
    (with-redefs [cli/on-path? #(= "nano" %)]
      (is (= "nano" (cli/resolve-editor {})))))
  (testing "falls back to vi when nano is not on PATH"
    (with-redefs [cli/on-path? (constantly false)]
      (is (= "vi" (cli/resolve-editor {}))))))

(defn- prime-ctx
  "Build a `ctx` for prime-cmd that mirrors `discover-ctx` with a
   project-found flag. `project-name` is forwarded to the renderer when set."
  ([tmp] (prime-ctx tmp nil))
  ([tmp project-name]
   ;; :home points into the fixture so the skill search can't reach the
   ;; developer's real ~/.claude/skills/knot and make the preamble
   ;; machine-dependent.
   (cond-> (assoc (ctx tmp) :project-found? true :home (str (fs/path tmp "home")))
     project-name (assoc :project-name project-name))))

(deftest prime-cmd-text-shape-test
  (testing "prime-cmd emits Project + In Progress + Ready when a project is found and tickets exist"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Live ticket"})
            a-id (id-of-created a "live-ticket")
            _    (cli/start-cmd c {:id a-id})
            out  (cli/prime-cmd (prime-ctx tmp) {})]
        (is (string? out))
        (is (str/includes? out "## Project"))
        (is (str/includes? out "## In Progress")
            "started ticket triggers In Progress section")
        (is (str/includes? out "## Ready"))
        (is (not (str/includes? out "## Commands"))
            "Commands cheatsheet retired in v0.4 — preamble + skill carry the verb mappings")
        (is (not (str/includes? out "## Schema"))
            "schema cheatsheet is retired"))))

  (testing "the rendered project metadata reflects live and archive counts"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Alpha"})
            _ (cli/create-cmd c {:title "Beta"})
            a-id (id-of-created a "alpha")
            _ (cli/close-cmd c {:id a-id})
            out (cli/prime-cmd (prime-ctx tmp) {})
            start (str/index-of out "## Project")
            end   (str/index-of out "## Ready")
            section (subs out start end)]
        (is (re-find #"live: 1" section))
        (is (re-find #"archive: 1" section))))))

(deftest prime-cmd-in-progress-active-status-test
  (testing "## In Progress section uses :active-status from config (custom statuses)"
    (with-tmp tmp
      (let [c (assoc (ctx tmp)
                     :statuses          ["open" "active" "closed"]
                     :terminal-statuses #{"closed"}
                     :active-status     "active")
            a (cli/create-cmd c {:title "Doing it"})
            a-id (id-of-created a "doing-it")
            _    (cli/start-cmd c {:id a-id})
            pctx (cond-> (assoc c :project-found? true))
            out  (cli/prime-cmd pctx {})]
        (is (str/includes? out "## In Progress")
            "ticket in the configured active status surfaces under In Progress")
        (is (str/includes? out "Doing it"))))))

(deftest prime-cmd-in-progress-sort-test
  (testing "in-progress section is sorted by :updated descending"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd (assoc c :now "2026-04-28T08:00:00Z")
                              {:title "Older started"})
            b (cli/create-cmd (assoc c :now "2026-04-28T09:00:00Z")
                              {:title "Newer started"})
            a-id (id-of-created a "older-started")
            b-id (id-of-created b "newer-started")
            _    (cli/start-cmd (assoc c :now "2026-04-28T10:00:00Z") {:id a-id})
            _    (cli/start-cmd (assoc c :now "2026-04-28T11:00:00Z") {:id b-id})
            out  (cli/prime-cmd (prime-ctx tmp) {})
            start (str/index-of out "## In Progress")
            end   (str/index-of out "## Ready")
            section (subs out start end)
            newer-i (str/index-of section "Newer started")
            older-i (str/index-of section "Older started")]
        (is (and newer-i older-i) "both in-progress titles present")
        (is (< newer-i older-i)
            "newer-updated ticket renders first (sorted by :updated desc)")))))

(deftest prime-cmd-ready-sort-test
  (testing "ready section is sorted by priority asc then :created desc"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (cli/create-cmd (assoc c :now "2026-04-28T08:00:00Z")
                        {:title "P2 older" :priority 2})
        (cli/create-cmd (assoc c :now "2026-04-28T09:00:00Z")
                        {:title "P2 newer" :priority 2})
        (cli/create-cmd (assoc c :now "2026-04-28T10:00:00Z")
                        {:title "P0 ticket" :priority 0})
        (let [out (cli/prime-cmd (prime-ctx tmp) {})
              start (str/index-of out "## Ready")
              end   (or (str/index-of out "## Recently Closed") (count out))
              section (subs out start end)
              p0-i  (str/index-of section "P0 ticket")
              newer-i (str/index-of section "P2 newer")
              older-i (str/index-of section "P2 older")]
          (is (and p0-i newer-i older-i))
          (is (< p0-i newer-i older-i)
              "P0 first (lower priority wins), then P2 newer-created before P2 older"))))))

(deftest prime-cmd-mode-filter-test
  (testing "--mode afk filters the ready section to afk-only tickets"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Afk job"  :mode "afk"})
      (cli/create-cmd (ctx tmp) {:title "Hitl job" :mode "hitl"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {:mode "afk"})
            start (str/index-of out "## Ready")
            end   (or (str/index-of out "## Recently Closed") (count out))
            section (subs out start end)]
        (is (str/includes? section "Afk job"))
        (is (not (str/includes? section "Hitl job"))
            "hitl ticket excluded from ready section under --mode afk")))))

(deftest prime-cmd-ready-to-close-partition-test
  (testing "active-status ticket with all AC done lands in ## Ready to close, not ## In Progress"
    (with-tmp tmp
      (let [c (ctx tmp)
            done    (cli/create-cmd c {:title "All AC done"  :acceptance ["a"]})
            d-id    (id-of-created done "all-ac-done")
            _       (cli/start-cmd c {:id d-id})
            _       (cli/update-cmd c {:id d-id :ac ["a"] :done true})
            partial (cli/create-cmd c {:title "Partial AC" :acceptance ["a" "b"]})
            p-id    (id-of-created partial "partial-ac")
            _       (cli/start-cmd c {:id p-id})
            no-ac   (cli/create-cmd c {:title "No AC"})
            n-id    (id-of-created no-ac "no-ac")
            _       (cli/start-cmd c {:id n-id})
            out     (cli/prime-cmd (prime-ctx tmp) {})
            ip-i    (str/index-of out "## In Progress")
            rtc-i   (str/index-of out "## Ready to close")
            rd-i    (str/index-of out "## Ready\n")]
        (is (and ip-i rtc-i rd-i))
        (is (< ip-i rtc-i rd-i)
            "section ordering: In Progress -> Ready to close -> Ready")
        (let [ip-section  (subs out ip-i rtc-i)
              rtc-section (subs out rtc-i rd-i)]
          (is (str/includes? rtc-section "All AC done")
              "ticket with all AC done lands in Ready to close")
          (is (not (str/includes? ip-section "All AC done"))
              "same ticket does NOT also appear in In Progress (mutually exclusive partition)")
          (is (str/includes? ip-section "Partial AC")
              "ticket with mixed AC stays in In Progress")
          (is (not (str/includes? rtc-section "Partial AC"))
              "mixed-AC ticket is not in Ready to close")
          (is (str/includes? ip-section "No AC")
              "ticket with no AC stays in In Progress (vacuously-complete must NOT trigger)")
          (is (not (str/includes? rtc-section "No AC"))
              "no-AC ticket is not in Ready to close")))))

  (testing "## Ready to close section is omitted when no active ticket has all AC done"
    (with-tmp tmp
      (let [c (ctx tmp)
            t (cli/create-cmd c {:title "Mixed" :acceptance ["a" "b"]})
            t-id (id-of-created t "mixed")
            _    (cli/start-cmd c {:id t-id})
            out  (cli/prime-cmd (prime-ctx tmp) {})]
        (is (not (str/includes? out "## Ready to close"))
            "no Ready to close heading when no ticket qualifies"))))

  (testing "prime --json emits a ready_to_close array parallel to in_progress"
    (with-tmp tmp
      (let [c (ctx tmp)
            done (cli/create-cmd c {:title "Done one" :acceptance ["a"]})
            d-id (id-of-created done "done-one")
            _    (cli/start-cmd c {:id d-id})
            _    (cli/update-cmd c {:id d-id :ac ["a"] :done true})
            out  (cli/prime-cmd (prime-ctx tmp) {:json? true})
            parsed (cheshire/parse-string out true)
            rtc  (get-in parsed [:data :ready_to_close])]
        (is (vector? rtc))
        (is (= 1 (count rtc))
            "ready_to_close has the qualifying ticket")
        (is (= "Done one" (:title (first rtc))))))))

(deftest prime-cmd-ready-to-close-sort-and-parity-test
  (testing "Ready to close section is sorted by :updated descending; JSON array order matches"
    (with-tmp tmp
      (let [c (ctx tmp)
            ;; older updated (start) first
            t1 (cli/create-cmd (assoc c :now "2026-04-25T08:00:00Z")
                               {:title "Older done" :acceptance ["a"]})
            id1 (id-of-created t1 "older-done")
            _   (cli/start-cmd (assoc c :now "2026-04-25T09:00:00Z") {:id id1})
            _   (cli/update-cmd (assoc c :now "2026-04-25T10:00:00Z")
                                {:id id1 :ac ["a"] :done true})
            ;; newer updated last
            t2 (cli/create-cmd (assoc c :now "2026-04-28T08:00:00Z")
                               {:title "Newer done" :acceptance ["b"]})
            id2 (id-of-created t2 "newer-done")
            _   (cli/start-cmd (assoc c :now "2026-04-28T09:00:00Z") {:id id2})
            _   (cli/update-cmd (assoc c :now "2026-04-28T10:00:00Z")
                                {:id id2 :ac ["b"] :done true})
            ;; text shape
            out (cli/prime-cmd (prime-ctx tmp) {})
            rtc-i (str/index-of out "## Ready to close")
            rtc-end (str/index-of out "## Ready\n" rtc-i)
            section (subs out rtc-i rtc-end)
            newer-i (str/index-of section "Newer done")
            older-i (str/index-of section "Older done")]
        (is (every? some? [newer-i older-i]))
        (is (< newer-i older-i)
            "newer-updated ticket renders first (sorted by :updated desc)"))
      (let [out  (cli/prime-cmd (prime-ctx tmp) {:json? true})
            parsed (cheshire/parse-string out true)
            rtc  (get-in parsed [:data :ready_to_close])
            titles (mapv :title rtc)]
        (is (= ["Newer done" "Older done"] titles)
            "JSON array preserves the same :updated-desc order as the text section")))))

(deftest prime-cmd-default-cap-and-truncation-test
  (testing "ready section is capped at 20 by default with a truncation footer"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (dotimes [n 22]
          (cli/create-cmd c {:title (str "Ticket-" n)}))
        (let [out (cli/prime-cmd (prime-ctx tmp) {})
              start (str/index-of out "## Ready")
              end   (or (str/index-of out "## Recently Closed") (count out))
              section (subs out start end)
              ticket-lines (->> (str/split-lines section)
                                (filter #(str/starts-with? % "kno-")))]
          (is (= 20 (count ticket-lines))
              "exactly 20 ticket rows when 22 tickets exist and limit is default")
          (is (str/includes? section "+2 more"))
          (is (str/includes? section "knot ready"))))))

  (testing "no truncation footer when ready count fits within the cap"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Just one"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (not (str/includes? out "more (run"))
            "no truncation footer when ready section fits"))))

  (testing ":limit overrides the default cap"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (dotimes [n 5]
          (cli/create-cmd c {:title (str "Ticket-" n)}))
        (let [out (cli/prime-cmd (prime-ctx tmp) {:limit 2})
              start (str/index-of out "## Ready")
              end   (or (str/index-of out "## Recently Closed") (count out))
              section (subs out start end)
              ticket-lines (->> (str/split-lines section)
                                (filter #(str/starts-with? % "kno-")))]
          (is (= 2 (count ticket-lines))
              "explicit --limit 2 overrides the default cap")
          (is (str/includes? section "+3 more")))))))

(deftest prime-cmd-mode-applies-before-limit-test
  (testing "--mode afk filters BEFORE --limit truncation"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (dotimes [n 3] (cli/create-cmd c {:title (str "Hitl-" n) :mode "hitl"}))
        (dotimes [n 4] (cli/create-cmd c {:title (str "Afk-" n)  :mode "afk"}))
        (let [out (cli/prime-cmd (prime-ctx tmp) {:mode "afk" :limit 2})
              start (str/index-of out "## Ready")
              end   (or (str/index-of out "## Recently Closed") (count out))
              section (subs out start end)
              afk-hits  (count (re-seq #"Afk-" section))
              hitl-hits (count (re-seq #"Hitl-" section))]
          (is (= 2 afk-hits) "exactly 2 afk rows after filter+limit")
          (is (zero? hitl-hits) "no hitl rows leak through")
          ;; 4 afk total minus 2 shown = 2 remaining.
          (is (str/includes? section "+2 more")))))))

(deftest prime-cmd-archive-only-test
  (testing "an archive-only project drops In Progress entirely and shows an empty Ready section"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Will close"})
            a-id (id-of-created a "will-close")
            _    (cli/close-cmd c {:id a-id})
            out  (cli/prime-cmd (prime-ctx tmp) {})
            rd-start (str/index-of out "## Ready")
            rd-end   (or (str/index-of out "## Recently Closed") (count out))
            rd-section (subs out rd-start rd-end)]
        (is (not (str/includes? out "## In Progress"))
            "no in-progress tickets → no In Progress heading")
        (is (not (str/includes? rd-section "Will close"))
            "closed ticket does not appear in ready")
        (is (re-find #"archive: 1" out)
            "archive count reflects the closed ticket")))))

(deftest prime-cmd-empty-project-test
  (testing "an empty project (no tickets) emits Project + Ready but suppresses empty In Progress"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (str/includes? out "## Project"))
        (is (str/includes? out "## Ready"))
        (is (not (str/includes? out "## In Progress"))
            "empty in-progress section is suppressed entirely")))))

(deftest prime-cmd-in-progress-section-toggle-test
  (testing "## In Progress heading is omitted when no in-progress tickets exist"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Open but not started"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (not (str/includes? out "## In Progress"))
            "open ticket should not trigger an In Progress section"))))

  (testing "## In Progress heading appears when at least one ticket is in_progress"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Will start"})
            a-id (id-of-created a "will-start")
            _    (cli/start-cmd c {:id a-id})
            out  (cli/prime-cmd (prime-ctx tmp) {})]
        (is (str/includes? out "## In Progress"))
        (is (str/includes? out "Will start"))))))

(deftest prime-cmd-mode-afk-preamble-test
  (testing "prime --mode afk emits the autonomous-agent preamble"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live ticket"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {:mode "afk"})
            first-section (str/index-of out "## ")
            preamble (subs out 0 first-section)]
        (is (re-find #"(?i)autonomous|agent" preamble)
            "preamble shifts to autonomous framing under --mode afk")
        (is (re-find #"knot ready --mode afk" preamble)
            "preamble surfaces the candidate-enumeration command")
        (is (not (re-find #"what's next" preamble))
            "human intent phrases are dropped under --mode afk"))))

  (testing "prime without --mode keeps the human-oriented preamble"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live ticket"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})
            first-section (str/index-of out "## ")
            preamble (subs out 0 first-section)]
        (is (re-find #"what's next" preamble)
            "default preamble retains human intent phrases"))))

  (testing "prime --mode hitl keeps the human-oriented preamble (hitl is the human default)"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live ticket"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {:mode "hitl"})
            first-section (str/index-of out "## ")
            preamble (subs out 0 first-section)]
        (is (re-find #"what's next" preamble)
            "hitl mode is the human default — same preamble as bare prime")))))

(deftest prime-cmd-afk-mode-config-driven-test
  (testing "custom :modes + :afk-mode reach the agent preamble under the configured mode name"
    (with-tmp tmp
      (let [c (assoc (ctx tmp)
                     :modes        ["robot" "human"]
                     :default-mode "human"
                     :afk-mode     "robot")
            _ (cli/create-cmd c {:title "Live ticket"})
            pctx (assoc c :project-found? true)
            out  (cli/prime-cmd pctx {:mode "robot"})
            first-section (str/index-of out "## ")
            preamble (subs out 0 first-section)]
        (is (re-find #"(?i)autonomous|agent" preamble)
            "configured agent mode reaches the autonomous preamble"))))

  (testing "with :afk-mode nil, no mode value picks up the agent preamble"
    (with-tmp tmp
      (let [c (assoc (ctx tmp) :afk-mode nil)
            _ (cli/create-cmd c {:title "Live ticket"})
            pctx (assoc c :project-found? true)
            out  (cli/prime-cmd pctx {:mode "afk"})
            first-section (str/index-of out "## ")
            preamble (subs out 0 first-section)]
        (is (re-find #"what's next" preamble)
            "config opt-out wins — even --mode afk gets the human preamble"))))

  (testing "no-project branch sources :afk-mode from (config/defaults), preserving back-compat"
    ;; The no-project branch in prime-cmd builds its data map without the
    ;; project ctx, so it must thread :afk-mode from defaults the same way
    ;; it does for :active-status. Without that thread, the renderer falls
    ;; back to defaults itself; either way the back-compat path stays green.
    (with-tmp tmp
      (let [no-proj-ctx {:project-found? false}
            out (cli/prime-cmd no-proj-ctx {:mode "afk"})]
        (is (str/includes? out "knot init")
            "no-project preamble still wins over the agent preamble when no project is found")))))

(deftest prime-cmd-stale-in-progress-test
  (testing "in-progress ticket whose :updated is ~30 days before now renders age in weeks"
    (with-tmp tmp
      (let [c-old (assoc (ctx tmp) :now "2026-04-01T10:00:00Z")
            a (cli/create-cmd c-old {:title "Stalled work"})
            a-id (id-of-created a "stalled-work")
            _    (cli/start-cmd c-old {:id a-id})
            out  (cli/prime-cmd (assoc (prime-ctx tmp) :now "2026-05-01T10:00:00Z") {})
            ip-start (str/index-of out "## In Progress")
            ip-end   (str/index-of out "## Ready")
            section  (subs out ip-start ip-end)]
        (is (re-find #"\b4w\b" section)
            "30-day-old in-progress ticket renders `4w` (30/7 = 4) in the age column")
        (is (not (str/includes? section "[stale]"))
            "[stale] prefix retired in v0.4 — age column carries the signal"))))

  (testing "in-progress ticket whose :updated is recent renders a small Nd age"
    (with-tmp tmp
      (let [c (assoc (ctx tmp) :now "2026-04-29T10:00:00Z")
            a (cli/create-cmd c {:title "Active work"})
            a-id (id-of-created a "active-work")
            _    (cli/start-cmd c {:id a-id})
            out  (cli/prime-cmd (assoc (prime-ctx tmp) :now "2026-04-29T11:00:00Z") {})]
        (is (str/includes? out "0d")
            "fresh in-progress ticket renders `0d` in the age column")
        (is (not (str/includes? out "[stale]"))
            "fresh ticket is not flagged"))))

  (testing "JSON still exposes stale:true for stalled in-progress tickets (asymmetry preserved)"
    (with-tmp tmp
      (let [c-old (assoc (ctx tmp) :now "2026-04-01T10:00:00Z")
            a (cli/create-cmd c-old {:title "Stalled work"})
            a-id (id-of-created a "stalled-work")
            _    (cli/start-cmd c-old {:id a-id})
            out  (cli/prime-cmd
                  (assoc (prime-ctx tmp) :now "2026-05-01T10:00:00Z")
                  {:json? true})]
        (is (str/includes? out "\"stale\":true")
            "JSON in_progress entry still carries stale:true (text drops [stale]; JSON keeps the flag)"))))

  (testing "exactly 14 days old renders as `2w` and JSON stale:true (boundary lock)"
    (with-tmp tmp
      (let [c-old (assoc (ctx tmp) :now "2026-04-01T10:00:00Z")
            a (cli/create-cmd c-old {:title "Edge case"})
            a-id (id-of-created a "edge-case")
            _    (cli/start-cmd c-old {:id a-id})
            out  (cli/prime-cmd
                  (assoc (prime-ctx tmp) :now "2026-04-15T10:00:00Z")
                  {})
            json-out (cli/prime-cmd
                      (assoc (prime-ctx tmp) :now "2026-04-15T10:00:00Z")
                      {:json? true})]
        (is (str/includes? out "2w")
            "14d age renders as `2w` (boundary into weeks bucket)")
        (is (str/includes? json-out "\"stale\":true")
            "14d threshold is inclusive in JSON stale-flag (asymmetry preserved)"))))

  (testing "13 days 23 hours renders `13d` and JSON has no stale flag (boundary lock)"
    (with-tmp tmp
      (let [c-old (assoc (ctx tmp) :now "2026-04-01T10:00:00Z")
            a (cli/create-cmd c-old {:title "Just under threshold"})
            a-id (id-of-created a "just-under-threshold")
            _    (cli/start-cmd c-old {:id a-id})
            out  (cli/prime-cmd
                  (assoc (prime-ctx tmp) :now "2026-04-15T09:00:00Z")
                  {})
            json-out (cli/prime-cmd
                      (assoc (prime-ctx tmp) :now "2026-04-15T09:00:00Z")
                      {:json? true})]
        (is (str/includes? out "13d")
            "13d 23h renders as `13d` (still in days bucket)")
        (is (not (str/includes? json-out "\"stale\":true"))
            "13d 23h is NOT stale — locks the boundary against future drift")))))

(deftest prime-cmd-recently-closed-test
  (testing "closing a ticket surfaces its title in Recently Closed, but not its summary"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Shipped feature X"})
            a-id (id-of-created a "shipped-feature-x")
            _    (cli/close-cmd c {:id a-id :summary "shipped in #482"})
            out  (cli/prime-cmd (prime-ctx tmp) {})
            rc-start (str/index-of out "## Recently Closed")
            cm-start (count out)]
        (is (some? rc-start) "Recently Closed section appears after closing")
        (let [section (subs out rc-start cm-start)]
          (is (str/includes? section "Shipped feature X")
              "title surfaces under Recently Closed")
          ;; The section orients — "this was just done" — and the title
          ;; carries that; `knot show` carries the rest. ADR 0017.
          (is (not (str/includes? section "shipped in #482"))
              "the close summary stays off the push surface")))))

  (testing "section is suppressed when no tickets have been closed"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Open ticket"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (not (str/includes? out "## Recently Closed"))
            "no closes → no Recently Closed heading"))))

  (testing "Recently Closed is capped at 3 entries, newest first"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (doseq [i (range 4)]
          (let [path (cli/create-cmd
                      (assoc c :now (format "2026-04-%02dT08:00:00Z" (+ 20 i)))
                      {:title (str "Cl-" i)})
                id   (id-of-created path (str "cl-" i))]
            (cli/close-cmd
             (assoc c :now (format "2026-04-%02dT09:00:00Z" (+ 20 i)))
             {:id id :summary (str "summary-" i)})))
        (let [out (cli/prime-cmd (prime-ctx tmp) {})
              rc-start (str/index-of out "## Recently Closed")
              cm-start (count out)
              section  (subs out rc-start cm-start)]
          (is (str/includes? section "Cl-3")  "newest closed surfaces")
          (is (str/includes? section "Cl-2")  "second-newest surfaces")
          (is (str/includes? section "Cl-1")  "third-newest surfaces")
          (is (not (str/includes? section "Cl-0"))
              "fourth-oldest is dropped — cap is 3")))))

  (testing "JSON output exposes recently_closed array with snake_case keys"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Done"})
            a-id (id-of-created a "done")
            _    (cli/close-cmd c {:id a-id :summary "wrapped up"})
            out  (cli/prime-cmd (prime-ctx tmp) {:json? true})]
        (is (str/includes? out "\"recently_closed\""))
        (is (str/includes? out "\"summary\":\"wrapped up\""))
        (is (str/includes? out "\"title\":\"Done\"")))))

  ;; Summaries reach JSON consumers only, so the "which note is the
  ;; summary?" contract is pinned there rather than on the text surface.
  (testing "the recently-closed summary is the close --summary, not an earlier progress note"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Built it"})
            a-id (id-of-created a "built-it")
            _    (cli/start-cmd c {:id a-id})
            _    (cli/add-note-cmd
                  (assoc c :now "2026-04-29T10:00:00Z")
                  {:id a-id :text "halfway there"})
            _    (cli/close-cmd
                  (assoc c :now "2026-04-30T10:00:00Z")
                  {:id a-id :summary "shipped in #999"})
            out  (cli/prime-cmd (prime-ctx tmp) {:json? true})]
        (is (str/includes? out "\"summary\":\"shipped in #999\"")
            "the close summary is what lands in recently_closed")
        (is (not (str/includes? out "halfway there"))
            "earlier progress notes are not surfaced as the summary")))))

(deftest prime-cmd-omits-schema-section-test
  (testing "prime text never emits the legacy ## Schema cheatsheet"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Whatever"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (not (str/includes? out "## Schema"))
            "## Schema section was hardcoded; agents read .knot.edn or `knot prime --json` instead"))))

  (testing "prime --json never carried the schema cheatsheet (regression guard)"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Whatever"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {:json? true})]
        (is (not (str/includes? out "## Schema")))))))

(deftest prime-cmd-no-project-test
  (testing "with :project-found? false, prime-cmd still returns a string and points at `knot init`"
    (with-tmp tmp
      (let [no-proj-ctx (-> (ctx tmp) (dissoc :project-found?))
            out (cli/prime-cmd no-proj-ctx {})]
        (is (string? out))
        (is (str/includes? out "knot init")
            "preamble references `knot init` so the agent can bootstrap")))))

(deftest prime-cmd-config-error-test
  (testing "with :config-error, prime-cmd reads no tickets and reports the message"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Hidden ticket"})
      (let [err-ctx {:project-found? true :project-root (str tmp) :config-error "bad key :x"}
            text    (cli/prime-cmd err-ctx {})
            project (get-in (cheshire/parse-string (cli/prime-cmd err-ctx {:json? true}) true)
                            [:data :project])]
        (is (str/includes? text "bad key :x"))
        (is (not (str/includes? text "Hidden ticket")))
        (is (not (str/includes? text "knot init")))
        (is (true? (:found project)))
        (is (= "bad key :x" (:config_error project)))
        (is (= 0 (:live_count project)))
        (is (not (contains? project :parse_errors)))))))

(deftest prime-cmd-json-test
  (testing "with :json? true, prime-cmd emits a v0.3 success-envelope JSON string"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Ready ticket"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {:json? true})]
        (is (str/starts-with? out "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"in_progress\""))
        (is (str/includes? out "\"ready\""))
        (is (str/includes? out "\"ready_truncated\""))
        (is (str/includes? out "\"ready_remaining\""))
        (is (str/includes? out "Ready ticket"))
        (is (not (str/includes? out "## Schema"))
            "JSON output omits the schema cheatsheet"))))

  (testing ":json? truncation flag and remaining count match the pre-limit ready set"
    (with-tmp tmp
      (let [c (ctx tmp)]
        (dotimes [n 5] (cli/create-cmd c {:title (str "T-" n)}))
        (let [out (cli/prime-cmd (prime-ctx tmp) {:json? true :limit 2})]
          (is (str/includes? out "\"ready_truncated\":true"))
          (is (str/includes? out "\"ready_remaining\":3")))))))

(deftest prime-cmd-project-name-from-config-test
  (testing "project name is rendered when ctx supplies :project-name"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live"})
      (let [out (cli/prime-cmd (prime-ctx tmp "my-project") {})
            start (str/index-of out "## Project")
            end   (str/index-of out "## Ready")
            section (subs out start end)]
        (is (str/includes? section "my-project")))))

  (testing "no project name line when :project-name is absent"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Live"})
      (let [out (cli/prime-cmd (prime-ctx tmp) {})
            start (str/index-of out "## Project")
            end   (str/index-of out "## Ready")
            section (subs out start end)]
        (is (not (re-find #"^name:" section))
            "name: line absent when :project-name not provided")))))

(defn- save-direct
  "Bypass cli/create-cmd to install a ticket with a deterministic id —
   `cli/create-cmd` derives the id from a millisecond clock, which makes
   short-prefix collision tests racy."
  [tmp id slug status]
  (store/save! tmp ".tickets" id slug
               {:frontmatter {:id id :title slug :status status :type "task"
                              :priority 2 :mode "hitl"}
                :body ""}
               {:now "2026-04-28T10:00:00Z" :terminal-statuses #{"closed"}}))

(deftest partial-id-resolution-test
  (testing "show-cmd resolves a unique prefix-of-full ID"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (save-direct tmp "kno-99zz000000"  "beta"  "open")
      (let [out (cli/show-cmd (ctx tmp) {:id "kno-01abc"})]
        (is (some? out))
        (is (str/includes? out "kno-01abc111111")))))

  (testing "show-cmd resolves a unique prefix-of-suffix (no project prefix)"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (save-direct tmp "kno-99zz000000"  "beta"  "open")
      (let [out (cli/show-cmd (ctx tmp) {:id "01abc"})]
        (is (str/includes? out "kno-01abc111111")))))

  (testing "show-cmd throws ex-info on ambiguous partial id"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (save-direct tmp "kno-01abc222222" "beta"  "open")
      (let [e (try (cli/show-cmd (ctx tmp) {:id "kno-01abc"})
                   nil
                   (catch clojure.lang.ExceptionInfo ex ex))]
        (is (some? e))
        (is (= :ambiguous (:kind (ex-data e)))))))

  (testing "show-cmd still returns nil on not-found (preserves cli contract)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (is (nil? (cli/show-cmd (ctx tmp) {:id "kno-nope"})))))

  (testing "status-cmd accepts a partial id"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (let [path (cli/status-cmd (ctx tmp) {:id "01abc" :status "in_progress"})
            loaded (store/load-one tmp ".tickets" "kno-01abc111111")]
        (is (some? path))
        (is (= "in_progress" (get-in loaded [:frontmatter :status]))))))

  (testing "add-note-cmd accepts a partial id"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (let [path   (cli/add-note-cmd (ctx tmp) {:id "01abc" :text "hello"})
            loaded (store/load-one tmp ".tickets" "kno-01abc111111")]
        (is (some? path))
        (is (str/includes? (:body loaded) "hello")))))

  (testing "edit-cmd accepts a partial id"
    (with-tmp tmp
      (save-direct tmp "kno-01abc111111" "alpha" "open")
      (let [path (cli/edit-cmd (ctx tmp) {:id "01abc" :editor-fn (fn [_] nil)})]
        (is (some? path))
        (is (str/includes? path "kno-01abc111111")))))

  (testing "dep-cmd accepts a partial id for both <from> and <to>"
    (with-tmp tmp
      (save-direct tmp "kno-aaaa11111111" "from-t" "open")
      (save-direct tmp "kno-bbbb22222222" "to-t"   "open")
      (let [path   (cli/dep-cmd (ctx tmp) {:from "aaaa" :to "bbbb"})
            loaded (store/load-one tmp ".tickets" "kno-aaaa11111111")]
        (is (some? path))
        (is (= ["kno-bbbb22222222"]
               (vec (get-in loaded [:frontmatter :deps])))
            "dep should resolve <to> to its canonical full id"))))

  (testing "dep-cmd preserves a deliberately-broken <to> reference"
    (with-tmp tmp
      (save-direct tmp "kno-aaaa11111111" "from-t" "open")
      (let [path   (cli/dep-cmd (ctx tmp) {:from "aaaa" :to "future-id"})
            loaded (store/load-one tmp ".tickets" "kno-aaaa11111111")]
        (is (some? path))
        (is (= ["future-id"]
               (vec (get-in loaded [:frontmatter :deps])))
            "non-resolvable <to> should be stored verbatim — broken refs are tolerated"))))

  (testing "link-cmd accepts partial ids"
    (with-tmp tmp
      (save-direct tmp "kno-aaaa11111111" "a" "open")
      (save-direct tmp "kno-bbbb22222222" "b" "open")
      (cli/link-cmd (ctx tmp) {:ids ["aaaa" "bbbb"]})
      (let [a (store/load-one tmp ".tickets" "kno-aaaa11111111")
            b (store/load-one tmp ".tickets" "kno-bbbb22222222")]
        (is (= ["kno-bbbb22222222"]
               (vec (get-in a [:frontmatter :links]))))
        (is (= ["kno-aaaa11111111"]
               (vec (get-in b [:frontmatter :links])))))))

  (testing "dep-tree-cmd accepts a partial root id"
    (with-tmp tmp
      (save-direct tmp "kno-aaaa11111111" "root"  "open")
      (save-direct tmp "kno-bbbb22222222" "child" "open")
      (cli/dep-cmd (ctx tmp) {:from "kno-aaaa11111111" :to "kno-bbbb22222222"})
      (let [out (cli/dep-tree-cmd (ctx tmp) {:id "aaaa"})]
        (is (str/includes? out "kno-aaaa11111111"))
        (is (str/includes? out "kno-bbbb22222222"))))))

(deftest ready-blocked-closed-cmd-age-column-test
  (testing "ready-cmd renders an AGE column with bucketed values"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Solo ready"})
      (let [advanced (assoc (ctx tmp) :now "2026-05-05T10:00:00Z")
            out      (cli/view-cmd :ready advanced {:tty? false :color? false})
            row      (some (fn [l] (when (str/includes? l "Solo ready") l))
                           (str/split-lines out))]
        (is (some? row))
        (is (re-find #"\b7d\b" row)
            "AGE renders 7d for a ticket touched 7 days before :now"))))

  (testing "blocked-cmd renders an AGE column with bucketed values"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Blocked task"})
            b (cli/create-cmd (ctx tmp) {:title "Blocker"})
            a-id (id-of-created a "blocked-task")
            b-id (id-of-created b "blocker")
            _    (cli/dep-cmd (ctx tmp) {:from a-id :to b-id})
            advanced (assoc (ctx tmp) :now "2026-05-05T10:00:00Z")
            out  (cli/view-cmd :blocked advanced {:tty? false :color? false})
            row  (some (fn [l] (when (str/includes? l "Blocked task") l))
                       (str/split-lines out))]
        (is (some? row))
        (is (re-find #"\b7d\b" row)
            "blocked-cmd AGE bucketing matches the listing contract"))))

  (testing "closed-cmd renders an AGE column with bucketed values"
    (with-tmp tmp
      (let [a (cli/create-cmd (ctx tmp) {:title "Closed task"})
            a-id (id-of-created a "closed-task")
            _    (cli/close-cmd (ctx tmp) {:id a-id})
            advanced (assoc (ctx tmp) :now "2026-05-05T10:00:00Z")
            out      (cli/view-cmd :closed advanced {:tty? false :color? false})
            row      (some (fn [l] (when (str/includes? l "Closed task") l))
                           (str/split-lines out))]
        (is (some? row))
        (is (re-find #"\b7d\b" row)
            "closed-cmd AGE bucketing matches the listing contract")))))

(deftest ls-cmd-age-column-test
  (testing "ls-cmd renders an AGE column with bucketed values per ticket"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Touched today"})
      ;; ctx :now is 2026-04-28; advance ctx for ls to 2026-05-10 → 12 days
      (let [advanced (assoc (ctx tmp) :now "2026-05-10T10:00:00Z")
            out      (cli/view-cmd :list advanced {:tty? false :color? false})
            row      (some (fn [l] (when (str/includes? l "Touched today") l))
                           (str/split-lines out))]
        (is (some? row) "ticket row is present")
        (is (re-find #"\b12d\b" row)
            "AGE cell renders 12d for a ticket touched 12 days before :now"))))

  (testing "ls-cmd AGE renders `-` when :updated is unparseable"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      ;; Hand-roll a ticket file with a corrupt :updated so the parser
      ;; can't compute an age delta. Exercises the nil-fallback branch
      ;; through the full CLI pipeline.
      (let [content (str "---\n"
                         "id: kno-noupdate0001\n"
                         "title: No updated\n"
                         "status: open\n"
                         "type: task\n"
                         "priority: 2\n"
                         "mode: hitl\n"
                         "created: '2026-04-28T10:00:00Z'\n"
                         "updated: not-a-timestamp\n"
                         "---\n\n")]
        (spit (str (fs/path tmp ".tickets" "kno-noupdate0001--no-updated.md"))
              content))
      (let [out (cli/view-cmd :list (ctx tmp) {:tty? false :color? false})
            row (some (fn [l] (when (str/includes? l "kno-noupdate0001") l))
                      (str/split-lines out))]
        (is (some? row))
        (is (re-find #"\s-\s+0\s+0\s+0\s+No updated" row)
            "unparseable :updated renders as `-` in the AGE cell (LEV 0, CPL 0, LVL 0, then TITLE)")))))

(deftest ls-cmd-limit-test
  (testing "ls-cmd with :limit caps the result count"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (cli/create-cmd (ctx tmp) {:title "Beta"})
      (cli/create-cmd (ctx tmp) {:title "Gamma"})
      (let [out  (cli/view-cmd :list (ctx tmp) {:tty? false :color? false :limit 2})
            rows (->> (str/split-lines out)
                      (filter #(str/starts-with? % "kno-")))]
        (is (= 2 (count rows)) "exactly 2 rows with :limit 2"))))

  (testing "ls-cmd without :limit returns all tickets"
    (with-tmp tmp
      (cli/create-cmd (ctx tmp) {:title "Alpha"})
      (cli/create-cmd (ctx tmp) {:title "Beta"})
      (cli/create-cmd (ctx tmp) {:title "Gamma"})
      (let [out (cli/view-cmd :list (ctx tmp) {:tty? false :color? false})]
        (is (str/includes? out "Alpha"))
        (is (str/includes? out "Beta"))
        (is (str/includes? out "Gamma"))))))

(deftest blocked-cmd-filter-test
  (testing "blocked-cmd with :mode filters by mode"
    (with-tmp tmp
      (let [a       (cli/create-cmd (ctx tmp) {:title "Afk blocked"  :mode "afk"})
            b       (cli/create-cmd (ctx tmp) {:title "Hitl blocked" :mode "hitl"})
            blocker (cli/create-cmd (ctx tmp) {:title "Blocker"})
            a-id       (id-of-created a       "afk-blocked")
            b-id       (id-of-created b       "hitl-blocked")
            blocker-id (id-of-created blocker "blocker")
            _ (cli/dep-cmd (ctx tmp) {:from a-id :to blocker-id})
            _ (cli/dep-cmd (ctx tmp) {:from b-id :to blocker-id})
            out (cli/view-cmd :blocked (ctx tmp) {:tty? false :color? false :mode #{"afk"}})]
        (is (str/includes? out "Afk blocked"))
        (is (not (str/includes? out "Hitl blocked"))
            "hitl-mode blocked ticket filtered out"))))

  (testing "blocked-cmd with :type filters by type"
    (with-tmp tmp
      (let [a   (cli/create-cmd (ctx tmp) {:title "Bug blocked"  :type "bug"})
            b   (cli/create-cmd (ctx tmp) {:title "Task blocked" :type "task"})
            dep (cli/create-cmd (ctx tmp) {:title "Common dep"})
            a-id   (id-of-created a   "bug-blocked")
            b-id   (id-of-created b   "task-blocked")
            dep-id (id-of-created dep "common-dep")
            _ (cli/dep-cmd (ctx tmp) {:from a-id :to dep-id})
            _ (cli/dep-cmd (ctx tmp) {:from b-id :to dep-id})
            out (cli/view-cmd :blocked (ctx tmp) {:tty? false :color? false :type #{"bug"}})]
        (is (str/includes? out "Bug blocked"))
        (is (not (str/includes? out "Task blocked"))
            "task-type blocked ticket filtered out"))))

  (testing "blocked-cmd with :limit caps result count"
    (with-tmp tmp
      (let [dep (cli/create-cmd (ctx tmp) {:title "Common dep"})
            a   (cli/create-cmd (ctx tmp) {:title "Blocked A"})
            b   (cli/create-cmd (ctx tmp) {:title "Blocked B"})
            c   (cli/create-cmd (ctx tmp) {:title "Blocked C"})
            dep-id (id-of-created dep "common-dep")
            a-id   (id-of-created a   "blocked-a")
            b-id   (id-of-created b   "blocked-b")
            c-id   (id-of-created c   "blocked-c")
            _ (cli/dep-cmd (ctx tmp) {:from a-id :to dep-id})
            _ (cli/dep-cmd (ctx tmp) {:from b-id :to dep-id})
            _ (cli/dep-cmd (ctx tmp) {:from c-id :to dep-id})
            out  (cli/view-cmd :blocked (ctx tmp) {:tty? false :color? false :limit 2})
            ;; these blocked tickets share a live dep → a multi-member live
            ;; component → the leading CC column appears, so rows no longer
            ;; START with the id; match on its presence instead.
            rows (->> (str/split-lines out)
                      (filter #(str/includes? % "kno-")))]
        (is (= 2 (count rows)) ":limit 2 returns exactly 2 blocked tickets")))))

(deftest cc-column-ready-blocked-parity-test
  ;; blocker (ready) <-deps- dependent (blocked) form one 2-member live
  ;; component. The same component must surface on BOTH listings with the
  ;; same ordinal, and on --json as a cc integer; a solo ticket stays nil.
  (testing "CC renders identically on ready and blocked, and emits cc in --json"
    (with-tmp tmp
      (let [c          (ctx tmp)
            blocker    (cli/create-cmd c {:title "Keystone"})
            dependent  (cli/create-cmd c {:title "Waiter"})
            solo       (cli/create-cmd c {:title "Lonely"})
            blocker-id   (id-of-created blocker   "keystone")
            dependent-id (id-of-created dependent "waiter")
            _ (cli/dep-cmd c {:from dependent-id :to blocker-id})
            ready-out   (cli/view-cmd :ready c {:tty? false :color? false})
            blocked-out (cli/view-cmd :blocked c {:tty? false :color? false})
            ready-hdr   (first (str/split-lines ready-out))
            blocked-hdr (first (str/split-lines blocked-out))
            cc-cell     (fn [out id]
                          (-> (some (fn [l] (when (str/includes? l id) l))
                                    (str/split-lines out))
                              str/triml
                              (str/split #"\s+")
                              first))]
        (is (re-find #"\bCC\b" ready-hdr)   "ready shows the CC column (blocker is in a component)")
        (is (re-find #"\bCC\b" blocked-hdr) "blocked shows the CC column (dependent is in a component)")
        (is (= "1" (cc-cell ready-out blocker-id))
            "blocker's row leads with ordinal 1 on ready")
        (is (= "1" (cc-cell blocked-out dependent-id))
            "dependent's row leads with the SAME ordinal 1 on blocked")

        (let [solo-id (id-of-created solo "lonely")
              data    (-> (cli/view-cmd :ready c {:json? true})
                          (cheshire/parse-string true)
                          :data)
              by-id   (into {} (map (juxt :id identity)) data)]
          (is (= 1 (get-in by-id [blocker-id :cc])) "ready --json: blocker cc = 1")
          (is (contains? (get by-id solo-id) :cc)   "ready --json: solo carries the cc key")
          (is (nil? (get-in by-id [solo-id :cc]))   "ready --json: solo cc is null"))))))

(deftest closed-cmd-filter-test
  (testing "closed-cmd with :mode filters by mode"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Afk closed"  :mode "afk"})
            b (cli/create-cmd c {:title "Hitl closed" :mode "hitl"})
            a-id (id-of-created a "afk-closed")
            b-id (id-of-created b "hitl-closed")
            _ (cli/close-cmd c {:id a-id})
            _ (cli/close-cmd c {:id b-id})
            out (cli/view-cmd :closed c {:tty? false :color? false :mode #{"afk"}})]
        (is (str/includes? out "Afk closed"))
        (is (not (str/includes? out "Hitl closed"))
            "hitl-mode closed ticket filtered out"))))

  (testing "closed-cmd with :type filters by type"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Bug done"  :type "bug"})
            b (cli/create-cmd c {:title "Task done" :type "task"})
            a-id (id-of-created a "bug-done")
            b-id (id-of-created b "task-done")
            _ (cli/close-cmd c {:id a-id})
            _ (cli/close-cmd c {:id b-id})
            out (cli/view-cmd :closed c {:tty? false :color? false :type #{"bug"}})]
        (is (str/includes? out "Bug done"))
        (is (not (str/includes? out "Task done"))
            "task-type closed ticket filtered out"))))

  (testing "closed-cmd filters apply before sort and limit"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd (assoc c :now "2026-04-28T10:00:00Z")
                              {:title "Bug A" :type "bug"})
            b (cli/create-cmd (assoc c :now "2026-04-28T11:00:00Z")
                              {:title "Task B" :type "task"})
            d (cli/create-cmd (assoc c :now "2026-04-28T12:00:00Z")
                              {:title "Bug C" :type "bug"})
            a-id (id-of-created a "bug-a")
            b-id (id-of-created b "task-b")
            d-id (id-of-created d "bug-c")
            _ (cli/close-cmd (assoc c :now "2026-04-28T13:00:00Z") {:id a-id})
            _ (cli/close-cmd (assoc c :now "2026-04-28T14:00:00Z") {:id b-id})
            _ (cli/close-cmd (assoc c :now "2026-04-28T15:00:00Z") {:id d-id})
            out (cli/view-cmd :closed c {:tty? false :color? false :type #{"bug"} :limit 1})]
        (is (str/includes? out "Bug C") "most-recently closed bug retained")
        (is (not (str/includes? out "Bug A")) "second-newest bug dropped by limit")
        (is (not (str/includes? out "Task B")) "task-type excluded by filter")))))

(deftest prime-cmd-filter-all-sections-test
  (testing "prime :type filter applies to in_progress section"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Bug in progress"  :type "bug"})
            b (cli/create-cmd c {:title "Task in progress" :type "task"})
            a-id (id-of-created a "bug-in-progress")
            b-id (id-of-created b "task-in-progress")
            _ (cli/start-cmd c {:id a-id})
            _ (cli/start-cmd c {:id b-id})
            out     (cli/prime-cmd (prime-ctx tmp) {:type #{"bug"}})
            ip-start (str/index-of out "## In Progress")
            rd-start (str/index-of out "## Ready")
            section  (subs out ip-start rd-start)]
        (is (str/includes? section "Bug in progress"))
        (is (not (str/includes? section "Task in progress"))
            "task-type in-progress ticket filtered from In Progress section"))))

  (testing "prime :type filter applies to recently_closed section"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Bug done"  :type "bug"})
            b (cli/create-cmd c {:title "Task done" :type "task"})
            a-id (id-of-created a "bug-done")
            b-id (id-of-created b "task-done")
            _ (cli/close-cmd c {:id a-id})
            _ (cli/close-cmd c {:id b-id})
            out      (cli/prime-cmd (prime-ctx tmp) {:type #{"bug"}})
            rc-start (str/index-of out "## Recently Closed")
            cm-start (count out)
            section  (subs out rc-start cm-start)]
        (is (some? rc-start) "Recently Closed section present")
        (is (str/includes? section "Bug done"))
        (is (not (str/includes? section "Task done"))
            "task-type closed ticket filtered from Recently Closed section"))))

  (testing "prime :mode filter applies to in_progress section (not just ready)"
    (with-tmp tmp
      (let [c (ctx tmp)
            a (cli/create-cmd c {:title "Afk active"  :mode "afk"})
            b (cli/create-cmd c {:title "Hitl active" :mode "hitl"})
            a-id (id-of-created a "afk-active")
            b-id (id-of-created b "hitl-active")
            _ (cli/start-cmd c {:id a-id})
            _ (cli/start-cmd c {:id b-id})
            out     (cli/prime-cmd (prime-ctx tmp) {:mode "afk"})
            ip-start (str/index-of out "## In Progress")
            rd-start (str/index-of out "## Ready")
            section  (subs out ip-start rd-start)]
        (is (str/includes? section "Afk active"))
        (is (not (str/includes? section "Hitl active"))
            "hitl-mode in-progress ticket filtered from In Progress under --mode afk")))))

(defn- prime-parent-fixture
  "Umbrella with one direct child per primer section, plus a parallel set
   of grandchildren under the ready child. The umbrella itself is live and
   dep-free, so it qualifies for the Ready section — which is what makes
   \"the umbrella is not its own direct child\" observable."
  [tmp]
  (let [c  (ctx tmp)
        mk (fn [title slug opts]
             (id-of-created (cli/create-cmd c (merge {:title title} opts)) slug))
        u  (mk "Umbrella root"   "umbrella-root"   {})
        c1 (mk "Alpha active"    "alpha-active"    {:parent u})
        c2 (mk "Bravo sealing"   "bravo-sealing"   {:parent u :acceptance ["a"]})
        c3 (mk "Charlie waiting" "charlie-waiting" {:parent u})
        c4 (mk "Delta shipped"   "delta-shipped"   {:parent u})
        g1 (mk "Echo active"     "echo-active"     {:parent c3})
        g2 (mk "Foxtrot sealing" "foxtrot-sealing" {:parent c3 :acceptance ["a"]})
        _  (mk "Golf waiting"    "golf-waiting"    {:parent c3})
        g4 (mk "Hotel shipped"   "hotel-shipped"   {:parent c3})]
    (cli/start-cmd  c {:id c1})
    (cli/start-cmd  c {:id c2})
    (cli/update-cmd c {:id c2 :ac ["a"] :done true})
    (cli/close-cmd  c {:id c4})
    (cli/start-cmd  c {:id g1})
    (cli/start-cmd  c {:id g2})
    (cli/update-cmd c {:id g2 :ac ["a"] :done true})
    (cli/close-cmd  c {:id g4})
    {:umbrella u :children [c1 c2 c3 c4]}))

(def ^:private prime-parent-outsiders
  ["Echo active" "Foxtrot sealing" "Golf waiting" "Hotel shipped" "Umbrella root"])

(deftest prime-cmd-parent-filter-test
  (testing ":parent restricts all four markdown sections to direct children"
    (with-tmp tmp
      (let [{:keys [umbrella]} (prime-parent-fixture tmp)
            out   (cli/prime-cmd (prime-ctx tmp) {:parent #{umbrella}})
            ip-i  (str/index-of out "## In Progress")
            rtc-i (str/index-of out "## Ready to close")
            rd-i  (str/index-of out "## Ready\n")
            rc-i  (str/index-of out "## Recently Closed")]
        (is (and ip-i rtc-i rd-i rc-i) "all four sections render")
        (is (str/includes? (subs out ip-i rtc-i) "Alpha active"))
        (is (str/includes? (subs out rtc-i rd-i) "Bravo sealing"))
        (is (str/includes? (subs out rd-i rc-i) "Charlie waiting"))
        (is (str/includes? (subs out rc-i (count out)) "Delta shipped"))
        (doseq [title prime-parent-outsiders]
          (is (not (str/includes? out title))
              (str "grandchildren and the umbrella itself are excluded: " title))))))

  (testing ":parent restricts all four --json sections to direct children"
    (with-tmp tmp
      (let [{:keys [umbrella]} (prime-parent-fixture tmp)
            parsed (cheshire/parse-string
                    (cli/prime-cmd (prime-ctx tmp) {:parent #{umbrella} :json? true})
                    true)
            titles (fn [k] (set (map :title (get-in parsed [:data k]))))]
        (is (contains? (titles :in_progress) "Alpha active"))
        (is (contains? (titles :ready_to_close) "Bravo sealing"))
        (is (contains? (titles :ready) "Charlie waiting"))
        (is (contains? (titles :recently_closed) "Delta shipped"))
        (let [all (reduce into #{} (map titles [:in_progress :ready_to_close
                                                :ready :recently_closed]))]
          (doseq [title prime-parent-outsiders]
            (is (not (contains? all title))
                (str "excluded from every JSON section: " title)))))))

  (testing ":parent is repeatable — the sections union the direct children of each id"
    (with-tmp tmp
      (let [c  (ctx tmp)
            mk (fn [title slug opts]
                 (id-of-created (cli/create-cmd c (merge {:title title} opts)) slug))
            u1 (mk "First umbrella"  "first-umbrella"  {})
            u2 (mk "Second umbrella" "second-umbrella" {})
            _  (mk "Kid of first"    "kid-of-first"    {:parent u1})
            _  (mk "Kid of second"   "kid-of-second"   {:parent u2})
            _  (mk "Orphan kid"      "orphan-kid"      {})
            out (cli/prime-cmd (prime-ctx tmp) {:parent #{u1 u2}})]
        (is (str/includes? out "Kid of first"))
        (is (str/includes? out "Kid of second"))
        (is (not (str/includes? out "Orphan kid"))
            "a parentless ticket matches no --parent value")))))

(deftest prime-cmd-parent-composes-with-mode-test
  (testing ":parent and :mode intersect — afk children of the umbrella only"
    (with-tmp tmp
      (let [c  (ctx tmp)
            mk (fn [title slug opts]
                 (id-of-created (cli/create-cmd c (merge {:title title} opts)) slug))
            u  (mk "Composed umbrella" "composed-umbrella" {})
            _  (mk "Afk kid"     "afk-kid"     {:parent u :mode "afk"})
            _  (mk "Hitl kid"    "hitl-kid"    {:parent u :mode "hitl"})
            _  (mk "Afk outsider" "afk-outsider" {:mode "afk"})
            out (cli/prime-cmd (prime-ctx tmp) {:parent #{u} :mode "afk"})]
        (is (str/includes? out "Afk kid"))
        (is (not (str/includes? out "Hitl kid"))
            "--mode afk still applies inside the parent scope")
        (is (not (str/includes? out "Afk outsider"))
            "--parent still applies to afk tickets outside the umbrella")))))

(deftest info-cmd-text-shape-test
  (testing "info-cmd returns a string with all five fixed section headings"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/info-cmd (ctx tmp) {})]
        (is (string? out))
        (is (str/includes? out "Project"))
        (is (str/includes? out "Paths"))
        (is (str/includes? out "Defaults"))
        (is (str/includes? out "Allowed Values"))
        (is (str/includes? out "Counts"))))))

(deftest info-cmd-json-envelope-test
  (testing "info-cmd with :json? true returns a v0.3 envelope with nested data sections"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            parsed (cheshire/parse-string out true)]
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (map? (:data parsed)))
        (is (every? (set (keys (:data parsed)))
                    [:project :paths :defaults :allowed_values :counts])
            "data carries all five nested section keys")))))

(deftest info-cmd-project-block-test
  (testing "project block carries knot_version, prefix, name (nullable), config_present"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c       (assoc (ctx tmp) :prefix "kno" :config-present? false)
            out     (cli/info-cmd c {:json? true})
            project (get-in (cheshire/parse-string out true) [:data :project])]
        (is (= "kno" (:prefix project)))
        (is (string? (:knot_version project)))
        (is (re-matches #"\d+\.\d+\.\d+" (:knot_version project)))
        (is (contains? project :name))
        (is (nil? (:name project)) "name is null when not configured")
        (is (= false (:config_present project))))))

  (testing "project.config_present is true when ctx says so, project.name passes through"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c       (assoc (ctx tmp)
                           :project-name "Knot"
                           :config-present? true)
            out     (cli/info-cmd c {:json? true})
            project (get-in (cheshire/parse-string out true) [:data :project])]
        (is (= "Knot" (:name project)))
        (is (= true (:config_present project)))))))

(deftest info-cmd-paths-block-test
  ;; --json `paths.*` are POSIX-normalized regardless of platform — the
  ;; expected side wraps in `fs/unixify` so the test pins the wire-shape
  ;; contract on Windows too. See docs/agents/testing.md "Cross-platform
  ;; considerations".
  (testing "paths carries cwd, project_root, config_path, tickets_dir, tickets_path, archive_path"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c     (assoc (ctx tmp) :cwd tmp :tickets-dir ".tickets")
            out   (cli/info-cmd c {:json? true})
            paths (get-in (cheshire/parse-string out true) [:data :paths])]
        (is (= (fs/unixify tmp) (:cwd paths)))
        (is (= (fs/unixify tmp) (:project_root paths)))
        (is (= ".tickets" (:tickets_dir paths)))
        (is (= (fs/unixify (fs/path tmp ".knot.edn"))   (:config_path paths))
            "config_path is the expected effective absolute path even when missing")
        (is (= (fs/unixify (fs/path tmp ".tickets"))    (:tickets_path paths)))
        (is (= (fs/unixify (fs/path tmp ".tickets" "archive")) (:archive_path paths))))))

  (testing "paths uses :tickets-dir from config (not the literal default) when overridden"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp "issues"))
      (let [c     (assoc (ctx tmp) :cwd tmp :tickets-dir "issues")
            out   (cli/info-cmd c {:json? true})
            paths (get-in (cheshire/parse-string out true) [:data :paths])]
        (is (= "issues" (:tickets_dir paths)))
        (is (= (fs/unixify (fs/path tmp "issues"))            (:tickets_path paths)))
        (is (= (fs/unixify (fs/path tmp "issues" "archive"))  (:archive_path paths)))))))

(deftest info-cmd-defaults-block-test
  (testing "defaults carries default_type, default_priority, default_mode (from config)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c        (-> (ctx tmp)
                         (assoc :default-type     "feature"
                                :default-priority 1
                                :default-mode     "afk"))
            out      (cli/info-cmd c {:json? true})
            defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
        (is (= "feature" (:default_type defaults)))
        (is (= 1         (:default_priority defaults)))
        (is (= "afk"     (:default_mode defaults))))))

  (testing "default_assignee is config-only and stays null when unset"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (with-redefs [git/user-name (constantly "Git User")]
        (let [c        (ctx tmp)
              out      (cli/info-cmd c {:json? true})
              defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
          (is (contains? defaults :default_assignee))
          (is (nil? (:default_assignee defaults))
              "default_assignee reflects only :default-assignee from config, never git fallback")))))

  (testing "default_assignee carries the config value when set"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c        (assoc (ctx tmp) :default-assignee "alice")
            out      (cli/info-cmd c {:json? true})
            defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
        (is (= "alice" (:default_assignee defaults))))))

  (testing "effective_create_assignee falls back to git user.name when config :default-assignee is unset"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (with-redefs [git/user-name (constantly "Git User")]
        (let [c        (ctx tmp)
              out      (cli/info-cmd c {:json? true})
              defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
          (is (= "Git User" (:effective_create_assignee defaults)))))))

  (testing "effective_create_assignee uses :default-assignee when set (config overrides git)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (with-redefs [git/user-name (constantly "Git User")]
        (let [c        (assoc (ctx tmp) :default-assignee "alice")
              out      (cli/info-cmd c {:json? true})
              defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
          (is (= "alice" (:effective_create_assignee defaults)))))))

  (testing "effective_create_assignee is null when :default-assignee is explicitly nil (opt-out)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (with-redefs [git/user-name (constantly "Git User")]
        (let [c        (assoc (ctx tmp) :default-assignee nil)
              ;; assoc nil leaves the key contained — same as `.knot.edn` setting it to nil
              out      (cli/info-cmd c {:json? true})
              defaults (get-in (cheshire/parse-string out true) [:data :defaults])]
          (is (contains? defaults :effective_create_assignee))
          (is (nil? (:effective_create_assignee defaults))
              "explicit :default-assignee nil means 'no auto-assign', not 'fall back to git'"))))))

(deftest info-cmd-allowed-values-block-test
  (testing "allowed_values carries statuses, active_status, terminal_statuses, types, modes, afk_mode, priority_range"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/info-cmd (ctx tmp) {:json? true})
            av  (get-in (cheshire/parse-string out true) [:data :allowed_values])]
        (is (= ["open" "in_progress" "deferred" "closed"] (:statuses av)))
        (is (= "in_progress"                   (:active_status av)))
        (is (= ["closed"]                      (:terminal_statuses av)))
        (is (= ["bug" "feature" "task" "epic" "chore"] (:types av)))
        (is (= ["afk" "hitl"]                  (:modes av)))
        (is (= "afk"                           (:afk_mode av))
            "afk_mode names which entry in :modes denotes the autonomous-agent role")
        (is (= {:min 0 :max 4}                 (:priority_range av))))))

  (testing "allowed_values surfaces a custom :afk-mode override"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c   (assoc (ctx tmp)
                       :modes        ["robot" "human"]
                       :default-mode "human"
                       :afk-mode     "robot")
            out (cli/info-cmd c {:json? true})
            av  (get-in (cheshire/parse-string out true) [:data :allowed_values])]
        (is (= "robot" (:afk_mode av))
            "user override of :afk-mode reaches info JSON"))))

  (testing "allowed_values reports :afk_mode as nil when explicitly opted out"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c   (assoc (ctx tmp) :afk-mode nil)
            out (cli/info-cmd c {:json? true})
            av  (get-in (cheshire/parse-string out true) [:data :allowed_values])]
        (is (contains? av :afk_mode)
            "afk_mode key is always present, even when nil")
        (is (nil? (:afk_mode av))
            "nil round-trips so consumers can detect opt-out"))))

  (testing "allowed_values preserves configured order across statuses, types, modes"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [c   (assoc (ctx tmp)
                       :statuses          ["open" "review" "in_progress" "done" "wontfix"]
                       :terminal-statuses #{"done" "wontfix"}
                       :active-status     "in_progress"
                       :types             ["task" "bug"]
                       :modes             ["hitl" "afk"])
            out (cli/info-cmd c {:json? true})
            av  (get-in (cheshire/parse-string out true) [:data :allowed_values])]
        (is (= ["open" "review" "in_progress" "done" "wontfix"] (:statuses av))
            "statuses preserve configured order")
        (is (= ["task" "bug"]   (:types av)) "types preserve configured order")
        (is (= ["hitl" "afk"]   (:modes av)) "modes preserve configured order")
        (is (= ["done" "wontfix"] (:terminal_statuses av))
            "terminal_statuses ordered by filtering :statuses in order — not the raw set"))))

  (testing "terminal_statuses is always an array, even when only one terminal status exists"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [out (cli/info-cmd (ctx tmp) {:json? true})
            av  (get-in (cheshire/parse-string out true) [:data :allowed_values])]
        (is (vector? (:terminal_statuses av)))))))

(deftest info-cmd-counts-block-test
  (testing "live_count, archive_count, total_count are top-level *.md file counts"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "archive"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--a.md")) "")
      (spit (str (fs/path tmp ".tickets" "kno-01b--b.md")) "")
      (spit (str (fs/path tmp ".tickets" "kno-01c--c.md")) "")
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01x--x.md")) "")
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01y--y.md")) "")
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            counts (get-in (cheshire/parse-string out true) [:data :counts])]
        (is (= 3 (:live_count counts)))
        (is (= 2 (:archive_count counts)))
        (is (= 5 (:total_count counts)) "total = live + archive"))))

  (testing "non-md files in tickets dir are ignored"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--a.md")) "")
      (spit (str (fs/path tmp ".tickets" "README.txt")) "")
      (spit (str (fs/path tmp ".tickets" ".gitkeep")) "")
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            counts (get-in (cheshire/parse-string out true) [:data :counts])]
        (is (= 1 (:live_count counts)) "only *.md files counted")))))

(deftest info-cmd-counts-edge-cases-test
  (testing "missing tickets dir yields zero counts (no error)"
    (with-tmp tmp
      ;; deliberately do NOT create .tickets/
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            counts (get-in (cheshire/parse-string out true) [:data :counts])]
        (is (= 0 (:live_count counts)))
        (is (= 0 (:archive_count counts)))
        (is (= 0 (:total_count counts))))))

  (testing "missing archive dir yields zero archive_count, live still counts"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--a.md")) "")
      ;; no .tickets/archive/ subdirectory
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            counts (get-in (cheshire/parse-string out true) [:data :counts])]
        (is (= 1 (:live_count counts)))
        (is (= 0 (:archive_count counts)))
        (is (= 1 (:total_count counts))))))

  (testing "nested .md files inside subdirectories of tickets dir do not count toward live_count"
    ;; Top-level only — archive/ is the only subdir we recurse into, and
    ;; its contents go to archive_count, not live_count. Anything else
    ;; nested (random subfolders, archive/sub/) is invisible.
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "scratch"))
      (fs/create-dirs (fs/path tmp ".tickets" "archive" "deep"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--a.md")) "")
      (spit (str (fs/path tmp ".tickets" "scratch" "kno-01b--b.md")) "")
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01x--x.md")) "")
      (spit (str (fs/path tmp ".tickets" "archive" "deep" "kno-01y--y.md")) "")
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            counts (get-in (cheshire/parse-string out true) [:data :counts])]
        (is (= 1 (:live_count counts))
            "only top-level .md in tickets dir counts toward live_count")
        (is (= 1 (:archive_count counts))
            "only top-level .md in archive dir counts toward archive_count")))))

(deftest info-cmd-tolerates-malformed-tickets-test
  (testing "malformed *.md files in tickets dir do not break info and do count"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "archive"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--good.md"))
            "---\nid: kno-01a\nstatus: open\ntitle: Good\n---\n\n# Good\n")
      (spit (str (fs/path tmp ".tickets" "kno-01b--broken-yaml.md"))
            "---\nthis is: { not valid : yaml }: : :\n---\n\n# broken\n")
      (spit (str (fs/path tmp ".tickets" "kno-01c--no-frontmatter.md"))
            "no frontmatter at all, just text\n")
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01x--archived-broken.md"))
            "---\n[][][]\n---\n")
      (let [out    (cli/info-cmd (ctx tmp) {:json? true})
            parsed (cheshire/parse-string out true)
            counts (get-in parsed [:data :counts])]
        (is (= true (:ok parsed)) "envelope still ok:true despite malformed tickets")
        (is (= 3 (:live_count counts)) "all three live *.md files counted, including malformed ones")
        (is (= 1 (:archive_count counts)))
        (is (= 4 (:total_count counts)))))))

(deftest migrate-ac-cmd-test
  (testing "lifts every body's `## Acceptance Criteria` section into frontmatter and strips the body section"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "archive"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--needs-migration.md"))
            (str "---\n"
                 "id: kno-01a\n"
                 "title: Needs migration\n"
                 "status: open\n"
                 "---\n\n"
                 "## Description\n\nDesc.\n\n"
                 "## Acceptance Criteria\n\n"
                 "- [ ] first\n"
                 "- [x] second\n"))
      (let [result (cli/migrate-ac-cmd (ctx tmp) {})
            loaded (store/load-one tmp ".tickets" "kno-01a")
            fm     (:frontmatter loaded)
            body   (:body loaded)]
        (is (= 1 (:migrated result)))
        (is (= [{:title "first"  :done false}
                {:title "second" :done true}]
               (:acceptance fm)))
        (is (not (str/includes? body "## Acceptance Criteria")))
        (is (str/includes? body "## Description")
            "other body sections survive the migration"))))

  (testing "tickets without a `## Acceptance Criteria` section are not rewritten"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01b--no-ac.md"))
            "---\nid: kno-01b\ntitle: No AC\nstatus: open\n---\n\n## Description\n\nD.\n")
      (let [path  (str (fs/path tmp ".tickets" "kno-01b--no-ac.md"))
            mtime-before (fs/last-modified-time path)
            result       (cli/migrate-ac-cmd (ctx tmp) {})
            mtime-after  (fs/last-modified-time path)]
        (is (= 0 (:migrated result)))
        (is (= 1 (:unchanged result)))
        (is (= mtime-before mtime-after)
            "tickets with nothing to migrate are not rewritten"))))

  (testing "running migrate-ac twice is a no-op on the second run (idempotent)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--m.md"))
            (str "---\nid: kno-01a\ntitle: M\nstatus: open\n---\n\n"
                 "## Acceptance Criteria\n\n- [ ] one\n"))
      (let [first-result  (cli/migrate-ac-cmd (ctx tmp) {})
            second-result (cli/migrate-ac-cmd (ctx tmp) {})]
        (is (= 1 (:migrated first-result)))
        (is (= 0 (:migrated second-result))
            "second run finds nothing to migrate"))))

  (testing "migration walks both live and archive directories"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "archive"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--live.md"))
            (str "---\nid: kno-01a\ntitle: Live\nstatus: open\n---\n\n"
                 "## Acceptance Criteria\n\n- [ ] live-item\n"))
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01b--archived.md"))
            (str "---\nid: kno-01b\ntitle: Archived\nstatus: closed\n---\n\n"
                 "## Acceptance Criteria\n\n- [x] archived-item\n"))
      (let [result (cli/migrate-ac-cmd (ctx tmp) {})]
        (is (= 2 (:migrated result))
            "both live and archived tickets get migrated"))))

  (testing "a ticket whose section leaves a code fence open is left untouched and listed in :skipped"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [open-path (str (fs/path tmp ".tickets" "kno-01a--open.md"))
            open-src  (str "---\nid: kno-01a\ntitle: Open\nstatus: open\n---\n\n"
                           "## Acceptance Criteria\n\n- [ ] one\n\n~~~\nopen\n\n"
                           "## Design\n\nkeep me\n")]
        (spit open-path open-src)
        (spit (str (fs/path tmp ".tickets" "kno-01b--fine.md"))
              (str "---\nid: kno-01b\ntitle: Fine\nstatus: open\n---\n\n"
                   "## Acceptance Criteria\n\n- [ ] two\n"))
        (let [result (cli/migrate-ac-cmd (ctx tmp) {})]
          (is (= {:total 2 :migrated 1 :unchanged 1
                  :skipped [{:id "kno-01a" :fence "~~~"}]}
                 result))
          (is (= open-src (slurp open-path))
              "the skipped ticket's file is byte-identical")
          (is (= [{:title "two" :done false}]
                 (:acceptance (:frontmatter (store/load-one tmp ".tickets" "kno-01b"))))
              "the other ticket is migrated in the same run")))))

  (testing "keeps the criteria already in frontmatter and appends the legacy ones"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "Repro"})
            id      (id-of-created created "repro")
            _       (cli/update-cmd (ctx tmp) {:id id :add-ac ["keepme"]})
            _       (spit (str created) (str "\n## Acceptance Criteria\n\n"
                                             "- [ ] legacy-one\n- [x] legacy-two\n")
                          :append true)
            result  (cli/migrate-ac-cmd (ctx tmp) {})
            loaded  (store/load-one tmp ".tickets" id)]
        (is (= 1 (:migrated result)))
        (is (= [{:title "keepme" :done false}
                {:title "legacy-one" :done false}
                {:title "legacy-two" :done true}]
               (vec (get-in loaded [:frontmatter :acceptance]))))
        (is (not (str/includes? (:body loaded) "## Acceptance Criteria")))))))

(deftest component-filter-cli-test
  (testing "--component on list isolates the seed's live component, excludes the rest"
    (with-tmp tmp
      (let [c        (ctx tmp)
            a        (cli/create-cmd c {:title "Island A"})
            b        (cli/create-cmd c {:title "Island B"})
            _solo    (cli/create-cmd c {:title "Lonely solo"})
            a-id     (id-of-created a "island-a")
            b-id     (id-of-created b "island-b")
            _ (cli/dep-cmd c {:from a-id :to b-id})
            out (cli/view-cmd :list c {:component a-id :tty? false :color? false})]
        (is (str/includes? out "Island A"))
        (is (str/includes? out "Island B") "the dep neighbor is in the component")
        (is (not (str/includes? out "Lonely solo"))
            "an unrelated ticket is excluded"))))

  (testing "--component on a singleton seed returns just the seed"
    (with-tmp tmp
      (let [c     (ctx tmp)
            solo  (cli/create-cmd c {:title "All alone"})
            _othr (cli/create-cmd c {:title "Someone else"})
            solo-id (id-of-created solo "all-alone")
            out   (cli/view-cmd :list c {:component solo-id :tty? false :color? false})]
        (is (str/includes? out "All alone"))
        (is (not (str/includes? out "Someone else"))))))

  (testing "--component composes with --tag (component ∩ tag)"
    (with-tmp tmp
      (let [c    (ctx tmp)
            a    (cli/create-cmd c {:title "Tagged member" :tags ["p0"]})
            b    (cli/create-cmd c {:title "Untagged member"})
            a-id (id-of-created a "tagged-member")
            b-id (id-of-created b "untagged-member")
            _ (cli/dep-cmd c {:from a-id :to b-id})
            out (cli/view-cmd :list c {:component a-id :tag #{"p0"}
                                       :tty? false :color? false})]
        (is (str/includes? out "Tagged member"))
        (is (not (str/includes? out "Untagged member"))
            "the tag filter narrows the component set"))))

  (testing "--component with a closed seed is a fail-fast error"
    (with-tmp tmp
      (let [c    (ctx tmp)
            x    (cli/create-cmd c {:title "Will close"})
            x-id (id-of-created x "will-close")
            _ (cli/close-cmd c {:id x-id :summary "done"})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"closed"
             (cli/view-cmd :list c {:component x-id :tty? false :color? false})))))))

(deftest effective-skill-dir-test
  (testing "without :skill-dir, the default is <root>/.claude/skills/knot"
    (with-tmp tmp
      (is (= (str (fs/path tmp ".claude" "skills" "knot"))
             (cli/effective-skill-dir (ctx tmp))))))

  (testing "a relative :skill-dir resolves from the project root"
    (with-tmp tmp
      (is (= (str (fs/path tmp "agents" "knot"))
             (cli/effective-skill-dir (assoc (ctx tmp) :skill-dir "agents/knot"))))))

  (testing "an absolute :skill-dir is used as-is"
    (with-tmp tmp
      (let [abs (str (fs/path tmp "elsewhere" "knot"))]
        (is (= abs (cli/effective-skill-dir (assoc (ctx tmp) :skill-dir abs)))))))

  (testing "an explicit dir wins and resolves against :cwd"
    (with-tmp tmp
      (is (= (str (fs/path tmp "sub" "here"))
             (cli/resolve-skill-dir (assoc (ctx tmp) :cwd (str (fs/path tmp "sub"))
                                           :skill-dir "agents/knot")
                                    "here")))))

  (testing "a ~-prefixed :skill-dir expands to the home directory"
    (with-tmp tmp
      (is (= (str (fs/path (fs/home) ".claude" "skills" "knot"))
             (cli/effective-skill-dir (assoc (ctx tmp)
                                             :skill-dir "~/.claude/skills/knot")))))))

(deftest skill-install-cmd-test
  (testing "with no dir, every skill file lands under the effective skill dir"
    (with-tmp tmp
      (let [out (cli/skill-install-cmd (ctx tmp) {})
            dir (fs/path tmp ".claude" "skills" "knot")]
        (is (str/includes? out (str dir)) "the target dir prints natively")
        (doseq [f cli/skill-files]
          (is (fs/regular-file? (fs/path dir f)) (str f " was not written"))
          (is (str/includes? out f))))))

  (testing "an explicit dir wins over the configured :skill-dir"
    (with-tmp tmp
      (let [out (cli/skill-install-cmd (assoc (ctx tmp) :skill-dir "agents/knot")
                                       {:dir (str (fs/path tmp "elsewhere"))})]
        (is (str/includes? out (str (fs/path tmp "elsewhere"))))
        (is (fs/regular-file? (fs/path tmp "elsewhere" "SKILL.md")))
        (is (not (fs/exists? (fs/path tmp "agents")))))))

  (testing "--json carries the POSIX-normalized dir and the file list"
    (with-tmp tmp
      (let [parsed (cheshire/parse-string
                    (cli/skill-install-cmd (ctx tmp) {:json? true}) true)]
        (is (true? (:ok parsed)))
        (is (= (fs/unixify (fs/path tmp ".claude" "skills" "knot"))
               (get-in parsed [:data :dir])))
        (is (= cli/skill-files (get-in parsed [:data :files]))))))

  (testing "the installed SKILL.md carries the version stamp after its frontmatter"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (let [md (slurp (str (fs/path tmp ".claude" "skills" "knot" "SKILL.md")))]
        (is (re-find (re-pattern (str "(?s)\\A---\\n.*?\\n---\\n<!-- installed by knot "
                                      version/version " -->\\n"))
                     md)))))

  (testing "the other files are written verbatim, stamp-free"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (doseq [f cli/skill-files :when (not= f "SKILL.md")]
        (is (= (slurp (io/resource (str "knot/skill/" f)))
               (slurp (str (fs/path tmp ".claude" "skills" "knot" f))))
            (str f " must be written verbatim")))))

  (testing "installing over an existing directory overwrites the files"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (let [skill-md (str (fs/path tmp ".claude" "skills" "knot" "SKILL.md"))]
        (spit skill-md "stale")
        (cli/skill-install-cmd (ctx tmp) {})
        (is (str/includes? (slurp skill-md) "# knot")))))

  (testing "an unrelated file in the target directory survives an install"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (let [stray (str (fs/path tmp ".claude" "skills" "knot" "notes.md"))]
        (spit stray "mine")
        (cli/skill-install-cmd (ctx tmp) {})
        (is (fs/exists? stray) "install writes its own files; it deletes nothing")))))

(defn- install-skill-md!
  "Drop a minimal SKILL.md under `dir`, stamped with the running version
   so the skill search finds it and the stale check passes it."
  [dir]
  (fs/create-dirs dir)
  (spit (str (fs/path dir "SKILL.md"))
        (str "---\nname: knot\n---\n<!-- installed by knot " version/version " -->\n")))

(deftest installed-skill-dir-test
  (testing "nil when no candidate directory holds a SKILL.md"
    (with-tmp tmp
      (is (nil? (cli/installed-skill-dir (assoc (ctx tmp) :home (str (fs/path tmp "home"))))))))

  (testing "the project default is found"
    (with-tmp tmp
      (let [dir (fs/path tmp ".claude" "skills" "knot")]
        (install-skill-md! dir)
        (is (= (str dir)
               (cli/installed-skill-dir (assoc (ctx tmp) :home (str (fs/path tmp "home")))))))))

  (testing "the home default is the last resort"
    (with-tmp tmp
      (let [home (fs/path tmp "home")
            dir  (fs/path home ".claude" "skills" "knot")]
        (install-skill-md! dir)
        (is (= (str dir)
               (cli/installed-skill-dir (assoc (ctx tmp) :home (str home))))))))

  (testing ":skill-dir wins over both defaults"
    (with-tmp tmp
      (let [home (fs/path tmp "home")]
        (install-skill-md! (fs/path tmp ".claude" "skills" "knot"))
        (install-skill-md! (fs/path home ".claude" "skills" "knot"))
        (install-skill-md! (fs/path tmp "agents" "knot"))
        (is (= (str (fs/path tmp "agents" "knot"))
               (cli/installed-skill-dir (assoc (ctx tmp) :home (str home)
                                               :skill-dir "agents/knot")))))))

  (testing "a :skill-dir with no SKILL.md falls through to the next candidate"
    (with-tmp tmp
      (let [dir (fs/path tmp ".claude" "skills" "knot")]
        (fs/create-dirs (fs/path tmp "agents" "knot"))
        (install-skill-md! dir)
        (is (= (str dir)
               (cli/installed-skill-dir (assoc (ctx tmp) :home (str (fs/path tmp "home"))
                                               :skill-dir "agents/knot")))))))

  (testing "a directory without the file is not an installed skill"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".claude" "skills" "knot"))
      (is (nil? (cli/installed-skill-dir (assoc (ctx tmp) :home (str (fs/path tmp "home"))))))))

  (testing "without a project root, only the home candidate is searched"
    (with-tmp tmp
      (let [home (fs/path tmp "home")]
        (install-skill-md! (fs/path home ".claude" "skills" "knot"))
        (is (= (str (fs/path home ".claude" "skills" "knot"))
               (cli/installed-skill-dir {:home (str home)})))))))

(deftest prime-cmd-skill-pointer-test
  (testing "no skill installed: the preamble routes to the topics and nudges the install"
    (with-tmp tmp
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (str/includes? out "knot help topics"))
        (is (str/includes? out "knot skill install")))))

  (testing "skill installed: the preamble points at it"
    (with-tmp tmp
      (install-skill-md! (fs/path tmp ".claude" "skills" "knot"))
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (str/includes? out "invoke the `knot` skill"))
        (is (not (str/includes? out "knot skill install"))))))

  (testing "--json carries skill_installed and the resolved skill_dir"
    (with-tmp tmp
      (let [absent (cheshire/parse-string (cli/prime-cmd (prime-ctx tmp) {:json? true}) true)]
        (is (false? (get-in absent [:data :skill_installed])))
        (is (nil? (get-in absent [:data :skill_dir])))
        (is (contains? (:data absent) :skill_dir)))
      (install-skill-md! (fs/path tmp "agents" "knot"))
      (let [ctx*   (assoc (prime-ctx tmp) :skill-dir "agents/knot")
            parsed (cheshire/parse-string (cli/prime-cmd ctx* {:json? true}) true)]
        (is (true? (get-in parsed [:data :skill_installed])))
        (is (= (fs/unixify (fs/path tmp "agents" "knot"))
               (get-in parsed [:data :skill_dir]))
            ":skill-dir is honored ahead of the two default locations"))))

  (testing "with no project found, the home candidate still answers"
    (with-tmp tmp
      (let [home (fs/path tmp "home")]
        (install-skill-md! (fs/path home ".claude" "skills" "knot"))
        (let [parsed (cheshire/parse-string
                      (cli/prime-cmd {:project-found? false :home (str home)} {:json? true})
                      true)]
          (is (true? (get-in parsed [:data :skill_installed])))
          (is (= (fs/unixify (fs/path home ".claude" "skills" "knot"))
                 (get-in parsed [:data :skill_dir]))))))))

(defn- write-stamped-skill-md!
  "Drop a SKILL.md under `dir` stamped with `stamp`, or unstamped when nil."
  [dir stamp]
  (fs/create-dirs dir)
  (spit (str (fs/path dir "SKILL.md"))
        (str "---\nname: knot\n---\n"
             (when stamp (str "<!-- installed by knot " stamp " -->\n"))
             "# knot\n")))

(defn- check-issues [ctx code]
  (let [{:keys [exit stdout]} (cli/check-cmd ctx {:json? true})]
    (is (zero? exit) "a stale skill warns and never fails")
    (filterv #(= code (:code %))
             (get-in (cheshire/parse-string stdout true) [:data :issues]))))

(deftest check-cmd-skill-stale-test
  (testing "a project copy with an older stamp surfaces skill_stale"
    (with-tmp tmp
      (let [dir (fs/path tmp ".claude" "skills" "knot")]
        (write-stamped-skill-md! dir "0.0.1")
        (let [[issue :as issues] (check-issues (ctx tmp) "skill_stale")]
          (is (= 1 (count issues)))
          (is (= "warning" (:severity issue)))
          (is (= (fs/unixify (fs/path dir "SKILL.md")) (:path issue)))
          (is (= "0.0.1" (:value issue)))))))

  (testing "a missing stamp serializes value as null"
    (with-tmp tmp
      (write-stamped-skill-md! (fs/path tmp ".claude" "skills" "knot") nil)
      (let [{:keys [stdout]} (cli/check-cmd (ctx tmp) {:json? true})]
        (is (str/includes? stdout "\"value\":null")))))

  (testing "a fresh knot skill install is not stale"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (is (= [] (check-issues (ctx tmp) "skill_stale")))))

  (testing ":skill-dir wins over the project default"
    (with-tmp tmp
      (write-stamped-skill-md! (fs/path tmp "agents" "knot") "0.0.1")
      (cli/skill-install-cmd (ctx tmp) {})
      (is (= 1 (count (check-issues (assoc (ctx tmp) :skill-dir "agents/knot")
                                    "skill_stale"))))))

  (testing "a home-only install is silent: check targets the repository"
    (with-tmp tmp
      (let [home (fs/path tmp "home")]
        (write-stamped-skill-md! (fs/path home ".claude" "skills" "knot") "0.0.1")
        (is (= [] (check-issues (assoc (ctx tmp) :home (str home)) "skill_stale"))))))

  (testing "no skill installed -> no issue"
    (with-tmp tmp
      (is (= [] (check-issues (ctx tmp) "skill_stale"))))))

(deftest prime-cmd-skill-stale-test
  (testing "a stale project copy: text names both versions and says commit; JSON flags it"
    (with-tmp tmp
      (write-stamped-skill-md! (fs/path tmp ".claude" "skills" "knot") "0.0.1")
      (let [out  (cli/prime-cmd (prime-ctx tmp) {})
            data (:data (cheshire/parse-string (cli/prime-cmd (prime-ctx tmp) {:json? true}) true))]
        (is (str/includes? out "invoke the `knot` skill"))
        (is (str/includes? out "0.0.1"))
        (is (str/includes? out version/version))
        (is (str/includes? out "run `knot skill install` and commit"))
        (is (true? (:skill_stale data)))
        (is (= "0.0.1" (:skill_version data))))))

  (testing "a stale home copy: the fix names the home directory, no commit"
    (with-tmp tmp
      (write-stamped-skill-md! (fs/path tmp "home" ".claude" "skills" "knot") nil)
      (let [out  (cli/prime-cmd (prime-ctx tmp) {})
            data (:data (cheshire/parse-string (cli/prime-cmd (prime-ctx tmp) {:json? true}) true))]
        (is (str/includes? out "run `knot skill install ~/.claude/skills/knot`"))
        (is (not (str/includes? out "and commit")))
        (is (true? (:skill_stale data)))
        (is (contains? data :skill_version))
        (is (nil? (:skill_version data))))))

  (testing "a newer project copy is stale too"
    (with-tmp tmp
      (write-stamped-skill-md! (fs/path tmp ".claude" "skills" "knot") "999.0.0")
      (let [out (cli/prime-cmd (prime-ctx tmp) {})]
        (is (str/includes? out "from knot 999.0.0, newer than this CLI")))))

  (testing "a fresh install carries no notice"
    (with-tmp tmp
      (cli/skill-install-cmd (ctx tmp) {})
      (let [out  (cli/prime-cmd (prime-ctx tmp) {})
            data (:data (cheshire/parse-string (cli/prime-cmd (prime-ctx tmp) {:json? true}) true))]
        (is (not (str/includes? out "knot skill install")))
        (is (false? (:skill_stale data)))
        (is (= version/version (:skill_version data))))))

  (testing "no skill installed: not stale, no version"
    (with-tmp tmp
      (let [data (:data (cheshire/parse-string (cli/prime-cmd (prime-ctx tmp) {:json? true}) true))]
        (is (false? (:skill_stale data)))
        (is (nil? (:skill_version data)))))))

(defn- mk-owner!
  "Create a ticket and return its full id — documents need a real owner."
  [tmp title]
  (get-in (ticket/parse (slurp (cli/create-cmd (ctx tmp) {:title title})))
          [:frontmatter :id]))

(defn- doc-id
  "The document id recorded inside the file at `path`."
  [path]
  (get-in (ticket/parse (slurp path)) [:frontmatter :id]))

(defn- create-doc
  [tmp owner title type body]
  (cli/document-add-cmd (ctx tmp) {:ticket owner :title title :type type :text body}))

(def ^:private adversarial-doc-body
  "Everything the frontmatter envelope could mangle: a fence-looking line, a
   heading knot reserves on a ticket, and trailing whitespace."
  "line one\n\n---\n\n## Blockers\n\ntrailing  \n")

(deftest document-add-cmd-test
  (testing "add writes under docs/<owner-id>/ with the document's own id leading"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "A design note" "spec" "body")
            fm    (:frontmatter (ticket/parse (slurp p)))]
        (is (fs/exists? p))
        (is (str/includes? p (str (fs/path ".tickets" "docs" owner))))
        (is (str/ends-with? p (str (:id fm) "--a-design-note.md")))
        (is (= owner (:ticket fm)))
        (is (= "A design note" (:title fm)))
        (is (= "spec" (:type fm)))
        (is (= "2026-04-28T10:00:00Z" (:created fm)))
        (is (= "2026-04-28T10:00:00Z" (:updated fm))))))

  (testing "an omitted type falls back to :default-doc-type"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (cli/document-add-cmd (ctx tmp) {:ticket owner :title "T" :text "b"})]
        (is (= "other" (get-in (ticket/parse (slurp p)) [:frontmatter :type]))))))

  (testing "a partial owning-ticket id resolves to the full one"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (cli/document-add-cmd (ctx tmp) {:ticket (subs owner 0 9)
                                                   :title "T" :type "spec" :text "b"})]
        (is (= owner (get-in (ticket/parse (slurp p)) [:frontmatter :ticket]))))))

  (testing "an owning ticket that resolves to nothing is refused, not filed as an orphan"
    (with-tmp tmp
      (is (thrown? clojure.lang.ExceptionInfo
                   (cli/document-add-cmd (ctx tmp) {:ticket "kno-01nope" :title "T"
                                                    :type "spec" :text "b"})))
      (is (empty? (store/load-all-docs (droot tmp))))))

  (testing "a type outside the allow-list is refused before anything is written"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            e     (try (create-doc tmp owner "T" "wat" "b") nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :invalid-doc-type (:kind (ex-data e))))
        (is (= "wat" (:value (ex-data e))))
        (is (empty? (store/load-all-docs (droot tmp)))))))

  (testing "--json returns the document envelope instead of the path"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            d     (cheshire/parse-string
                   (cli/document-add-cmd (ctx tmp) {:ticket owner :title "T" :type "spec"
                                                    :text "b" :json? true})
                   true)]
        (is (true? (:ok d)))
        (is (= owner (get-in d [:data :ticket])))
        (is (= "spec" (get-in d [:data :type])))))))

(deftest document-body-input-layers-test
  (testing "a body arrives by argument, by stdin and by injected editor"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")]
        (doseq [opts [{:text adversarial-doc-body}
                      {:stdin-tty? false :stdin-reader-fn (constantly adversarial-doc-body)}
                      {:stdin-tty? true :editor-fn (constantly adversarial-doc-body)}]]
          (let [p (cli/document-add-cmd (ctx tmp)
                                        (merge {:ticket owner :title "T" :type "spec"} opts))]
            (is (= adversarial-doc-body (:body (ticket/parse (slurp p))))
                (str "body must survive verbatim via " (pr-str (keys opts)))))))))

  (testing "a document body may carry a heading a ticket body would refuse"
    ;; The reserved-heading rule guards ticket bodies, where `show` renders
    ;; those sections from the graph. A document is a whole file with no
    ;; derived sections, so its body is opaque.
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "T" "spec" "## Blockers\n\nprose\n")]
        (is (str/includes? (:body (ticket/parse (slurp p))) "## Blockers")))))

  (testing "a blank body is a valid empty document, not a cancellation"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "T" "spec" "")]
        (is (fs/exists? p))
        (is (= "" (:body (ticket/parse (slurp p)))))))))

(deftest document-replace-refuses-missing-target-test
  (testing "replace never upserts: a mistyped selector must not create a second document"
    (with-tmp tmp
      (let [e (try (cli/document-replace-cmd (ctx tmp) {:id "kno-dnope" :title "T"
                                                        :type "spec" :text "b"})
                   nil
                   (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :doc-not-found (:kind (ex-data e))))
        (is (empty? (store/load-all-docs (droot tmp)))))))

  (testing "replace is total: title and type are required, never merged from the stored doc"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "Old" "spec" "one")]
        (doseq [missing [{:type "spec"} {:title "New"}]]
          (let [e (try (cli/document-replace-cmd (ctx tmp)
                                                 (merge {:id (doc-id p) :text "two"} missing))
                       nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
            (is (= :invalid-argument (:kind (ex-data e))))))
        (is (= "one" (:body (ticket/parse (slurp p))))
            "a refused replace must leave the stored document alone"))))

  (testing "a type outside the allow-list is refused"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "Old" "spec" "one")
            e     (try (cli/document-replace-cmd (ctx tmp) {:id (doc-id p) :title "New"
                                                            :type "wat" :text "two"})
                       nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :invalid-doc-type (:kind (ex-data e))))
        (is (= "one" (:body (ticket/parse (slurp p)))))))))

(deftest document-replace-preserves-created-test
  (testing "replace is total over fields but preserves the creation stamp"
    (with-tmp tmp
      (let [owner   (mk-owner! tmp "Owner")
            p       (create-doc tmp owner "Old" "spec" "one")
            created (get-in (ticket/parse (slurp p)) [:frontmatter :created])
            _       (cli/document-replace-cmd (assoc (ctx tmp) :now "2026-05-01T00:00:00Z")
                                              {:id (doc-id p) :title "New"
                                               :type "plan" :text "two"})
            after   (:frontmatter (ticket/parse (slurp p)))]
        (is (= created (:created after)))
        (is (= "2026-05-01T00:00:00Z" (:updated after)))
        (is (= "New" (:title after)))
        (is (= "plan" (:type after)))
        (is (= "two" (:body (ticket/parse (slurp p))))))))

  (testing "a retitle does not rename the file and leaves no second document"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "Old" "spec" "one")]
        (cli/document-replace-cmd (ctx tmp) {:id (doc-id p) :title "Completely different"
                                             :type "spec" :text "one"})
        (is (fs/exists? p))
        (is (= 1 (count (store/load-docs-for (droot tmp) owner))))))))

(defn- doc-partial
  "A segment-wise partial of document id `did`: owner and tail both truncated
   (`kp-01m2s4ec-d7f` for `kp-01m2s4ecygyc-d7f3k`)."
  [did]
  (let [[p owner tail] (str/split did #"-")]
    (str p "-" (subs owner 0 (max 1 (- (count owner) 3)))
         "-" (subs tail 0 (min (count tail) 3)))))

(deftest document-selector-test
  (testing "a document resolves by a unique id prefix, and by owner-plus-title"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "Design" "spec" "one")
            did   (doc-id p)]
        (is (= did (get-in (cheshire/parse-string
                            (cli/document-show-cmd (ctx tmp) {:id (doc-partial did) :json? true})
                            true)
                           [:data :id])))
        (is (= did (get-in (cheshire/parse-string
                            (cli/document-show-cmd (ctx tmp) {:id "Design" :ticket owner
                                                              :json? true})
                            true)
                           [:data :id]))))))

  (testing "an ambiguous selector is refused with its candidates named"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            a     (create-doc tmp owner "Design" "spec" "one")
            b     (create-doc tmp owner "Design" "plan" "two")
            e     (try (cli/document-show-cmd (ctx tmp) {:id "Design" :ticket owner}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :ambiguous-doc (:kind (ex-data e))))
        (is (= (sort [(doc-id a) (doc-id b)]) (sort (:candidates (ex-data e)))))))))

(deftest document-show-cmd-test
  (testing "text mode renders the document file, body included"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "T" "spec" adversarial-doc-body)
            out   (cli/document-show-cmd (ctx tmp) {:id (doc-id p)})]
        (is (= (slurp p) out)))))

  (testing "--json carries the body alongside the metadata"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "T" "spec" "the body")
            d     (cheshire/parse-string
                   (cli/document-show-cmd (ctx tmp) {:id (doc-id p) :json? true}) true)]
        (is (= "the body" (get-in d [:data :body])))
        (is (= owner (get-in d [:data :ticket])))))))

(deftest document-delete-cmd-test
  (testing "delete removes exactly one and leaves siblings byte-identical"
    (with-tmp tmp
      (let [owner   (mk-owner! tmp "Owner")
            a       (create-doc tmp owner "A" "spec" "a")
            b       (create-doc tmp owner "B" "spec" "b")
            a-bytes (slurp a)]
        (cli/document-delete-cmd (ctx tmp) {:id (doc-id b)})
        (is (not (fs/exists? b)))
        (is (fs/exists? a))
        (is (= a-bytes (slurp a))))))

  (testing "a selector matching nothing is refused and removes nothing"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            a     (create-doc tmp owner "A" "spec" "a")
            e     (try (cli/document-delete-cmd (ctx tmp) {:id "kno-dnope"}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :doc-not-found (:kind (ex-data e))))
        (is (fs/exists? a)))))

  (testing "--json reports the removed id and path"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            a     (create-doc tmp owner "A" "spec" "a")
            did   (doc-id a)
            d     (cheshire/parse-string
                   (cli/document-delete-cmd (ctx tmp) {:id did :json? true}) true)]
        (is (= did (get-in d [:data :deleted :id])))
        (is (str/ends-with? (get-in d [:data :deleted :path]) ".md"))
        (is (not (fs/exists? a)))))))

(deftest document-list-cmd-test
  (testing "list gives one owner's documents in filename order"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            other (mk-owner! tmp "Other")
            _     (create-doc tmp owner "Bravo" "spec" "b")
            _     (create-doc tmp owner "Alpha" "plan" "a")
            _     (create-doc tmp other "Gamma" "spec" "g")
            d     (cheshire/parse-string
                   (cli/document-list-cmd (ctx tmp) {:ticket owner :json? true}) true)
            docs  (get-in d [:data :documents])
            ids   (mapv :id docs)]
        (is (= owner (get-in d [:data :ticket])))
        (is (= #{"Bravo" "Alpha"} (set (map :title docs))))
        (is (= (vec (sort ids)) ids)
            "ordered by id, which is what the filename leads with")
        (is (not-any? #{"Gamma"} (map :title docs))))))

  (testing "a ticket with no documents lists an empty array, not an error"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            d     (cheshire/parse-string
                   (cli/document-list-cmd (ctx tmp) {:ticket owner :json? true}) true)]
        (is (= [] (get-in d [:data :documents])))))))

(deftest delete-refuses-while-documents-exist-test
  (testing "a bare delete refuses and enumerates the owned documents"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "A" "spec" "a")
            e     (try (cli/delete-cmd (ctx tmp) {:id owner}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))
            data  (ex-data e)]
        (is (= :has-incoming-refs (:kind data)))
        (is (= [(doc-id p)] (:documents data)))
        (is (fs/exists? p) "nothing is removed by a refused delete")
        (is (some? (store/ticket-file tmp ".tickets" owner))))))

  (testing "the refusal message names the documents, and its verb agrees"
    ;; Nothing pinned this sentence before, which is how `1 X prevent` shipped.
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            msg   (fn [] (try (cli/delete-cmd (ctx tmp) {:id owner}) nil
                              (catch clojure.lang.ExceptionInfo ex (.getMessage ex))))]
        (create-doc tmp owner "A" "spec" "a")
        (is (= (str "1 attached document prevents deletion of " owner) (msg))
            "a single singular subject takes a singular verb")
        (create-doc tmp owner "B" "spec" "b")
        (is (= (str "2 attached documents prevent deletion of " owner) (msg))))))

  (testing "referrers and documents combine into one compound subject"
    (with-tmp tmp
      (let [owner    (mk-owner! tmp "Owner")
            referrer (mk-owner! tmp "Referrer")]
        (create-doc tmp owner "A" "spec" "a")
        (cli/dep-cmd (ctx tmp) {:from referrer :to owner})
        (let [e (try (cli/delete-cmd (ctx tmp) {:id owner}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= (str "1 incoming reference and 1 attached document prevent deletion of " owner)
                 (.getMessage e))
              "two clauses are a compound subject and take the plural whatever the counts")))))

  (testing "a ticket owning no documents still deletes cleanly"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            r     (cli/delete-cmd (ctx tmp) {:id owner})]
        (is (nil? (store/ticket-file tmp ".tickets" owner)))
        (is (= [] (:documents r)))))))

(deftest cascade-removes-documents-after-the-ticket-test
  (testing "an interrupted cascade leaves reportable orphans, never documents under a live ticket"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            _     (create-doc tmp owner "A" "spec" "a")
            calls (atom 0)]
        (try
          (with-redefs [store/delete-doc!
                        (fn [& _args]
                          (swap! calls inc)
                          (throw (ex-info "simulated document removal failure"
                                          {:kind ::simulated})))]
            (cli/delete-cmd (ctx tmp) {:id owner :cascade? true})
            (is false "delete-cmd should re-throw on document removal failure"))
          (catch clojure.lang.ExceptionInfo e
            (is (= ::simulated (:kind (ex-data e))))))
        (is (nil? (store/ticket-file tmp ".tickets" owner))
            "the ticket is already gone — documents are removed last")
        (is (= 1 @calls)
            "the document-removal path was entered exactly once, so ::simulated came from there")
        (is (seq (store/load-all-docs (droot tmp)))
            "the documents survive the interrupted cascade")
        ;; AC-20's second half. Reportability is the whole justification in
        ;; ADR 0022 — documents-last is acceptable BECAUSE the intermediate
        ;; state is reportable — so assert the thing the ADR rests on.
        (let [scanned (check/scan tmp ".tickets" (droot tmp))
              issues  (:issues (check/run (assoc scanned :config (config/defaults))))]
          (is (some #(= :doc_unknown_ticket (:code %)) issues)
              "the orphaned documents are reported under the orphan code")))))

  (testing "a successful cascade removes the ticket and then its documents"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            a     (create-doc tmp owner "A" "spec" "a")
            b     (create-doc tmp owner "B" "spec" "b")
            ids   (sort [(doc-id a) (doc-id b)])
            r     (cli/delete-cmd (ctx tmp) {:id owner :cascade? true})]
        (is (nil? (store/ticket-file tmp ".tickets" owner)))
        (is (not (fs/exists? a)))
        (is (not (fs/exists? b)))
        (is (= ids (sort (:documents r))))
        (is (empty? (store/load-all-docs (droot tmp)))))))

  (testing "--json reports the removed documents"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            _     (create-doc tmp owner "A" "spec" "a")
            d     (cheshire/parse-string
                   (cli/delete-cmd (ctx tmp) {:id owner :cascade? true :json? true}) true)]
        (is (= 1 (count (get-in d [:data :documents]))))
        (is (= owner (get-in d [:data :deleted :id])))))))

(deftest document-delete-refuses-an-ambiguous-selector-test
  ;; AC-9c's second half. The no-match branch was covered; this is the one
  ;; where picking a first match would silently delete the wrong file.
  (testing "rm refuses an ambiguous selector and removes nothing"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            a     (create-doc tmp owner "Design" "spec" "a")
            b     (create-doc tmp owner "Design" "plan" "b")
            e     (try (cli/document-delete-cmd (ctx tmp) {:id "Design" :ticket owner}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= :ambiguous-doc (:kind (ex-data e))))
        (is (= (sort [(doc-id a) (doc-id b)]) (sort (:candidates (ex-data e)))))
        (is (fs/exists? a) "both documents must survive a refused delete")
        (is (fs/exists? b))
        (is (= 2 (count (store/load-docs-for (droot tmp) owner))))))))

(deftest retitled-document-slug-is-not-a-check-issue-test
  ;; AC-9a / R16. A retitle leaves the filename alone, so the slug stops
  ;; matching the title by design. This pins that `check` stays silent about
  ;; it — today that holds because no slug validator exists, which is
  ;; protection by absence; this test turns it into protection by assertion,
  ;; so adding one later fails here rather than in a user's project.
  (testing "a slug that no longer matches its title draws no issue"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            p     (create-doc tmp owner "Original title" "spec" "body")]
        (cli/document-replace-cmd (ctx tmp) {:id (doc-id p)
                                             :title "Completely unrelated now"
                                             :type "spec" :text "body"})
        (is (str/includes? p "original-title")
            "the filename still carries the ORIGINAL slug")
        (is (= "Completely unrelated now"
               (get-in (ticket/parse (slurp p)) [:frontmatter :title])))
        (let [scanned (check/scan tmp ".tickets" (droot tmp))
              issues  (:issues (check/run (assoc scanned :config (config/defaults))))]
          (is (empty? issues)
              (str "check must stay silent about a stale slug, got " (pr-str issues))))))))

(deftest document-replace-on-a-misplaced-document-test
  ;; R10: the ticket field is authoritative, the directory is a locator.
  ;; Recomputing the write path from the field made `put` fail doc_not_found
  ;; on a document that plainly exists.
  (testing "a document filed under the wrong owner can still be replaced"
    (with-tmp tmp
      (let [a     (mk-owner! tmp "Alpha")
            b     (mk-owner! tmp "Bravo")
            p     (create-doc tmp a "Design" "spec" "one")
            did   (doc-id p)
            ;; Move the file under Bravo while its frontmatter still names Alpha.
            moved (str (fs/path (store/owner-dir (droot tmp) b) (fs/file-name p)))]
        (fs/create-dirs (store/owner-dir (droot tmp) b))
        (fs/move p moved)
        (is (= moved (cli/document-replace-cmd (ctx tmp) {:id did :title "Design v2"
                                                          :type "plan" :text "two"}))
            "the replace writes the file that exists, not one recomputed from the field")
        (is (= "two" (:body (ticket/parse (slurp moved)))))
        (is (= 1 (count (store/load-all-docs (droot tmp))))
            "no second file is created under the named owner")
        (let [scanned (check/scan tmp ".tickets" (droot tmp))
              codes   (mapv :code (:issues (check/run (assoc scanned :config (config/defaults)))))]
          (is (= [:doc_directory_mismatch] codes)
              "the replace does not quietly relocate the file, so check still reports it"))))))

(deftest info-counts-documents-test
  ;; `info.counts` is the only surface that answers "does this project use
  ;; documents at all". `show` is per-ticket and `check --scanned.docs` is a
  ;; health-run byproduct.
  (testing "doc_count reports the document corpus, and is 0 when there is none"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [d (:data (cheshire/parse-string (cli/info-cmd (ctx tmp) {:json? true}) true))]
        (is (= 0 (get-in d [:counts :doc_count]))
            "the key is always present, not omitted on an empty corpus"))))

  (testing "documents across several owners are counted"
    (with-tmp tmp
      (let [a (mk-owner! tmp "Alpha")
            b (mk-owner! tmp "Bravo")]
        (create-doc tmp a "One" "spec" "1")
        (create-doc tmp a "Two" "plan" "2")
        (create-doc tmp b "Three" "spec" "3")
        (let [{:keys [counts]} (:data (cheshire/parse-string
                                       (cli/info-cmd (ctx tmp) {:json? true}) true))]
          (is (= 3 (:doc_count counts)))
          (is (= 2 (:live_count counts)) "the two owning tickets")
          (is (= 2 (:total_count counts))
              "total_count stays live + archive — documents are a separate corpus")))))

  (testing "counts stay a raw listing: a misplaced document lands in live_count"
    ;; `counts` does not parse or classify — the docstring on count-md-files
    ;; says so and the JSON protocol repeats it. A document sitting in the
    ;; ticket directory is therefore counted as a file there and not as a
    ;; document, and `knot check` is what diagnoses it. Pinned so nobody
    ;; "fixes" counts into a second, slower classifier.
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-d01bbb--misplaced.md"))
            "---\nid: kno-d01bbb\nticket: kno-01aaa\ntitle: T\ntype: spec\n---\n\nbody\n")
      (let [{:keys [counts]} (:data (cheshire/parse-string
                                     (cli/info-cmd (ctx tmp) {:json? true}) true))]
        (is (= 1 (:live_count counts)))
        (is (= 0 (:doc_count counts))))))

  (testing "info exposes :required-docs, so the gate is discoverable before it refuses"
    ;; An agent that cannot see the requirement finds out by being refused.
    (with-tmp tmp
      (let [c (assoc (ctx tmp) :required-docs {"in_progress" ["spec"]})
            d (:data (cheshire/parse-string (cli/info-cmd c {:json? true}) true))]
        (is (= {:in_progress ["spec"]} (get-in d [:allowed_values :required_docs]))
            "keyed by target status, listing the types that status demands"))
      (is (str/includes? (cli/info-cmd (assoc (ctx tmp)
                                              :required-docs {"in_progress" ["spec"]})
                                       {})
                         "Required docs: in_progress: spec"))))

  (testing "the text surface carries it too"
    (with-tmp tmp
      (let [a (mk-owner! tmp "Alpha")]
        (create-doc tmp a "One" "spec" "1")
        (is (str/includes? (cli/info-cmd (ctx tmp) {}) "Doc count: 1"))))))

(deftest show-and-list-honour-the-authoritative-ticket-field-test
  ;; R10: the `ticket` field is authoritative, the directory is a locator.
  ;; A document filed under Alpha while its frontmatter names Bravo is not
  ;; Alpha's to list — listing it there would make `show` assert an ownership
  ;; the document itself denies. It appears under neither, and `check` is
  ;; what reports the misfiling.
  (testing "a document whose field names another ticket is not listed under its directory"
    (with-tmp tmp
      (let [a   (mk-owner! tmp "Alpha")
            b   (mk-owner! tmp "Bravo")
            p   (create-doc tmp a "Design" "spec" "body")
            ;; Repoint the field at Bravo, leaving the file under Alpha.
            doc (ticket/parse (slurp p))]
        (spit p (ticket/render (assoc-in doc [:frontmatter :ticket] b)))
        (let [shown (get-in (cheshire/parse-string
                             (cli/show-cmd (ctx tmp) {:id a :json? true}) true)
                            [:data :documents])
              listed (get-in (cheshire/parse-string
                              (cli/document-list-cmd (ctx tmp) {:ticket a :json? true}) true)
                             [:data :documents])]
          (is (= [] shown) "show must not claim it for the directory's ticket")
          (is (= [] listed) "nor must ls"))
        (is (not (str/includes? (cli/show-cmd (ctx tmp) {:id a}) "## Documents"))
            "and the text mode agrees — both modes name the same documents")
        (let [scanned (check/scan tmp ".tickets" (droot tmp))
              codes   (mapv :code (:issues (check/run (assoc scanned :config (config/defaults)))))]
          (is (= [:doc_directory_mismatch] codes)
              "the misfiling is reported, so it is not silently lost")))))

  (testing "a correctly filed document is still listed"
    (with-tmp tmp
      (let [a (mk-owner! tmp "Alpha")]
        (create-doc tmp a "Design" "spec" "body")
        (is (= ["Design"]
               (mapv :title (get-in (cheshire/parse-string
                                     (cli/show-cmd (ctx tmp) {:id a :json? true}) true)
                                    [:data :documents])))
            "the filter must not be a no-op that happens to pass")))))

(defn- ctx+required-docs
  "A sandbox ctx whose config requires `types` before a transition to
   `target`."
  [tmp target types]
  (assoc (ctx tmp) :required-docs {target types}))

(deftest required-docs-gate-test
  ;; Reason the allow-list exists: a type means nothing until something
  ;; refuses to proceed without it. This gates a start the way acceptance
  ;; gates a close.
  (testing "start is refused while a required type is missing"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec" "plan"])
            e     (try (cli/start-cmd c {:id owner}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))
            data  (ex-data e)]
        (is (= true (:missing-required-docs data)))
        (is (= ["plan" "spec"] (sort (:missing-doc-types data))))
        (is (= "open" (get-in (store/load-one tmp ".tickets" owner)
                              [:frontmatter :status]))
            "a refused start must not have moved the ticket"))))

  (testing "attaching the required types opens the gate"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (create-doc tmp owner "Design" "spec" "body")
        (is (some? (cli/start-cmd c {:id owner})))
        (is (= "in_progress" (get-in (store/load-one tmp ".tickets" owner)
                                     [:frontmatter :status]))))))

  (testing "only the missing types are named, not every required one"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec" "plan"])]
        (create-doc tmp owner "Design" "spec" "body")
        (let [e (try (cli/start-cmd c {:id owner}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= ["plan"] (:missing-doc-types (ex-data e))))))))

  (testing "--force overrides, and needs no summary on a start"
    ;; Matches gate-open-children!: a start is provisional (ADR 0003), so
    ;; unlike a close it does not demand a recorded reason.
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (is (some? (cli/start-cmd c {:id owner :force? true})))
        (is (= "in_progress" (get-in (store/load-one tmp ".tickets" owner)
                                     [:frontmatter :status]))))))

  (testing "a ticket already in the target status is not re-gated"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (cli/start-cmd c {:id owner :force? true})
        (is (some? (cli/status-cmd c {:id owner :status "in_progress"}))
            "re-entering the same status must not fire the gate"))))

  (testing "a transition to an ungated status is unaffected"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (is (some? (cli/close-cmd c {:id owner :summary "done"}))
            "no requirement is configured for the terminal status"))))

  (testing "no :required-docs means no gate anywhere"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")]
        (is (some? (cli/start-cmd (ctx tmp) {:id owner})))))))

(deftest required-docs-gate-covers-every-transition-path-test
  ;; `start`, `status` and `update --status` all reach the same transition.
  ;; A gate wired into some of them is not a gate: the ungated path is a
  ;; documented bypass.
  (testing "update --status is gated exactly as start is"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])
            e     (try (cli/update-cmd c {:id owner :status "in_progress"}) nil
                       (catch clojure.lang.ExceptionInfo ex ex))]
        (is (= true (:missing-required-docs (ex-data e)))
            "update --status must fire the same gate `start` does")
        (is (= ["spec"] (:missing-doc-types (ex-data e))))
        (is (= "open" (get-in (store/load-one tmp ".tickets" owner)
                              [:frontmatter :status]))
            "and must not have moved the ticket"))))

  (testing "update --status --force overrides, as start --force does"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (is (some? (cli/update-cmd c {:id owner :status "in_progress" :force? true})))
        (is (= "in_progress" (get-in (store/load-one tmp ".tickets" owner)
                                     [:frontmatter :status]))))))

  (testing "an update that does not touch status is never gated"
    (with-tmp tmp
      (let [owner (mk-owner! tmp "Owner")
            c     (ctx+required-docs tmp "in_progress" ["spec"])]
        (is (some? (cli/update-cmd c {:id owner :title "Renamed"}))
            "a title change must not be blocked by a transition gate"))))

  (testing "all three commands agree once the document is attached"
    (with-tmp tmp
      (doseq [cmd [:start :status :update]]
        (let [owner (mk-owner! tmp (str "Owner " (name cmd)))
              c     (ctx+required-docs tmp "in_progress" ["spec"])]
          (create-doc tmp owner "Design" "spec" "body")
          (is (some? (case cmd
                       :start  (cli/start-cmd c {:id owner})
                       :status (cli/status-cmd c {:id owner :status "in_progress"})
                       :update (cli/update-cmd c {:id owner :status "in_progress"})))
              (str (name cmd) " should proceed once the requirement is met")))))))

(deftest required-docs-gate-honours-ownership-test
  ;; The gate must read ownership the way every other surface does: the
  ;; document's own `ticket` field, never the directory it sits in.
  ;; Otherwise a ticket satisfies its gate with a document that belongs to
  ;; someone else.
  (testing "a document filed under B but owned by A does not open B's gate"
    (with-tmp tmp
      (let [a (mk-owner! tmp "Alpha")
            b (mk-owner! tmp "Bravo")
            c (ctx+required-docs tmp "in_progress" ["spec"])]
        ;; Plant A's document inside B's directory.
        (let [dir (store/owner-dir (store/docs-root tmp ".tickets" nil) b)]
          (fs/create-dirs dir)
          (spit (str (fs/path dir "kno-dmis--p.md"))
                (str "---\nid: kno-dmis\nticket: " a
                     "\ntitle: T\ntype: spec\ncreated: x\nupdated: y\n---\n\nbody\n")))
        (let [e (try (cli/start-cmd c {:id b}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= true (:missing-required-docs (ex-data e)))
              "B must not pass its gate on a document whose ticket field names A"))
        (let [e (try (cli/start-cmd c {:id a}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= true (:missing-required-docs (ex-data e)))
              "and A must not pass either — the document is not in A's directory")))))

  (testing "update --status honours ownership identically"
    (with-tmp tmp
      (let [a (mk-owner! tmp "Alpha")
            b (mk-owner! tmp "Bravo")
            c (ctx+required-docs tmp "in_progress" ["spec"])]
        (let [dir (store/owner-dir (store/docs-root tmp ".tickets" nil) b)]
          (fs/create-dirs dir)
          (spit (str (fs/path dir "kno-dmis--p.md"))
                (str "---\nid: kno-dmis\nticket: " a
                     "\ntitle: T\ntype: spec\ncreated: x\nupdated: y\n---\n\nbody\n")))
        (let [e (try (cli/update-cmd c {:id b :status "in_progress"}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (= true (:missing-required-docs (ex-data e)))))))))

(deftest body-open-fence-guard-test
  (testing "update --body refuses a body that leaves a fence open, before any write"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})
            id      (id-of-created created "t")
            before  (slurp created)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"--body opens a code fence at \"```sh\""
             (cli/update-cmd (ctx tmp)
                             {:id id :body "## Description\n\n```sh\necho\n\n## Notes\n\nx\n"})))
        (is (= before (slurp created)) "refused before any write")))))

(deftest summary-section-fragment-guard-test
  (doseq [[what summary re] [["a ## line" "done\n## Stray" #"--summary contains the heading \"## Stray\""]
                             ["a # line" "later\n# H1" #"--summary contains the heading \"# H1\""]
                             ["an open fence" "done\n```\nopen" #"--summary opens a code fence at \"```\""]]
          [cmd run] [["close" #(cli/close-cmd %1 {:id %2 :summary %3})]
                     ["status <terminal>" #(cli/status-cmd %1 {:id %2 :status "closed" :summary %3})]
                     ["update --status <terminal>" #(cli/update-cmd %1 {:id %2 :status "closed" :summary %3})]
                     ["defer" #(cli/defer-cmd %1 {:ids [%2] :summary %3})]]]
    (testing (str cmd " refuses a --summary carrying " what ", before any write")
      (with-tmp tmp
        (let [created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})
              id      (id-of-created created "t")
              before  (slurp created)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo re (run (ctx tmp) id summary)))
          (is (= before (slurp created)) "refused before any write"))))))

(defn- open-fence-ticket!
  "Create a ticket, then leave its body ending inside an open fence, as a
   hand edit or `knot edit` can. Returns `[path id]`."
  [tmp]
  (let [created (cli/create-cmd (ctx tmp) {:title "T" :description "Old."})]
    (spit created (str (slurp created) "\n```sh\necho open\n"))
    [created (id-of-created created "t")]))

(deftest stored-open-fence-guard-test
  (doseq [[cmd run] [["update --description" #(cli/update-cmd %1 {:id %2 :description "New."})]
                     ["update --description \"\"" #(cli/update-cmd %1 {:id %2 :description ""})]
                     ["update --design" #(cli/update-cmd %1 {:id %2 :design "D."})]
                     ["add-note" #(cli/add-note-cmd %1 {:id %2 :text "a note"})]
                     ["close --summary" #(cli/close-cmd %1 {:id %2 :summary "done"})]
                     ["update --status <terminal> --summary"
                      #(cli/update-cmd %1 {:id %2 :status "closed" :summary "done"})]
                     ["defer --summary" #(cli/defer-cmd %1 {:ids [%2] :summary "later"})]]]
    (testing (str cmd " refuses a stored body left inside an open fence, before any write")
      (with-tmp tmp
        (let [[path id] (open-fence-ticket! tmp)
              before    (slurp path)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"the ticket body opens a code fence at \"```sh\""
                                (run (ctx tmp) id)))
          (is (= before (slurp path)) "refused before any write")))))

  (doseq [[cmd run] [["close --summary" #(cli/close-cmd %1 {:id %2 :summary "done"})]
                     ["status --summary" #(cli/status-cmd %1 {:id %2 :status "closed" :summary "done"})]
                     ["defer --summary" #(cli/defer-cmd %1 {:ids [%2] :summary "later"})]
                     ["update --status <terminal> --summary"
                      #(cli/update-cmd %1 {:id %2 :status "closed" :summary "done"})]
                     ["add-note" #(cli/add-note-cmd %1 {:id %2 :text "a note"})]]]
    (testing (str cmd " names the remedy for a stored open fence")
      (with-tmp tmp
        (let [[_ id] (open-fence-ticket! tmp)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"Close a stored fence with `knot update --body` or `knot edit`\."
                                (run (ctx tmp) id)))))))

  (testing "a transition without --summary still succeeds on an open fence"
    (with-tmp tmp
      (let [[_ id] (open-fence-ticket! tmp)]
        (cli/close-cmd (ctx tmp) {:id id})
        (is (= "closed" (get-in (store/load-one tmp ".tickets" id) [:frontmatter :status]))))))

  (testing "update --body still closes the fence"
    (with-tmp tmp
      (let [[_ id] (open-fence-ticket! tmp)]
        (cli/update-cmd (ctx tmp) {:id id :body "## Description\n\n```sh\necho open\n```\n"})
        (is (nil? (ticket/open-fence (:body (store/load-one tmp ".tickets" id)))))
        (cli/add-note-cmd (ctx tmp) {:id id :text "after the fix"})
        (is (str/includes? (:body (store/load-one tmp ".tickets" id)) "after the fix")))))

  (testing "update --body with a terminal --status and --summary closes the fence in one write"
    (with-tmp tmp
      (let [[_ id] (open-fence-ticket! tmp)]
        (cli/update-cmd (ctx tmp) {:id id :body "## Description\n\nfixed\n"
                                   :status "closed" :summary "done"})
        (let [loaded (store/load-one tmp ".tickets" id)]
          (is (= "closed" (get-in loaded [:frontmatter :status])))
          (is (str/includes? (:body loaded) "done"))))))

  (testing "a non-terminal --status with a heading --summary still names the terminal rule"
    (with-tmp tmp
      (let [created (cli/create-cmd (ctx tmp) {:title "T"})
            id      (id-of-created created "t")]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only valid on transitions to a terminal status"
                              (cli/update-cmd (ctx tmp) {:id id :status "in_progress" :summary "x\n## Y"}))))))

  (testing "defer over several ids refuses them all when a later one holds an open fence"
    (with-tmp tmp
      (let [first-path (cli/create-cmd (ctx tmp) {:title "A"})
            first-id   (id-of-created first-path "a")
            [path id]  (open-fence-ticket! tmp)
            before     [(slurp first-path) (slurp path)]]
        (is (thrown? clojure.lang.ExceptionInfo
                     (cli/defer-cmd (ctx tmp) {:ids [first-id id] :summary "later"})))
        (is (= before [(slurp first-path) (slurp path)])))))

  (testing "blank add-note content stays a no-op on an open fence"
    (with-tmp tmp
      (let [[path id] (open-fence-ticket! tmp)
            before    (slurp path)]
        (is (nil? (cli/add-note-cmd (ctx tmp) {:id id :text "   "})))
        (is (= before (slurp path)))))))
