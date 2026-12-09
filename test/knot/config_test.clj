(ns knot.config-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.config :as config]
            [knot.store :as store]
            [knot.test-support :refer [with-tmp]]))

(defn- mkdir-p! [path]
  (fs/create-dirs path))

(deftest defaults-test
  (testing "default config carries the v0 schema defaults"
    (let [d (config/defaults)]
      (is (= ".tickets" (:tickets-dir d)))
      (is (= "task" (:default-type d)))
      (is (= 2 (:default-priority d)))
      (is (= ["open" "in_progress" "deferred" "closed"] (:statuses d)))
      (is (= #{"closed"} (:terminal-statuses d)))
      (is (= "in_progress" (:active-status d)))
      (is (= ["bug" "feature" "task" "epic" "chore"] (:types d)))
      (is (= ["afk" "hitl"] (:modes d)))
      (is (= "hitl" (:default-mode d)))
      (is (= "afk" (:afk-mode d))
          ":afk-mode names which entry in :modes denotes the autonomous-agent role"))))

(deftest find-project-root-test
  (testing "walks up to find the dir containing .tickets/"
    (let [tmp (str (fs/create-temp-dir))
          root (str (fs/path tmp "proj"))
          deep (str (fs/path root "a" "b" "c"))]
      (try
        (mkdir-p! deep)
        (mkdir-p! (fs/path root ".tickets"))
        (is (= (str (fs/canonicalize root))
               (str (fs/canonicalize (config/find-project-root deep)))))
        (finally
          (fs/delete-tree tmp)))))

  (testing "returns nil when no marker is found anywhere up the tree"
    (let [tmp (str (fs/create-temp-dir))
          deep (str (fs/path tmp "x" "y"))]
      (try
        (mkdir-p! deep)
        ;; ancestors of /tmp may have markers we don't control; canonicalize
        ;; to the temp tree only by looking up to tmp
        (is (= nil (config/find-project-root-within deep tmp)))
        (finally
          (fs/delete-tree tmp))))))

(deftest load-config-test
  (testing "missing .knot.edn returns the defaults"
    (with-tmp tmp
      (mkdir-p! (fs/path tmp ".tickets"))
      (is (= (config/defaults) (config/load-config tmp)))))

  (testing "fully-specified .knot.edn replaces defaults across all keys"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:tickets-dir       "tasks"
                     :prefix            "abc"
                     :default-assignee  "alice"
                     :default-type      "feature"
                     :default-priority  0
                     :statuses          ["open" "review" "done"]
                     :terminal-statuses #{"done"}
                     :active-status     "review"
                     :types             ["feature" "chore"]
                     :modes             ["afk" "hitl"]
                     :default-mode      "afk"}))
      (let [c (config/load-config tmp)]
        (is (= "tasks" (:tickets-dir c)))
        (is (= "abc" (:prefix c)))
        (is (= "alice" (:default-assignee c)))
        (is (= "feature" (:default-type c)))
        (is (= 0 (:default-priority c)))
        (is (= ["open" "review" "done"] (:statuses c)))
        (is (= #{"done"} (:terminal-statuses c)))
        (is (= "review" (:active-status c)))
        (is (= ["feature" "chore"] (:types c)))
        (is (= ["afk" "hitl"] (:modes c)))
        (is (= "afk" (:default-mode c))))))

  (testing "partial .knot.edn merges with defaults — absent keys keep default values"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:default-type "feature"
                     :default-priority 0}))
      (let [c (config/load-config tmp)]
        (is (= "feature" (:default-type c)))
        (is (= 0 (:default-priority c)))
        (is (= ".tickets" (:tickets-dir c)) "absent key kept default")
        (is (= ["open" "in_progress" "deferred" "closed"] (:statuses c)) "absent key kept default")
        (is (= ["afk" "hitl"] (:modes c)) "absent key kept default"))))

  (testing ":default-assignee nil round-trips through load-config"
    ;; Nil is explicit opt-out: user is saying "no default assignee, even
    ;; if git config user.name is set." load-config must preserve the key
    ;; (with nil value) so callers can distinguish "absent" from "set to nil".
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:default-assignee nil}))
      (let [c (config/load-config tmp)]
        (is (contains? c :default-assignee))
        (is (nil? (:default-assignee c))))))

  (testing "unknown keys are dropped with a stderr warning, known keys still applied"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:default-type "feature"
                     :nonsense     "ignored"
                     :another-bad  42}))
      (let [err (java.io.StringWriter.)
            c   (binding [*err* err]
                  (config/load-config tmp))]
        (is (= "feature" (:default-type c)))
        (is (not (contains? c :nonsense)))
        (is (not (contains? c :another-bad)))
        (is (str/includes? (str err) "nonsense") "stderr should mention the unknown key")
        (is (str/includes? (str err) "another-bad") "stderr should mention the other unknown key")))))

(defn- write-config! [dir m]
  (spit (str (fs/path dir ".knot.edn")) (pr-str m)))

(defn- load-throws
  "Run `load-config` against `dir` and return the thrown ex-message, or
   nil if no exception. Suppresses stderr so test output stays clean."
  [dir]
  (try
    (binding [*err* (java.io.StringWriter.)]
      (config/load-config dir))
    nil
    (catch Exception e (.getMessage e))))

(deftest load-config-validation-test
  (testing ":default-priority must be an integer in 0..4"
    (with-tmp tmp
      (write-config! tmp {:default-priority "high"})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "default-priority"))))
    (with-tmp tmp
      (write-config! tmp {:default-priority 9})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "default-priority")))))

  (testing ":tickets-dir must be a non-blank string"
    (with-tmp tmp
      (write-config! tmp {:tickets-dir 42})
      (is (str/includes? (load-throws tmp) "tickets-dir")))
    (with-tmp tmp
      (write-config! tmp {:tickets-dir ""})
      (is (str/includes? (load-throws tmp) "tickets-dir"))))

  (testing ":statuses must be a non-empty list of strings"
    (with-tmp tmp
      (write-config! tmp {:statuses []})
      (is (str/includes? (load-throws tmp) "statuses")))
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" 7]})
      (is (str/includes? (load-throws tmp) "statuses"))))

  (testing ":terminal-statuses must be a subset of :statuses"
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" "done"]
                          :terminal-statuses #{"closed"}})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "terminal-statuses")))))

  (testing ":default-type must be one of :types"
    (with-tmp tmp
      (write-config! tmp {:types ["bug" "task"]
                          :default-type "feature"})
      (is (str/includes? (load-throws tmp) "default-type"))))

  (testing ":default-mode must be one of :modes"
    (with-tmp tmp
      (write-config! tmp {:modes ["afk" "hitl"]
                          :default-mode "auto"})
      (is (str/includes? (load-throws tmp) "default-mode"))))

  (testing ":afk-mode must be one of :modes when supplied"
    (with-tmp tmp
      (write-config! tmp {:modes ["afk" "hitl"]
                          :afk-mode "robot"})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "afk-mode")
            "error message names the offending key")
        (is (str/includes? msg "robot")
            "error message names the rejected value"))))

  (testing ":afk-mode nil is allowed (opt out of the agent preamble)"
    (with-tmp tmp
      (write-config! tmp {:modes ["afk" "hitl"]
                          :afk-mode nil})
      (is (nil? (load-throws tmp))
          "nil :afk-mode disables the agent preamble; should not throw")))

  (testing ":afk-mode user override wins on merge and round-trips through load-config"
    (with-tmp tmp
      (write-config! tmp {:modes ["robot" "human"]
                          :default-mode "human"
                          :afk-mode "robot"})
      (let [c (config/load-config tmp)]
        (is (= "robot" (:afk-mode c))
            "user override of :afk-mode reaches the merged map")
        (is (contains? c :afk-mode)
            ":afk-mode is a known key — not dropped during select-keys"))))

  (testing ":skill-dir is a known key and survives the merge"
    (with-tmp tmp
      (write-config! tmp {:skill-dir "~/.claude/skills/knot"})
      (let [err (java.io.StringWriter.)
            c   (binding [*err* err] (config/load-config tmp))]
        (is (= "~/.claude/skills/knot" (:skill-dir c)))
        (is (not (str/includes? (str err) "skill-dir"))
            ":skill-dir must not be warned about as an unknown key"))))

  (testing ":skill-dir must be a non-blank string when set"
    (with-tmp tmp
      (write-config! tmp {:skill-dir ""})
      (is (str/includes? (load-throws tmp) "skill-dir"))))

  (testing ":prefix must be a non-empty [a-z0-9]+ string"
    (with-tmp tmp
      (write-config! tmp {:prefix "BAD!"})
      (is (str/includes? (load-throws tmp) "prefix"))))

  (testing ":active-status must be a member of :statuses"
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" "active" "closed"]
                          :terminal-statuses #{"closed"}
                          :active-status "in_progress"})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "active-status"))
        (is (str/includes? msg "in_progress")
            "error names the offending value")
        (is (str/includes? msg "open")
            "error names the valid set"))))

  (testing ":active-status must not be in :terminal-statuses"
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" "in_progress" "closed"]
                          :terminal-statuses #{"closed"}
                          :active-status "closed"})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? msg "active-status"))
        (is (str/includes? msg "terminal")))))

  (testing ":active-status equal to (first :statuses) is allowed"
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" "in_progress" "closed"]
                          :terminal-statuses #{"closed"}
                          :active-status "open"})
      (is (nil? (load-throws tmp)))))

  (testing "user override of :active-status wins on merge"
    (with-tmp tmp
      (write-config! tmp {:statuses ["open" "active" "closed"]
                          :terminal-statuses #{"closed"}
                          :active-status "active"})
      (is (= "active" (:active-status (config/load-config tmp))))))

  (testing "valid full config does NOT throw"
    (with-tmp tmp
      (write-config! tmp {:tickets-dir       "tasks"
                          :prefix            "abc"
                          :default-assignee  "alice"
                          :default-type      "feature"
                          :default-priority  0
                          :statuses          ["open" "review" "done"]
                          :terminal-statuses #{"done"}
                          :active-status     "review"
                          :types             ["feature" "chore"]
                          :modes             ["afk" "hitl"]
                          :default-mode      "afk"})
      (is (nil? (load-throws tmp))))))

(deftest active-status-issue-test
  (testing "valid active-status -> nil"
    (let [merged {:statuses          ["open" "in_progress" "closed"]
                  :terminal-statuses #{"closed"}
                  :active-status     "in_progress"}]
      (is (nil? (config/active-status-issue merged)))))

  (testing "active-status not in :statuses -> issue map with :code and :message"
    (let [merged {:statuses          ["open" "active" "closed"]
                  :terminal-statuses #{"closed"}
                  :active-status     "in_progress"}
          issue  (config/active-status-issue merged)]
      (is (some? issue))
      (is (= :invalid_active_status (:code issue)))
      (is (string? (:message issue)))
      (is (str/includes? (:message issue) "active-status"))
      (is (str/includes? (:message issue) "in_progress"))))

  (testing "active-status in :terminal-statuses -> issue map"
    (let [merged {:statuses          ["open" "in_progress" "closed"]
                  :terminal-statuses #{"closed"}
                  :active-status     "closed"}
          issue  (config/active-status-issue merged)]
      (is (some? issue))
      (is (= :invalid_active_status (:code issue)))
      (is (str/includes? (:message issue) "terminal")))))

(deftest status-roles-validation-test
  (testing "a :statuses list with no intake status fails to load"
    (doseq [cfg [{:statuses ["in_progress" "closed"]}
                 {:statuses ["in_progress" "open"] :terminal-statuses #{"open"}}
                 {:statuses ["in_progress" "deferred" "closed"]
                  :deferred-status nil :terminal-statuses #{"closed" "deferred"}}]]
      (with-tmp tmp
        (write-config! tmp cfg)
        (let [msg (load-throws tmp)]
          (is (some? msg) (pr-str cfg))
          (is (str/includes? (str msg) ":statuses") (pr-str cfg))
          (is (str/includes? (str msg) "intake status") (pr-str cfg))))))

  (testing "an empty :terminal-statuses fails to load"
    (with-tmp tmp
      (write-config! tmp {:terminal-statuses #{}})
      (let [msg (load-throws tmp)]
        (is (some? msg))
        (is (str/includes? (str msg) ":terminal-statuses"))
        (is (str/includes? (str msg) "at least one"))))))

(defn- canon [p] (str (fs/canonicalize p)))

(deftest discover-test
  (testing "discover walks up from a deeply-nested cwd to find the root"
    (with-tmp tmp
      (let [root (str (fs/path tmp "proj"))
            deep (str (fs/path root "a" "b" "c" "d"))]
        (mkdir-p! deep)
        (mkdir-p! (fs/path root ".tickets"))
        (let [r (config/discover deep)]
          (is (= (canon root) (canon (:project-root r))))
          (is (= ".tickets" (-> r :config :tickets-dir)))))))

  (testing "when both markers exist at different ancestors, the nearest wins"
    ;; cwd ─ b/ has .tickets/  (nearest)
    ;;     ─ a/  has .knot.edn (further up)
    (with-tmp tmp
      (let [a    (str (fs/path tmp "a"))
            b    (str (fs/path a "b"))
            cwd  (str (fs/path b "c"))]
        (mkdir-p! cwd)
        (mkdir-p! (fs/path b ".tickets"))
        (write-config! a {:default-type "feature"})
        (let [r (config/discover cwd)]
          (is (= (canon b) (canon (:project-root r)))
              "nearest marker (.tickets at b) should be the project root")
          (is (= "task" (-> r :config :default-type))
              "config from a/ should NOT leak into b/")))))

  (testing "when both markers exist at different ancestors, .knot.edn nearer wins"
    (with-tmp tmp
      (let [a    (str (fs/path tmp "a"))
            b    (str (fs/path a "b"))
            cwd  (str (fs/path b "c"))]
        (mkdir-p! cwd)
        (mkdir-p! (fs/path a ".tickets"))
        (write-config! b {:default-type "feature"})
        (let [r (config/discover cwd)]
          (is (= (canon b) (canon (:project-root r))))
          (is (= "feature" (-> r :config :default-type)))))))

  (testing "config wins on conflict: :tickets-dir from .knot.edn overrides on-disk .tickets/"
    (with-tmp tmp
      (let [root (str (fs/path tmp "proj"))]
        (mkdir-p! root)
        (mkdir-p! (fs/path root ".tickets"))
        (write-config! root {:tickets-dir "tasks"})
        (let [r (config/discover root)]
          (is (= (canon root) (canon (:project-root r))))
          (is (= "tasks" (-> r :config :tickets-dir))
              "config :tickets-dir wins over the on-disk .tickets/ directory")))))

  (testing "discover returns nil when no marker is found"
    (with-tmp tmp
      (let [deep (str (fs/path tmp "x" "y"))]
        (mkdir-p! deep)
        (is (nil? (config/discover-within deep tmp)))))))

(deftest doc-type-defaults-test
  (testing "defaults carry a non-empty allow-list and a member default"
    (let [d (config/defaults)]
      (is (= ["spec" "plan" "other"] (:doc-types d)))
      (is (= "other" (:default-doc-type d)))
      (is (contains? (set (:doc-types d)) (:default-doc-type d))
          "the default must be a member, or the allow-list cannot be enforced"))))

(deftest doc-type-known-keys-test
  (testing "both keys are recognised, so neither is warned about and dropped"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:doc-types ["spec" "other"] :default-doc-type "other"}))
      (let [{:keys [config]} (config/discover tmp)]
        (is (= ["spec" "other"] (:doc-types config)))
        (is (= "other" (:default-doc-type config)))))))

(deftest doc-type-validation-test
  (testing "a default outside its own list fails at command start"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #":default-doc-type must be one of :doc-types"
         (config/validate! (assoc (config/defaults)
                                  :doc-types ["spec"] :default-doc-type "other")))))
  (testing "an empty allow-list is refused instead of silently disabling the gate"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #":doc-types must be a non-empty list"
         (config/validate! (assoc (config/defaults) :doc-types [])))))
  (testing "a well-formed pair validates"
    (is (map? (config/validate! (assoc (config/defaults)
                                       :doc-types ["a" "b"] :default-doc-type "b"))))))

(deftest docs-dir-config-test
  (testing "the default is nil, meaning <tickets-dir>/docs"
    (is (contains? (config/defaults) :docs-dir))
    (is (nil? (:docs-dir (config/defaults))))
    (testing "so a renamed tickets dir carries the document corpus with it"
      (is (= (str (fs/path "/p" "issues" "docs"))
             (store/docs-root "/p" "issues" nil)))))

  (testing "a configured value resolves against the project root"
    (is (= (str (fs/path "/p" "docs" "tickets"))
           (store/docs-root "/p" ".tickets" "docs/tickets"))))

  (testing "an absolute configured value inside the project is taken as-is"
    ;; Outside the project it is refused — see
    ;; docs-dir-must-stay-inside-the-project-test.
    (is (= (str (fs/path "/p" "elsewhere" "docs"))
           (store/docs-root "/p" ".tickets" "/p/elsewhere/docs"))))

  (testing ":docs-dir is a known key, so it draws no unknown-key warning"
    (is (contains? @#'config/known-keys :docs-dir)))

  (testing "a blank :docs-dir is refused; nil is not"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (config/validate! (assoc (config/defaults) :docs-dir "   "))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (config/validate! (assoc (config/defaults) :docs-dir 7))))
    (is (map? (config/validate! (assoc (config/defaults) :docs-dir nil))))))

(deftest required-docs-config-test
  (testing "the default is an empty map, so no project gains a gate by upgrading"
    (is (= {} (:required-docs (config/defaults))))
    (is (contains? @#'config/known-keys :required-docs)))

  (testing "a valid mapping passes"
    (is (map? (config/validate!
               (assoc (config/defaults) :required-docs {"in_progress" ["spec"]})))))

  (testing "a key outside :statuses is refused"
    ;; An unknown status silently gates nothing, which is worse than an
    ;; error: the project believes it is protected and isn't.
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":required-docs"
                          (config/validate!
                           (assoc (config/defaults) :required-docs {"nope" ["spec"]})))))

  (testing "a type outside :doc-types is refused"
    ;; An unknown type gates forever: nothing can ever satisfy it.
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not in :doc-types"
                          (config/validate!
                           (assoc (config/defaults)
                                  :required-docs {"in_progress" ["blueprint"]})))))

  (testing "a non-map and an empty type list are both refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":required-docs"
                          (config/validate!
                           (assoc (config/defaults) :required-docs ["spec"]))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":required-docs"
                          (config/validate!
                           (assoc (config/defaults) :required-docs {"in_progress" []}))))))

(deftest docs-dir-must-stay-inside-the-project-test
  ;; A .knot.edn travels with the repo. Cloning someone's project and
  ;; running knot in it must not read or write outside that project, so a
  ;; :docs-dir that escapes the root is refused rather than resolved.
  (testing "a relative path that climbs out is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" "../outside"))))

  (testing "an absolute path outside the project is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" "/etc"))))

  (testing "a home-relative path is refused unless home is inside the project"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" "~/private"))))

  (testing "paths inside the project are accepted, including deep ones"
    (is (= (str (fs/path "/p/proj" "docs" "tickets"))
           (store/docs-root "/p/proj" ".tickets" "docs/tickets")))
    (is (= (str (fs/path "/p/proj" "a" "b" "c"))
           (store/docs-root "/p/proj" ".tickets" "a/b/c")))
    (is (= (str (fs/path "/p/proj" "docs"))
           (store/docs-root "/p/proj" ".tickets" "./docs"))))

  (testing "a path that is or contains the tickets directory is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":tickets-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" ".tickets")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":tickets-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" "."))))

  (testing "a symlink is judged by where it points"
    (if (fs/windows?)
      (println "SKIP docs-dir symlink case: creating a symlink needs a privilege on Windows.")
      (with-tmp root
        (with-tmp outside
          (fs/create-sym-link (fs/path root "out") outside)
          (fs/create-dirs (fs/path root "real"))
          (fs/create-sym-link (fs/path root "in") (fs/path root "real"))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inside the project"
                                (#'config/docs-dir-inside! root ".tickets" "out")))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inside the project"
                                (#'config/docs-dir-inside! root ".tickets" "out/not-yet")))
          (is (nil? (#'config/docs-dir-inside! root ".tickets" "in")))
          (is (nil? (#'config/docs-dir-inside! root ".tickets" "not/yet/made")))))))

  (testing "an inside path and a nil path pass the guard"
    (is (nil? (#'config/docs-dir-inside! "/p/proj" ".tickets" "docs/tickets")))
    (is (nil? (#'config/docs-dir-inside! "/p/proj" ".tickets" ".tickets/docs")))
    (is (nil? (#'config/docs-dir-inside! "/p/proj" ".tickets" nil))))

  (testing "an absolute path that happens to be inside the project is accepted"
    (is (= (str (fs/path "/p/proj" "docs"))
           (store/docs-root "/p/proj" ".tickets" "/p/proj/docs"))))

  (testing "the default is unaffected"
    (is (= (str (fs/path "/p/proj" ".tickets" "docs"))
           (store/docs-root "/p/proj" ".tickets" nil))))

  (testing "a sibling directory sharing a name prefix is not mistaken for inside"
    ;; /p/proj-evil starts with /p/proj as a string but is not under it.
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":docs-dir"
                          (#'config/docs-dir-inside! "/p/proj" ".tickets" "/p/proj-evil/docs")))))
