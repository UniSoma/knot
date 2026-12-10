(ns knot.integration-test
  "End-to-end tests that drive the real CLI via babashka.process. The
   project's source tree is loaded by bb via -cp, so these tests do not
   shell back into a `bb` task."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [knot.test-support :refer [with-tmp]]
            [knot.ticket :as ticket]))

(def ^:private project-root
  (or (System/getProperty "user.dir") "."))

(def ^:private classpath
  "`src` plus `resources` — commands that print bundled files (`help
   <topic>`, `skill install`) read them off the classpath."
  (str (fs/path project-root "src")
       java.io.File/pathSeparator
       (fs/path project-root "resources")))

(defn- run-knot
  "Run `knot <args...>` with `cwd` as the working directory. Returns
   `{:exit n :out s :err s}`. Stdin is closed (empty) by default so that
   commands which probe stdin (`add-note` without a text arg) do not
   block waiting for the parent's tty."
  [cwd & args]
  @(p/process (concat ["bb" "-cp" classpath
                       "-e"
                       (str "(require '[knot.main]) "
                            "(apply (resolve 'knot.main/-main) *command-line-args*)")
                       "--"]
                      args)
              {:dir cwd :in "" :out :string :err :string}))

(defn- run-knot-with-stdin
  "Like `run-knot`, but pipes `stdin-str` into the subprocess's stdin
   instead of closing it. Use to exercise commands that read piped input
   (`add-note` with no text arg)."
  [cwd stdin-str & args]
  @(p/process (concat ["bb" "-cp" classpath
                       "-e"
                       (str "(require '[knot.main]) "
                            "(apply (resolve 'knot.main/-main) *command-line-args*)")
                       "--"]
                      args)
              {:dir cwd :in stdin-str :out :string :err :string}))

(defn- run-knot-with-env
  "Like `run-knot`, but merges `extra-env` (a string→string map) into
   the subprocess environment. Use to exercise env-driven behaviour
   such as `NO_COLOR`."
  [cwd extra-env & args]
  @(p/process (concat ["bb" "-cp" classpath
                       "-e"
                       (str "(require '[knot.main]) "
                            "(apply (resolve 'knot.main/-main) *command-line-args*)")
                       "--"]
                      args)
              {:dir cwd :in "" :out :string :err :string
               :extra-env extra-env}))

(defn- id-from-create-out
  "Extract the ticket id from a create-cmd's stdout path string of the
   form `<root>/.tickets/<id>--<slug>.md`."
  [out slug]
  (->> (str/trim out)
       fs/file-name
       str
       (re-matches (re-pattern (str "(.+)--" slug "\\.md")))
       second))

(deftest create-then-show-end-to-end-test
  (testing "create writes a slug-suffixed file in .tickets/, show reads it back"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "create" "Fix login bug")]
        (is (zero? exit) (str "create exited non-zero. err=" err))
        (let [path (str/trim out)]
          (is (str/includes? path ".tickets"))
          (is (fs/exists? path))
          (is (str/ends-with? path "--fix-login-bug.md"))
          (let [filename (str (fs/file-name path))
                id       (->> filename
                              (re-matches #"(.+)--fix-login-bug\.md")
                              second)
                shown    (run-knot tmp "show" id)]
            (is (zero? (:exit shown)) (str "show exited non-zero. err=" (:err shown)))
            (is (str/includes? (:out shown) (str "id: " id)))
            (is (str/includes? (:out shown) "title: Fix login bug"))
            (testing "show preserves the file's frontmatter key order"
              (is (= (slurp path) (:out shown))))))))))

(deftest show-preserves-order-with-many-keys-test
  (testing "show output equals the on-disk file even with many frontmatter keys"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "Hello"
                      "-d" "Desc"
                      "-p" "1"
                      "-t" "bug"
                      "-a" "alice"
                      "--parent" "kno-other"
                      "--tags" "auth,p0"
                      "--external-ref" "JIRA-1"
                      "--external-ref" "JIRA-2")]
        (is (zero? exit) (str "create err=" err))
        (let [path (str/trim out)
              id   (->> (str (fs/file-name path))
                        (re-matches #"(.+)--hello\.md")
                        second)
              shown (run-knot tmp "show" id)]
          (is (zero? (:exit shown)))
          (is (= (slurp path) (:out shown))
              "show should reproduce the on-disk file exactly"))))))

(deftest create-from-subdirectory-test
  (testing "create works when invoked from any subdirectory of the project"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [sub (str (fs/path tmp "a" "b" "c"))]
        (fs/create-dirs sub)
        (let [{:keys [exit out]} (run-knot sub "create" "Walk up works")]
          (is (zero? exit))
          ;; the created file lives under the *project root's* .tickets, not
          ;; under the subdirectory we ran from. Canonicalize tmp because
          ;; macOS symlinks /var → /private/var; knot's output is canonical.
          (is (str/starts-with? (str/trim out)
                                (str (fs/path (fs/canonicalize tmp) ".tickets")
                                     java.io.File/separator))))))))

(deftest unknown-command-test
  (testing "unknown commands fail with non-zero exit and a stderr message"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "frobnicate")]
        (is (= 1 exit))
        (is (str/includes? err "unknown command"))))))

(deftest check-end-to-end-test
  (testing "check on a clean project: exit 0, ok footer on stdout"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (let [{:keys [exit out err]} (run-knot tmp "check")]
        (is (zero? exit) (str "check err=" err))
        (is (str/blank? err))
        (is (str/includes? out "ok")))))

  (testing "check --json on a clean project: ok:true envelope, exit 0"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (let [{:keys [exit out err]} (run-knot tmp "check" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (str/blank? err))
        (is (true? (:ok parsed)))
        (is (= [] (get-in parsed [:data :issues])))
        (is (map? (get-in parsed [:data :scanned]))))))

  (testing "check exit 2 when run outside a project (cannot scan)"
    (with-tmp tmp
      ;; tmp has no .knot.edn and no .tickets/ — nothing to scan
      (let [{:keys [exit out err]} (run-knot tmp "check")]
        (is (= 2 exit))
        (is (str/blank? out))
        (is (str/includes? err "knot check:")))))

  (testing "check --json exit 2 emits an error envelope on stdout"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "check" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 2 exit))
        (is (str/blank? err))
        (is (false? (:ok parsed)))
        (is (some? (get-in parsed [:error :code])))
        (is (not (contains? parsed :data))
            "cannot-scan envelope omits :data")))))

(deftest show-missing-id-test
  (testing "show on a missing id exits non-zero with a stderr message"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "show" "no-such-id")]
        (is (= 1 exit))
        (is (str/includes? err "no ticket matching"))))))

(deftest show-rejects-unknown-flag-test
  ;; Smoke test for the project-wide strict-parsing contract: every
  ;; command in `help/registry` carries `:restrict? true`, so unknown
  ;; flags exit 1 with `Unknown option: :<name>` on stderr instead of
  ;; being silently absorbed. `:show` is the canary — the same contract
  ;; applies to every command; the registry-invariant test in
  ;; `knot.help-test/registry-shape-test` pins the rule across the
  ;; whole registry.
  (testing "knot show <id> --bogus exits 1 with Unknown option on stderr"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "show" "no-such-id" "--bogus")]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (str/includes? err "Unknown option")
            "stderr must name the unknown-option failure")
        (is (re-find #"(?i)bogus" err)
            "stderr must name the offending flag")))))

(deftest unknown-flag-error-message-test
  ;; The bb-cli `Unknown option` message must reach the user verbatim
  ;; on a genuine unknown flag — no dash-leading hint, no swallow. This
  ;; pins the residual surface after kno-01kr0129m0y9 made registered
  ;; value-bearing string flags pre-extract their dash-leading values.
  (testing "show <id> --bogus surfaces the bb-cli Unknown-option message"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "show" "no-such-id" "--bogus")]
        (is (= 1 exit))
        (is (str/includes? err "Unknown option"))
        (is (not (str/includes? err "value starting with `-`"))
            "the dash-leading hint must not fire on genuine unknown flags")))))

(deftest dash-leading-value-flags-survive-create-test
  ;; Pre-extract phase pulls value-bearing string flags out of argv before
  ;; babashka.cli sees them, so dash-leading values land verbatim instead
  ;; of being reparsed as flag tokens (babashka.cli cli.cljc:344-367 treats
  ;; any dash-leading token as a flag name, including after `=`). See
  ;; kno-01kr0129m0y9 (follow-up to kno-01kqxd0amhnb).
  ;;
  ;; Four-shape equivalence (kno-01krsyn5v7sq AC #2): every value-bearing
  ;; string flag flows through the same `extract-value-flags` walk (see
  ;; src/knot/main.clj). The four argv shapes (single-line dash,
  ;; double-dash, alias-shaped, multi-line) test that walk, not per-flag
  ;; semantics — so the `--acceptance` doseq below proves the walk for
  ;; all four shapes once. Each other flag then gets a single-shape
  ;; round-trip test to confirm (a) the walk is wired into that flag's
  ;; handler and (b) its downstream normaliser / persistence path
  ;; accepts the extracted value. Flag-specific normalisers
  ;; (`normalize-tag-delta-values`, `normalize-delta-values`,
  ;; `extract-rel-order`) have their own targeted assertions below.
  (testing "--acceptance survives all four dash-leading shapes"
    (doseq [[label value rendered]
            [["single-line"  "- text"                "1. [ ] - text"]
             ["double-dash"  "--text"                "1. [ ] --text"]
             ["alias-shaped" "-x"                    "1. [ ] -x"]
             ["multi-line"   "- one\n- two\n- three" "1. [ ] - one\n- two\n- three"]]]
      (testing label
        (with-tmp tmp
          (run-knot tmp "init")
          (let [{:keys [exit out err]} (run-knot tmp "create" "x" "--acceptance" value)]
            (is (zero? exit) (str label " create err=" err))
            (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
              (is (str/includes? shown rendered)
                  (str label " value must round-trip through show"))))))))
  (testing "--acceptance via `=` form survives dash-leading value"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x" "--acceptance=- text")]
        (is (zero? exit) (str "= form err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "1. [ ] - text"))))))
  (testing "aliases (-t, -a) accept dash-leading values"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x" "-t" "-bug" "-a" "-jonas")]
        (is (zero? exit) (str "alias err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "type: -bug"))
          (is (str/includes? shown "assignee: -jonas"))))))
  (testing "body alias -d accepts dash-leading values (covered by extract-body-flags)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x" "-d" "- bullet body")]
        (is (zero? exit) (str "alias -d err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "- bullet body"))))))
  (testing "single-value string flags (--type, --assignee, --parent, --tags, --mode)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x"
                                             "--type" "-bug"
                                             "--assignee" "-me"
                                             "--parent" "-pid"
                                             "--tags" "-foo,-bar"
                                             "--mode" "-afk")]
        (is (zero? exit) (str "string-flag err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "type: -bug"))
          (is (str/includes? shown "assignee: -me"))
          (is (str/includes? shown "parent: -pid"))
          (is (str/includes? shown "- -foo"))
          (is (str/includes? shown "- -bar"))
          (is (str/includes? shown "mode: -afk"))))))
  (testing "repeatable flags (--external-ref) accumulate with dash-leading values"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x"
                                             "--external-ref" "- one"
                                             "--external-ref" "--two")]
        (is (zero? exit) (str "external-ref err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "- '- one'"))
          (is (str/includes? shown "- --two"))))))
  (testing "--dep dash-leading value round-trips into :deps (lenient path)"
    ;; `--dep` is lenient on missing targets — unresolved ids are kept
    ;; verbatim as forward refs. extract-rel-order observes argv before
    ;; extract-value-flags consumes the token; both passes must see the
    ;; dash-leading value as the flag value, not a flag name.
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x" "--dep" "-bogus")]
        (is (zero? exit) (str "create --dep err=" err))
        (let [{shown :out} (run-knot tmp "show" (id-from-create-out out "x"))]
          (is (str/includes? shown "- -bogus")
              "the dash-leading id must land verbatim in :deps")))))
  (testing "--link dash-leading value surfaces verbatim in the strict-resolution error"
    ;; `--link` is strict: unresolved targets fail before any write. The
    ;; success signal is that the dash-leading id reaches the resolver
    ;; (and shows up in the error) — not that bb-cli swallows it as a
    ;; flag token.
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit err]} (run-knot tmp "create" "x" "--link" "-bogus")]
        (is (= 1 exit) "strict --link must reject the unresolved id")
        (is (str/includes? err "-bogus")
            "the dash-leading id must appear in the resolver's error message")))))

(deftest dash-leading-value-flags-survive-update-test
  ;; update mirrors create's pre-extraction so dash-leading values land
  ;; verbatim on --title / --add-tag / --add-ac / --external-ref / --ac
  ;; etc. See kno-01kr0129m0y9.
  (testing "--title survives dash-leading value"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id "--title" "- new title")]
        (is (zero? exit) (str "update --title err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "title: '- new title'"))))))
  (testing "--add-tag survives dash-leading value (repeatable)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--add-tag" "-foo"
                                         "--add-tag" "--bar")]
        (is (zero? exit) (str "update --add-tag err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "- -foo"))
          (is (str/includes? shown "- --bar"))))))
  (testing "--add-ac survives dash-leading value (repeatable)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--add-ac" "- first"
                                         "--add-ac" "--second")]
        (is (zero? exit) (str "update --add-ac err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [ ] - first"))
          (is (str/includes? shown "2. [ ] --second"))))))
  (testing "--external-ref survives dash-leading value (repeatable)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--external-ref" "- one"
                                         "--external-ref" "--two")]
        (is (zero? exit) (str "update --external-ref err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "- '- one'"))
          (is (str/includes? shown "- --two"))))))
  (testing "--ac dash-leading title matches the existing AC entry"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x" "--acceptance" "- task")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id "--ac" "- task" "--done")]
        (is (zero? exit) (str "update --ac --done err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [x] - task"))))))
  (testing "--remove-tag dash-leading value removes the matching tag"
    ;; Mirrors the --add-tag dash-leading test against the remove branch.
    ;; normalize-tag-delta-values runs over the extracted values and must
    ;; accept dash-leading inputs (it only rejects blanks and commas).
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")]
        (run-knot tmp "update" id "--add-tag" "-foo" "--add-tag" "--bar")
        (let [{:keys [exit err]} (run-knot tmp "update" id
                                           "--remove-tag" "-foo"
                                           "--remove-tag" "--bar")]
          (is (zero? exit) (str "update --remove-tag err=" err))
          (let [{shown :out} (run-knot tmp "show" id)]
            (is (not (str/includes? shown "- -foo"))
                "the dash-leading tag -foo must actually be removed")
            (is (not (str/includes? shown "- --bar"))
                "the dash-leading tag --bar must actually be removed"))))))
  (testing "--remove-ac dash-leading value removes the matching AC entry"
    ;; Mirrors the --add-ac dash-leading test against the remove branch.
    ;; normalize-delta-values runs over the extracted values and must
    ;; accept dash-leading inputs (it only rejects blanks).
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x"
                                    "--acceptance" "- first"
                                    "--acceptance" "--second")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--remove-ac" "- first"
                                         "--remove-ac" "--second")]
        (is (zero? exit) (str "update --remove-ac err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (not (str/includes? shown "1. [ ] - first"))
              "the dash-leading AC `- first` must actually be removed")
          (is (not (str/includes? shown "2. [ ] --second"))
              "the dash-leading AC `--second` must actually be removed"))))))

(deftest dash-leading-value-flags-survive-transition-test
  ;; close/status take --summary; pre-extract lets summaries that start
  ;; with `-` survive (e.g. "--won't-fix" or "-cancelled"). Use --force
  ;; so the summary is required and definitely persisted.
  (testing "close --summary \"-cancelled\" round-trips through show"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "close" id
                                         "--force"
                                         "--summary" "-cancelled")]
        (is (zero? exit) (str "close err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "-cancelled"))))))
  (testing "status --summary survives via the `=` form too"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]} (run-knot tmp "create" "x")
            id            (id-from-create-out out "x")
            {:keys [exit err]} (run-knot tmp "status" id "closed"
                                         "--force"
                                         "--summary=--legacy reason")]
        (is (zero? exit) (str "status err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "--legacy reason")))))))

(deftest dash-leading-value-flags-survive-list-filters-test
  ;; list/ls/ready/blocked/closed share the same filter set
  ;; (--status / --assignee / --tag / --type / --mode, all :coerce []).
  ;; Pre-extract lets dash-leading filter values reach the query
  ;; instead of erroring under bb-cli's restrict.
  (testing "ls --status \"-open\" reaches the filter (zero matches, no error)"
    (with-tmp tmp
      (run-knot tmp "init")
      (run-knot tmp "create" "x")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--status" "-open" "--json")]
        (is (zero? exit) (str "ls err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= true (:ok parsed)))
          (is (empty? (get-in parsed [:data :rows]))
              "filter for nonexistent status \"-open\" must yield zero rows, not all rows")))))
  (testing "ls --tag \"-stale\" survives parsing"
    (with-tmp tmp
      (run-knot tmp "init")
      (run-knot tmp "create" "x")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--tag" "-stale" "--json")]
        (is (zero? exit) (str "ls err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= true (:ok parsed)))
          (is (empty? (get-in parsed [:data :rows]))))))))

(deftest dash-leading-value-flags-survive-prime-init-check-test
  ;; prime / init / check round out the AC-listed surface. The prime
  ;; case is the regression baseline from kno-01kqxd0amhnb's surface
  ;; map: --status -open used to be silently dropped by bb-cli; after
  ;; pre-extract it reaches the filter.
  (testing "prime --status \"-open\" reaches the filter (zero matches, not silently dropped)"
    (with-tmp tmp
      (run-knot tmp "init")
      (run-knot tmp "create" "x")
      (let [{:keys [exit out err]} (run-knot tmp "prime" "--status" "-open" "--json")]
        (is (zero? exit) (str "prime err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= true (:ok parsed)))
          (is (empty? (get-in parsed [:data :ready]))
              "filter for nonexistent status \"-open\" must clear the ready section")))))
  (testing "init --prefix \"-foo\" reaches downstream prefix validation (not parser)"
    ;; --prefix validates `[a-z0-9]+` downstream — the success signal is
    ;; that the value reaches the config validator (which rejects it
    ;; loudly) rather than getting eaten as a flag token by bb-cli.
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "init" "--prefix" "-foo")]
        (is (= 1 exit))
        (is (str/includes? err ":prefix must be")
            "the value must reach prefix validation, not the parser")
        (is (not (str/includes? err "value starting with `-`"))
            "the dash-leading hint must not fire — the value was extracted cleanly"))))
  (testing "init --tickets-dir \"-foo\" persists the dash-leading dir name"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "init" "--tickets-dir" "-foo")]
        (is (zero? exit) (str "init err=" err))
        (is (str/includes? (slurp (str (fs/path tmp ".knot.edn"))) "-foo")
            ".knot.edn must record the dash-leading tickets-dir"))))
  (testing "check --code \"-cycle\" survives parsing"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "check" "--code" "-cycle" "--json")]
        ;; exit 0 (no matching issues with the bogus code filter) — the
        ;; important assertion is that it does not error under bb-cli's
        ;; restrict on the dash-leading value.
        (is (zero? exit) (str "check err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= true (:ok parsed))))))))

(deftest missing-numeric-value-error-hint-test
  ;; A value-bearing numeric flag (e.g. `--priority`) given no value
  ;; makes babashka.cli bind the flag to implicit boolean `true`; the
  ;; subsequent `:coerce :long` then fails with the cryptic message
  ;; `Coerce failure: cannot transform (implicit) true to long` which
  ;; never names the offending flag. -main's catch detects that ex-data
  ;; signature (:cause :coerce + "(implicit) " in :msg) and replaces
  ;; the message with one that names the flag. See kno-01kqys6tvsdr.
  (testing "create x --priority --tags x names --priority and drops the bare bb-cli text"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "create" "x" "--priority" "--tags" "x")]
        (is (= 1 exit))
        (is (str/blank? out))
        (is (str/includes? err "--priority")
            "stderr must name the offending flag")
        (is (not (str/includes? err "(implicit)"))
            "the bb-cli `(implicit) true` text must not reach the user")
        (is (not (str/includes? err "Coerce failure"))
            "the bb-cli `Coerce failure` text must not reach the user"))))
  (testing "update <id> --priority hits the same hint (numeric flag, different command)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [out]}      (run-knot tmp "create" "x")
            id                 (-> out str/trim
                                   (->> (re-matches #".+/([^/]+)--x\.md"))
                                   second)
            {:keys [exit err]} (run-knot tmp "update" id "--priority")]
        (is (= 1 exit))
        (is (str/includes? err "--priority"))
        (is (not (str/includes? err "(implicit)")))
        (is (not (str/includes? err "Coerce failure"))))))
  (testing "a genuine bad value (--priority abc) still surfaces the bb-cli coerce-failure message"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit err]} (run-knot tmp "create" "x" "--priority" "abc")]
        (is (= 1 exit))
        (is (str/includes? err "abc")
            "the hint must not fire on legit-but-unparseable values; bb-cli's own message, which quotes the input, reaches the user")
        (is (not (str/includes? err "none was provided"))
            "the missing-value hint must not fire when a value was provided")))))

(deftest read-cmd-error-envelope-test
  (testing "show --json on a missing id emits the v0.3 error envelope on stdout (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "show" "no-such-id" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err)
            "error envelope goes to stdout, not stderr — JSON consumers parse stdout")
        (is (= 1 (:schema_version parsed)))
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code])))
        (is (str/includes? (get-in parsed [:error :message]) "no-such-id"))
        (is (not (contains? parsed :data))
            "error envelope does not carry a :data key"))))

  (testing "show --json on an ambiguous partial id emits ambiguous_id error envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01abc111111--a.md"))
            "---\nid: kno-01abc111111\nstatus: open\n---\n\n# A\n")
      (spit (str (fs/path tmp ".tickets" "kno-01abc222222--b.md"))
            "---\nid: kno-01abc222222\nstatus: open\n---\n\n# B\n")
      (let [{:keys [exit out err]} (run-knot tmp "show" "kno-01abc" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= 1 (:schema_version parsed)))
        (is (= false (:ok parsed)))
        (is (= "ambiguous_id" (get-in parsed [:error :code])))
        (is (= ["kno-01abc111111" "kno-01abc222222"]
               (get-in parsed [:error :candidates])))
        (is (not (contains? parsed :data))))))

  (testing "dep tree --json on an ambiguous partial id emits ambiguous_id error envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01abc111111--a.md"))
            "---\nid: kno-01abc111111\nstatus: open\n---\n\n# A\n")
      (spit (str (fs/path tmp ".tickets" "kno-01abc222222--b.md"))
            "---\nid: kno-01abc222222\nstatus: open\n---\n\n# B\n")
      (let [{:keys [exit out err]} (run-knot tmp "dep" "tree" "kno-01abc" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "ambiguous_id" (get-in parsed [:error :code])))
        (is (= ["kno-01abc111111" "kno-01abc222222"]
               (get-in parsed [:error :candidates]))))))

  (testing "dep tree --json on an UNKNOWN root id intentionally returns ok:true with data.missing:true"
    ;; Unlike `show`, `dep tree` is tolerant of unknown roots: it renders the
    ;; root as a `[missing]` leaf so consumers can discover broken `:deps`
    ;; refs *via* the parent that links to them. Pinning this here so the
    ;; v0.3 contract asymmetry between show (`ok:false, not_found`) and
    ;; dep tree (`ok:true, data.missing:true`) for the same input is
    ;; deliberate, not accidental.
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "dep" "tree" "no-such-id" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (str/blank? err))
        (is (= true (:ok parsed)))
        (is (= true (get-in parsed [:data :missing])))
        (is (= "no-such-id" (get-in parsed [:data :id])))))))

(deftest ls-end-to-end-test
  (testing "ls renders a table with both ticket titles when piped"
    (with-tmp tmp
      (run-knot tmp "create" "First ticket")
      (run-knot tmp "create" "Second ticket")
      (let [{:keys [exit out err]} (run-knot tmp "ls")]
        (is (zero? exit) (str "ls err=" err))
        (is (str/includes? out "ID"))
        (is (str/includes? out "STATUS"))
        (is (str/includes? out "TITLE"))
        (is (str/includes? out "First ticket"))
        (is (str/includes? out "Second ticket"))
        (is (not (re-find #"\[" out))
            "no ANSI escape sequences should appear when stdout is piped"))))

  (testing "ls --json emits a v0.3 success-envelope wrapping a JSON array"
    (with-tmp tmp
      (run-knot tmp "create" "Hello")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--json")]
        (is (zero? exit) (str "ls --json err=" err))
        (let [trimmed (str/trim out)]
          (is (str/starts-with? trimmed "{"))
          (is (str/ends-with? trimmed "}"))
          (is (str/includes? trimmed "\"schema_version\":1"))
          (is (str/includes? trimmed "\"ok\":true"))
          (is (str/includes? trimmed "\"data\":["))
          (is (str/includes? trimmed "\"status\":\"open\"")))))))

(deftest list-no-color-end-to-end-test
  ;; Sibling to the unit-level coverage of `output/color-enabled?` in
  ;; output_test (the empty-string spec edge case + NO_COLOR=1 + the
  ;; --no-color flag). This test pins the wiring: subprocess stdout is
  ;; already piped (so tty? is false and no ANSI ever appears), but
  ;; both `--no-color` and `NO_COLOR=1` must reach the handler without
  ;; crashing and must produce the same plain output as the default.
  (testing "knot list --no-color exits 0 and matches the default plain output"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (let [a (run-knot tmp "list")
            b (run-knot tmp "list" "--no-color")]
        (is (zero? (:exit a)) (str "list err=" (:err a)))
        (is (zero? (:exit b)) (str "list --no-color err=" (:err b)))
        (is (= (:out a) (:out b)))
        (is (not (re-find #"\[" (:out b)))
            "no ANSI escape sequences when --no-color is set"))))

  (testing "knot list with NO_COLOR=1 in env exits 0 and matches the default output"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (let [a (run-knot tmp "list")
            b (run-knot-with-env tmp {"NO_COLOR" "1"} "list")]
        (is (zero? (:exit a)) (str "list err=" (:err a)))
        (is (zero? (:exit b)) (str "list NO_COLOR=1 err=" (:err b)))
        (is (= (:out a) (:out b)))
        (is (not (re-find #"\[" (:out b)))
            "no ANSI escape sequences when NO_COLOR=1 is set")))))

(deftest list-end-to-end-test
  (testing "knot list renders the same table as knot ls"
    (with-tmp tmp
      (run-knot tmp "create" "First ticket")
      (run-knot tmp "create" "Second ticket")
      (let [{:keys [exit out err]} (run-knot tmp "list")]
        (is (zero? exit) (str "list err=" err))
        (is (str/includes? out "ID"))
        (is (str/includes? out "STATUS"))
        (is (str/includes? out "TITLE"))
        (is (str/includes? out "First ticket"))
        (is (str/includes? out "Second ticket")))))

  (testing "knot list --json emits the same envelope shape as knot ls --json"
    (with-tmp tmp
      (run-knot tmp "create" "Hello")
      (let [{:keys [exit out err]} (run-knot tmp "list" "--json")]
        (is (zero? exit) (str "list --json err=" err))
        (let [trimmed (str/trim out)]
          (is (str/starts-with? trimmed "{"))
          (is (str/ends-with? trimmed "}"))
          (is (str/includes? trimmed "\"schema_version\":1"))
          (is (str/includes? trimmed "\"ok\":true"))
          (is (str/includes? trimmed "\"data\":["))
          (is (str/includes? trimmed "\"status\":\"open\""))))))

  (testing "knot list --acceptance-complete=false keeps only tickets with at least one undone AC"
    (with-tmp tmp
      (run-knot tmp "create" "no-ac")
      (let [{:keys [out]} (run-knot tmp "create" "all-done"
                                    "--acceptance" "x")
            done-id (->> (str (fs/file-name (str/trim out)))
                         (re-matches #"(.+)--all-done\.md")
                         second)]
        (run-knot tmp "update" done-id "--ac" "x" "--done")
        (run-knot tmp "create" "still-pending"
                  "--acceptance" "x" "--acceptance" "y"))
      (let [{:keys [exit out err]}
            (run-knot tmp "list" "--acceptance-complete=false")]
        (is (zero? exit) (str "list --acceptance-complete err=" err))
        (is (str/includes? out "still-pending"))
        (is (not (str/includes? out "no-ac"))
            "tickets without acceptance criteria are excluded")
        (is (not (str/includes? out "all-done"))
            "tickets where every AC is done are excluded")))))

(defn- id-of-create
  "Extract the ticket id from a create-cmd stdout path, slug-agnostic:
   the id is everything before the `--<slug>.md` suffix."
  [out]
  (-> (str/trim out) fs/file-name str (str/split #"--") first))

(deftest parent-filter-end-to-end-test
  (testing "list --parent filters to the direct children of the resolved id"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella")
            parent-id    (id-of-create p-out)]
        (run-knot tmp "create" "Child one" "--parent" parent-id)
        (run-knot tmp "create" "Child two" "--parent" parent-id)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--parent" parent-id)]
          (is (zero? exit) (str "list --parent err=" err))
          (is (str/includes? out "Child one"))
          (is (str/includes? out "Child two"))
          (is (not (str/includes? out "Unrelated"))
              "non-children are excluded")
          (is (not (str/includes? out "Umbrella"))
              "the parent itself is not a child of itself")))))

  (testing "list --parent resolves a partial id (suffix form)"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella")
            parent-id    (id-of-create p-out)
            suffix       (subs parent-id (inc (str/index-of parent-id "-")))]
        (run-knot tmp "create" "Child one" "--parent" parent-id)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--parent" suffix)]
          (is (zero? exit) (str "list --parent <suffix> err=" err))
          (is (str/includes? out "Child one"))
          (is (not (str/includes? out "Unrelated")))))))

  (testing "list --parent is repeatable: children of either parent (OR)"
    (with-tmp tmp
      (let [{p1-out :out} (run-knot tmp "create" "Parent A")
            p1            (id-of-create p1-out)
            {p2-out :out} (run-knot tmp "create" "Parent B")
            p2            (id-of-create p2-out)]
        (run-knot tmp "create" "Child of A" "--parent" p1)
        (run-knot tmp "create" "Child of B" "--parent" p2)
        (run-knot tmp "create" "Orphan ticket")
        (let [{:keys [exit out err]}
              (run-knot tmp "list" "--parent" p1 "--parent" p2)]
          (is (zero? exit) (str "list --parent --parent err=" err))
          (is (str/includes? out "Child of A"))
          (is (str/includes? out "Child of B"))
          (is (not (str/includes? out "Orphan ticket")))))))

  (testing "list --parent on an unknown id dies in text mode (exit 1, stderr)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "list" "--parent" "kno-ghost")]
        (is (= 1 exit))
        (is (str/blank? out) "no rows printed when resolution fails")
        (is (str/includes? err "kno-ghost")
            "stderr names the unresolvable value"))))

  (testing "list --parent --json on an unknown id emits a not_found envelope on stdout"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]}
            (run-knot tmp "list" "--parent" "kno-ghost" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err) "envelope routes to stdout, not stderr")
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code])))
        (is (str/includes? (get-in parsed [:error :message]) "kno-ghost")))))

  (testing "list --parent --json on an ambiguous id emits an ambiguous_id envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01abc111111--a.md"))
            "---\nid: kno-01abc111111\nstatus: open\n---\n\n# A\n")
      (spit (str (fs/path tmp ".tickets" "kno-01abc222222--b.md"))
            "---\nid: kno-01abc222222\nstatus: open\n---\n\n# B\n")
      (let [{:keys [exit out err]}
            (run-knot tmp "list" "--parent" "kno-01abc" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "ambiguous_id" (get-in parsed [:error :code])))
        (is (= ["kno-01abc111111" "kno-01abc222222"]
               (get-in parsed [:error :candidates]))))))

  (testing "--parent works on ready and blocked"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella")
            parent-id    (id-of-create p-out)
            {bk-out :out} (run-knot tmp "create" "Blocker")
            blocker-id   (id-of-create bk-out)
            {rd-out :out} (run-knot tmp "create" "Ready child" "--parent" parent-id)
            ready-id     (id-of-create rd-out)
            {bd-out :out} (run-knot tmp "create" "Blocked child" "--parent" parent-id)
            blocked-id   (id-of-create bd-out)]
        (run-knot tmp "dep" blocked-id blocker-id)
        (run-knot tmp "create" "Ready non-child")
        (let [{:keys [exit out err]} (run-knot tmp "ready" "--parent" parent-id)]
          (is (zero? exit) (str "ready --parent err=" err))
          (is (str/includes? out "Ready child"))
          (is (not (str/includes? out "Ready non-child"))
              "ready --parent filters the ready set to children")
          (is (not (str/includes? out "Blocked child"))
              "blocked child is not ready"))
        (let [{:keys [exit out err]} (run-knot tmp "blocked" "--parent" parent-id)]
          (is (zero? exit) (str "blocked --parent err=" err))
          (is (str/includes? out "Blocked child"))
          (is (not (str/includes? out "Ready child")))))))

  (testing "closed --parent finds children of an ARCHIVED parent"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella")
            parent-id    (id-of-create p-out)
            {c-out :out} (run-knot tmp "create" "Done child" "--parent" parent-id)
            child-id     (id-of-create c-out)]
        ;; Close the child (it archives) and the parent (it archives too),
        ;; so resolving the parent id must reach the archive.
        (run-knot tmp "close" child-id "--summary" "shipped")
        (run-knot tmp "close" parent-id "--summary" "shipped")
        (let [{:keys [exit out err]} (run-knot tmp "closed" "--parent" parent-id)]
          (is (zero? exit) (str "closed --parent err=" err))
          (is (str/includes? out "Done child")
              "an archived parent still resolves and matches its child"))))))

(deftest umbrella-progress-rollup-end-to-end-test
  (testing "list/show surface the CHLD rollup, counting archived (closed) children"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella")
            parent-id    (id-of-create p-out)
            {c1-out :out} (run-knot tmp "create" "Child one" "--parent" parent-id)
            child1-id     (id-of-create c1-out)]
        (run-knot tmp "create" "Child two" "--parent" parent-id)
        ;; Closing child one archives it; the rollup must still count it.
        (run-knot tmp "close" child1-id "--summary" "shipped")
        (testing "list text: parent row shows CHLD 1/2; non-umbrella child shows -"
          (let [{:keys [exit out err]} (run-knot tmp "list")
                line (some (fn [l] (when (str/includes? l parent-id) l))
                           (str/split-lines out))]
            (is (zero? exit) (str "list err=" err))
            (is (str/includes? out "CHLD") "CHLD header surfaces when an umbrella is present")
            (is (some? line))
            (is (re-find #"\b1/2\b" line) "parent rolls up 1 of 2 children terminal")
            (let [child-line (some (fn [l] (when (str/includes? l "Child two") l))
                                   (str/split-lines out))]
              (is (some? child-line))
              (is (str/includes? child-line " - ") "non-umbrella child renders -"))))
        (testing "list --json: parent emits children_total/terminal; child omits them"
          (let [{:keys [out]} (run-knot tmp "list" "--json")
                parsed (json/parse-string (str/trim out) true)
                by-id  (into {} (map (juxt :id identity)) (:data parsed))]
            (is (= 2 (get-in by-id [parent-id :children_total])))
            (is (= 1 (get-in by-id [parent-id :children_terminal])))
            (let [child-two (some (fn [t] (when (= "Child two" (:title t)) t))
                                  (:data parsed))]
              (is (not (contains? child-two :children_total))))))
        (testing "show text: parent gets ## Children (1/2)"
          (let [{:keys [out]} (run-knot tmp "show" parent-id)]
            (is (str/includes? out "## Children (1/2)"))))
        (testing "show --json: parent emits children_total/terminal"
          (let [{:keys [out]} (run-knot tmp "show" parent-id "--json")
                parsed (json/parse-string (str/trim out) true)]
            (is (= 2 (get-in parsed [:data :children_total])))
            (is (= 1 (get-in parsed [:data :children_terminal])))))))))

(deftest show-json-end-to-end-test
  (testing "show --json emits a v0.3 success envelope wrapping the ticket"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Hello"
                                    "--external-ref" "JIRA-1")
            id   (->> (str (fs/file-name (str/trim out)))
                      (re-matches #"(.+)--hello\.md")
                      second)
            {:keys [exit out err]} (run-knot tmp "show" id "--json")]
        (is (zero? exit) (str "show --json err=" err))
        (let [trimmed (str/trim out)]
          (is (str/starts-with? trimmed "{"))
          (is (str/ends-with? trimmed "}"))
          (is (str/includes? trimmed "\"schema_version\":1"))
          (is (str/includes? trimmed "\"ok\":true"))
          (is (str/includes? trimmed (str "\"id\":\"" id "\"")))
          (is (str/includes? trimmed "\"external_refs\""))
          (is (str/includes? trimmed "\"body\"")))))))

(deftest show-json-preserves-key-order-test
  (testing "show --json keeps frontmatter keys in on-disk order even with > 8 keys"
    ;; Regression: `(into {} ordered-map)` silently rebuilds as a hash-map
    ;; once Clojure's array-map threshold (8 entries) is crossed, scrambling
    ;; the JSON key order. Drive a fully-populated ticket through `--json`
    ;; and assert the canonical key positions are strictly increasing.
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Hello"
                                    "-d" "Desc"
                                    "-p" "1"
                                    "-t" "bug"
                                    "-a" "alice"
                                    "--parent" "kno-other"
                                    "--tags" "auth,p0"
                                    "--external-ref" "JIRA-1")
            id (->> (str (fs/file-name (str/trim out)))
                    (re-matches #"(.+)--hello\.md")
                    second)
            {:keys [exit out err]} (run-knot tmp "show" id "--json")
            positions (mapv #(str/index-of out (str "\"" % "\""))
                            ["id" "status" "type" "priority" "mode"
                             "created" "updated" "assignee" "parent"
                             "tags" "external_refs"])]
        (is (zero? exit) (str "show --json err=" err))
        (is (every? some? positions)
            (str "expected all canonical keys present, got positions=" positions))
        (is (apply < positions)
            (str "JSON keys should appear in canonical on-disk order, got positions="
                 positions))))))

(deftest stderr-discipline-test
  (testing "create — data on stdout, stderr is empty on success"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "create" "Title")]
        (is (zero? exit))
        (is (not (str/blank? out)) "expected the created path on stdout")
        (is (str/blank? err) (str "expected stderr empty on success, got: " (pr-str err))))))

  (testing "show — data on stdout, stderr is empty on success"
    (with-tmp tmp
      (let [created (run-knot tmp "create" "T")
            id (->> (str (fs/file-name (str/trim (:out created))))
                    (re-matches #"(.+)--t\.md")
                    second)
            {:keys [exit out err]} (run-knot tmp "show" id)]
        (is (zero? exit))
        (is (not (str/blank? out)))
        (is (str/blank? err)))))

  (testing "ls — data on stdout, stderr is empty on success"
    (with-tmp tmp
      (run-knot tmp "create" "T1")
      (let [{:keys [exit out err]} (run-knot tmp "ls")]
        (is (zero? exit))
        (is (not (str/blank? out)))
        (is (str/blank? err)))))

  (testing "ls --json — data on stdout, stderr is empty on success"
    (with-tmp tmp
      (run-knot tmp "create" "T1")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--json")]
        (is (zero? exit))
        (is (not (str/blank? out)))
        (is (str/blank? err)))))

  (testing "show on a missing id — error on stderr, stdout is empty"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "show" "no-such-id")]
        (is (= 1 exit))
        (is (str/blank? out) (str "expected stdout empty on error, got: " (pr-str out)))
        (is (not (str/blank? err))))))

  (testing "unknown command — usage on stderr, stdout is empty"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "frobnicate")]
        (is (= 1 exit))
        (is (str/blank? out))
        (is (str/includes? err "unknown command"))))))

(deftest status-end-to-end-test
  (testing "status <id> <new-status> updates the ticket and is visible via show"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Hello")
            id (->> (str (fs/file-name (str/trim out)))
                    (re-matches #"(.+)--hello\.md")
                    second)
            {:keys [exit err]} (run-knot tmp "status" id "in_progress")]
        (is (zero? exit) (str "status err=" err))
        (let [shown (run-knot tmp "show" id "--json")]
          (is (zero? (:exit shown)))
          (is (str/includes? (:out shown) "\"status\":\"in_progress\"")))))))

(deftest start-close-reopen-end-to-end-test
  (testing "start moves a ticket to in_progress; close archives; reopen restores"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Hello")
            live-path (str/trim out)
            id        (->> (str (fs/file-name live-path))
                           (re-matches #"(.+)--hello\.md")
                           second)
            ;; start
            {:keys [exit err]} (run-knot tmp "start" id)
            _ (is (zero? exit) (str "start err=" err))
            shown1 (run-knot tmp "show" id "--json")
            _ (is (str/includes? (:out shown1) "\"status\":\"in_progress\""))
            ;; close — file should move into archive/
            {:keys [exit err]} (run-knot tmp "close" id)
            _ (is (zero? exit) (str "close err=" err))
            archive-path (str (fs/path tmp ".tickets" "archive"
                                       (fs/file-name live-path)))
            _ (is (fs/exists? archive-path)
                  (str "expected archived file at " archive-path))
            _ (is (not (fs/exists? live-path))
                  "live-directory file should be gone after close")
            shown2 (run-knot tmp "show" id "--json")
            _ (is (str/includes? (:out shown2) "\"status\":\"closed\""))
            _ (is (str/includes? (:out shown2) "\"closed\":")
                  "closed timestamp should be present after close")
            ;; reopen — file should move back to live
            {:keys [exit err]} (run-knot tmp "reopen" id)
            _ (is (zero? exit) (str "reopen err=" err))]
        (is (fs/exists? live-path) "reopened file should be back in live dir")
        (is (not (fs/exists? archive-path))
            "archive copy should be gone after reopen")
        (let [shown3 (run-knot tmp "show" id "--json")]
          (is (str/includes? (:out shown3) "\"status\":\"open\""))
          (is (not (str/includes? (:out shown3) "\"closed\":"))
              "reopen should clear :closed from frontmatter"))))))

(deftest status-missing-id-test
  (testing "status on a missing id exits non-zero with a stderr message"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "status" "no-such-id" "open")]
        (is (= 1 exit))
        (is (str/includes? err "no ticket matching"))))))

(deftest ls-default-hides-closed-test
  (testing "default ls excludes terminal-status tickets"
    (with-tmp tmp
      (run-knot tmp "create" "Live ticket")
      ;; Hand-write a closed ticket directly to disk to avoid depending on
      ;; a 'close' command (not yet implemented).
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "tmp-closedid001--closed-ticket.md"))
            (str "---\n"
                 "id: tmp-closedid001\n"
                 "status: closed\n"
                 "type: task\n"
                 "priority: 2\n"
                 "mode: hitl\n"
                 "---\n\n"
                 "# Closed ticket\n"))
      (let [{:keys [exit out err]} (run-knot tmp "ls")]
        (is (zero? exit) (str "ls err=" err))
        (is (str/includes? out "Live ticket"))
        (is (not (str/includes? out "Closed ticket"))
            "default ls should hide terminal-status tickets")))))

(deftest init-end-to-end-test
  (testing "knot init writes .knot.edn and creates the tickets dir"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "init")]
        (is (zero? exit) (str "init err=" err))
        (is (str/includes? (str/trim out) ".knot.edn"))
        (is (fs/exists? (fs/path tmp ".knot.edn")))
        (is (fs/directory? (fs/path tmp ".tickets"))))))

  (testing "knot init --tickets-dir tasks --prefix abc honors flags"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "init"
                                         "--tickets-dir" "tasks"
                                         "--prefix" "abc")]
        (is (zero? exit) (str "init err=" err))
        (is (fs/directory? (fs/path tmp "tasks")))
        (let [content (slurp (str (fs/path tmp ".knot.edn")))]
          (is (str/includes? content ":tickets-dir \"tasks\""))
          (is (str/includes? content ":prefix \"abc\""))))))

  (testing "knot init aborts when .knot.edn already exists"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit err]} (run-knot tmp "init")]
        (is (= 1 exit))
        (is (str/includes? err "already exists")))))

  (testing "knot init --force overwrites an existing .knot.edn"
    (with-tmp tmp
      (run-knot tmp "init")
      ;; Hand-edit so we can detect the overwrite
      (spit (str (fs/path tmp ".knot.edn")) "{:default-type \"feature\"}")
      (let [{:keys [exit err]} (run-knot tmp "init" "--force")]
        (is (zero? exit) (str "init --force err=" err))
        (is (str/includes? (slurp (str (fs/path tmp ".knot.edn")))
                           ":default-priority")
            "stub should be back after --force")))))

(deftest create-mode-shortcut-flags-removed-test
  ;; `--mode <value>` is the only path to set the mode on `knot create`.
  ;; The legacy `--afk` and `--hitl` shortcuts have been removed because
  ;; they baked canonical mode names into CLI parsing (a project that
  ;; customizes :modes — e.g. ["solo" "team"] — would expose shortcuts
  ;; referencing modes it does not have).
  ;;
  ;; `:create` carries `:restrict? true` so the parser rejects the removed
  ;; flags loudly rather than silently absorbing them. A user with stale
  ;; muscle memory typing `--afk` gets a clear unknown-option error, not a
  ;; quietly-wrong ticket whose mode falls through to the default.
  (testing "--afk is rejected as an unknown option"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "create" "Job" "--afk")]
        (is (= 1 exit) (str "expected exit 1, got " exit "; out=" out))
        (is (str/includes? err "Unknown option")
            "stderr must name the unknown-option failure")
        (is (re-find #"(?i)afk" err)
            "stderr must name the offending flag"))))

  (testing "--hitl is rejected as an unknown option"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "create" "Job" "--hitl")]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (str/includes? err "Unknown option"))
        (is (re-find #"(?i)hitl" err)))))

  (testing "--mode hitl still sets the mode (sanity check that --mode works)"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "Hitl job" "--mode" "hitl")]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (str/includes? text "mode: hitl"))))))

  (testing "knot serve is no longer a command"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "serve" "--help")]
        (is (= 1 exit))
        (is (str/includes? err "unknown command: serve")))
      (let [{:keys [exit err]} (run-knot tmp "help" "serve")]
        (is (= 1 exit))
        (is (str/includes? err "unknown command: serve")))))

  (testing "knot create --help still works with :restrict? true"
    ;; The help router intercepts --help before parse-args runs, so
    ;; restrict-mode rejection does not block discoverability.
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "create" "--help")]
        (is (zero? exit) (str "help err=" err))
        (is (str/includes? out "--mode")
            "--mode is still advertised as the canonical entry point")
        (is (not (re-find #"--afk\b" out))
            "help text must not advertise --afk")
        (is (not (re-find #"--hitl\b" out))
            "help text must not advertise --hitl")
        (is (not (re-find #"(?i)shortcut for --mode" out))
            "help text must not describe any --mode shortcut")))))

(deftest create-body-flags-with-dash-prefixed-values-end-to-end-test
  (testing "--description and --design accept dash-prefixed values"
    ;; Regression: babashka.cli mis-parsed body-section flag values whose
    ;; first token began with `-`, treating each whitespace-split fragment
    ;; as its own flag and (depending on neighbouring flags) either crashing
    ;; or silently writing garbage. `--description / --design` must consume
    ;; their next argv slot verbatim. (`--acceptance` is no longer a body
    ;; flag in v0.3 — see the structured-frontmatter sub-test below.)
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "T"
                      "--description" "- desc bullet"
                      "--design"      "- design bullet")]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (str/includes? text "## Description"))
          (is (str/includes? text "- desc bullet"))
          (is (str/includes? text "## Design"))
          (is (str/includes? text "- design bullet"))))))

  (testing "ordinary flags still parse identically when mixed with body flags"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "T"
                      "--priority" "1"
                      "--type"     "bug"
                      "--tags"     "auth,p0"
                      "--acceptance" "Ship it")]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (str/includes? text "priority: 1"))
          (is (str/includes? text "type: bug"))
          (is (str/includes? text "- auth"))
          (is (str/includes? text "- p0"))
          (is (str/includes? text "- title: Ship it")
              "acceptance is stored as a frontmatter list of {title done} maps")
          (is (str/includes? text "  done: false")))))))

(deftest mode-missing-on-legacy-tickets-test
  (testing "tickets without :mode load and behave leniently"
    ;; Legacy tickets predating the :mode field must continue to work:
    ;; show/ls/ready treat them as 'unfiltered' rather than rewriting or
    ;; rejecting them. A future change adding `(or mode default)` somewhere
    ;; on the load path would silently mutate these files; this test
    ;; locks in lenient handling.
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      ;; Hand-write a ticket with no :mode key in frontmatter.
      (spit (str (fs/path tmp ".tickets" "tmp-noModeId01--no-mode.md"))
            (str "---\n"
                 "id: tmp-noModeId01\n"
                 "title: No mode\n"
                 "status: open\n"
                 "type: task\n"
                 "priority: 2\n"
                 "---\n"))
      (testing "show works and does not invent a :mode line"
        (let [{:keys [exit out]} (run-knot tmp "show" "tmp-noModeId01")]
          (is (zero? exit))
          (is (str/includes? out "title: No mode"))
          (is (not (re-find #"(?m)^mode: " out))
              "show output must not synthesize a mode line absent from disk")))
      (testing "ls includes the mode-less ticket by default"
        (let [{:keys [exit out]} (run-knot tmp "ls")]
          (is (zero? exit))
          (is (str/includes? out "No mode"))))
      (testing "ls --mode afk excludes the mode-less ticket"
        (let [{:keys [exit out]} (run-knot tmp "ls" "--mode" "afk")]
          (is (zero? exit))
          (is (not (str/includes? out "No mode"))
              "explicit --mode afk filter must not match a ticket with no :mode")))
      (testing "ready includes the mode-less ticket (no deps, non-terminal)"
        (let [{:keys [exit out]} (run-knot tmp "ready")]
          (is (zero? exit))
          (is (str/includes? out "No mode"))))
      (testing "the on-disk file is unchanged after these reads"
        (let [path (fs/path tmp ".tickets" "tmp-noModeId01--no-mode.md")]
          (is (not (str/includes? (slurp (str path)) "mode:"))
              "no mode key should have been written to the file"))))))

(deftest config-flows-into-create-test
  (testing ".knot.edn :default-type and :default-priority show up in created tickets"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:default-type "feature"
                     :default-priority 0}))
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "create" "Configured")]
        (is (zero? exit) (str "create err=" err))
        (let [path  (str/trim out)
              text  (slurp path)]
          (is (str/includes? text "type: feature")
              "config :default-type should override the hardcoded default")
          (is (str/includes? text "priority: 0")
              "config :default-priority should override the hardcoded default")))))

  (testing "custom :tickets-dir from .knot.edn is honored on create"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:tickets-dir "tasks"}))
      (fs/create-dirs (fs/path tmp "tasks"))
      (let [{:keys [exit out err]} (run-knot tmp "create" "Routed")]
        (is (zero? exit) (str "create err=" err))
        (is (str/starts-with? (str/trim out)
                              (str (fs/path (fs/canonicalize tmp) "tasks")
                                   java.io.File/separator))
            "ticket should be written under the configured tickets-dir"))))

  (testing "invalid .knot.edn fails fast with a clear stderr error"
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:default-priority "high"}))
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "create" "X")]
        (is (= 1 exit))
        (is (str/includes? err "default-priority"))))))

(deftest dep-undep-end-to-end-test
  (testing "dep adds to :deps, undep removes; cycle add is rejected with stderr"
    (with-tmp tmp
      (let [a-out (run-knot tmp "create" "Alpha")
            b-out (run-knot tmp "create" "Beta")
            a-id  (id-from-create-out (:out a-out) "alpha")
            b-id  (id-from-create-out (:out b-out) "beta")
            ;; happy path: a depends on b
            dep1  (run-knot tmp "dep" a-id b-id)
            shown (run-knot tmp "show" a-id)]
        (is (zero? (:exit dep1)) (str "dep err=" (:err dep1)))
        (is (str/includes? (:out shown) (str "- " b-id))
            "show output should list b under :deps")

        ;; cycle: b depends on a → reject
        (let [{:keys [exit err]} (run-knot tmp "dep" b-id a-id)]
          (is (= 1 exit))
          (is (str/includes? err "cycle"))
          (is (str/includes? err a-id))
          (is (str/includes? err b-id)))

        ;; the rejected edge must not have been written
        (let [shown-b (run-knot tmp "show" b-id)]
          (is (not (str/includes? (:out shown-b) "## Blockers"))
              "rejected dep must not be persisted (b has no :deps)")
          (is (not (str/includes? (:out shown-b) "deps:"))
              "b's frontmatter must not contain a :deps key"))

        ;; undep removes the edge
        (let [{:keys [exit]} (run-knot tmp "undep" a-id b-id)
              shown-a (run-knot tmp "show" a-id)]
          (is (zero? exit))
          (is (not (str/includes? (:out shown-a) "## Blockers"))
              "undep should drop the only :deps entry"))))))

(deftest dep-tree-end-to-end-test
  (testing "dep tree renders ASCII; --json emits a nested object"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta")) "beta")
            _    (run-knot tmp "dep" a-id b-id)
            text (run-knot tmp "dep" "tree" a-id)
            json (run-knot tmp "dep" "tree" a-id "--json")]
        (is (zero? (:exit text)))
        (is (str/includes? (:out text) "└──"))
        (is (str/includes? (:out text) "Alpha"))
        (is (str/includes? (:out text) "Beta"))
        (is (zero? (:exit json)))
        (is (str/starts-with? (str/trim (:out json)) "{"))
        (is (str/includes? (:out json) "\"schema_version\":1"))
        (is (str/includes? (:out json) "\"ok\":true"))
        (is (str/includes? (:out json) (str "\"id\":\"" a-id "\"")))
        (is (str/includes? (:out json) (str "\"id\":\"" b-id "\"")))))))

(deftest check-detects-hand-edited-cycle-test
  (testing "knot check on a hand-edited cycle: exit 1, dep_cycle row in stdout"
    ;; The CLI rejects cycle-creating `dep` adds, so the only way to land
    ;; one is to bypass it by editing the file directly. `knot check`
    ;; subsumes the role formerly held by `knot dep cycle`.
    (with-tmp tmp
      (let [a-out  (run-knot tmp "create" "Alpha")
            b-out  (run-knot tmp "create" "Beta")
            a-id   (id-from-create-out (:out a-out) "alpha")
            b-id   (id-from-create-out (:out b-out) "beta")
            _      (run-knot tmp "dep" a-id b-id)
            b-path (str/trim (:out b-out))
            [before after] (str/split (slurp b-path) #"---\n" 2)
            _ (spit b-path (str before "---\ndeps:\n  - " a-id "\n" after))
            {:keys [exit out err]} (run-knot tmp "check")]
        (is (= 1 exit) "cycle present -> exit 1")
        (is (str/blank? err) "issues land on stdout, not stderr")
        (is (str/includes? out "dep_cycle"))
        (is (str/includes? out a-id))
        (is (str/includes? out b-id))))))

(deftest ready-blocked-end-to-end-test
  (testing "ready surfaces unblocked tickets; blocked surfaces tickets with open deps"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha task")) "alpha-task")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta task")) "beta-task")
            _    (run-knot tmp "dep" a-id b-id)
            ready   (run-knot tmp "ready")
            blocked (run-knot tmp "blocked")]
        (is (zero? (:exit ready)))
        (is (str/includes? (:out ready) "Beta task")
            "Beta has no deps → ready")
        (is (not (str/includes? (:out ready) "Alpha task"))
            "Alpha is blocked by Beta → not ready")
        (is (zero? (:exit blocked)))
        (is (str/includes? (:out blocked) "Alpha task"))
        (is (not (str/includes? (:out blocked) "Beta task")))))))

(deftest ls-filter-flags-end-to-end-test
  (testing "ls --mode afk filters out hitl tickets"
    (with-tmp tmp
      (run-knot tmp "create" "Afk job"  "--mode" "afk")
      (run-knot tmp "create" "Hitl job" "--mode" "hitl")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--mode" "afk")]
        (is (zero? exit) (str "ls err=" err))
        (is (str/includes? out "Afk job"))
        (is (not (str/includes? out "Hitl job"))))))

  (testing "ls --status open --mode afk ANDs the filters"
    (with-tmp tmp
      (run-knot tmp "create" "Afk open"  "--mode" "afk")
      (run-knot tmp "create" "Hitl open" "--mode" "hitl")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--status" "open"
                                             "--mode" "afk")]
        (is (zero? exit) (str "ls err=" err))
        (is (str/includes? out "Afk open"))
        (is (not (str/includes? out "Hitl open"))))))

  (testing "ls --type bug filters by type"
    (with-tmp tmp
      (run-knot tmp "create" "A bug"     "-t" "bug")
      (run-knot tmp "create" "A feature" "-t" "feature")
      (let [{:keys [out]} (run-knot tmp "ls" "--type" "bug")]
        (is (str/includes? out "A bug"))
        (is (not (str/includes? out "A feature"))))))

  (testing "ls --status closed surfaces archived tickets"
    (with-tmp tmp
      (run-knot tmp "create" "Live one")
      (let [created (run-knot tmp "create" "Will close")
            id      (id-from-create-out (:out created) "will-close")
            _       (run-knot tmp "close" id)
            {:keys [out]} (run-knot tmp "ls" "--status" "closed")]
        (is (str/includes? out "Will close"))
        (is (not (str/includes? out "Live one")))))))

(deftest ls-priority-filter-end-to-end-test
  (testing "ls --priority N scopes results to tickets with that priority"
    (with-tmp tmp
      (run-knot tmp "create" "Top one"  "-p" "0")
      (run-knot tmp "create" "Mid one"  "-p" "2")
      (run-knot tmp "create" "Mid two"  "-p" "2")
      (let [{:keys [exit out err]} (run-knot tmp "ls" "--priority" "0")]
        (is (zero? exit) (str "ls --priority 0 err=" err))
        (is (str/includes? out "Top one"))
        (is (not (str/includes? out "Mid one")))
        (is (not (str/includes? out "Mid two"))))))

  (testing "ls --priority 5 rejects out-of-range with a clear message"
    (with-tmp tmp
      (run-knot tmp "create" "Anything")
      (let [{:keys [exit err]} (run-knot tmp "ls" "--priority" "5")]
        (is (= 1 exit) "out-of-range priority must exit non-zero")
        (is (str/includes? err "--priority")
            "error message must name the offending flag")
        (is (str/includes? err "0..4")
            "error message must spell out the allowed range"))))

  (testing "--priority works on ready/blocked/closed/prime in addition to ls"
    (with-tmp tmp
      (run-knot tmp "create" "Top one" "-p" "0")
      (run-knot tmp "create" "Mid one" "-p" "2")
      (testing "ready"
        (let [{:keys [out]} (run-knot tmp "ready" "--priority" "0")]
          (is (str/includes? out "Top one"))
          (is (not (str/includes? out "Mid one")))))
      (testing "closed"
        (let [{:keys [out]} (run-knot tmp "closed" "--priority" "0")]
          ;; no closed tickets — just smoke-test that --priority is accepted
          (is (string? out))))
      (testing "blocked"
        (let [{:keys [exit]} (run-knot tmp "blocked" "--priority" "0")]
          (is (zero? exit))))
      (testing "prime"
        (let [{:keys [out]} (run-knot tmp "prime" "--priority" "0")]
          (is (str/includes? out "Top one"))
          (is (not (str/includes? out "Mid one")))))
      (testing "out-of-range is rejected on every command"
        (doseq [cmd ["ready" "blocked" "closed" "prime"]]
          (let [{:keys [exit err]} (run-knot tmp cmd "--priority" "5")]
            (is (= 1 exit) (str cmd " must reject --priority 5"))
            (is (str/includes? err "0..4") (str cmd " err=" err)))))))

  (testing "ls --priority N --priority M enumerates (set union)"
    (with-tmp tmp
      (run-knot tmp "create" "Top one" "-p" "0")
      (run-knot tmp "create" "Mid one" "-p" "2")
      (run-knot tmp "create" "Low one" "-p" "4")
      (let [{:keys [out]} (run-knot tmp "ls"
                                    "--priority" "0"
                                    "--priority" "2")]
        (is (str/includes? out "Top one"))
        (is (str/includes? out "Mid one"))
        (is (not (str/includes? out "Low one")))))))

(deftest ready-mode-filter-end-to-end-test
  (testing "ready --mode afk hides hitl tickets even when ready"
    (with-tmp tmp
      (run-knot tmp "create" "Afk job"  "--mode" "afk")
      (run-knot tmp "create" "Hitl job" "--mode" "hitl")
      (let [{:keys [exit out err]} (run-knot tmp "ready" "--mode" "afk")]
        (is (zero? exit) (str "ready err=" err))
        (is (str/includes? out "Afk job"))
        (is (not (str/includes? out "Hitl job"))))))

  (testing "ready --mode afk --limit caps after filtering"
    (with-tmp tmp
      (run-knot tmp "create" "Hitl one"   "--mode" "hitl")
      (run-knot tmp "create" "Hitl two"   "--mode" "hitl")
      (run-knot tmp "create" "Afk one"    "--mode" "afk")
      (run-knot tmp "create" "Afk two"    "--mode" "afk")
      (run-knot tmp "create" "Afk three"  "--mode" "afk")
      (let [{:keys [exit out]} (run-knot tmp "ready" "--mode" "afk"
                                         "--limit" "2")
            afk-hits  (count (re-seq #"Afk " out))
            hitl-hits (count (re-seq #"Hitl " out))]
        (is (zero? exit))
        (is (= 2 afk-hits))
        (is (zero? hitl-hits))))))

(deftest closed-end-to-end-test
  (testing "closed lists terminal tickets, closed --limit caps to newest"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta"))  "beta")
            c-id (id-from-create-out (:out (run-knot tmp "create" "Gamma")) "gamma")
            _    (run-knot tmp "close" a-id)
            ;; Sleep a real wall-clock millisecond between closes — store/save!
            ;; uses Instant/now when :now is not threaded in. The integration
            ;; harness invokes a fresh JVM per command, so this is the only way
            ;; to differentiate :closed timestamps.
            _    (Thread/sleep 5)
            _    (run-knot tmp "close" b-id)
            _    (Thread/sleep 5)
            _    (run-knot tmp "close" c-id)
            {full :out :as full-result} (run-knot tmp "closed")
            {capped :out} (run-knot tmp "closed" "--limit" "2")]
        (is (zero? (:exit full-result)))
        (is (str/includes? full "Alpha"))
        (is (str/includes? full "Beta"))
        (is (str/includes? full "Gamma"))
        ;; --limit 2 keeps the two most-recently closed (Beta, Gamma)
        (is (str/includes? capped "Gamma"))
        (is (str/includes? capped "Beta"))
        (is (not (str/includes? capped "Alpha"))))))

  (testing "closed --json returns a v0.3 success-envelope wrapping a JSON array"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            _    (run-knot tmp "close" a-id)
            {:keys [out]} (run-knot tmp "closed" "--json")]
        (is (str/starts-with? (str/trim out) "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":["))
        (is (str/includes? out "\"status\":\"closed\"")))))

  (testing "closed --mode filters by mode"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Afk ticket" "--mode" "afk")) "afk-ticket")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Hitl ticket" "--mode" "hitl")) "hitl-ticket")
            _ (run-knot tmp "close" a-id)
            _ (run-knot tmp "close" b-id)
            {:keys [exit out err]} (run-knot tmp "closed" "--mode" "afk")]
        (is (zero? exit) (str "closed --mode err=" err))
        (is (str/includes? out "Afk ticket"))
        (is (not (str/includes? out "Hitl ticket"))
            "hitl-mode closed ticket filtered out by --mode afk"))))

  (testing "closed --type filters by type"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "A bug" "-t" "bug")) "a-bug")
            b-id (id-from-create-out (:out (run-knot tmp "create" "A task" "-t" "task")) "a-task")
            _ (run-knot tmp "close" a-id)
            _ (run-knot tmp "close" b-id)
            {:keys [exit out err]} (run-knot tmp "closed" "--type" "bug")]
        (is (zero? exit) (str "closed --type err=" err))
        (is (str/includes? out "A bug"))
        (is (not (str/includes? out "A task"))
            "task-type closed ticket filtered out by --type bug"))))

  (testing "contradictory filter yields empty `data` array, not an error"
    ;; Pins the v0.3 contract: contradictory filters are valid and return
    ;; []. `closed --status open` is the canonical case — it cannot match
    ;; any terminal ticket, so the JSON envelope must still be ok=true with
    ;; data=[]. Earlier surfaces rejected this combination at parse time.
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Live")) "live")
            _ (run-knot tmp "close" a-id)
            {:keys [exit out err]} (run-knot tmp "closed" "--status" "open" "--json")]
        (is (zero? exit) (str "closed --status open --json err=" err))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"data\":[]")
            "empty result renders as data=[], not as an error envelope")))))

(deftest blocked-filter-flags-end-to-end-test
  (testing "blocked --mode filters by mode"
    (with-tmp tmp
      (let [dep-id  (id-from-create-out (:out (run-knot tmp "create" "Dep")) "dep")
            afk-id  (id-from-create-out (:out (run-knot tmp "create" "Afk blocked" "--mode" "afk")) "afk-blocked")
            hitl-id (id-from-create-out (:out (run-knot tmp "create" "Hitl blocked" "--mode" "hitl")) "hitl-blocked")
            _ (run-knot tmp "dep" afk-id dep-id)
            _ (run-knot tmp "dep" hitl-id dep-id)
            {:keys [exit out err]} (run-knot tmp "blocked" "--mode" "afk")]
        (is (zero? exit) (str "blocked --mode err=" err))
        (is (str/includes? out "Afk blocked"))
        (is (not (str/includes? out "Hitl blocked"))
            "hitl-mode blocked ticket filtered out by --mode afk"))))

  (testing "blocked --type filters by type"
    (with-tmp tmp
      (let [dep-id  (id-from-create-out (:out (run-knot tmp "create" "Dep")) "dep")
            bug-id  (id-from-create-out (:out (run-knot tmp "create" "A bug" "-t" "bug")) "a-bug")
            task-id (id-from-create-out (:out (run-knot tmp "create" "A task" "-t" "task")) "a-task")
            _ (run-knot tmp "dep" bug-id dep-id)
            _ (run-knot tmp "dep" task-id dep-id)
            {:keys [exit out err]} (run-knot tmp "blocked" "--type" "bug")]
        (is (zero? exit) (str "blocked --type err=" err))
        (is (str/includes? out "A bug"))
        (is (not (str/includes? out "A task"))
            "task-type blocked ticket filtered out by --type bug")))))

(deftest ls-limit-end-to-end-test
  (testing "list --limit caps the row count"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (run-knot tmp "create" "Beta")
      (run-knot tmp "create" "Gamma")
      (let [{:keys [exit out err]} (run-knot tmp "list" "--limit" "2")
            ;; Count title-hits rather than id-row prefix — the project prefix
            ;; is derived from the temp dir name, not "kno-".
            title-hits (count (filter #(str/includes? out %) ["Alpha" "Beta" "Gamma"]))]
        (is (zero? exit) (str "list --limit err=" err))
        (is (= 2 title-hits) "--limit 2 shows exactly 2 of the 3 tickets")))))

(deftest prime-filter-all-sections-end-to-end-test
  (testing "prime --type filters in_progress section"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "A bug" "-t" "bug")) "a-bug")
            b-id (id-from-create-out (:out (run-knot tmp "create" "A task" "-t" "task")) "a-task")
            _ (run-knot tmp "start" a-id)
            _ (run-knot tmp "start" b-id)
            {:keys [exit out err]} (run-knot tmp "prime" "--type" "bug")]
        (is (zero? exit) (str "prime --type err=" err))
        (is (str/includes? out "A bug") "bug ticket surfaces in output")
        (is (not (str/includes? out "A task"))
            "task-type ticket filtered out of in_progress section"))))

  (testing "prime --type filters recently_closed section"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "A bug" "-t" "bug")) "a-bug")
            b-id (id-from-create-out (:out (run-knot tmp "create" "A task" "-t" "task")) "a-task")
            _ (run-knot tmp "close" a-id)
            _ (run-knot tmp "close" b-id)
            {:keys [exit out err]} (run-knot tmp "prime" "--type" "bug")]
        (is (zero? exit) (str "prime --type recently_closed err=" err))
        (is (str/includes? out "A bug") "bug ticket surfaces in recently_closed")
        (is (not (str/includes? out "A task"))
            "task-type ticket filtered out of recently_closed section")))))

(deftest prime-corrupt-ticket-end-to-end-test
  ;; One unparseable ticket file must not make prime report that the
  ;; project is missing: prime still renders from the tickets that parse,
  ;; names the bad file, and keeps the SessionStart exit-0 contract.
  (let [seed! (fn [tmp]
                (run-knot tmp "init" "--prefix" "kno")
                (run-knot tmp "create" "Good one")
                (let [bad-id (id-of-create (:out (run-knot tmp "create" "Will be corrupt")))
                      bad    (first (fs/glob (fs/path tmp ".tickets") (str bad-id "--*.md")))]
                  (spit (str bad) "---\nid: [unclosed\ntitle: \"broken\n---\nbody\n")
                  (str (fs/file-name bad))))]
    (testing "text: the project is found and the bad file is named"
      (with-tmp tmp
        (let [bad-name (seed! tmp)
              {:keys [exit out err]} (run-knot tmp "prime")]
          (is (zero? exit) (str "prime err=" err))
          (is (not (str/includes? out "No Knot project was discovered")))
          (is (str/includes? out "prefix: kno"))
          (is (str/includes? out "live: 1"))
          (is (str/includes? out "Good one"))
          (is (str/includes? out bad-name)))))

    (testing "--json: ok envelope with project.parse_errors naming the bad file"
      (with-tmp tmp
        (let [bad-name (seed! tmp)
              {:keys [exit out err]} (run-knot tmp "prime" "--json")
              {:keys [ok data]} (json/parse-string (str/trim out) true)
              project (:project data)]
          (is (zero? exit) (str "prime --json err=" err))
          (is (true? ok))
          (is (true? (:found project)))
          (is (= "kno" (:prefix project)))
          (is (= 1 (:live_count project)))
          (is (= 1 (count (:parse_errors project))))
          (let [{:keys [path message]} (first (:parse_errors project))]
            (is (fs/absolute? path) "ADR 0016: JSON paths are absolute")
            (is (str/ends-with? path bad-name))
            (is (not (str/blank? message)))))))

    (testing "--json: a project whose tickets all parse reports parse_errors []"
      (with-tmp tmp
        (run-knot tmp "create" "Good one")
        (let [{:keys [out]} (run-knot tmp "prime" "--json")]
          (is (= [] (get-in (json/parse-string (str/trim out) true)
                            [:data :project :parse_errors]))))))

    (testing "--json survives the fallback: an unresolvable --parent answers with the no-project envelope"
      (with-tmp tmp
        (run-knot tmp "create" "Some ticket")
        (let [{:keys [exit out]} (run-knot tmp "prime" "--json" "--parent" "kno-ghost")
              {:keys [ok data]} (json/parse-string (str/trim out) true)]
          (is (zero? exit))
          (is (true? ok))
          (is (false? (get-in data [:project :found])))
          (is (not (contains? (:project data) :parse_errors))))))))

(deftest prime-config-error-end-to-end-test
  ;; A project whose .knot.edn fails to load is still a project: prime
  ;; names the load error and points at `knot check`, never at `knot init`,
  ;; and keeps the SessionStart exit-0 contract.
  (let [seed! (fn [tmp]
                (run-knot tmp "init" "--prefix" "kno")
                (spit (str (fs/path tmp ".knot.edn")) "{:terminal-statuses #{}}"))]
    (testing "text: says the config failed to load and gives the loader's message"
      (with-tmp tmp
        (seed! tmp)
        (let [{:keys [exit out err]} (run-knot tmp "prime")]
          (is (zero? exit) (str "prime err=" err))
          (is (str/includes? out ".knot.edn failed to load"))
          (is (str/includes? out ":terminal-statuses must name at least one status"))
          (is (str/includes? out "knot check"))
          (is (not (str/includes? out "knot init"))))))

    (testing "--json: ok envelope, found true, config_error set, no parse_errors"
      (with-tmp tmp
        (seed! tmp)
        (let [{:keys [exit out err]} (run-knot tmp "prime" "--json")
              {:keys [ok data]} (json/parse-string (str/trim out) true)
              project (:project data)]
          (is (zero? exit) (str "prime --json err=" err))
          (is (true? ok))
          (is (true? (:found project)))
          (is (str/includes? (:config_error project)
                             ":terminal-statuses must name at least one status"))
          (is (= 0 (:live_count project)))
          (is (= 0 (:archive_count project)))
          (is (not (contains? project :parse_errors))))))

    (testing "--json --parent: the config error wins over the unresolvable parent"
      (with-tmp tmp
        (seed! tmp)
        (let [{:keys [exit out]} (run-knot tmp "prime" "--json" "--parent" "kno-ghost")
              {:keys [data]} (json/parse-string (str/trim out) true)]
          (is (zero? exit))
          (is (true? (get-in data [:project :found])))
          (is (string? (get-in data [:project :config_error]))))))))

(deftest unparseable-ticket-skipped-end-to-end-test
  ;; One unparseable ticket file must not take down reads and plain edits
  ;; of other tickets: they skip it, warn once naming it when they read it,
  ;; and print what they would print with the file removed. A write that
  ;; must read every ticket to decide refuses instead.
  ;; Each skipping command runs in two copies of one project, the second
  ;; without the bad file, and the stdouts are compared with each root masked.
  (let [bad-text "---\nid: kno-01zzzzzzzzzz\ntitle: [broken\n---\nbody\n"
        seed!    (fn [tmp bad-name]
                   (run-knot tmp "init" "--prefix" "kno")
                   (let [ids (mapv #(id-of-create (:out (run-knot tmp "create" %)))
                                   ["Alpha" "Beta" "Gamma"])
                         clean (fs/path tmp "clean")
                         dirty (fs/path tmp "dirty")]
                     (fs/create-dirs clean)
                     (fs/copy-tree (fs/path tmp ".tickets") (fs/path clean ".tickets"))
                     (fs/copy (fs/path tmp ".knot.edn") (fs/path clean ".knot.edn"))
                     (fs/copy-tree clean dirty)
                     (spit (str (fs/path dirty ".tickets" bad-name)) bad-text)
                     {:ids ids :clean (str clean) :dirty (str dirty)}))
        warnings (fn [err bad-name]
                   (filter #(and (str/includes? % "unparseable") (str/includes? % bad-name))
                           (str/split-lines err)))
        compare! (fn [{:keys [clean dirty]} bad-name expect-warning? args]
                   (let [c (apply run-knot clean args)
                         d (apply run-knot dirty args)
                         label (str/join " " args)]
                     (is (= (:exit c) (:exit d)) (str label " err=" (:err d)))
                     (is (= (str/replace (:out c) clean "<root>")
                            (str/replace (:out d) dirty "<root>"))
                         label)
                     (when expect-warning?
                       (is (= 1 (count (warnings (:err d) bad-name)))
                           (str label " err=" (:err d))))))]
    (testing "a file named for an id: reads and plain edits skip it, and each that reads the corpus warns once"
      (with-tmp tmp
        (let [bad "kno-01zzzzzzzzzz--broken.md"
              {[a b c] :ids :as p} (seed! tmp bad)]
          (doseq [args [["ls"] ["ls" "--json"] ["ready"] ["ready" "--json"]
                        ["blocked"] ["closed"] ["show" a] ["show" a "--json"]
                        ["dep" "tree" a] ["dep" "tree" a "--json"]
                        ["undep" a b] ["status" a "open"] ["reopen" a]
                        ["update" a "--status" "open"]]]
            (compare! p bad (not= "undep" (first args)) args)))))

    (testing "a write that must read every ticket refuses, names the file and writes nothing"
      (doseq [bad ["kno-01zzzzzzzzzz--broken.md" "broken.md"]]
        (with-tmp tmp
          (let [{[a b c] :ids :keys [dirty]} (seed! tmp bad)
                bad-path (fs/path dirty ".tickets" bad)
                aside    (fs/path dirty "aside.md")
                _        (fs/move bad-path aside)
                _        (run-knot dirty "defer" b)
                _        (fs/move aside bad-path)
                snapshot #(mapv (fn [f] [(str f) (slurp (str f))])
                                (sort (fs/glob dirty ".tickets/**.md")))
                before   (snapshot)]
            (doseq [args [["dep" a c] ["start" a] ["close" a] ["status" a "closed"]
                          ["update" a "--status" "in_progress"]
                          ["update" a "--status" "closed"] ["defer" a] ["defer" a c]
                          ["undefer" b] ["reopen" b] ["status" b "open"]
                          ["delete" c] ["delete" c "--cascade"]]]
              (let [r     (apply run-knot dirty args)
                    label (str bad ": " (str/join " " args))]
                (is (= 1 (:exit r)) (str label " out=" (:out r) " err=" (:err r)))
                (is (str/includes? (:err r) bad) (str label " err=" (:err r)))
                (is (str/includes? (:err r) "knot check") (str label " err=" (:err r)))
                (is (= before (snapshot)) (str label ": no ticket file changes"))))
            (let [r   (run-knot dirty "close" a "--json")
                  env (json/parse-string (str/trim (:out r)) true)]
              (is (= 1 (:exit r)))
              (is (= "invalid_argument" (get-in env [:error :code])) (:out r))
              (is (str/includes? (get-in env [:error :message]) bad) (:out r)))))))

    (testing "a file not named for an id: commands that resolve an id skip it and warn once"
      (with-tmp tmp
        (let [bad "broken.md"
              {[a b] :ids :as p} (seed! tmp bad)]
          (doseq [args [["show" a] ["update" a "--add-tag" "x"] ["add-note" a "hi"]
                        ["link" a b] ["unlink" a b]]]
            (compare! p bad true args)))))

    (testing "a command naming the unparseable ticket itself still fails"
      (with-tmp tmp
        (let [{:keys [dirty]} (seed! tmp "kno-01zzzzzzzzzz--broken.md")]
          (doseq [input ["kno-01zzzzzzzzzz" "01zzzz"]]
            (is (= 1 (:exit (run-knot dirty "show" input))) input))))
      (with-tmp tmp
        (let [{:keys [dirty]} (seed! tmp "broken.md")]
          (is (= 1 (:exit (run-knot dirty "show" "kno-01zzzzzzzzzz")))
              "a file not named for an id: its id resolves to nothing"))))

    (testing "a partial id matching a ticket and the unparseable file is ambiguous: nothing is written"
      (with-tmp tmp
        (let [{[a] :ids :keys [dirty]} (seed! tmp "broken.md")
              partial (subs a 0 (- (count a) 2))
              bad-id  (str partial (if (str/ends-with? a "zz") "yy" "zz"))
              _       (fs/delete (fs/path dirty ".tickets" "broken.md"))
              _       (spit (str (fs/path dirty ".tickets" (str bad-id "--broken.md"))) bad-text)
              before  (mapv (comp slurp str) (sort (fs/glob dirty ".tickets/**.md")))
              closed  (run-knot dirty "close" partial)
              shown   (run-knot dirty "show" partial "--json")
              env     (json/parse-string (str/trim (:out shown)) true)]
          (is (= 1 (:exit closed)) (:err closed))
          (is (= before (mapv (comp slurp str) (sort (fs/glob dirty ".tickets/**.md"))))
              "no ticket file changes")
          (is (= 1 (:exit shown)))
          (is (= "ambiguous_id" (get-in env [:error :code])) (:out shown))
          (is (= #{a bad-id} (set (get-in env [:error :candidates]))) (:out shown)))))

    (testing "check and prime keep their reports and print no skip warning"
      (with-tmp tmp
        (let [bad "kno-01zzzzzzzzzz--broken.md"
              {:keys [dirty]} (seed! tmp bad)
              chk   (run-knot dirty "check" "--json")
              prime (run-knot dirty "prime" "--json")]
          (is (= 1 (:exit chk)))
          (is (some #(= "frontmatter_parse_error" (:code %))
                    (get-in (json/parse-string (str/trim (:out chk)) true) [:data :issues])))
          (is (empty? (warnings (:err chk) bad)) (:err chk))
          (is (zero? (:exit prime)) (:err prime))
          (is (= 1 (count (get-in (json/parse-string (str/trim (:out prime)) true)
                                  [:data :project :parse_errors]))))
          (is (empty? (warnings (:err prime) bad)) (:err prime)))))

    (testing "prime --parent resolving past a file not named for an id prints no skip warning"
      (with-tmp tmp
        (let [{[a] :ids :keys [dirty]} (seed! tmp "broken.md")
              prime (run-knot dirty "prime" "--parent" a)]
          (is (zero? (:exit prime)))
          (is (empty? (warnings (:err prime) "broken.md")) (:err prime)))))))

(deftest write-over-unparseable-ticket-refuses-end-to-end-test
  ;; A write that certifies an absence (no open child, no referrer) must
  ;; not certify it over a ticket file it could not read.
  (testing "close refuses an in-progress parent whose child's file does not parse"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [p      (id-of-create (:out (run-knot tmp "create" "Parent")))
            c-path (str/trim (:out (run-knot tmp "create" "Child" "--parent" p)))
            _      (run-knot tmp "start" p "--force")
            _      (spit c-path (str "---\nid: [x\nparent: " p "\n---\n"))
            before (mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md")))
            r      (run-knot tmp "close" p)]
        (is (= 1 (:exit r)) (:err r))
        (is (str/includes? (:err r) (str (fs/file-name c-path))) (:err r))
        (is (= before (mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md"))))
            "the parent stays live and unchanged"))))
  (testing "delete refuses a ticket an unparseable ticket depends on"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [x      (id-of-create (:out (run-knot tmp "create" "X")))
            y-path (str/trim (:out (run-knot tmp "create" "Y" "--dep" x)))
            _      (spit y-path (str/replace (slurp y-path) #"(?m)^id: .*$" "id: [broken"))
            before (mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md")))
            r      (run-knot tmp "delete" x)]
        (is (= 1 (:exit r)) (:err r))
        (is (str/includes? (:err r) (str (fs/file-name y-path))) (:err r))
        (is (= before (mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md"))))
            "X is not deleted")))))

(deftest ticket-file-without-frontmatter-is-unparseable-end-to-end-test
  ;; A file whose frontmatter knot cannot find must count as unparseable,
  ;; not as a ticket with no fields that close's open-children check passes over.
  (doseq [[shape mangle] [["CRLF line endings" #(str/replace % "\n" "\r\n")]
                          ["a byte-order mark" #(str "\uFEFF" %)]
                          ["a leading blank line" #(str "\n" %)]
                          ["no content" (constantly "")]]]
    (testing (str "close refuses a parent whose child's file has " shape)
      (with-tmp tmp
        (run-knot tmp "init" "--prefix" "kno")
        (let [p      (id-of-create (:out (run-knot tmp "create" "Parent")))
              c-path (str/trim (:out (run-knot tmp "create" "Child" "--parent" p)))
              _      (run-knot tmp "start" p "--force")
              _      (spit c-path (mangle (slurp c-path)))
              files  #(mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md")))
              before (files)
              r      (run-knot tmp "close" p)]
          (is (= 1 (:exit r)) (str shape " err=" (:err r)))
          (is (str/includes? (:err r) (str (fs/file-name c-path))) (:err r))
          (is (= before (files)) "the parent stays live and unchanged")
          (let [check (run-knot tmp "check")]
            (is (= 1 (:exit check)) (:out check))
            (is (str/includes? (:out check) "frontmatter_parse_error") (:out check)))
          (let [env (json/parse-string (str/trim (:out (run-knot tmp "prime" "--json"))) true)]
            (is (= [(str (fs/file-name c-path))]
                   (mapv #(str (fs/file-name (:path %)))
                         (get-in env [:data :project :parse_errors])))
                (str env)))))))
  (testing "delete refuses a ticket whose document file has CRLF line endings"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [x        (id-of-create (:out (run-knot tmp "create" "X")))
            x-path   (str (first (fs/glob tmp (str ".tickets/" x "*.md"))))
            doc-path (str/trim (:out (run-knot tmp "document" "add" x "--title" "Plan" "step one")))
            _        (spit doc-path (str/replace (slurp doc-path) "\n" "\r\n"))
            r        (run-knot tmp "delete" x)]
        (is (= 1 (:exit r)) (str "out=" (:out r) " err=" (:err r)))
        (is (fs/exists? x-path) "the ticket is not deleted")
        (is (fs/exists? doc-path) "the document is not deleted")))))

(deftest prime-parent-filter-end-to-end-test
  (testing "prime --parent scopes the primer to the direct children of the resolved id"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella root")
            parent-id    (id-of-create p-out)
            {c-out :out} (run-knot tmp "create" "Child one" "--parent" parent-id)
            child-id     (id-of-create c-out)]
        (run-knot tmp "create" "Grandchild deep" "--parent" child-id)
        (run-knot tmp "create" "Unrelated ticket")
        (let [{:keys [exit out err]} (run-knot tmp "prime" "--parent" parent-id)]
          (is (zero? exit) (str "prime --parent err=" err))
          (is (str/includes? out "Child one"))
          (is (not (str/includes? out "Grandchild deep"))
              "grandchildren are not direct children")
          (is (not (str/includes? out "Unrelated ticket")))
          (is (not (str/includes? out "Umbrella root"))
              "the umbrella is not its own direct child")))))

  (testing "prime --parent resolves a partial id (suffix form)"
    (with-tmp tmp
      (let [{p-out :out} (run-knot tmp "create" "Umbrella root")
            parent-id    (id-of-create p-out)
            suffix       (subs parent-id (inc (str/index-of parent-id "-")))]
        (run-knot tmp "create" "Child one" "--parent" parent-id)
        (run-knot tmp "create" "Unrelated ticket")
        (let [{:keys [exit out err]} (run-knot tmp "prime" "--parent" suffix)]
          (is (zero? exit) (str "prime --parent <suffix> err=" err))
          (is (str/includes? out "Child one"))
          (is (not (str/includes? out "Unrelated ticket")))))))

  ;; The asymmetry, pinned as one artifact: `prime` is wired to SessionStart
  ;; and must never fail a session, so an unresolvable --parent degrades to
  ;; the fallback primer at exit 0. Every other listing command exits 1.
  (testing "an unresolvable --parent degrades prime to the fallback primer (exit 0) but exits 1 on list"
    (with-tmp tmp
      (run-knot tmp "create" "Some ticket")
      (let [{:keys [exit out]} (run-knot tmp "prime" "--parent" "kno-ghost")]
        (is (zero? exit) "prime never breaks a SessionStart hook")
        (is (str/includes? out "knot init")
            "degrades to the same fallback primer prime already emits")
        (is (not (str/includes? out "Some ticket"))
            "the primer does not silently drop the filter and list everything"))
      (let [{:keys [exit]} (run-knot tmp "list" "--parent" "kno-ghost")]
        (is (= 1 exit) "list --parent still fails loudly on an unresolvable id")))))

(deftest link-unlink-end-to-end-test
  (testing "link writes symmetric :links to both files"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta")) "beta")
            {:keys [exit err]} (run-knot tmp "link" a-id b-id)]
        (is (zero? exit) (str "link err=" err))
        ;; show on either ticket should now expose the symmetric Linked section
        (let [{a-out :out} (run-knot tmp "show" a-id)
              {b-out :out} (run-knot tmp "show" b-id)]
          (is (str/includes? a-out "## Linked"))
          (is (str/includes? a-out (str "- " b-id "  [open]  Beta")))
          (is (str/includes? b-out "## Linked"))
          (is (str/includes? b-out (str "- " a-id "  [open]  Alpha")))))))

  (testing "link a b c creates all three pairs in one shot"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta")) "beta")
            c-id (id-from-create-out (:out (run-knot tmp "create" "Gamma")) "gamma")
            {:keys [exit]} (run-knot tmp "link" a-id b-id c-id)]
        (is (zero? exit))
        (let [{a-out :out} (run-knot tmp "show" a-id "--json")
              {b-out :out} (run-knot tmp "show" b-id "--json")
              {c-out :out} (run-knot tmp "show" c-id "--json")]
          (is (str/includes? a-out (str "\"id\":\"" b-id "\"")))
          (is (str/includes? a-out (str "\"id\":\"" c-id "\"")))
          (is (str/includes? b-out (str "\"id\":\"" a-id "\"")))
          (is (str/includes? b-out (str "\"id\":\"" c-id "\"")))
          (is (str/includes? c-out (str "\"id\":\"" a-id "\"")))
          (is (str/includes? c-out (str "\"id\":\"" b-id "\"")))))))

  (testing "unlink removes the link from both files"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta")) "beta")
            _    (run-knot tmp "link"   a-id b-id)
            {:keys [exit]} (run-knot tmp "unlink" a-id b-id)
            {a-out :out} (run-knot tmp "show" a-id)
            {b-out :out} (run-knot tmp "show" b-id)]
        (is (zero? exit))
        (is (not (str/includes? a-out "## Linked")))
        (is (not (str/includes? b-out "## Linked"))))))

  (testing "link too few args fails with a clear stderr message"
    (with-tmp tmp
      (let [_ (run-knot tmp "create" "Alpha")
            {:keys [exit err]} (run-knot tmp "link" "kno-only-one")]
        (is (= 1 exit))
        (is (str/includes? err "two or more")))))

  (testing "links survive archive transitions (closing one ticket leaves the other's link intact)"
    ;; AC: links survive archive transitions because :links references IDs not paths
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b-id (id-from-create-out (:out (run-knot tmp "create" "Beta")) "beta")
            _    (run-knot tmp "link"  a-id b-id)
            ;; close A — its file moves to .tickets/archive/
            {close-exit :exit} (run-knot tmp "close" a-id)
            archived-a (str (fs/path tmp ".tickets" "archive"))]
        (is (zero? close-exit))
        (is (some #(str/starts-with? (str (fs/file-name %)) a-id)
                  (when (fs/directory? archived-a) (fs/list-dir archived-a)))
            "A's file should now be in archive")
        ;; B is still live — its :links reference to A must still resolve via load-all
        (let [{b-out :out} (run-knot tmp "show" b-id)
              {b-json :out} (run-knot tmp "show" b-id "--json")]
          (is (str/includes? b-out "## Linked")
              "B's Linked section still computed even though A is archived")
          (is (str/includes? b-out (str "- " a-id "  [closed]  Alpha"))
              "B's Linked entry resolves the archived A's title")
          (is (str/includes? b-json (str "\"id\":\"" a-id "\""))
              "B's --json linked array still names the archived A"))))))

(deftest broken-ref-warning-end-to-end-test
  (testing "show on a ticket with a broken :deps ref emits a stderr warning, exits 0"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            _    (run-knot tmp "dep" a-id "kno-ghost")
            {:keys [exit out err]} (run-knot tmp "show" a-id)]
        (is (zero? exit))
        (is (str/includes? out "kno-ghost") "raw :deps still rendered")
        (is (str/includes? err "kno-ghost"))
        (is (str/includes? err "missing"))))))

(deftest add-note-end-to-end-test
  (testing "add-note <id> <text> appends a timestamped note under ## Notes"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit out err]}
            (run-knot tmp "add-note" a-id "first note")]
        (is (zero? exit) (str "add-note err=" err))
        (is (str/includes? (str/trim out) "--alpha.md")
            "stdout is the saved path")
        (let [{:keys [out]} (run-knot tmp "show" a-id)]
          (is (str/includes? out "## Notes"))
          (is (str/includes? out "first note"))))))

  (testing "add-note <id> with no text and no piped stdin shows nothing weird"
    ;; This test documents the non-TTY path: when stdin is closed (default
    ;; for p/process) and no text arg, add-note tries to read stdin (gets
    ;; EOF / empty string), treats as cancel, and exits 0.
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit]} (run-knot tmp "add-note" a-id)]
        (is (zero? exit))
        (let [{:keys [out]} (run-knot tmp "show" a-id)]
          (is (not (str/includes? out "## Notes"))
              "blank stdin should leave the file unchanged")))))

  (testing "add-note <id> reads piped stdin when no text arg is supplied"
    ;; Pins the real (slurp *in*) wiring in knot.main: with content piped
    ;; on stdin and no text arg, the body of the note is whatever was
    ;; piped in. Companion to the unit-level :stdin-reader-fn tests.
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit out err]}
            (run-knot-with-stdin tmp "piped note body" "add-note" a-id)]
        (is (zero? exit) (str "add-note err=" err))
        (is (str/includes? (str/trim out) "--alpha.md"))
        (let [{:keys [out]} (run-knot tmp "show" a-id)]
          (is (str/includes? out "## Notes"))
          (is (str/includes? out "piped note body"))))))

  (testing "add-note on a missing id exits non-zero with a stderr message"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "add-note" "kno-nope" "x")]
        (is (= 1 exit))
        (is (str/includes? err "no ticket matching"))))))

(deftest close-with-summary-end-to-end-test
  (testing "close <id> --summary appends a closure note and archives"
    (with-tmp tmp
      (let [a-id     (id-from-create-out (:out (run-knot tmp "create" "Alpha"))
                                         "alpha")
            {:keys [exit out err]}
            (run-knot tmp "close" a-id "--summary" "shipped to prod")]
        (is (zero? exit) (str "close err=" err))
        (is (some #{"archive"} (map str (fs/components (str/trim out))))
            "closed file moved to archive")
        (let [{:keys [out]} (run-knot tmp "show" a-id)]
          (is (str/includes? out "status: closed"))
          (is (str/includes? out "## Notes"))
          (is (str/includes? out "shipped to prod"))))))

  (testing "status <id> closed --summary appends a closure note"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha"))
                                     "alpha")
            {:keys [exit err]}
            (run-knot tmp "status" a-id "closed" "--summary" "completed")]
        (is (zero? exit) (str "status err=" err))
        (let [{:keys [out]} (run-knot tmp "show" a-id)]
          (is (str/includes? out "completed")))))))

(deftest open-children-gate-start-stderr-end-to-end-test
  (testing "start on a parent with an open child exits 1 and enumerates the child on stderr"
    (with-tmp tmp
      (let [p-id (id-from-create-out (:out (run-knot tmp "create" "Parent"))
                                     "parent")
            c-id (id-from-create-out
                  (:out (run-knot tmp "create" "Child" "--parent" p-id))
                  "child")
            {:keys [exit err]} (run-knot tmp "start" p-id)]
        (is (= 1 exit) (str "start should exit 1, err=" err))
        (is (str/includes? err "start") "stderr names the command")
        (is (str/includes? err c-id) "stderr enumerates the open child id")
        (is (str/includes? err "--force")
            "stderr suggests --force as the override")
        (is (not (str/includes? err "--summary"))
            "start footer must not advise --summary (only close requires it)")))))

(deftest summary-rejected-on-non-terminal-end-to-end-test
  (testing "status <id> <non-terminal> --summary exits non-zero with stderr message"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha"))
                                     "alpha")
            {:keys [exit err]}
            (run-knot tmp "status" a-id "in_progress" "--summary" "nope")]
        (is (= 1 exit))
        (is (str/includes? err "summary")))))

  (testing "start <id> --summary errors"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha"))
                                     "alpha")
            {:keys [exit err]} (run-knot tmp "start" a-id
                                         "--summary" "nope")]
        (is (= 1 exit))
        (is (str/includes? err "summary")))))

  (testing "reopen <id> --summary errors"
    (with-tmp tmp
      (let [a-id (id-from-create-out (:out (run-knot tmp "create" "Alpha"))
                                     "alpha")
            _    (run-knot tmp "close" a-id)
            {:keys [exit err]} (run-knot tmp "reopen" a-id
                                         "--summary" "nope")]
        (is (= 1 exit))
        (is (str/includes? err "summary"))))))

(deftest prime-end-to-end-test
  (testing "prime in a populated project exits 0 and emits Project + Ready + Commands"
    (with-tmp tmp
      (run-knot tmp "create" "Live ticket")
      (let [{:keys [exit out err]} (run-knot tmp "prime")]
        (is (zero? exit) (str "prime err=" err))
        (is (str/includes? out "## Project"))
        (is (str/includes? out "## Ready"))
        (is (not (str/includes? out "## Commands"))
            "Commands cheatsheet retired in v0.4 — preamble + skill carry the verb mappings")
        (is (not (str/includes? out "## Schema"))
            "schema cheatsheet is retired")
        (is (not (str/includes? out "## In Progress"))
            "open-but-not-started ticket should not trigger an In Progress section")
        (is (str/includes? out "Live ticket")))))

  (testing "prime --json emits a v0.3 success envelope with documented snake_case keys"
    (with-tmp tmp
      (run-knot tmp "create" "Live ticket")
      (let [{:keys [exit out err]} (run-knot tmp "prime" "--json")]
        (is (zero? exit) (str "prime --json err=" err))
        (is (str/starts-with? (str/trim out) "{"))
        (is (str/includes? out "\"schema_version\":1"))
        (is (str/includes? out "\"ok\":true"))
        (is (str/includes? out "\"project\""))
        (is (str/includes? out "\"in_progress\""))
        (is (str/includes? out "\"ready\""))
        (is (str/includes? out "\"ready_truncated\""))
        (is (str/includes? out "\"ready_remaining\""))
        (is (not (str/includes? out "## Schema"))
            "JSON output drops the schema cheatsheet"))))

  (testing "prime in a directory with no Knot project still exits 0 and points at `knot init`"
    ;; Bound the walk-up by creating a temp dir under a parent we can mark
    ;; with a marker — but actually the simplest safe variant is to use
    ;; the temp dir itself: babashka.fs/create-temp-dir returns a path
    ;; under /tmp which has no `.knot.edn` or `.tickets/` ancestor.
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "prime")]
        (is (zero? exit) (str "prime in non-project dir err=" err))
        (is (str/includes? out "knot init")
            "preamble points the user at `knot init`"))))

  (testing "prime in an empty Knot project exits 0 with Project + Ready headings (no In Progress)"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "prime")]
        (is (zero? exit) (str "prime in empty project err=" err))
        (is (str/includes? out "## Project"))
        (is (str/includes? out "## Ready"))
        (is (not (str/includes? out "## In Progress"))
            "empty project has no in-progress tickets — heading is suppressed"))))

  (testing "prime in an archive-only project exits 0 with empty ready section and no In Progress"
    (with-tmp tmp
      (let [a-out (run-knot tmp "create" "Will close")
            a-id  (id-from-create-out (:out a-out) "will-close")
            _     (run-knot tmp "close" a-id)
            {:keys [exit out err]} (run-knot tmp "prime")]
        (is (zero? exit) (str "prime in archive-only project err=" err))
        (is (re-find #"archive: 1" out))
        (is (not (str/includes? out "## In Progress"))
            "no in-progress tickets → no In Progress heading")
        (let [rd-start (str/index-of out "## Ready")
              rd-end   (or (str/index-of out "## Recently Closed") (count out))
              rd-section (subs out rd-start rd-end)]
          (is (not (str/includes? rd-section "Will close"))
              "closed ticket does not appear in ready")))))

  (testing "prime --mode afk filters the ready section to afk-only tickets"
    (with-tmp tmp
      (run-knot tmp "create" "Afk job"  "--mode" "afk")
      (run-knot tmp "create" "Hitl job" "--mode" "hitl")
      (let [{:keys [exit out err]} (run-knot tmp "prime" "--mode" "afk")]
        (is (zero? exit) (str "prime --mode afk err=" err))
        (let [rd-start (str/index-of out "## Ready")
              cm-start (or (str/index-of out "## Recently Closed") (count out))
              section  (subs out rd-start cm-start)]
          (is (str/includes? section "Afk job"))
          (is (not (str/includes? section "Hitl job")))))))

  (testing "prime --limit overrides the default cap and emits a truncation footer"
    (with-tmp tmp
      (run-knot tmp "create" "T1")
      (run-knot tmp "create" "T2")
      (run-knot tmp "create" "T3")
      (let [{:keys [exit out err]} (run-knot tmp "prime" "--limit" "1")]
        (is (zero? exit) (str "prime --limit err=" err))
        (is (str/includes? out "+2 more"))
        (is (str/includes? out "knot ready")))))

  (testing "prime opens with a directive line and surfaces the user-says mapping"
    (with-tmp tmp
      (run-knot tmp "create" "Live ticket")
      (let [{:keys [exit out err]} (run-knot tmp "prime")
            first-line (->> (str/split-lines out)
                            (remove str/blank?)
                            first)]
        (is (zero? exit) (str "prime err=" err))
        (is (some? first-line) "prime emitted a non-blank line")
        (is (re-find #"(?i)^use\b.*\bknot\b" first-line)
            "first non-blank line is a directive about using `knot`")
        (is (not (re-find #"^You are working in" first-line))
            "first line is no longer the legacy descriptive preamble")
        (is (str/includes? out "what's next")
            "user-phrase mapping surfaces 'what's next'")
        (is (str/includes? out "show me")
            "user-phrase mapping surfaces 'show me <id>'")
        (is (str/includes? out "let's close")
            "user-phrase mapping surfaces 'let's close this'")
        (is (re-find #"(?i)don't|do not" out)
            "negative-space directive present")
        (is (str/includes? out ".tickets")
            "negative-space directive references .tickets/"))))

  (testing "prime --json shape unchanged: no directive prose key, snake_case envelope preserved"
    (with-tmp tmp
      (run-knot tmp "create" "Live ticket")
      (let [{:keys [exit out err]} (run-knot tmp "prime" "--json")]
        (is (zero? exit) (str "prime --json err=" err))
        (is (str/starts-with? (str/trim out) "{"))
        (is (str/includes? out "\"project\""))
        (is (str/includes? out "\"in_progress\""))
        (is (str/includes? out "\"ready\""))
        (is (str/includes? out "\"ready_truncated\""))
        (is (str/includes? out "\"ready_remaining\""))
        (is (not (re-find #"(?i)you are working in" out))
            "JSON output carries no descriptive preamble")
        (is (not (str/includes? out "what's next"))
            "JSON output does not embed the user-says mapping prose"))))

  (testing "show resolves a unique partial id (post-prefix ULID portion)"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Partial id")
            full-id  (id-from-create-out out "partial-id")
            ;; first 6 chars of the ULID suffix — a generated id has 12, so
            ;; 6 is statistically unique in a single-ticket project
            suffix   (subs full-id (inc (str/index-of full-id "-")))
            partial  (subs suffix 0 6)
            shown    (run-knot tmp "show" partial)]
        (is (zero? (:exit shown)) (str "show <partial> err=" (:err shown)))
        (is (str/includes? (:out shown) (str "id: " full-id))))))

  (testing "show fails with a candidate list when the partial id is ambiguous"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01abc111111--a.md"))
            "---\nid: kno-01abc111111\nstatus: open\n---\n\n# A\n")
      (spit (str (fs/path tmp ".tickets" "kno-01abc222222--b.md"))
            "---\nid: kno-01abc222222\nstatus: open\n---\n\n# B\n")
      (let [{:keys [exit err]} (run-knot tmp "show" "kno-01abc")]
        (is (= 1 exit))
        (is (str/includes? err "ambiguous"))
        (is (str/includes? err "kno-01abc111111"))
        (is (str/includes? err "kno-01abc222222")))))

  (testing "custom :statuses + :active-status: init, create, start, prime end-to-end"
    (with-tmp tmp
      (run-knot tmp "init")
      ;; Replace the stub config with a custom statuses workflow.
      (spit (str (fs/path tmp ".knot.edn"))
            (pr-str {:statuses          ["open" "active" "closed"]
                     :terminal-statuses #{"closed"}
                     :active-status     "active"}))
      (let [{:keys [exit out]} (run-knot tmp "create" "Custom workflow")
            id (id-from-create-out out "custom-workflow")]
        (is (zero? exit) "create succeeds under custom :statuses")
        (let [{:keys [exit err]} (run-knot tmp "start" id)]
          (is (zero? exit)
              (str "start succeeds under custom :statuses; err=" err))
          (is (not (str/includes? err "validation"))
              "start does not bounce off status validation"))
        (let [{:keys [out]} (run-knot tmp "show" id "--json")]
          (is (str/includes? out "\"status\":\"active\"")
              "ticket landed in the configured active status, not in_progress"))
        (let [{:keys [exit out err]} (run-knot tmp "prime")]
          (is (zero? exit) (str "prime err=" err))
          (is (str/includes? out "## In Progress")
              "ticket in :active-status surfaces under ## In Progress")
          (is (str/includes? out "Custom workflow"))))))

  (testing "custom :statuses without :active-status fails fast with a strict-validation error on start"
    (with-tmp tmp
      ;; Set up a valid config and create a ticket under it, so we can
      ;; later run `start` against a real id once the config is broken.
      (run-knot tmp "init")
      (let [a-out (run-knot tmp "create" "Will be started")
            a-id  (id-from-create-out (:out a-out) "will-be-started")]
        ;; Now break the config: override :statuses to a list that does
        ;; NOT contain "in_progress", without supplying :active-status.
        ;; The default :active-status (in_progress) no longer satisfies
        ;; the validator, and any command that reads config — including
        ;; the original-bug surface, `start` — must fail fast.
        (spit (str (fs/path tmp ".knot.edn"))
              (pr-str {:statuses          ["open" "active" "closed"]
                       :terminal-statuses #{"closed"}}))
        (let [{:keys [exit err]} (run-knot tmp "start" a-id)]
          (is (= 1 exit) "start must abort on config validation")
          (is (str/includes? err "active-status")
              "stderr names :active-status as the offending key")))))

  (testing "knot init does NOT modify .claude/settings.json"
    ;; Ensure a global SessionStart hook can be wired from the README
    ;; without `knot init` clobbering it. The init command writes only
    ;; .knot.edn and the tickets directory.
    (with-tmp tmp
      (let [claude-dir (fs/path tmp ".claude")
            settings   (fs/path claude-dir "settings.json")
            _ (fs/create-dirs claude-dir)
            _ (spit (str settings) "{\"hooks\":{\"SessionStart\":\"existing\"}}")
            before (slurp (str settings))
            {:keys [exit err]} (run-knot tmp "init")]
        (is (zero? exit) (str "init err=" err))
        (is (= before (slurp (str settings)))
            "init must not touch .claude/settings.json")))))

(defn- id-of [out slug-pat]
  (->> (str/trim out)
       fs/file-name
       str
       (re-matches (re-pattern (str "(.+)--" slug-pat "\\.md")))
       second))

(deftest mutating-json-end-to-end-test
  (testing "create --json emits a v0.3 envelope wrapping the new ticket"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [{:keys [exit out err]} (run-knot tmp "create" "Hello world" "--json")]
        (is (zero? exit) (str "create --json err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= 1 (:schema_version parsed)))
          (is (= true (:ok parsed)))
          (is (= "Hello world" (get-in parsed [:data :title])))
          (is (= "open" (get-in parsed [:data :status])))
          (is (str/starts-with? (get-in parsed [:data :id]) "kno-"))))))

  (testing "start --json emits the post-mutation ticket envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Task")
            id (id-of out "task")
            {:keys [exit out err]} (run-knot tmp "start" id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "start --json err=" err))
        (is (= true (:ok parsed)))
        (is (= "in_progress" (get-in parsed [:data :status])))
        (is (not (contains? parsed :meta))
            "start emits no :meta — never a terminal transition"))))

  (testing "close --json populates meta.archived_to"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Closing task")
            id (id-of out "closing-task")
            {:keys [exit out err]} (run-knot tmp "close" id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "close --json err=" err))
        (is (= true (:ok parsed)))
        (is (= "closed" (get-in parsed [:data :status])))
        (is (str/includes? (get-in parsed [:meta :archived_to]) "/archive/")
            "close --json's :meta.archived_to points at the archive dir"))))

  (testing "close --json --summary embeds the note in :data.body"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Closing task")
            id (id-of out "closing-task")
            {:keys [exit out]} (run-knot tmp "close" id "--summary" "Shipped." "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (str/includes? (get-in parsed [:data :body]) "Shipped.")))))

  (testing "reopen --json reverses close cleanly"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Reopen me")
            id (id-of out "reopen-me")
            _  (run-knot tmp "close" id)
            {:keys [exit out]} (run-knot tmp "reopen" id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (= "open" (get-in parsed [:data :status])))
        (is (not (contains? parsed :meta))))))

  (testing "status --json on a missing id emits not_found envelope (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]}
            (run-knot tmp "status" "kno-ghost" "open" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err)
            "json error envelope goes to stdout, not stderr")
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code]))))))

  (testing "dep --json emits the from ticket post-mutation"
    (with-tmp tmp
      (let [{from-out :out} (run-knot tmp "create" "From")
            {to-out :out}   (run-knot tmp "create" "To")
            from-id (id-of from-out "from")
            to-id   (id-of to-out "to")
            {:keys [exit out]} (run-knot tmp "dep" from-id to-id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (= from-id (get-in parsed [:data :id])))
        (is (= [to-id] (get-in parsed [:data :deps]))))))

  (testing "dep --json on a cycle emits a cycle error envelope (exit 1)"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "A")
            {b-out :out} (run-knot tmp "create" "B")
            a-id (id-of a-out "a")
            b-id (id-of b-out "b")
            _    (run-knot tmp "dep" a-id b-id)
            {:keys [exit out err]}
            (run-knot tmp "dep" b-id a-id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "cycle" (get-in parsed [:error :code])))
        (is (vector? (get-in parsed [:error :cycle]))))))

  (testing "undep --json emits the from ticket with the dep removed"
    (with-tmp tmp
      (let [{from-out :out} (run-knot tmp "create" "From")
            {to-out :out}   (run-knot tmp "create" "To")
            from-id (id-of from-out "from")
            to-id   (id-of to-out "to")
            _       (run-knot tmp "dep" from-id to-id)
            {:keys [exit out]} (run-knot tmp "undep" from-id to-id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (= [] (get-in parsed [:data :deps]))
            "removing the last dep emits :deps as [] in the envelope (disk YAML still pruned)"))))

  (testing "link --json emits an array of post-mutation tickets (no body)"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Alpha")
            {b-out :out} (run-knot tmp "create" "Beta")
            a-id (id-of a-out "alpha")
            b-id (id-of b-out "beta")
            {:keys [exit out]} (run-knot tmp "link" a-id b-id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (vector? (:data parsed)))
        (is (= 2 (count (:data parsed))))
        (is (= #{a-id b-id} (set (map :id (:data parsed)))))
        (is (not (contains? (get-in parsed [:data 0]) :body))
            "list-style envelope excludes :body"))))

  (testing "unlink --json emits an array of post-mutation tickets"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Alpha")
            {b-out :out} (run-knot tmp "create" "Beta")
            a-id (id-of a-out "alpha")
            b-id (id-of b-out "beta")
            _    (run-knot tmp "link" a-id b-id)
            {:keys [exit out]} (run-knot tmp "unlink" a-id b-id "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (= 2 (count (:data parsed)))))))

  (testing "add-note --json emits the post-mutation ticket including the note"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Noted")
            id (id-of out "noted")
            {:keys [exit out]} (run-knot tmp "add-note" id "first note" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= true (:ok parsed)))
        (is (= id (get-in parsed [:data :id])))
        (is (str/includes? (get-in parsed [:data :body]) "first note")))))

  (testing "add-note --json on a missing id emits not_found envelope (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]}
            (run-knot tmp "add-note" "kno-ghost" "x" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code])))))))

(deftest update-end-to-end-test
  (testing "update <id> --title rewrites frontmatter and prints the saved path"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "Original")
            id (id-of out "original")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--title" "Renamed")]
        (is (zero? exit) (str "update --title err=" err))
        (is (str/includes? (str/trim out) ".tickets")
            "stdout is the saved path")
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "Renamed"))
          (is (not (str/includes? shown "Original")))))))

  (testing "update --description replaces a body section visible via show"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--description" "Old description.")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--description" "Brand new desc.")]
        (is (zero? exit) (str "update --description err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "Brand new desc."))
          (is (not (str/includes? shown "Old description.")))))))

  (testing "update --body replaces the whole body, including dash-prefixed values"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--body" "- [ ] task one\n- [ ] task two\n")]
        (is (zero? exit) (str "update --body err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "- [ ] task one"))
          (is (str/includes? shown "- [ ] task two"))))))

  (testing "update --body conflicts with --description and exits non-zero"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--body" "x" "--description" "y")]
        (is (= 1 exit))
        (is (str/includes? err "mutually exclusive")))))

  (testing "update --json emits a v0.3 envelope wrapping the post-mutation ticket"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--title" "New" "--priority" "1" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update --json err=" err))
        (is (= 1 (:schema_version parsed)))
        (is (= true (:ok parsed)))
        (is (= "New" (get-in parsed [:data :title])))
        (is (= 1 (get-in parsed [:data :priority])))
        (is (not (contains? parsed :meta))
            "resulting status is non-terminal — no :meta slot"))))

  (testing "update --json on a missing id emits not_found envelope (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]}
            (run-knot tmp "update" "kno-ghost" "--title" "X" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err)
            "json error envelope goes to stdout, not stderr")
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code]))))))

  (testing "update --ac \"<title>\" --done flips one frontmatter acceptance entry end-to-end"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--ac" "second" "--done")]
        (is (zero? exit) (str "update --ac err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [ ] first"))
          (is (str/includes? shown "2. [x] second"))))))

  (testing "update --ac with a non-matching title exits non-zero"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--acceptance" "real")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--ac" "ghost" "--done")]
        (is (= 1 exit))
        (is (str/includes? err "no acceptance criterion")))))

  (testing "update --ac <n> is repeatable and flips by ordinal end-to-end"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second"
                                    "--acceptance" "third")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--ac" "1" "--ac" "3" "--done")]
        (is (zero? exit) (str "update --ac ordinal err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [x] first"))
          (is (str/includes? shown "2. [ ] second"))
          (is (str/includes? shown "3. [x] third"))))))

  (testing "update --ac with an out-of-range ordinal exits 1"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--acceptance" "real")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--ac" "9" "--done")]
        (is (= 1 exit))
        (is (str/includes? err "no acceptance criterion")))))

  (testing "update --remove-ac with a non-matching value exits 1 instead of succeeding"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--acceptance" "real")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--remove-ac" "ghost")]
        (is (= 1 exit))
        (is (str/includes? err "no acceptance criterion")))))

  (testing "update --remove-ac <n> drops the nth criterion end-to-end"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--remove-ac" "1")]
        (is (zero? exit) (str "update --remove-ac ordinal err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [ ] second"))
          (is (not (str/includes? shown "first"))))))))

(deftest update-ac-retitle-end-to-end-test
  (testing "update --ac <n> --retitle rewrites the title in place via the real CLI"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second")
            id (id-of out "t")
            _  (run-knot tmp "update" id "--ac" "1" "--done")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--ac" "1" "--retitle" "- reworded" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update --retitle err=" err))
        (is (= [{:title "- reworded" :done true}
                {:title "second"     :done false}]
               (mapv (fn [e] {:title (:title e) :done (:done e)})
                     (get-in parsed [:data :acceptance])))
            "the dash-leading new title lands verbatim, in place, still done"))))

  (testing "a retitle onto another criterion's title emits invalid_argument under --json"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second")
            id (id-of out "t")
            {:keys [exit out]}
            (run-knot tmp "update" id "--ac" "1" "--retitle" "second" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (str/includes? (get-in parsed [:error :message]) "already titled")))))

  (testing "--retitle without --ac exits 1"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--acceptance" "first")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id "--retitle" "x")]
        (is (= 1 exit))
        (is (str/includes? err "exactly one --ac")))))

  (testing "the flag-shape and selector refusals also emit invalid_argument under --json"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--acceptance" "first")
            id (id-of out "t")]
        (doseq [[args msg] [[["--retitle" "x"] "exactly one --ac"]
                            [["--ac" "1" "--retitle" " "] "non-blank"]
                            [["--ac" "ghost" "--retitle" "x"] "no acceptance criterion"]]]
          (let [{:keys [exit out]} (apply run-knot tmp "update" id (conj args "--json"))
                parsed (json/parse-string (str/trim out) true)]
            (is (= 1 exit) (str args))
            (is (= "invalid_argument" (get-in parsed [:error :code])) (str args))
            (is (str/includes? (str (get-in parsed [:error :message])) msg) (str args))))))))

(deftest update-ac-deltas-end-to-end-test
  (testing "update --add-ac round-trips via the real CLI"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--add-ac" "First" "--add-ac" "Second" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update --add-ac err=" err))
        (is (= true (:ok parsed)))
        (is (= [{:title "First"  :done false}
                {:title "Second" :done false}]
               (mapv (fn [e] {:title (:title e) :done (:done e)})
                     (get-in parsed [:data :acceptance])))))))

  (testing "update --remove-ac round-trips via the real CLI"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--acceptance" "first"
                                    "--acceptance" "second")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--remove-ac" "first" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update --remove-ac err=" err))
        (is (= true (:ok parsed)))
        (is (= [{:title "second" :done false}]
               (mapv (fn [e] {:title (:title e) :done (:done e)})
                     (get-in parsed [:data :acceptance])))))))

  (testing "update --add-ac + --ac --done compose in one CLI call"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id
                      "--add-ac" "Ship it"
                      "--ac" "Ship it" "--done")]
        (is (zero? exit) (str "compose err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "1. [x] Ship it")))))))

(deftest update-ac-delta-errors-end-to-end-test
  (testing "--add-ac and --remove-ac overlap exits 1 with invalid_argument JSON envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--add-ac" "x" "--remove-ac" "x" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"overlap" (get-in parsed [:error :message]))))))

  (testing "--add-ac \"\" (blank value) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--add-ac" "" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "--remove-ac \"   \" (whitespace-only) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--remove-ac" "   " "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))))))

(deftest update-tag-deltas-end-to-end-test
  (testing "update --add-tag and --remove-tag round-trip via the real CLI"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--tags" "a,b")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--add-tag" "c" "--add-tag" "d"
                      "--remove-tag" "a" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update tag deltas err=" err))
        (is (= true (:ok parsed)))
        (is (= ["b" "c" "d"] (vec (get-in parsed [:data :tags]))))))))

(deftest update-tag-delta-errors-end-to-end-test
  (testing "--add-tag and --remove-tag overlap exits 1 with invalid_argument JSON envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--add-tag" "x" "--remove-tag" "x" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"overlap" (get-in parsed [:error :message]))))))

  (testing "--add-tag and --remove-tag overlap exits 1 with descriptive stderr (no --json)"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "update" id "--add-tag" "x" "--remove-tag" "x")]
        (is (= 1 exit))
        (is (re-find #"overlap" err)))))

  (testing "--tags combined with --add-tag exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--tags" "p0" "--add-tag" "stale" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"mutually exclusive" (get-in parsed [:error :message]))))))

  (testing "--add-tag \"\" (blank value) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--add-tag" "" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "--add-tag \"   \" (whitespace-only) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--add-tag" "   " "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "--remove-tag \"\" (blank value) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--remove-tag" "" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "--add-tag \"p0,auth\" (comma in value) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--add-tag" "p0,auth" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "--remove-tag \"p0,auth\" (comma in value) exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]}
            (run-knot tmp "update" id "--remove-tag" "p0,auth" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))))))

(deftest update-external-ref-clear-end-to-end-test
  (testing "update --external-ref \"\" clears external_refs from the CLI"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--external-ref" "JIRA-1")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id "--external-ref" "" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "update --external-ref \"\" err=" err))
        (is (= true (:ok parsed)))
        (is (= [] (get-in parsed [:data :external_refs]))
            "blank --external-ref must clear external_refs to [] in the envelope, not store [\"\"]")))))

(deftest close-external-ref-end-to-end-test
  (testing "close --summary --external-ref appends the ref and closes in one call"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--external-ref" "JIRA-1")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "close" id
                      "--summary" "Shipped."
                      "--external-ref" "git:abc123" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "close --external-ref err=" err))
        (is (= true (:ok parsed)))
        (is (= "closed" (get-in parsed [:data :status])))
        (is (= ["JIRA-1" "git:abc123"]
               (vec (get-in parsed [:data :external_refs])))
            "the ref appends to the existing list rather than replacing it")
        (is (str/includes? (get-in parsed [:data :body]) "Shipped.")
            "status, summary note and ref all land in the same write")
        (is (str/includes? (get-in parsed [:meta :archived_to]) "archive")))))

  (testing "closing twice with the same ref does not duplicate it"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            _ (run-knot tmp "close" id "--external-ref" "git:abc123")
            {:keys [exit out]}
            (run-knot tmp "close" id "--external-ref" "git:abc123" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= ["git:abc123"]
               (vec (get-in parsed [:data :external_refs])))))))

  (testing "update --add-external-ref / --remove-external-ref round-trip"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T"
                                    "--external-ref" "JIRA-1")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--add-external-ref" "git:abc"
                      "--remove-external-ref" "JIRA-1" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "external-ref deltas err=" err))
        (is (= ["git:abc"] (vec (get-in parsed [:data :external_refs])))))))

  (testing "--external-ref with --add-external-ref exits 1 invalid_argument"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "update" id
                      "--external-ref" "JIRA-1"
                      "--add-external-ref" "git:abc" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"mutually exclusive" (get-in parsed [:error :message])))))))

(deftest close-external-ref-blank-test
  (testing "close --external-ref \"\" exits 1 invalid_argument under --json and does not close"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "close" id "--summary" "S"
                      "--external-ref" "" "--json")
            parsed (json/parse-string (str/trim out) true)
            shown  (json/parse-string
                    (str/trim (:out (run-knot tmp "show" id "--json"))) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (= "--external-ref value must not be blank"
               (get-in parsed [:error :message])))
        (is (= "open" (get-in shown [:data :status])) "no write happened")
        (is (not (str/includes? (get-in shown [:data :body]) "S"))
            "the summary did not land either"))))

  (testing "close --external-ref \"\" without --json exits 1 with the message on stderr"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]}
            (run-knot tmp "close" id "--summary" "S" "--external-ref" "")]
        (is (= 1 exit))
        (is (str/includes? err "--external-ref value must not be blank")))))

  (testing "close --external-ref \"   \" (whitespace-only) is rejected as blank"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]}
            (run-knot tmp "close" id "--summary" "S"
                      "--external-ref" "   " "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code]))))))

  (testing "close --external-ref \"  git:abc \" trims and records git:abc"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]}
            (run-knot tmp "close" id "--summary" "S"
                      "--external-ref" "  git:abc " "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit) (str "err=" err))
        (is (= ["git:abc"] (vec (get-in parsed [:data :external_refs])))))))

  (testing "update --add-external-ref \"\" still exits 1 invalid_argument (the two paths agree)"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]}
            (run-knot tmp "update" id "--add-external-ref" "" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (= "--add-external-ref value must not be blank"
               (get-in parsed [:error :message])))))))

(deftest create-body-flag-not-consumed-end-to-end-test
  ;; Regression guard for kno-01kqgqcqmy19 review: --body is `update`'s
  ;; whole-body-replace flag, not a `create` flag. Adding it to a global
  ;; body-flag-extraction map silently routed `--body x` into create's
  ;; body-opts where it was dropped on the floor. Scope --body to update.
  ;;
  ;; With `:restrict? true` on `:create` (kno-01kqgqa7wnep), the contract is
  ;; now stronger: `--body` is rejected as an unknown option rather than
  ;; silently absorbed. The user gets a clear error instead of a ticket
  ;; whose `--body` value vanished.
  (testing "create --body x is rejected as an unknown option (not silently dropped)"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "T" "--body" "should-not-leak")]
        (is (= 1 exit) (str "expected exit 1, got " exit "; out=" out))
        (is (str/includes? err "Unknown option")
            "stderr must name the unknown-option failure")
        (is (re-find #"(?i)body" err)
            "stderr must name the offending flag")))))

(deftest info-end-to-end-test
  (testing "knot info in a discovered project prints the five fixed sections (exit 0)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "info")]
        (is (zero? exit) (str "info exited non-zero. err=" err))
        (is (str/blank? err))
        (is (str/includes? out "## Project"))
        (is (str/includes? out "## Paths"))
        (is (str/includes? out "## Defaults"))
        (is (str/includes? out "## Allowed Values"))
        (is (str/includes? out "## Counts")))))

  (testing "knot info --json emits a v0.3 envelope with all five nested sections"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out]} (run-knot tmp "info" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (= 1     (:schema_version parsed)))
        (is (= true  (:ok parsed)))
        (let [d (:data parsed)]
          (is (map? (:project d)))
          (is (map? (:paths d)))
          (is (map? (:defaults d)))
          (is (map? (:allowed_values d)))
          (is (map? (:counts d)))))))

  (testing "knot info uses the derived prefix when .knot.edn omits :prefix"
    (with-tmp tmp
      ;; The tmp dir name is the auto-derive source (per ticket/derive-prefix).
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out]}  (run-knot tmp "info" "--json")
            project (-> out str/trim (json/parse-string true) :data :project)
            expected-prefix     (ticket/derive-prefix (str (fs/file-name tmp)))]
        (is (zero? exit))
        (is (= expected-prefix (:prefix project))
            "prefix derives from the project directory name when config has no :prefix")
        (is (= false (:config_present project))
            ".tickets/-only project (no .knot.edn) reports config_present=false"))))

  (testing "knot info uses :prefix from .knot.edn when configured"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".knot.edn")) "{:prefix \"abc\"}")
      (let [{:keys [exit out]} (run-knot tmp "info" "--json")
            project (-> out str/trim (json/parse-string true) :data :project)]
        (is (zero? exit))
        (is (= "abc" (:prefix project)))
        (is (= true  (:config_present project))))))

  (testing "knot info from outside any project exits 1 with stderr message"
    (with-tmp tmp
      ;; No .knot.edn and no .tickets/ — make sure the walk-up does not
      ;; cross into the project that hosts the test runner. with-tmp
      ;; creates the dir in the OS tmp area, so this is naturally bounded.
      (let [{:keys [exit out err]} (run-knot tmp "info")]
        (is (= 1 exit))
        (is (str/blank? out))
        (is (str/includes? err "no project")))))

  (testing "knot info --json from outside any project emits the no_project error envelope"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "info" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err)
            "JSON consumers parse stdout — error envelope goes there, not stderr")
        (is (= 1     (:schema_version parsed)))
        (is (= false (:ok parsed)))
        (is (= "no_project" (get-in parsed [:error :code])))
        (is (not (contains? parsed :data))))))

  (testing "knot info --json with invalid .knot.edn emits the config_invalid error envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".knot.edn")) "{:prefix not-a-string-and-broken-edn (((")
      (let [{:keys [exit out err]} (run-knot tmp "info" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "config_invalid" (get-in parsed [:error :code]))))))

  (testing "knot info --no-color is accepted and does not change the plain text output"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [a (run-knot tmp "info")
            b (run-knot tmp "info" "--no-color")]
        (is (zero? (:exit a)))
        (is (zero? (:exit b)))
        (is (= (:out a) (:out b))
            "--no-color is a no-op on info text output (always plain)"))))

  (testing "knot info counts include malformed ticket files (no parsing)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets" "archive"))
      (spit (str (fs/path tmp ".tickets" "kno-01a--good.md"))
            "---\nid: kno-01a\n---\n\nBody\n")
      (spit (str (fs/path tmp ".tickets" "kno-01b--broken.md"))
            "garbage with no frontmatter\n")
      (spit (str (fs/path tmp ".tickets" "archive" "kno-01x--archived.md"))
            "---\nid: kno-01x\n---\n")
      (let [{:keys [exit out]} (run-knot tmp "info" "--json")
            counts (-> out str/trim (json/parse-string true) :data :counts)]
        (is (zero? exit))
        (is (= 2 (:live_count counts)))
        (is (= 1 (:archive_count counts)))
        (is (= 3 (:total_count counts)))))))

(deftest info-parse-error-json-envelope-test
  (testing "knot info --bogus --json emits an invalid_argument JSON envelope on stdout"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "info" "--bogus" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err)
            "JSON consumers parse stdout — error envelope goes there, not stderr")
        (is (= 1 (:schema_version parsed)))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"(?i)bogus" (get-in parsed [:error :message] ""))
            "the parser message should name the offending flag")
        (is (not (contains? parsed :data))))))

  (testing "knot info --bogus (no --json) still emits the plain stderr message"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "info" "--bogus")]
        (is (= 1 exit))
        (is (str/blank? out))
        (is (str/includes? err "knot info: ")
            "stderr keeps the existing plain-text framing")
        (is (str/includes? err "Unknown option")
            "stderr names the unknown-option failure")))))

(deftest json-vector-defaults-end-to-end-test
  (let [vector-keys [:tags :deps :links :external_refs]]
    (testing "knot list --json emits tags/deps/links/external_refs as [] for a tagless ticket"
      (with-tmp tmp
        (let [{create-out :out} (run-knot tmp "create" "Bare")
              {:keys [exit out]} (run-knot tmp "list" "--json")
              parsed (json/parse-string (str/trim out) true)
              entry  (first (filter #(= "Bare" (:title %)) (:data parsed)))]
          (is (zero? exit))
          (is (some? entry) (str "tagless ticket should appear in list output: " create-out))
          (doseq [k vector-keys]
            (is (= [] (get entry k))
                (str "list --json must emit " k " as [] for a tagless ticket"))))))
    (testing "knot show --json emits tags/deps/links/external_refs as [] for a tagless ticket"
      (with-tmp tmp
        (let [{create-out :out} (run-knot tmp "create" "Bare")
              id (id-of create-out "bare")
              {:keys [exit out]} (run-knot tmp "show" id "--json")
              parsed (json/parse-string (str/trim out) true)]
          (is (zero? exit))
          (doseq [k vector-keys]
            (is (= [] (get-in parsed [:data k]))
                (str "show --json must emit " k " as [] for a tagless ticket"))))))
    (testing "on-disk YAML pruning is preserved: tagless ticket has no tags/deps/links/external_refs lines"
      (with-tmp tmp
        (let [{create-out :out} (run-knot tmp "create" "Bare")
              md-path (str/trim create-out)
              md-body (slurp md-path)]
          (doseq [field-name ["tags:" "deps:" "links:" "external_refs:"]]
            (is (not (str/includes? md-body field-name))
                (str "tagless .md must not contain `" field-name "` line"))))))
    (testing "present vector values pass through unchanged in --json"
      (with-tmp tmp
        (let [{create-out :out} (run-knot tmp "create" "Tagged"
                                          "--tags" "alpha,beta"
                                          "--external-ref" "JIRA-1")
              id (id-of create-out "tagged")
              {:keys [exit out]} (run-knot tmp "show" id "--json")
              parsed (json/parse-string (str/trim out) true)]
          (is (zero? exit))
          (is (= ["alpha" "beta"] (get-in parsed [:data :tags])))
          (is (= ["JIRA-1"]       (get-in parsed [:data :external_refs])))
          (is (= [] (get-in parsed [:data :deps])))
          (is (= [] (get-in parsed [:data :links]))))))))

(deftest create-dep-link-end-to-end-test
  (testing "knot create --dep <existing> stores the canonical id"
    (with-tmp tmp
      (let [{t-out :out}
            (run-knot tmp "create" "Target")
            t-id (id-of t-out "target")
            {:keys [exit out err]}
            (run-knot tmp "create" "Wires" "--dep" t-id)]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (re-find (re-pattern (str "(?m)^- " t-id "$")) text)
              "deps yaml list should carry the canonical id")))))

  (testing "knot create --link <existing> writes reciprocal link on the target"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "A")
            a-id (id-of a-out "a")
            {:keys [exit out err]}
            (run-knot tmp "create" "Linker" "--link" a-id)
            new-id (id-of out "linker")
            a-text (:out (run-knot tmp "show" a-id))]
        (is (zero? exit) (str "create err=" err))
        (is (re-find (re-pattern (str "(?m)^- " new-id "$")) a-text)
            "target A reciprocates the link to the new ticket"))))

  (testing "knot create --link <missing> plain text fails with `knot create:` prefix"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "Bad" "--link" "kno-ghost")]
        (is (= 1 exit) (str "expected exit 1, out=" out))
        (is (re-find #"^knot create:" err)
            "stderr must use the `knot create:` prefix"))))

  (testing "knot create --link <missing> --json emits a not_found error envelope"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "Bad" "--link" "kno-ghost" "--json")]
        (is (= 1 exit) (str "expected exit 1, err=" err))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= false (:ok parsed)))
          (is (= "not_found" (get-in parsed [:error :code])))))))

  (testing "knot create --link <ambiguous> --json emits an ambiguous_id envelope"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "A")
            _            (run-knot tmp "create" "B")
            ;; both seed ids share the auto-derived project prefix; pass
            ;; the bare prefix so layer-2 prefix match is ambiguous
            prefix (->> (str (fs/file-name (str/trim a-out)))
                        (re-find #"^([^-]+)-")
                        second)
            {:keys [exit out]}
            (run-knot tmp "create" "Bad" "--link" (str prefix "-") "--json")]
        (is (= 1 exit))
        (let [parsed (json/parse-string (str/trim out) true)]
          (is (= false (:ok parsed)))
          (is (= "ambiguous_id" (get-in parsed [:error :code])))
          (is (vector? (get-in parsed [:error :candidates])))))))

  (testing "knot create --link <missing> aborts before any file is written"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [before (set (map (comp str fs/file-name)
                             (fs/list-dir (fs/path tmp ".tickets"))))
            _ (run-knot tmp "create" "Bad" "--link" "kno-ghost" "--json")
            after (set (map (comp str fs/file-name)
                            (fs/list-dir (fs/path tmp ".tickets"))))]
        (is (= before after)
            "no ticket file should be created when a strict --link fails"))))

  (testing "knot create --dep <missing> succeeds (lenient on dep)"
    (with-tmp tmp
      (let [{:keys [exit out err]}
            (run-knot tmp "create" "Forward" "--dep" "kno-ghost")]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (str/includes? text "deps:"))
          (is (str/includes? text "- kno-ghost"))))))

  (testing "knot create --dep X --link X records both (cross-flag value reuse)"
    (with-tmp tmp
      (let [{t-out :out} (run-knot tmp "create" "Target")
            t-id (id-of t-out "target")
            {:keys [exit out err]}
            (run-knot tmp "create" "Both" "--dep" t-id "--link" t-id)]
        (is (zero? exit) (str "create err=" err))
        (let [text (slurp (str/trim out))]
          (is (re-find (re-pattern (str "(?m)^deps:\\n- " t-id "$")) text))
          (is (re-find (re-pattern (str "(?m)^links:\\n- " t-id "$")) text))))))

  (testing "missing title fails before relationship resolution (no --link probe)"
    (with-tmp tmp
      (let [{:keys [exit err]}
            (run-knot tmp "create" "" "--link" "kno-ghost")]
        (is (= 1 exit))
        (is (re-find #"(?i)title is required" err)
            "title-missing error is surfaced even though --link target is also bad"))))

  (testing "successful plain-text create still prints only the new ticket path"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "A")
            a-id (id-of a-out "a")
            {:keys [exit out err]}
            (run-knot tmp "create" "Wires" "--dep" a-id "--link" a-id)]
        (is (zero? exit) (str "create err=" err))
        (let [trimmed (str/trim out)]
          (is (str/ends-with? trimmed "--wires.md")
              "stdout is just the saved-path line")
          (is (= 1 (count (str/split-lines trimmed)))
              "stdout has exactly one line — no extra prose"))))))

(deftest delete-end-to-end-test
  (testing "knot delete <id> removes a leaf live ticket and prints the removed path"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Junk")
            id          (id-of c-out "junk")
            ticket-path (str/trim c-out)
            _           (is (fs/exists? ticket-path) "precondition: ticket file exists")
            {:keys [exit out err]} (run-knot tmp "delete" id)]
        (is (zero? exit) (str "delete exited non-zero; err=" err))
        (is (= ticket-path (str/trim out))
            "stdout is the removed path on its own line")
        (is (str/blank? err))
        (is (not (fs/exists? ticket-path))
            "file is gone from disk"))))

  (testing "knot delete <id> removes a leaf archived ticket"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Old")
            id           (id-of c-out "old")
            _            (run-knot tmp "close" id "--summary" "shipped")
            ;; locate the archived path before delete
            {ls-out :out}     (run-knot tmp "closed" "--json")
            archived-rel
            (-> (json/parse-string ls-out true)
                :data first)
            _ (is (= id (:id archived-rel)))
            {:keys [exit out]} (run-knot tmp "delete" id)]
        (is (zero? exit))
        (is (str/includes? out (str fs/file-separator "archive" fs/file-separator))
            (str "removed path is under archive/, got " out)))))

  (testing "knot delete <id> refuses when any live ticket has the target in :deps; exit 1, enumerate referrers on stderr"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            target-path  (str/trim a-out)
            {b-out :out} (run-knot tmp "create" "Referrer")
            ref-id       (id-of b-out "referrer")
            _            (run-knot tmp "dep" ref-id target-id)
            {:keys [exit out err]} (run-knot tmp "delete" target-id)]
        (is (= 1 exit))
        (is (str/blank? out)
            (str "plain-text refusal goes to stderr, not stdout; got out=" out))
        (is (str/includes? err ref-id)
            (str "stderr enumerates the referrer id; got err=" err))
        (is (re-find #"(?i)deps" err)
            (str "stderr names the field; got err=" err))
        (is (fs/exists? target-path)
            "target file survives the refusal"))))

  (testing "knot delete <id> --json success envelope shape"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Junk")
            id           (id-of c-out "junk")
            {:keys [exit out err]} (run-knot tmp "delete" id "--json")]
        (is (zero? exit) (str "err=" err))
        (let [env (json/parse-string (str/trim out) true)]
          (is (= 1 (:schema_version env)))
          (is (true? (:ok env)))
          (is (= id (get-in env [:data :deleted :id])))
          (is (string? (get-in env [:data :deleted :path])))
          (is (= [] (get-in env [:data :cleaned])))))))

  (testing "knot delete <id> --json refusal envelope: code=has_incoming_refs, referrers payload"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            target-path  (str/trim a-out)
            {b-out :out} (run-knot tmp "create" "Referrer")
            ref-id       (id-of b-out "referrer")
            _            (run-knot tmp "dep" ref-id target-id)
            {:keys [exit out err]} (run-knot tmp "delete" target-id "--json")]
        (is (= 1 exit))
        (is (str/blank? err)
            "JSON refusal envelope routes to stdout, not stderr")
        (let [env (json/parse-string (str/trim out) true)]
          (is (= 1 (:schema_version env)))
          (is (false? (:ok env)))
          (is (= "has_incoming_refs" (get-in env [:error :code])))
          (let [referrers (get-in env [:error :referrers])]
            (is (vector? referrers))
            (is (= [{:id ref-id :field "deps"}] referrers)
                "field is serialized as a string in the JSON payload")))
        (is (fs/exists? target-path)
            "target file is NOT deleted under JSON refusal"))))

  (testing "knot check is clean after a successful delete (no unknown_id from the removed leaf)"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Junk")
            id           (id-of c-out "junk")
            _            (run-knot tmp "delete" id)
            {:keys [exit out]} (run-knot tmp "check" "--json")
            env (json/parse-string (str/trim out) true)
            issues (get-in env [:data :issues])]
        (is (zero? exit) (str "check should exit 0; issues=" issues))
        (is (= [] issues)
            (str "no issues after deleting a leaf; got " issues))))))

(deftest delete-cascade-end-to-end-test
  (testing "knot delete --cascade rewrites a :deps referrer, unlinks the target, prints one cleaned audit line on stderr and only the removed path on stdout"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            target-path  (str/trim a-out)
            {b-out :out} (run-knot tmp "create" "Referrer")
            ref-id       (id-of b-out "referrer")
            _            (run-knot tmp "dep" ref-id target-id)
            {:keys [exit out err]} (run-knot tmp "delete" target-id "--cascade")]
        (is (zero? exit) (str "cascade exited non-zero; err=" err))
        (is (= target-path (str/trim out))
            "stdout is the removed path on its own line")
        (is (= 1 (count (str/split-lines (str/trim out))))
            "stdout has exactly one line — only the removed path")
        (is (str/includes? err (str "knot delete: cleaned " ref-id))
            (str "stderr emits a cleaned audit line for the referrer; got err=" err))
        (is (str/includes? err ":deps")
            (str "stderr names the cleaned field with a leading colon; got err=" err))
        (is (not (fs/exists? target-path))
            "target file is gone after cascade"))))

  (testing "knot delete --cascade emits one stderr audit line per cleaned referrer"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            {b-out :out} (run-knot tmp "create" "Alpha")
            alpha-id     (id-of b-out "alpha")
            {c-out :out} (run-knot tmp "create" "Beta")
            beta-id      (id-of c-out "beta")
            _            (run-knot tmp "dep" alpha-id target-id)
            _            (run-knot tmp "dep" beta-id  target-id)
            {:keys [exit err]} (run-knot tmp "delete" target-id "--cascade")
            audit-lines  (->> (str/split-lines err)
                              (filter #(str/starts-with? % "knot delete: cleaned ")))]
        (is (zero? exit))
        (is (= 2 (count audit-lines))
            (str "two referrers → two audit lines; got " audit-lines))
        (is (every? #(re-find #"\(:deps\)" %) audit-lines)
            (str "each line names the cleaned field; got " audit-lines)))))

  (testing "knot delete --cascade --json populates data.cleaned with referrer + fields rows"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            {b-out :out} (run-knot tmp "create" "Referrer")
            ref-id       (id-of b-out "referrer")
            _            (run-knot tmp "dep"  ref-id target-id)
            _            (run-knot tmp "link" ref-id target-id)
            {:keys [exit out err]} (run-knot tmp "delete" target-id
                                             "--cascade" "--json")]
        (is (zero? exit) (str "err=" err))
        (let [env (json/parse-string (str/trim out) true)]
          (is (true? (:ok env)))
          (is (= target-id (get-in env [:data :deleted :id])))
          (is (= [{:id ref-id :fields ["deps" "links"]}]
                 (get-in env [:data :cleaned]))
              "cleaned row carries every field cleaned on the referrer (deps + links)")))))

  (testing "knot check reports zero unknown_id issues after a successful cascade delete"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Target")
            target-id    (id-of a-out "target")
            {b-out :out} (run-knot tmp "create" "Referrer")
            ref-id       (id-of b-out "referrer")
            _            (run-knot tmp "dep" ref-id target-id)
            _            (run-knot tmp "delete" target-id "--cascade")
            {:keys [exit out]} (run-knot tmp "check" "--json")
            env (json/parse-string (str/trim out) true)
            issues (get-in env [:data :issues])]
        (is (zero? exit))
        (is (= [] issues)
            (str "no unknown_id issues attributable to the deleted target; got " issues))))))

(deftest if-unassigned-end-to-end-test
  (testing "start --if-unassigned fails on stderr, not a stack trace, and writes nothing"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Taken" "--assignee" "alice")
            id     (id-of-create c-out)
            path   (str/trim c-out)
            before (slurp path)
            {:keys [exit out err]} (run-knot tmp "start" id
                                             "--assignee" "agent-1"
                                             "--if-unassigned")]
        (is (= 1 exit) (str "expected exit 1, got " exit "; out=" out))
        (is (str/includes? err "alice") "stderr names the current assignee")
        (is (not (str/includes? err "Exception"))
            "a lost claim is a clean failure, not a stack trace")
        (is (= before (slurp path)) "no write on a lost claim"))))

  (testing "update --if-unassigned fails the same way"
    (with-tmp tmp
      (let [{c-out :out} (run-knot tmp "create" "Taken" "--assignee" "alice")
            id     (id-of-create c-out)
            path   (str/trim c-out)
            before (slurp path)
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--assignee" "agent-1"
                                         "--priority" "0"
                                         "--if-unassigned")]
        (is (= 1 exit))
        (is (str/includes? err "alice"))
        (is (= before (slurp path))
            "the other flags in the same call are dropped too")))))

(deftest empty-assignee-filter-end-to-end-test
  (testing "ready --assignee \"\" lists exactly the ready tickets with no assignee"
    (with-tmp tmp
      ;; `--assignee ""` because create otherwise defaults the assignee
      ;; to `git config user.name`, which is set in this repo's checkout.
      (run-knot tmp "create" "Unclaimed work" "--assignee" "")
      (run-knot tmp "create" "Claimed work" "--assignee" "alice")
      (let [{:keys [exit out err]} (run-knot tmp "ready" "--assignee" "")]
        (is (zero? exit) (str "ready --assignee \"\" err=" err))
        (is (str/includes? out "Unclaimed work"))
        (is (not (str/includes? out "Claimed work"))))))

  (testing "list --assignee \"\" mirrors the same convention"
    (with-tmp tmp
      (run-knot tmp "create" "Unclaimed work" "--assignee" "")
      (run-knot tmp "create" "Claimed work" "--assignee" "alice")
      (let [{:keys [exit out]} (run-knot tmp "list" "--assignee" "")]
        (is (zero? exit))
        (is (str/includes? out "Unclaimed work"))
        (is (not (str/includes? out "Claimed work")))))))

(deftest closure-filter-end-to-end-test
  (testing "list --closure pulls in relatives across parent/deps/links, excludes unrelated"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)
            {c-out :out} (run-knot tmp "create" "Child" "--parent" umbrella)
            child        (id-of-create c-out)
            {d-out :out} (run-knot tmp "create" "Depends on umbrella")
            dependent    (id-of-create d-out)
            {l-out :out} (run-knot tmp "create" "Linked to child")
            linked       (id-of-create l-out)]
        (run-knot tmp "dep" dependent umbrella)
        (run-knot tmp "link" linked child)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--closure" umbrella)]
          (is (zero? exit) (str "list --closure err=" err))
          (is (str/includes? out "Umbrella"))
          (is (str/includes? out "Child"))
          (is (str/includes? out "Depends on umbrella")
              "a ticket depending on the seed is in the closure")
          (is (str/includes? out "Linked to child")
              "a ticket linked to a member is in the closure")
          (is (not (str/includes? out "Unrelated")))))))

  (testing "list --closure resolves a partial (suffix) seed id"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)
            suffix       (subs umbrella (inc (str/index-of umbrella "-")))]
        (run-knot tmp "create" "Child" "--parent" umbrella)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--closure" suffix)]
          (is (zero? exit) (str "list --closure <suffix> err=" err))
          (is (str/includes? out "Child"))
          (is (not (str/includes? out "Unrelated")))))))

  (testing "list --closure multi-seed (comma) is the union of each seed's closure"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Tree A root")
            a-root       (id-of-create a-out)
            {b-out :out} (run-knot tmp "create" "Tree B root")
            b-root       (id-of-create b-out)]
        (run-knot tmp "create" "A child" "--parent" a-root)
        (run-knot tmp "create" "B child" "--parent" b-root)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]}
              (run-knot tmp "list" "--closure" (str a-root "," b-root))]
          (is (zero? exit) (str "list --closure a,b err=" err))
          (is (str/includes? out "A child"))
          (is (str/includes? out "B child"))
          (is (not (str/includes? out "Unrelated")))))))

  (testing "--via narrows the closure to the listed axes"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)
            {d-out :out} (run-knot tmp "create" "Depends on umbrella")
            dependent    (id-of-create d-out)]
        (run-knot tmp "create" "Child" "--parent" umbrella)
        (run-knot tmp "dep" dependent umbrella)
        (let [{:keys [exit out err]}
              (run-knot tmp "list" "--closure" umbrella "--via" "parent")]
          (is (zero? exit) (str "list --closure --via parent err=" err))
          (is (str/includes? out "Child") "parent-axis member retained")
          (is (not (str/includes? out "Depends on umbrella"))
              "deps-axis member excluded when --via is parent only")))))

  (testing "--closure composes with --type and the --json shape is unchanged"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)]
        (run-knot tmp "create" "Bug child" "--parent" umbrella "--type" "bug")
        (run-knot tmp "create" "Task child" "--parent" umbrella "--type" "task")
        (testing "text: --type narrows the closure result"
          (let [{:keys [exit out err]}
                (run-knot tmp "list" "--closure" umbrella "--type" "bug")]
            (is (zero? exit) (str "list --closure --type err=" err))
            (is (str/includes? out "Bug child"))
            (is (not (str/includes? out "Task child")))))
        (testing "json: rows carry no extra closure fields"
          (let [{:keys [exit out]} (run-knot tmp "list" "--closure" umbrella "--json")
                rows (json/parse-string (str/trim out) true)
                row  (first (get rows :data))]
            (is (zero? exit))
            (is (map? row))
            (is (nil? (:closure_via row)) "no closure annotation leaks into JSON")
            (is (nil? (:closure_distance row))))))))

  (testing "--closure traverses the archive: a closed seed reaches its open relatives"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)
            {g-out :out} (run-knot tmp "create" "Grandchild")
            grandchild   (id-of-create g-out)]
        ;; child links umbrella<->grandchild, then child is closed (archived).
        ;; A live-only walk would halt at the archived child and miss the
        ;; grandchild; full-corpus traversal must still reach it.
        (let [{c-out :out} (run-knot tmp "create" "Mid child" "--parent" umbrella)
              child        (id-of-create c-out)]
          (run-knot tmp "update" grandchild "--parent" child)
          (run-knot tmp "close" child "--summary" "shipped"))
        (let [{:keys [exit out err]} (run-knot tmp "list" "--closure" umbrella)]
          (is (zero? exit) (str "list --closure (archived hop) err=" err))
          (is (str/includes? out "Grandchild")
              "closure reaches a live grandchild through an archived child")))))

  (testing "--closure works on ready, blocked, and closed"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)
            {bk-out :out} (run-knot tmp "create" "Blocker child" "--parent" umbrella)
            blocker      (id-of-create bk-out)
            {bd-out :out} (run-knot tmp "create" "Blocked child" "--parent" umbrella)
            blocked      (id-of-create bd-out)]
        (run-knot tmp "dep" blocked blocker)
        (run-knot tmp "create" "Ready non-member")
        (let [{:keys [out]} (run-knot tmp "ready" "--closure" umbrella)]
          (is (str/includes? out "Blocker child") "ready member of the closure")
          (is (not (str/includes? out "Ready non-member"))))
        (let [{:keys [out]} (run-knot tmp "blocked" "--closure" umbrella)]
          (is (str/includes? out "Blocked child"))
          (is (not (str/includes? out "Blocker child"))))
        (run-knot tmp "close" blocker "--summary" "shipped")
        (let [{:keys [out]} (run-knot tmp "closed" "--closure" umbrella)]
          (is (str/includes? out "Blocker child")
              "closed --closure surfaces an archived member of the closure")))))

  (testing "--closure on an unknown seed dies in text mode (exit 1, stderr)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "list" "--closure" "kno-ghost")]
        (is (= 1 exit))
        (is (str/blank? out) "no rows printed when a seed fails to resolve")
        (is (str/includes? err "kno-ghost")))))

  (testing "--closure --json on an unknown seed emits a not_found envelope on stdout"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]}
            (run-knot tmp "list" "--closure" "kno-ghost" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err) "envelope routes to stdout")
        (is (= false (:ok parsed)))
        (is (= "not_found" (get-in parsed [:error :code]))))))

  (testing "--closure --json on an ambiguous seed emits an ambiguous_id envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (spit (str (fs/path tmp ".tickets" "kno-01abc111111--a.md"))
            "---\nid: kno-01abc111111\nstatus: open\n---\n\n# A\n")
      (spit (str (fs/path tmp ".tickets" "kno-01abc222222--b.md"))
            "---\nid: kno-01abc222222\nstatus: open\n---\n\n# B\n")
      (let [{:keys [exit out err]}
            (run-knot tmp "list" "--closure" "kno-01abc" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (str/blank? err))
        (is (= false (:ok parsed)))
        (is (= "ambiguous_id" (get-in parsed [:error :code]))))))

  (testing "an empty --closure seed is rejected at parse (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "list" "--closure" "")]
        (is (= 1 exit))
        (is (str/includes? err "--closure")))))

  (testing "an unknown --via axis is rejected at parse (exit 1)"
    (with-tmp tmp
      (let [{u-out :out} (run-knot tmp "create" "Umbrella")
            umbrella     (id-of-create u-out)]
        (let [{:keys [exit err]}
              (run-knot tmp "list" "--closure" umbrella "--via" "bogus")]
          (is (= 1 exit))
          (is (str/includes? err "--via")))))))

(deftest component-filter-end-to-end-test
  (testing "list --component isolates the seed's live component, excludes the rest"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Island anchor")
            anchor       (id-of-create a-out)
            {d-out :out} (run-knot tmp "create" "Depends on anchor")
            dependent    (id-of-create d-out)
            {l-out :out} (run-knot tmp "create" "Linked to anchor")
            linked       (id-of-create l-out)]
        (run-knot tmp "dep" dependent anchor)
        (run-knot tmp "link" linked anchor)
        (run-knot tmp "create" "Unrelated island")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--component" anchor)]
          (is (zero? exit) (str "list --component err=" err))
          (is (str/includes? out "Island anchor"))
          (is (str/includes? out "Depends on anchor") "deps neighbor is in the component")
          (is (str/includes? out "Linked to anchor") "links neighbor is in the component")
          (is (not (str/includes? out "Unrelated island"))
              "a ticket on a different island is excluded")))))

  (testing "list --component on a singleton seed returns just the seed"
    (with-tmp tmp
      (let [{s-out :out} (run-knot tmp "create" "All alone")
            solo         (id-of-create s-out)]
        (run-knot tmp "create" "Someone else")
        (let [{:keys [exit out]} (run-knot tmp "list" "--component" solo)]
          (is (zero? exit))
          (is (str/includes? out "All alone"))
          (is (not (str/includes? out "Someone else")))))))

  (testing "list --component resolves a partial (suffix) seed id"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)
            suffix       (subs anchor (inc (str/index-of anchor "-")))
            {d-out :out} (run-knot tmp "create" "Dependent")
            dependent    (id-of-create d-out)]
        (run-knot tmp "dep" dependent anchor)
        (run-knot tmp "create" "Unrelated")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--component" suffix)]
          (is (zero? exit) (str "list --component <suffix> err=" err))
          (is (str/includes? out "Dependent"))
          (is (not (str/includes? out "Unrelated")))))))

  (testing "live-induced: a closed bridge severs the cluster (closed non-conductive)"
    (with-tmp tmp
      ;; anchor -links- mid, mid -links- far; close mid. anchor's live
      ;; component is {anchor} only — far is unreachable through the closed mid.
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)
            {m-out :out} (run-knot tmp "create" "Mid bridge")
            mid          (id-of-create m-out)
            {f-out :out} (run-knot tmp "create" "Far side")
            far          (id-of-create f-out)]
        (run-knot tmp "link" anchor mid)
        (run-knot tmp "link" mid far)
        (run-knot tmp "close" mid "--summary" "shipped")
        (let [{:keys [exit out]} (run-knot tmp "list" "--component" anchor)]
          (is (zero? exit))
          (is (str/includes? out "Anchor"))
          (is (not (str/includes? out "Far side"))
              "the far side is in a different live component once the bridge closes")))))

  (testing "--component composes with --type, and the --json cc shape is unchanged"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)
            {b-out :out} (run-knot tmp "create" "Bug member" "--type" "bug")
            bug          (id-of-create b-out)
            {t-out :out} (run-knot tmp "create" "Task member" "--type" "task")
            task         (id-of-create t-out)]
        (run-knot tmp "dep" bug anchor)
        (run-knot tmp "dep" task anchor)
        (testing "text: --type narrows the component result"
          (let [{:keys [exit out err]}
                (run-knot tmp "list" "--component" anchor "--type" "bug")]
            (is (zero? exit) (str "list --component --type err=" err))
            (is (str/includes? out "Bug member"))
            (is (not (str/includes? out "Task member")))))
        (testing "json: rows carry the cc integer (filter does not alter output shape)"
          (let [{:keys [exit out]} (run-knot tmp "list" "--component" anchor "--json")
                rows (json/parse-string (str/trim out) true)
                row  (first (get rows :data))]
            (is (zero? exit))
            (is (map? row))
            (is (integer? (:cc row))
                "the seed's component is multi-member, so cc is a global ordinal")
            (is (nil? (:component row)) "no --component annotation leaks into JSON"))))))

  (testing "--component works on ready and blocked"
    (with-tmp tmp
      (let [{bk-out :out} (run-knot tmp "create" "Blocker")
            blocker       (id-of-create bk-out)
            {bd-out :out} (run-knot tmp "create" "Blocked dependent")
            blocked       (id-of-create bd-out)]
        (run-knot tmp "dep" blocked blocker)
        (run-knot tmp "create" "Ready non-member")
        (run-knot tmp "create" "Blocked non-member")
        (let [{:keys [out]} (run-knot tmp "ready" "--component" blocker)]
          (is (str/includes? out "Blocker") "ready member of the component")
          (is (not (str/includes? out "Ready non-member"))))
        (let [{:keys [out]} (run-knot tmp "blocked" "--component" blocker)]
          (is (str/includes? out "Blocked dependent"))
          (is (not (str/includes? out "Blocker")) "blocker is ready, not blocked")
          (is (not (str/includes? out "Blocked non-member")))))))

  (testing "--component on a closed seed is a fail-fast error (exit 1, stderr)"
    (with-tmp tmp
      (let [{x-out :out} (run-knot tmp "create" "Will close")
            x-id         (id-of-create x-out)]
        (run-knot tmp "close" x-id "--summary" "done")
        (let [{:keys [exit out err]} (run-knot tmp "list" "--component" x-id)]
          (is (= 1 exit))
          (is (str/blank? out) "no rows printed for a closed seed")
          (is (str/includes? err "closed"))))))

  (testing "--component together with --closure is a fail-fast error (exit 1)"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)]
        (let [{:keys [exit err]}
              (run-knot tmp "list" "--component" anchor "--closure" anchor)]
          (is (= 1 exit))
          (is (str/includes? err "--component"))
          (is (str/includes? err "--closure"))))))

  (testing "an ordinal is not accepted as a seed (a bare integer fails to resolve)"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)
            {d-out :out} (run-knot tmp "create" "Dependent")
            dependent    (id-of-create d-out)]
        (run-knot tmp "dep" dependent anchor)
        (let [{:keys [exit out]} (run-knot tmp "list" "--component" "1")]
          (is (= 1 exit) "a bare ordinal does not resolve to a ticket id")
          (is (str/blank? out))))))

  (testing "--component is rejected on closed (no live components in the archive)"
    (with-tmp tmp
      (let [{a-out :out} (run-knot tmp "create" "Anchor")
            anchor       (id-of-create a-out)]
        (let [{:keys [exit err]} (run-knot tmp "closed" "--component" anchor)]
          (is (= 1 exit) "closed has no --component flag")
          (is (not (str/blank? err)))))))

  (testing "an empty --component seed is rejected at parse (exit 1)"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "list" "--component" "")]
        (is (= 1 exit))
        (is (str/includes? err "--component"))))))

(deftest section-heading-guard-end-to-end-test
  (testing "create --description with a `## ` heading exits 1 before any write"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "create" "T"
                                         "--description" "## Problem\n\nIt broke.\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "## Problem"))
        (is (str/includes? err "###"))
        (is (str/includes? err "--body"))
        (is (empty? (fs/glob tmp ".tickets/*.md"))
            "no ticket file written"))))

  (testing "create --design --json refuses with the invalid_argument envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit out err]} (run-knot tmp "create" "T"
                                             "--design" "## Approach\n" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"## Approach" (get-in parsed [:error :message])))
        (is (nil? (:data parsed))))))

  (testing "update --description refuses; --json uses the error envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--description" "## Problem\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "## Problem"))
        (let [{:keys [exit out err]} (run-knot tmp "update" id
                                               "--design" "## Approach\n" "--json")
              parsed (json/parse-string (str/trim out) true)]
          (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
          (is (= false (:ok parsed)))
          (is (= "invalid_argument" (get-in parsed [:error :code])))
          (is (re-find #"## Approach" (get-in parsed [:error :message]))))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (not (str/includes? shown "## Problem")))
          (is (not (str/includes? shown "## Approach")))))))

  (testing "update --body still accepts `## ` sections"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--body" "## Description\n\nD.\n")]
        (is (zero? exit) (str "update --body err=" err))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "## Description"))))))

  (testing "add-note refuses the text arg, piped stdin, and JSON gets the envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "add-note" id "## Findings")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "## Findings"))
        (is (str/includes? err "###"))
        (let [{:keys [exit err]} (run-knot-with-stdin tmp "## Findings\n"
                                                      "add-note" id)]
          (is (= 1 exit) (str "expected exit 1; err=" err))
          (is (str/includes? err "## Findings")))
        (let [{:keys [exit out err]} (run-knot tmp "add-note" id
                                               "## Findings" "--json")
              parsed (json/parse-string (str/trim out) true)]
          (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
          (is (= false (:ok parsed)))
          (is (= "invalid_argument" (get-in parsed [:error :code])))
          (is (re-find #"## Findings" (get-in parsed [:error :message]))))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (not (str/includes? shown "## Findings"))))))))

(deftest fenced-section-heading-end-to-end-test
  (testing "fenced # lines go in through create and add-note and show back verbatim"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [fenced "```sh\n# a shell comment\necho hi\n```"
            {:keys [exit out err]} (run-knot tmp "create" "fence" "-d" fenced)
            id (id-of out "fence")]
        (is (zero? exit) (str "create err=" err))
        (let [{:keys [exit err]} (run-knot tmp "add-note" id "```\n# c\n```")]
          (is (zero? exit) (str "add-note err=" err)))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown fenced))
          (is (str/includes? shown "```\n# c\n```"))))))

  (testing "an open fence exits 1 with its own message; --json gets the error envelope"
    (with-tmp tmp
      (fs/create-dirs (fs/path tmp ".tickets"))
      (let [{:keys [exit err]} (run-knot tmp "create" "T" "-d" "```\nopen\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "opens a code fence"))
        (is (empty? (fs/glob tmp ".tickets/*.md")) "no ticket file written"))
      (let [{:keys [exit out]} (run-knot tmp "create" "T" "--design" "~~~\nopen\n" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"opens a code fence at \"~~~\"" (get-in parsed [:error :message]))))
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]} (run-knot tmp "add-note" id "```\nopen" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"note content opens a code fence" (get-in parsed [:error :message])))))))

(deftest body-open-fence-guard-end-to-end-test
  (testing "update --body that leaves a fence open exits 1 and writes nothing"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id "--body"
                                         "## Description\n\n```sh\necho open\n\n## Notes\n\nx\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "--body opens a code fence at \"```sh\""))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "Old.")
              "refused before any write — the old body stands")))))

  (testing "--json refuses with the invalid_argument envelope"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]} (run-knot tmp "update" id "--body" "~~~\nopen\n" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"--body opens a code fence at \"~~~\"" (get-in parsed [:error :message]))))))

  (testing "a body whose fences all close, a fenced ## line included, is written"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id (id-of out "t")
            body "## Description\n\n```md\n## Not a section\n```\n\n## Design\n\nd\n"
            {:keys [exit err]} (run-knot tmp "update" id "--body" body)
            {shown :out} (run-knot tmp "show" id "--json")
            sections (get-in (json/parse-string (str/trim shown) true) [:data :sections])]
        (is (zero? exit) (str "update err=" err))
        (is (= #{:description :design} (set (keys sections))))))))

(deftest open-fence-check-end-to-end-test
  (testing "knot check warns about a ticket file edited by hand to leave a fence open"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id   (id-of out "t")
            path (first (fs/glob tmp ".tickets/*.md"))]
        (spit (str path) (str (slurp (str path)) "\n```sh\necho open\n"))
        (let [{:keys [exit out]} (run-knot tmp "check" "--json")
              issues (get-in (json/parse-string (str/trim out) true) [:data :issues])
              hit    (filter #(= "open_fence" (:code %)) issues)]
          (is (zero? exit) "a warning alone exits 0")
          (is (= 1 (count hit)))
          (is (= "warning" (:severity (first hit))))
          (is (= [id] (:ids (first hit)))))))))

(deftest summary-fence-guard-end-to-end-test
  (testing "close --summary with a ## line exits 1 and writes nothing"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "close" id "--summary" "done\n## Stray")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "--summary contains the heading \"## Stray\""))
        (let [{shown :out} (run-knot tmp "show" id "--json")
              data (:data (json/parse-string (str/trim shown) true))]
          (is (= "open" (:status data)))
          (is (= #{:description} (set (keys (:sections data)))))))))

  (testing "defer --summary with an open fence refuses with invalid_argument under --json"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]} (run-knot tmp "defer" id "--summary" "later\n```\nopen" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"--summary opens a code fence" (get-in parsed [:error :message]))))))

  (testing "status <terminal> --summary with a # line refuses with invalid_argument under --json"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out]} (run-knot tmp "status" id "closed" "--summary" "done\n# H1" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit))
        (is (= "invalid_argument" (get-in parsed [:error :code])))))))

(deftest stored-open-fence-guard-end-to-end-test
  (let [open-fence! (fn [tmp]
                      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
                            id   (id-of out "t")
                            path (str (first (fs/glob tmp ".tickets/*.md")))]
                        (spit path (str (slurp path) "\n```sh\necho open\n"))
                        [id path]))]
    (doseq [argv [["update" :id "--description" "New."]
                  ["update" :id "--design" "D."]
                  ["add-note" :id "a note"]
                  ["update" :id "--status" "closed" "--summary" "done"]]]
      (testing (str (first argv) " " (str/join " " (drop 2 argv)) " on an open fence exits 1 and writes nothing")
        (with-tmp tmp
          (let [[id path] (open-fence! tmp)
                before    (slurp path)
                {:keys [exit err]} (apply run-knot tmp (replace {:id id} argv))]
            (is (= 1 exit) (str "expected exit 1; err=" err))
            (is (str/includes? err "the ticket body opens a code fence at \"```sh\""))
            (is (= before (slurp path)))))))

    (doseq [argv [["add-note" :id "a note"]
                  ["update" :id "--description" "New."]
                  ["close" :id "--summary" "done"]]]
      (testing (str (first argv) " --json on an open fence is an invalid_argument envelope")
        (with-tmp tmp
          (let [[id _] (open-fence! tmp)
                {:keys [exit out]} (apply run-knot tmp (concat (replace {:id id} argv) ["--json"]))
                parsed (json/parse-string (str/trim out) true)]
            (is (= 1 exit))
            (is (= "invalid_argument" (get-in parsed [:error :code])))))))

    (testing "update --body closes the fence, after which add-note writes"
      (with-tmp tmp
        (let [[id _] (open-fence! tmp)
              r1 (run-knot tmp "update" id "--body" "## Description\n\n```sh\necho open\n```\n")
              r2 (run-knot tmp "add-note" id "after")]
          (is (zero? (:exit r1)) (:err r1))
          (is (zero? (:exit r2)) (:err r2)))))))

(deftest reserved-section-guard-end-to-end-test
  (testing "update --body with a reserved heading exits 1, naming the field and its writer"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--body" "## Blockers\n\n- kno-1\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "## Blockers"))
        (is (str/includes? err "deps field"))
        (is (str/includes? err "knot dep"))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "Old.")
              "refused before any write — the old body stands")))))

  (testing "the Children heading as show renders it, progress suffix and all, is refused too"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T" "--description" "Old.")
            id (id-of out "t")
            {:keys [exit err]} (run-knot tmp "update" id
                                         "--body" "## Children (1/2)\n\n- kno-1\n")]
        (is (= 1 exit) (str "expected exit 1; err=" err))
        (is (str/includes? err "## Children"))
        (is (str/includes? err "--parent"))
        (let [{shown :out} (run-knot tmp "show" id)]
          (is (str/includes? shown "Old."))))))

  (testing "--json refuses with the invalid_argument envelope and no data slot"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id (id-of out "t")
            {:keys [exit out err]} (run-knot tmp "update" id
                                             "--body" "## Children\n\n- kno-1\n"
                                             "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (= 1 exit) (str "expected exit 1, got " exit "; err=" err))
        (is (= false (:ok parsed)))
        (is (= "invalid_argument" (get-in parsed [:error :code])))
        (is (re-find #"## Children" (get-in parsed [:error :message])))
        (is (re-find #"--parent" (get-in parsed [:error :message])))
        (is (nil? (:data parsed))))))

  (testing "check reports reserved_section for a body written past the guard"
    (with-tmp tmp
      (let [{:keys [out]} (run-knot tmp "create" "T")
            id   (id-of out "t")
            path (first (fs/glob tmp ".tickets/*.md"))]
        (spit (fs/file path)
              (str/replace (slurp (fs/file path))
                           #"(?s)\n\n$"
                           "\n\n## Linked\n\n- kno-1\n"))
        (let [{:keys [exit out]} (run-knot tmp "check" "--code" "reserved_section")]
          (is (zero? exit) "a warning never changes the exit code")
          (is (str/includes? out "reserved_section"))
          (is (str/includes? out id)))))))

(deftest skill-install-test
  ;; Expected paths canonicalize tmp: knot's output resolves cwd first
  ;; (macOS /var → /private/var, Windows 8.3 names), so the raw temp-dir
  ;; string is not what the CLI prints.
  (testing "with no dir, the skill lands in .claude/skills/knot and is listed"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out err]} (run-knot tmp "skill" "install")]
        (is (zero? exit) (str "err=" err))
        (is (str/includes? out (str (fs/path (fs/canonicalize tmp) ".claude" "skills" "knot"))))
        (is (str/includes? out "SKILL.md"))
        (is (str/includes? out "references/json.md"))
        (is (str/blank? err) "no hint when the target is the effective skill dir")
        (is (fs/regular-file? (fs/path tmp ".claude" "skills" "knot" "SKILL.md")))
        (is (fs/regular-file? (fs/path tmp ".claude" "skills" "knot"
                                       "agents" "openai.yaml"))))))

  (testing "an explicit dir installs there and hints at :skill-dir on stderr"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit err]} (run-knot tmp "skill" "install" "agents/knot")]
        (is (zero? exit))
        (is (fs/regular-file? (fs/path tmp "agents" "knot" "SKILL.md")))
        (is (str/includes? err ":skill-dir"))
        (is (str/includes? err "\"agents/knot\"") "the hint echoes the dir as typed"))))

  (testing "a configured :skill-dir is the default target, and gets no hint"
    (with-tmp tmp
      (run-knot tmp "init")
      (spit (str (fs/path tmp ".knot.edn")) "{:skill-dir \"agents/knot\"}")
      (let [{:keys [exit out err]} (run-knot tmp "skill" "install")]
        (is (zero? exit) (str "err=" err))
        (is (str/includes? out (str (fs/path (fs/canonicalize tmp) "agents" "knot"))))
        (is (str/blank? err))
        (is (fs/regular-file? (fs/path tmp "agents" "knot" "SKILL.md"))))))

  (testing "--json returns the target dir and the written files"
    (with-tmp tmp
      (run-knot tmp "init")
      (let [{:keys [exit out]} (run-knot tmp "skill" "install" "--json")
            parsed (json/parse-string (str/trim out) true)]
        (is (zero? exit))
        (is (true? (:ok parsed)))
        (is (= (fs/unixify (fs/path (fs/canonicalize tmp) ".claude" "skills" "knot"))
               (get-in parsed [:data :dir])))
        (is (= ["SKILL.md" "agents/openai.yaml" "references/autonomous.md"
                "references/graph.md" "references/json.md"
                "references/lifecycle.md" "references/writes.md"]
               (get-in parsed [:data :files]))))))

  (testing "without a project and without a dir, install refuses"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "skill" "install")]
        (is (= 1 exit))
        (is (str/includes? err "no project found")))))

  (testing "without a project, an explicit dir still installs"
    (with-tmp tmp
      (let [{:keys [exit]} (run-knot tmp "skill" "install" "here")]
        (is (zero? exit))
        (is (fs/regular-file? (fs/path tmp "here" "SKILL.md"))))))

  (testing "bare `knot skill` prints the group help and exits 1"
    (with-tmp tmp
      (let [{:keys [exit out]} (run-knot tmp "skill")]
        (is (= 1 exit))
        (is (str/includes? out "knot skill install")))))

  (testing "an unknown subcommand is an error"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "skill" "uninstall")]
        (is (= 1 exit))
        (is (str/includes? err "unknown subcommand"))))))

(defn- doc-id-from-json
  "The document id out of a `--json` document envelope."
  [out]
  (get-in (json/parse-string out true) [:data :id]))

(deftest document-group-end-to-end-test
  (testing "add, list, show, replace and delete round-trip through the real CLI"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            add (run-knot tmp "document" "add" tid
                          "--title" "Rollout plan" "--type" "plan" "--json"
                          "step one")
            did (doc-id-from-json (:out add))]
        (is (zero? (:exit add)) (str "add err=" (:err add)))
        (is (re-matches #"[a-z0-9]+-[0-9a-z]+-d[0-9a-z]+" did)
            "a document id embeds its owning ticket, then the -d marker and a random tail")
        (is (not (re-matches #"[a-z0-9]+-01[0-9a-z]+" did)))

        (let [{:keys [exit out]} (run-knot tmp "document" "list" tid "--json")
              docs (get-in (json/parse-string out true) [:data :documents])]
          (is (zero? exit))
          (is (= ["Rollout plan"] (mapv :title docs)))
          (is (= ["plan"] (mapv :type docs))))

        (let [{:keys [exit out]} (run-knot tmp "document" "show" did "--json")]
          (is (zero? exit))
          (is (= "step one" (get-in (json/parse-string out true) [:data :body]))))

        (let [{:keys [exit]} (run-knot tmp "document" "replace" did
                                       "--title" "Rollout plan v2" "--type" "spec"
                                       "step two")
              {:keys [out]}  (run-knot tmp "document" "show" did "--json")
              d              (get-in (json/parse-string out true) [:data])]
          (is (zero? exit))
          (is (= "Rollout plan v2" (:title d)))
          (is (= "spec" (:type d)))
          (is (= "step two" (:body d))))

        (let [{:keys [exit]} (run-knot tmp "document" "delete" did)
              {:keys [out]}  (run-knot tmp "document" "list" tid "--json")]
          (is (zero? exit))
          (is (= [] (get-in (json/parse-string out true) [:data :documents])))))))

  (testing "a document body arrives on stdin when no text argument is given"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit out]}
            (run-knot-with-stdin tmp "## A heading\n\nprose\n"
                                 "document" "add" tid "--title" "T" "--json")
            did (doc-id-from-json out)]
        (is (zero? exit))
        (let [{:keys [out]} (run-knot tmp "document" "show" did "--json")]
          (is (= "## A heading\n\nprose\n"
                 (get-in (json/parse-string out true) [:data :body]))
              "a document body is opaque — a ticket body would refuse a reserved heading")))))

  (testing "put on a selector that matches nothing emits doc_not_found and creates nothing"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit out]} (run-knot tmp "document" "replace" "kno-dnope"
                                         "--title" "T" "--type" "spec" "--json" "b")
            parsed (json/parse-string out true)]
        (is (= 1 exit))
        (is (false? (:ok parsed)))
        (is (= "doc_not_found" (get-in parsed [:error :code])))
        (let [{:keys [out]} (run-knot tmp "document" "list" tid "--json")]
          (is (= [] (get-in (json/parse-string out true) [:data :documents])))))))

  (testing "an ambiguous selector emits ambiguous_doc with its candidates"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            a   (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "spec"
                                                  "--json" "a")))
            b   (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "plan"
                                                  "--json" "b")))
            {:keys [exit out]} (run-knot tmp "document" "show" "Design"
                                         "--ticket" tid "--json")
            parsed (json/parse-string out true)]
        (is (= 1 exit))
        (is (= "ambiguous_doc" (get-in parsed [:error :code])))
        (is (= (sort [a b]) (sort (get-in parsed [:error :candidates])))))))

  (testing "a type outside :doc-types emits invalid_doc_type and writes nothing"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit out]} (run-knot tmp "document" "add" tid
                                         "--title" "T" "--type" "wat" "--json" "b")
            parsed (json/parse-string out true)]
        (is (= 1 exit))
        (is (= "invalid_doc_type" (get-in parsed [:error :code])))
        (is (= "wat" (get-in parsed [:error :value])))
        (is (= ["spec" "plan" "other"] (get-in parsed [:error :allowed])))
        (let [{:keys [out]} (run-knot tmp "document" "list" tid "--json")]
          (is (= [] (get-in (json/parse-string out true) [:data :documents])))))))

  (testing "documents never appear in the ticket corpus, and check stays clean"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "T" "--type" "spec" "body")
        (let [{:keys [out]} (run-knot tmp "list" "--json")]
          (is (= 1 (count (get-in (json/parse-string out true) [:data])))
              "the document must not be loaded as a ticket"))
        (let [{:keys [exit out]} (run-knot tmp "check" "--json")
              parsed (json/parse-string out true)]
          (is (zero? exit) (str "check should be clean, got " out))
          (is (= [] (get-in parsed [:data :issues])))
          (is (= 1 (get-in parsed [:data :scanned :docs])))))))

  (testing "bare `knot document` prints the group help and exits 1"
    (with-tmp tmp
      (let [{:keys [exit out]} (run-knot tmp "document")]
        (is (= 1 exit))
        (is (str/includes? out "document")))))

  (testing "no doc or docs alias is dispatched"
    (with-tmp tmp
      (let [{:keys [exit err]} (run-knot tmp "doc" "ls" "kno-01abc")]
        (is (= 1 exit))
        (is (str/includes? err "unknown command: doc"))))))

(deftest a-trailing-value-flag-is-refused-on-every-command-test
  (with-tmp tmp
    (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
      (doseq [[flag argv] [["--title" ["update" tid "--title"]]
                           ["--assignee" ["update" tid "--assignee"]]
                           ["--type" ["create" "X" "--type"]]
                           ["--status" ["list" "--status"]]
                           ["--assignee" ["start" tid "--assignee"]]
                           ["--summary" ["close" tid "--summary"]]
                           ["--title" ["update" tid "--title" "--json"]]
                           ["--summary" ["close" tid "--summary" "--json"]]
                           ["--title" ["update" tid "--title" "--priority" "1"]]
                           ["--description" ["update" tid "--description"]]
                           ["-d" ["update" tid "-d" "--json"]]
                           ["--body" ["update" tid "--body"]]
                           ["--design" ["create" "X" "--design"]]]]
        (let [{:keys [exit err]} (apply run-knot tmp argv)]
          (is (= 1 exit) (str/join " " argv))
          (is (str/includes? err (str flag " needs a value")) (str/join " " argv))))
      (is (= "Alpha" (get-in (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)
                             [:data :title]))
          "update --title must not write true into the ticket")
      (is (not (str/includes? (:out (run-knot tmp "show" tid)) "--json"))
          "update -d --json must not write --json into the body")
      (testing "a value that merely starts with a dash is still accepted"
        (run-knot tmp "update" tid "--title=--json")
        (is (= "--json" (get-in (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)
                                [:data :title])))))))

(deftest an-outside-docs-dir-is-invalid-config-test
  (with-tmp tmp
    (run-knot tmp "init" "--prefix" "kno")
    (let [cfg (str (fs/path tmp ".knot.edn"))]
      (spit cfg (str/replace-first (slurp cfg) "\n{" "\n{:docs-dir \"../elsewhere\"")))
    (let [{:keys [exit out]} (run-knot tmp "check" "--json")]
      (is (= 2 exit))
      (is (= "config_invalid" (get-in (json/parse-string out true) [:error :code]))))
    (let [{:keys [out]} (run-knot tmp "info" "--json")]
      (is (= "config_invalid" (get-in (json/parse-string out true) [:error :code]))))))

(deftest other-markdown-under-docs-dir-is-not-a-document-test
  (with-tmp tmp
    (run-knot tmp "init" "--prefix" "kno")
    (let [cfg (str (fs/path tmp ".knot.edn"))]
      (spit cfg (str/replace-first (slurp cfg) "\n{" "\n{:docs-dir \"docs\"")))
    (fs/create-dirs (fs/path tmp "docs" "adr"))
    (spit (str (fs/path tmp "docs" "adr" "0001-record.md")) "# ADR 1\n\nbody\n")
    (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
      (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "body")
      (is (zero? (:exit (run-knot tmp "check"))))
      (is (= 1 (get-in (json/parse-string (:out (run-knot tmp "info" "--json")) true)
                       [:data :counts :doc_count]))))))

(deftest check-table-shows-a-dash-for-a-document-with-no-id-test
  (with-tmp tmp
    (let [tid  (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
          _    (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "body")
          f    (str (first (fs/glob (fs/path tmp ".tickets" "docs" tid) "*.md")))
          _    (spit f (str/replace (slurp f) #"(?m)^(id|type): .*\n" ""))
          {:keys [out]} (run-knot tmp "check")
          row  (first (filter #(str/includes? % "invalid_doc_type") (str/split-lines out)))]
      (is (some? row))
      (is (str/includes? row "—"))
      (is (not-any? nil? (mapcat :ids (get-in (json/parse-string (:out (run-knot tmp "check" "--json")) true)
                                              [:data :issues])))))))

(deftest check-refuses-a-valueless-flag-as-an-argument-error-test
  (with-tmp tmp
    (doseq [argv [["check" "--code"] ["check" "--code" "--json"] ["check" "--severity"]]]
      (let [{:keys [exit out err]} (apply run-knot tmp argv)]
        (is (= 2 exit) (str/join " " argv))
        (is (str/blank? out) (str/join " " argv))
        (is (str/includes? err "needs a value") (str/join " " argv))))))

(deftest a-malformed-document-does-not-break-other-commands-test
  (with-tmp tmp
    (let [a    (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
          b    (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")
          good (doc-id-from-json (:out (run-knot tmp "document" "add" a "--title" "G"
                                                 "--type" "spec" "--json" "g")))
          _    (run-knot tmp "document" "add" b "--title" "Bad" "--type" "spec" "b")
          bad  (str (first (fs/glob (fs/path tmp ".tickets" "docs" b) "*.md")))]
      (spit bad "---\nid: [unclosed\ntitle: x\n---\nbody\n")
      (is (zero? (:exit (run-knot tmp "document" "show" good))))
      (doseq [cmd ["list" "ready" "blocked" "closed"]]
        (is (zero? (:exit (run-knot tmp cmd))) cmd))
      (is (= 1 (:exit (run-knot tmp "check"))) "check still reports it"))))

(deftest a-partial-document-id-matching-an-unparseable-document-is-ambiguous-test
  (with-tmp tmp
    (let [tid     (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
          add     (fn [title]
                    (doc-id-from-json (:out (run-knot tmp "document" "add" tid "--title" title
                                                      "--type" "spec" "--json" "x"))))
          a       (add "A")
          b       (add "B")
          bad     (str (first (fs/glob (fs/path tmp ".tickets" "docs" tid) (str b "--*.md"))))
          _       (spit bad "---\nid: [unclosed\ntitle: x\n---\nbody\n")
          files   #(mapv (comp slurp str) (sort (fs/glob tmp ".tickets/**.md")))
          before  (files)
          sel     (str tid "-d")
          deleted (run-knot tmp "document" "delete" sel)
          shown   (run-knot tmp "document" "show" sel "--json")
          env     (json/parse-string (str/trim (:out shown)) true)]
      (is (= 1 (:exit deleted)) (:err deleted))
      (is (str/includes? (:err deleted) bad) "the message names the unparseable file")
      (is (= before (files)) "no file changes")
      (is (= 1 (:exit shown)))
      (is (= "ambiguous_doc" (get-in env [:error :code])) (:out shown))
      (is (= #{a b} (set (get-in env [:error :candidates]))) (:out shown))
      (let [exact (run-knot tmp "document" "show" b)]
        (is (= 1 (:exit exact)))
        (is (str/includes? (:err exact) "while parsing")
            "an id matching only the unparseable file fails with its parse error")))))

(deftest document-flags-accept-a-dash-leading-value-test
  (with-tmp tmp
    (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
          did (doc-id-from-json (:out (run-knot tmp "document" "add" tid "--title" "-draft notes"
                                                "--type" "spec" "--json" "b")))
          title #(get-in (json/parse-string (:out (run-knot tmp "document" "show" did "--json")) true)
                         [:data :title])]
      (is (= "-draft notes" (title)))
      (is (zero? (:exit (run-knot tmp "document" "replace" did "--title" "-v2" "--type" "spec" "c"))))
      (is (= "-v2" (title))))))

(deftest a-value-flag-given-no-value-is-refused-test
  (with-tmp tmp
    (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
          did (doc-id-from-json (:out (run-knot tmp "document" "add" tid "--title" "D"
                                                "--type" "spec" "--json" "b")))]
      (doseq [[flag argv] [["--title" ["document" "add" tid "--title"]]
                           ["--type" ["document" "add" tid "--title" "T" "--type"]]
                           ["--title" ["document" "replace" did "--title" "--type" "spec"]]
                           ["--type" ["document" "replace" did "--title" "T" "--type"]]
                           ["--ticket" ["document" "delete" did "--ticket"]]]]
        (let [{:keys [exit err]} (apply run-knot tmp argv)]
          (is (= 1 exit) (str/join " " argv))
          (is (str/includes? err (str flag " needs a value")) (str/join " " argv)))
        (let [{:keys [out]} (apply run-knot tmp (conj argv "--json"))]
          (is (= "invalid_argument" (get-in (json/parse-string out true) [:error :code]))
              (str/join " " argv)))))))

(deftest misfiled-document-is-not-a-ticket-test
  (testing "a document file in the tickets directory is never read or written as a ticket"
    (with-tmp tmp
      (let [tid  (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            did  (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                   "--title" "D" "--type" "spec"
                                                   "--json" "body")))
            from (first (fs/glob (fs/path tmp ".tickets" "docs" tid) "*.md"))
            to   (fs/path tmp ".tickets" (fs/file-name from))
            _    (fs/move from to)
            before (slurp (str to))]
        (is (= [tid] (map :id (:data (json/parse-string
                                      (:out (run-knot tmp "list" "--json")) true)))))
        (is (= tid (get-in (json/parse-string
                            (:out (run-knot tmp "show" (subs tid 0 9) "--json")) true)
                           [:data :id])))
        (doseq [argv [["start" did] ["close" did "--summary" "x"]
                      ["status" did "open"] ["update" did "--priority" "1"]]]
          (is (= 1 (:exit (apply run-knot tmp argv))) (first argv)))
        (is (= before (slurp (str to))) "no command wrote to the file")
        (is (not (str/includes? (:out (run-knot tmp "prime")) did)))))))

(deftest type-as-a-document-selector-end-to-end-test
  (testing "--type answers the same ownership question as list and show"
    ;; A misfiled document: --type must scope by directory like `show` and `document list`.
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (run-knot tmp "document" "add" a "--title" "The spec" "--type" "spec" "sbody")
        ;; move a's document into b's directory, leaving its ticket field alone
        (let [from (first (fs/glob (fs/path tmp ".tickets" "docs" a) "*.md"))
              to   (fs/path tmp ".tickets" "docs" b)]
          (fs/create-dirs to)
          (fs/move from (fs/path to (fs/file-name from))))

        (let [listed (get-in (json/parse-string
                              (:out (run-knot tmp "document" "list" a "--json")) true)
                             [:data :documents])
              shown  (get-in (json/parse-string
                              (:out (run-knot tmp "show" a "--json")) true)
                             [:data :documents])
              {:keys [exit err]} (run-knot tmp "document" "show" a "--type" "spec")]
          (is (empty? listed) "document list says the ticket owns nothing")
          (is (empty? shown)  "show agrees")
          (is (= 1 exit) "--type must agree rather than finding it corpus-wide")
          (is (str/includes? err "it owns no documents"))))))

  (testing "--type refuses a missing value rather than printing a Clojure one"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit err]} (run-knot tmp "document" "show" tid "--type")]
        (is (= 1 exit))
        (is (str/includes? err "--type needs a value"))
        (is (not (str/includes? err "no true document"))
            "a boolean must not reach user-facing prose")
        (is (= 1 (count (re-seq #"knot document show:" err)))
            "one command prefix, not two"))))

  (testing "--type refuses to be combined with --ticket rather than ignoring it"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "The spec" "--type" "spec" "sbody")
        (let [{:keys [exit err]} (run-knot tmp "document" "show" tid
                                           "--type" "spec" "--ticket" tid)]
          (is (= 1 exit))
          (is (str/includes? err "cannot be combined"))
          (is (= 1 (count (re-seq #"knot document show:" err))))))))

  (testing "a partial owning id resolves, since the owner is strict-resolved"
    ;; One ticket only: a truncated prefix would be ambiguous between two.
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "The spec" "--type" "spec" "sbody")
        (let [{:keys [exit out]} (run-knot tmp "document" "show" (subs tid 0 11)
                                           "--type" "spec" "--json")]
          (is (zero? exit))
          (is (= "The spec" (get-in (json/parse-string out true) [:data :title])))))))

  (testing "--type resolves a ticket's single document of that type"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :doc-types [\"spec\" \"plan\" \"other\"]"
                               " :doc-types [\"spec\" \"plan\" \"adr\" \"other\"]")))
      (let [tid  (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            tid2 (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (run-knot tmp "document" "add" tid "--title" "The spec" "--type" "spec" "sbody")
        (run-knot tmp "document" "add" tid "--title" "Plan one" "--type" "plan" "p1")
        (run-knot tmp "document" "add" tid "--title" "Plan two" "--type" "plan" "p2")

        (testing "exactly one of that type resolves, body included"
          (let [{:keys [exit out]} (run-knot tmp "document" "show" tid "--type" "spec" "--json")
                d (:data (json/parse-string out true))]
            (is (zero? exit))
            (is (= "The spec" (:title d)))
            (is (= "spec" (:type d)))
            (is (= "sbody" (:body d)))))

        (testing "several of that type refuses with the candidates named"
          (let [{:keys [exit err]} (run-knot tmp "document" "show" tid "--type" "plan")]
            (is (= 1 exit))
            (is (str/includes? err "ambiguous"))
            (is (str/includes? err (str "2 plan documents on " tid))
                "the ticket is the owner, not the ambiguous selector"))
          (let [{:keys [out]} (run-knot tmp "document" "show" tid "--type" "plan" "--json")
                e (:error (json/parse-string out true))]
            (is (= "ambiguous_doc" (:code e)))
            (is (= 2 (count (:candidates e))))))

        (testing "none of that type names the types the ticket does own"
          (let [{:keys [exit err]} (run-knot tmp "document" "show" tid "--type" "adr")]
            (is (= 1 exit))
            (is (str/includes? err "no adr document"))
            (is (str/includes? err "it owns: plan, spec")
                "the caller corrects in one step instead of listing to find out")))

        (testing "a ticket owning nothing says so rather than listing an empty set"
          (let [{:keys [err]} (run-knot tmp "document" "show" tid2 "--type" "spec")]
            (is (str/includes? err "it owns no documents"))))

        (testing "without --type a ticket id is still not a document selector"
          (let [{:keys [err]} (run-knot tmp "document" "show" tid)]
            (is (str/includes? err "that is a ticket id"))
            (is (str/includes? err (str "knot show " tid)))))))))

(deftest wrong-corpus-id-points-at-the-other-command-test
  (testing "a document id handed to a ticket command names the document command"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            did (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "spec"
                                                  "--json" "body")))]
        (let [{:keys [exit err]} (run-knot tmp "show" did)]
          (is (= 1 exit))
          (is (str/includes? err "that is a document id"))
          (is (str/includes? err (str "knot document show " did))))

        (testing "and says the same thing under --json"
          (let [{:keys [exit out]} (run-knot tmp "show" did "--json")
                parsed (json/parse-string out true)]
            (is (= 1 exit))
            (is (= "not_found" (get-in parsed [:error :code])))
            (is (str/includes? (get-in parsed [:error :message]) "that is a document id"))))

        (testing "every ticket command that takes an id says it, not only show"
          (doseq [cmd ["start" "close" "update" "add-note"]]
            (let [{:keys [err]} (run-knot tmp cmd did)]
              (is (str/includes? err "that is a document id")
                  (str cmd " should point at the document command")))))

        (testing "a ticket id handed to a document command names the ticket command"
          (let [{:keys [exit err]} (run-knot tmp "document" "show" tid)]
            (is (= 1 exit))
            (is (str/includes? err "that is a ticket id"))
            (is (str/includes? err (str "knot show " tid))))

          (let [{:keys [exit out]} (run-knot tmp "document" "show" tid "--json")
                parsed (json/parse-string out true)]
            (is (= 1 exit))
            (is (= "doc_not_found" (get-in parsed [:error :code])))
            (is (str/includes? (get-in parsed [:error :message]) "that is a ticket id")))))))

  (testing "the store's own not-found path points across too"
    ;; `link` resolves through store/not-found!, not main's message builder.
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            did (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "spec"
                                                  "--json" "body")))]
        (doseq [argv [["link" did tid]
                      ["delete" did]
                      ["document" "list" did]]]
          (let [{:keys [exit err]} (apply run-knot tmp argv)]
            (is (= 1 exit) (str/join " " argv))
            (is (str/includes? err "that is a document id")
                (str (str/join " " argv) " should point at the document command"))
            (is (str/includes? err (str "knot document show " did))
                (str (str/join " " argv) " must name a command that exists")))))))

  (testing "a genuine miss in either corpus says nothing extra"
    (with-tmp tmp
      (let [{:keys [err]} (run-knot tmp "show" "kno-01nosuchthing")]
        (is (str/includes? err "no ticket matching"))
        (is (not (str/includes? err "that is a"))))
      (let [{:keys [err]} (run-knot tmp "document" "show" "kno-01nosuch-dzzzz")]
        (is (str/includes? err "document not found"))
        (is (not (str/includes? err "that is a")))))))

(deftest show-renders-documents-end-to-end-test
  (testing "show names the same documents in text and JSON"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "Design" "--type" "spec" "body one")
        (run-knot tmp "document" "add" tid "--title" "Rollout" "--type" "plan" "body two")
        (let [text (:out (run-knot tmp "show" tid))
              j    (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)
              docs (get-in j [:data :documents])]
          (is (str/includes? text "## Documents"))
          (is (str/includes? text "Design (spec) — "))
          (is (str/includes? text "Rollout (plan) — "))
          (is (= #{"Design" "Rollout"} (set (map :title docs))))
          (is (= (vec (sort (map :id docs))) (mapv :id docs))
              "documents are listed in id order")
          (is (= #{:id :title :type} (set (mapcat keys docs)))
              "metadata only — a body would make the most common read unbounded")
          (is (not (str/includes? (:out (run-knot tmp "show" tid "--json")) "body one"))
              "document bodies never reach the show envelope")))))

  (testing "a ticket owning no documents renders no heading and an empty array"
    (with-tmp tmp
      (let [tid  (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            text (:out (run-knot tmp "show" tid))
            j    (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)]
        (is (not (str/includes? text "## Documents")))
        (is (= [] (get-in j [:data :documents]))))))

  (testing "a document's location does not change when its ticket is archived"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "Design" "--type" "spec" "body")
        (run-knot tmp "close" tid "--summary" "done")
        (let [j (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)]
          (is (= ["Design"] (mapv :title (get-in j [:data :documents])))
              "identity rides the ticket field, not the path"))
        (let [{:keys [exit out]} (run-knot tmp "check" "--json")]
          (is (zero? exit) (str "check should stay clean, got " out))))))

  (testing "a hand-written ## Documents heading warns, and the derived section still wins"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "Real" "--type" "spec" "body")
        ;; The write surface refuses this heading, so plant it the only way a
        ;; pre-upgrade project could have: directly in the file.
        (let [path (->> (fs/glob (fs/path tmp ".tickets") "*.md") first str)]
          (spit path (str (slurp path) "\n## Documents\n\nauthored prose\n")))
        (let [{:keys [out]} (run-knot tmp "check" "--json")
              parsed (json/parse-string out true)
              codes  (set (map :code (get-in parsed [:data :issues])))]
          (is (contains? codes "legacy_documents_section"))
          (is (not (contains? codes "reserved_section"))
              "one heading, one code, one remedy")
          (is (every? #(= "warning" (:severity %))
                      (filter #(= "legacy_documents_section" (:code %))
                              (get-in parsed [:data :issues])))))
        (let [text (:out (run-knot tmp "show" tid))
              j    (json/parse-string (:out (run-knot tmp "show" tid "--json")) true)]
          (is (= ["Real"] (mapv :title (get-in j [:data :documents])))
              "the derived section is the single authority")
          (is (str/includes? text "authored prose")
              "the authored text stays where it was written, as body")))))

  (testing "the write surface refuses a newly written ## Documents heading"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [exit]} (run-knot tmp "update" tid "--body" "## Documents\n\nnope\n")]
        (is (= 1 exit))))))

(deftest delete-with-documents-end-to-end-test
  (testing "a bare delete refuses and names the documents in both modes"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            did (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "spec"
                                                  "--json" "body")))
            {:keys [exit out]} (run-knot tmp "delete" tid "--json")
            parsed (json/parse-string out true)]
        (is (= 1 exit))
        (is (= "has_incoming_refs" (get-in parsed [:error :code])))
        (is (= [did] (get-in parsed [:error :documents])))
        ;; The one behaviourally — not merely additively — incompatible
        ;; change to a pinned contract: the code now fires on a LEAF ticket,
        ;; with `referrers` empty. Argued in ADR 0022's final Consequence and
        ;; documented in references/json.md; pinned here so a consumer that
        ;; branches on `referrers` being non-empty has a test naming the case.
        (is (= [] (get-in parsed [:error :referrers]))
            "a leaf ticket owning only documents refuses with no referrers")
        (let [{:keys [exit err]} (run-knot tmp "delete" tid)]
          (is (= 1 exit))
          (is (str/includes? err did))
          (is (str/includes? err "knot document delete")))
        (is (= 1 (count (get-in (json/parse-string
                                 (:out (run-knot tmp "list" "--json")) true) [:data])))
            "a refused delete removes nothing"))))

  (testing "a document filed here but owned elsewhere is neither counted nor destroyed"
    (with-tmp tmp
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (run-knot tmp "document" "add" a "--title" "A doc" "--type" "spec" "--json" "a")
        (run-knot tmp "document" "add" b "--title" "B doc" "--type" "spec" "--json" "b")
        ;; misfile b's document under a, leaving its ticket field naming b
        (let [from (first (fs/glob (fs/path tmp ".tickets" "docs" b) "*.md"))
              to   (fs/path tmp ".tickets" "docs" a (fs/file-name from))]
          (fs/move from to))

        (testing "the refusal counts only what the ticket owns"
          (let [{:keys [err]} (run-knot tmp "delete" a)]
            (is (str/includes? err "1 attached document prevents")
                "only the owned document")))

        (let [{:keys [exit out]} (run-knot tmp "delete" a "--cascade" "--json")
              deleted (get-in (json/parse-string out true) [:data :documents])]
          (is (zero? exit))
          (is (= 1 (count deleted)) "the cascade removes only the ticket's own"))

        (testing "the other ticket is untouched and its document still exists"
          (is (= "open" (get-in (json/parse-string
                                 (:out (run-knot tmp "show" b "--json")) true)
                                [:data :status])))
          (is (seq (fs/glob (fs/path tmp ".tickets" "docs" a) "*.md"))
              "b's file survives")
          (let [codes (set (map :code (get-in (json/parse-string
                                               (:out (run-knot tmp "check" "--json")) true)
                                              [:data :issues])))]
            (is (contains? codes "doc_directory_mismatch")
                "check still reports the misfiling"))))))

  (testing "--cascade removes the ticket and its documents, and check stays clean"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            did (doc-id-from-json (:out (run-knot tmp "document" "add" tid
                                                  "--title" "Design" "--type" "spec"
                                                  "--json" "body")))
            {:keys [exit out]} (run-knot tmp "delete" tid "--cascade" "--json")
            parsed (json/parse-string out true)]
        (is (zero? exit))
        (is (= [did] (get-in parsed [:data :documents])))
        (let [{:keys [exit out]} (run-knot tmp "check" "--json")]
          (is (zero? exit) (str "check should be clean, got " out))
          (is (zero? (get-in (json/parse-string out true) [:data :scanned :docs]))))))))

(deftest document-error-messages-are-not-double-prefixed-test
  ;; The document router prints `knot document <sub>: <message>`, so a
  ;; message that carries its own prefix prints it twice. Nothing pinned the
  ;; rendered text, so three of them shipped doubled and the suite stayed
  ;; green. This asserts the rendered line, which is the only level at which
  ;; the fault is visible.
  (testing "each refusal prints exactly one command prefix"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (doseq [[label argv expected]
                [["add without --title"
                  ["document" "add" tid "body"]
                  "knot document add: --title is required"]
                 ["replace without --title"
                  ["document" "replace" "kno-dx" "--type" "spec" "body"]
                  "knot document replace: --title is required"]
                 ["replace without --type"
                  ["document" "replace" "kno-dx" "--title" "T" "body"]
                  "knot document replace: --type is required"]
                 ["show with no match"
                  ["document" "show" "kno-dnope"]
                  "knot document show: document not found: kno-dnope"]]]
          (let [{:keys [exit err]} (apply run-knot tmp argv)
                line (str/trim (last (remove str/blank? (str/split-lines err))))]
            (is (= 1 exit) label)
            (is (= expected line) label)
            (is (= 1 (count (re-seq #"document (add|replace|show|delete|list):" line)))
                (str label " — the prefix must appear once, not twice"))))))))

(deftest missing-positional-emits-json-envelope-test
  (testing "under --json a missing positional is an invalid_argument envelope on stdout"
    (with-tmp tmp
      (doseq [[argv message]
              [[["create"] "a title is required"]
               [["create" ""] "a title is required"]
               [["show"] "an id is required"]
               [["start"] "an id is required"]
               [["status" "kno-x"] "an id and new status are required"]
               [["dep" "kno-x"] "<from> and <to> ids are required"]
               [["dep" "tree"] "an id is required"]
               [["link" "kno-x"] "two or more ticket ids are required"]
               [["unlink" "kno-x"] "<from> and <to> ids are required"]
               [["delete"] "an id is required"]
               [["add-note"] "an id is required"]
               [["update"] "an id is required"]
               [["document" "add"] "a ticket id is required"]
               [["document" "show"] "a selector is required"]
               [["document" "replace"] "a selector is required"]
               [["document" "delete"] "a selector is required"]
               [["document" "list"] "a ticket id is required"]]]
        (let [{:keys [exit out err]} (apply run-knot tmp (conj argv "--json"))
              label (str/join " " argv)]
          (is (= 1 exit) label)
          (is (= {:ok false :error {:code "invalid_argument" :message message}}
                 (dissoc (json/parse-string out true) :schema_version))
              label)
          (is (str/blank? err) label)))))

  (testing "without --json the stderr line and exit code are unchanged"
    (with-tmp tmp
      (let [{:keys [exit out err]} (run-knot tmp "show")]
        (is (= 1 exit))
        (is (str/blank? out))
        (is (= "knot show: an id is required" (str/trim err)))))))

(defn- plant-doc-file!
  "Write a document file straight to disk under `dir`, bypassing the CLI.
   `knot document add` cannot produce a faulty document, so the only way to
   reach check's document arms end-to-end is to plant one."
  [tmp dir filename {:keys [id ticket type]}]
  (let [d (fs/path tmp dir)]
    (fs/create-dirs d)
    (spit (str (fs/path d filename))
          (str "---\nid: " id "\nticket: " ticket "\ntitle: Planted\ntype: " type
               "\ncreated: 2026-01-01T00:00:00Z\nupdated: 2026-01-01T00:00:00Z\n---\n\nbody\n"))))

(deftest check-reports-document-faults-end-to-end-test
  ;; The document arms are reachable only if `check-cmd` actually hands
  ;; `scan`'s :documents to `check/run`. Every other test in the suite drives
  ;; `check/run` directly, so all of them stay green when that wiring is
  ;; missing and `knot check` silently validates nothing. This asserts through
  ;; the real command.
  (testing "a document type outside :doc-types is reported by the command"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (plant-doc-file! tmp (str ".tickets/docs/" tid) "kno-dbad--p.md"
                         {:id "kno-dbad" :ticket tid :type "wat"})
        (let [{:keys [exit out]} (run-knot tmp "check" "--json")
              parsed (json/parse-string out true)
              codes  (set (map :code (get-in parsed [:data :issues])))]
          (is (= 1 exit) "an error-severity issue must set the exit code")
          (is (contains? codes "invalid_doc_type")
              (str "expected invalid_doc_type, got " out))
          (is (= 1 (get-in parsed [:data :scanned :docs])))))))

  (testing "an orphaned document is reported by the command"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (plant-doc-file! tmp ".tickets/docs/kno-01ghost" "kno-01ghost-dorph--p.md"
                       {:id "kno-01ghost-dorph" :ticket "kno-01ghost" :type "spec"})
      (let [{:keys [out]} (run-knot tmp "check" "--json")
            codes (set (map :code (get-in (json/parse-string out true) [:data :issues])))]
        (is (contains? codes "doc_unknown_ticket") (str "got " out)))))

  (testing "a misplaced document is reported by the command, and only once"
    (with-tmp tmp
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (plant-doc-file! tmp (str ".tickets/docs/" a) "kno-dmis--p.md"
                         {:id "kno-dmis" :ticket b :type "spec"})
        (let [{:keys [out]} (run-knot tmp "check" "--json")
              codes (set (map :code (get-in (json/parse-string out true) [:data :issues])))]
          (is (contains? codes "doc_directory_mismatch") (str "got " out))
          (is (not (contains? codes "doc_unknown_ticket"))
              "the agreement check runs before the orphan check")))))

  (testing "two files claiming one document id are reported by the command"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (doseq [f ["kno-ddupe--a.md" "kno-ddupe--b.md"]]
          (plant-doc-file! tmp (str ".tickets/docs/" tid) f
                           {:id "kno-ddupe" :ticket tid :type "spec"}))
        (let [{:keys [out]} (run-knot tmp "check" "--json")
              codes (set (map :code (get-in (json/parse-string out true) [:data :issues])))]
          (is (contains? codes "duplicate_doc_id") (str "got " out))))))

  (testing "a document in the ticket directory is diagnosed as misplaced by the command"
    (with-tmp tmp
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (plant-doc-file! tmp ".tickets" (str tid "-dstry--p.md")
                         {:id (str tid "-dstry") :ticket tid :type "spec"})
        (let [{:keys [out]} (run-knot tmp "check" "--json")
              codes (set (map :code (get-in (json/parse-string out true) [:data :issues])))]
          (is (contains? codes "doc_directory_mismatch") (str "got " out))
          (is (not (contains? codes "invalid_type"))
              "not diagnosed as a malformed ticket")
          (is (not (contains? codes "missing_required_field"))))))))

(deftest docs-dir-config-end-to-end-test
  ;; `:docs-dir` is only real if every document surface resolves it. The
  ;; plumbing compiles whether or not each call site was updated, so this
  ;; drives add, ls, show, check and info through the CLI with the corpus
  ;; deliberately outside `.tickets/`.
  (testing "a configured docs dir moves the whole corpus, and nothing looks in the default"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " ;; :docs-dir \"docs/tickets\""
                               " :docs-dir \"writing/tickets\"")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            add (run-knot tmp "document" "add" tid "--title" "Design" "--type" "spec"
                          "--json" "body")
            did (doc-id-from-json (:out add))]
        (is (zero? (:exit add)) (str "add err=" (:err add)))
        (is (fs/directory? (fs/path tmp "writing" "tickets" tid))
            "the document landed under the configured root")
        (is (not (fs/exists? (fs/path tmp ".tickets" "docs")))
            "and nothing was written to the default root")

        (testing "ls and show resolve the configured root"
          (let [{:keys [out]} (run-knot tmp "document" "list" tid "--json")]
            (is (= ["Design"] (mapv :title (get-in (json/parse-string out true)
                                                   [:data :documents])))))
          (let [{:keys [out]} (run-knot tmp "document" "show" did "--json")]
            (is (= "body" (get-in (json/parse-string out true) [:data :body])))))

        (testing "show renders the ticket's documents from the configured root"
          (is (str/includes? (:out (run-knot tmp "show" tid)) "Design (spec)")))

        (testing "check scans the configured root"
          (let [{:keys [exit out]} (run-knot tmp "check" "--json")]
            (is (zero? exit) (str "check should be clean, got " out))
            (is (= 1 (get-in (json/parse-string out true) [:data :scanned :docs])))))

        (testing "info counts the configured root"
          (let [{:keys [out]} (run-knot tmp "info" "--json")]
            (is (= 1 (get-in (json/parse-string out true) [:data :counts :doc_count])))))

        (testing "put and rm reach it too"
          (run-knot tmp "document" "replace" did "--title" "Design v2" "--type" "plan" "new")
          (let [{:keys [out]} (run-knot tmp "document" "show" did "--json")]
            (is (= "new" (get-in (json/parse-string out true) [:data :body]))))
          (run-knot tmp "document" "delete" did)
          (let [{:keys [out]} (run-knot tmp "document" "list" tid "--json")]
            (is (= [] (get-in (json/parse-string out true) [:data :documents]))))))))

  (testing "the default still tracks a renamed tickets dir"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno" "--tickets-dir" ".issues")
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "b")
        (is (fs/directory? (fs/path tmp ".issues" "docs" tid))
            "an unset :docs-dir follows :tickets-dir rather than hardcoding .tickets")))))

(deftest required-docs-gate-end-to-end-test
  ;; The gate is only real if it reaches the command. Drives `knot start`
  ;; through the CLI with a configured requirement.
  (testing "forcing past it into a terminal status requires a --summary"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {}"
                               " :required-docs {\"closed\" [\"spec\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "start" tid)
        (doseq [argv [["close" tid "--force"]
                      ["status" tid "closed" "--force"]
                      ["update" tid "--status" "closed" "--force"]]]
          (let [{:keys [exit err]} (apply run-knot tmp argv)]
            (is (= 1 exit) (first argv))
            (is (str/includes? err "--force requires a non-blank --summary") (first argv))))
        (is (zero? (:exit (run-knot tmp "close" tid "--force" "--summary" "no spec")))))))

  (testing "the refusal names each missing type once, in the bullets not the headline"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {}"
                               " :required-docs {\"in_progress\" [\"spec\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [err]} (run-knot tmp "start" tid)]
        (is (str/includes? err "1 required document type missing")
            "singular, and the headline carries the count only")
        (is (= 1 (count (re-seq #"spec" err)))
            "the type is named exactly once, in the bullet")
        (is (str/includes? err "  - spec")))

      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {\"in_progress\" [\"spec\"]}"
                               " :required-docs {\"in_progress\" [\"spec\" \"plan\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")
            {:keys [err]} (run-knot tmp "start" tid)]
        (is (str/includes? err "2 required document types missing")
            "plural on more than one")
        (is (= 1 (count (re-seq #"spec" err))))
        (is (= 1 (count (re-seq #"plan" err))))))

    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {}"
                               " :required-docs {\"in_progress\" [\"spec\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            {:keys [out]} (run-knot tmp "start" tid "--json")
            parsed (json/parse-string out true)]
        (is (= ["spec"] (get-in parsed [:error :missing_doc_types]))))))

  (testing "start refuses, names only what's missing, and writes nothing"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {}"
                               " :required-docs {\"in_progress\" [\"spec\" \"plan\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "body")

        (let [{:keys [exit out]} (run-knot tmp "start" tid "--json")
              parsed (json/parse-string out true)]
          (is (= 1 exit))
          (is (= "missing_required_docs" (get-in parsed [:error :code])))
          (is (= ["plan"] (get-in parsed [:error :missing_doc_types]))
              "only the missing type, not every required one")
          (is (= "in_progress" (get-in parsed [:error :target]))))

        (let [{:keys [out]} (run-knot tmp "show" tid "--json")]
          (is (= "open" (get-in (json/parse-string out true) [:data :status]))
              "a refused start leaves the ticket where it was"))

        (testing "the stderr form names the remedy"
          (let [{:keys [err]} (run-knot tmp "start" tid)]
            (is (str/includes? err "plan"))
            (is (str/includes? err "knot document add"))))

        (testing "--force overrides without a summary"
          (let [{:keys [exit]} (run-knot tmp "start" tid "--force")]
            (is (zero? exit))
            (let [{:keys [out]} (run-knot tmp "show" tid "--json")]
              (is (= "in_progress" (get-in (json/parse-string out true) [:data :status])))))))))

  (testing "attaching the last required type opens the gate"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [cfg (str (fs/path tmp ".knot.edn"))]
        (spit cfg (str/replace (slurp cfg)
                               " :required-docs {}"
                               " :required-docs {\"in_progress\" [\"spec\"]}")))
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (is (= 1 (:exit (run-knot tmp "start" tid))))
        (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "body")
        (is (zero? (:exit (run-knot tmp "start" tid))))))))

(deftest documents-in-listing-views-end-to-end-test
  ;; Reason 2: an agent scanning for work should see whether a ticket
  ;; already has a spec without opening it. The column is conditional, so
  ;; both halves are asserted: present when a document exists, absent
  ;; otherwise.
  (testing "ls and ready carry a DOCS column, and --json carries doc_types"
    (with-tmp tmp
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (run-knot tmp "document" "add" a "--title" "Design" "--type" "spec" "x")
        (run-knot tmp "document" "add" a "--title" "Rollout" "--type" "plan" "y")

        (let [{:keys [out]} (run-knot tmp "list")]
          (is (str/includes? out "DOCS") "the header appears")
          (is (re-find #"plan,spec" out) "types are listed, sorted and deduped")
          ;; Asserted as the absence of any type on that row, not as the
          ;; presence of a dash: the row already carries dashes in the
          ;; ASSIGNEE and metric columns, so a dash match proves nothing.
          (let [b-row (first (filter #(str/includes? % b) (str/split-lines out)))]
            (is (some? b-row))
            (is (not (str/includes? b-row "spec"))
                "a ticket owning none names no type")
            (is (not (str/includes? b-row "plan")))))

        (let [{:keys [out]} (run-knot tmp "list" "--json")
              rows (json/parse-string out true)
              by-id (into {} (map (juxt :id identity)) (:data rows))]
          (is (= ["plan" "spec"] (:doc_types (get by-id a)))
              "doc_types on the owning row")
          (is (nil? (:doc_types (get by-id b)))
              "and absent on a row owning none, not an empty array"))

        (is (str/includes? (:out (run-knot tmp "ready")) "DOCS")
            "ready renders it too"))))

  (testing "the column is absent entirely when no ticket owns a document"
    (with-tmp tmp
      (run-knot tmp "create" "Alpha")
      (let [{:keys [out]} (run-knot tmp "list")]
        (is (not (str/includes? out "DOCS"))
            "a project not using documents sees no new column"))))

  (testing "prime shows the types in text and JSON"
    (with-tmp tmp
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" a "--title" "Design" "--type" "spec" "x")
        (run-knot tmp "document" "add" a "--title" "Rollout" "--type" "plan" "y")
        ;; Asserted on the ticket's own line, not anywhere in the output:
        ;; a bare `str/includes? "spec"` would pass on an incidental match.
        (let [out  (:out (run-knot tmp "prime"))
              line (first (filter #(str/includes? % a) (str/split-lines out)))]
          (is (some? line) "the ticket appears in prime")
          (is (str/includes? line "plan,spec")
              (str "expected the types on the ticket's line, got " (pr-str line))))
        (let [{:keys [out]} (run-knot tmp "prime" "--json")
              ready (get-in (json/parse-string out true) [:data :ready])]
          (is (= ["plan" "spec"] (:doc_types (first ready))))))))

  (testing "a misfiled document is not claimed by the ticket whose folder holds it"
    ;; Ownership is the `ticket` field, not the directory, in listings as
    ;; everywhere else.
    (with-tmp tmp
      (let [a (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")
            b (id-from-create-out (:out (run-knot tmp "create" "Bravo")) "bravo")]
        (plant-doc-file! tmp (str ".tickets/docs/" a) "kno-dmis--p.md"
                         {:id "kno-dmis" :ticket b :type "spec"})
        (let [{:keys [out]} (run-knot tmp "list" "--json")
              by-id (into {} (map (juxt :id identity))
                          (:data (json/parse-string out true)))]
          (is (nil? (:doc_types (get by-id a)))
              "the folder's owner does not claim it")
          (is (= ["spec"] (:doc_types (get by-id b)))
              "the ticket its frontmatter names does"))))))

(deftest check-reports-an-unreachable-corpus-end-to-end-test
  ;; Twice now a key returned by `check/scan` was dropped when `check-cmd`
  ;; rebuilt the map for `check/run`, and twice the unit tests passed
  ;; because they call `check/run` directly. This asserts through the
  ;; command, which is the only level at which that class of fault shows.
  (testing "a :docs-dir pointing somewhere empty is reported by the command"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (let [tid (id-from-create-out (:out (run-knot tmp "create" "Alpha")) "alpha")]
        (run-knot tmp "document" "add" tid "--title" "D" "--type" "spec" "body")
        (is (zero? (count (get-in (json/parse-string
                                   (:out (run-knot tmp "check" "--json")) true)
                                  [:data :issues])))
            "clean on the default layout")

        ;; Repoint the corpus at a directory that holds nothing.
        (let [cfg (str (fs/path tmp ".knot.edn"))]
          (spit cfg (str/replace (slurp cfg)
                                 " ;; :docs-dir \"docs/tickets\""
                                 " :docs-dir \"writing/typo\"")))

        (let [{:keys [exit out]} (run-knot tmp "check" "--json")
              issues (get-in (json/parse-string out true) [:data :issues])
              issue  (first (filter #(= "unreachable_documents" (:code %)) issues))]
          (is (some? issue)
              (str "the stranded corpus must be reported, got " out))
          (is (= "warning" (:severity issue)))
          (is (str/includes? (:path issue) "docs")
              "and must name where the documents actually are")
          (is (zero? exit) "a warning does not fail the check"))

        (testing "every document surface agrees they are gone"
          (is (str/includes? (:out (run-knot tmp "document" "list" tid))
                             "has no documents"))
          (is (= [] (get-in (json/parse-string
                             (:out (run-knot tmp "show" tid "--json")) true)
                            [:data :documents]))))))))

;; Repro 1 and Repro 2 are the reproductions on kno-01m9bgwbqg5c.
(deftest writes-refuse-an-unlocatable-ticket-test
  (let [init!   (fn [tmp] (run-knot tmp "init" "--prefix" "kno"))
        create! (fn [tmp title] (-> (run-knot tmp "create" title "--json")
                                    :out (json/parse-string true) :data :id))
        files   (fn [tmp] (into {} (map (fn [p] [(str (fs/file-name p)) (slurp (str p))]))
                                (fs/glob (fs/path tmp ".tickets") "**.md")))]
    (testing "Repro 1: update on a hand-renamed ticket refuses, names the file and the rename, and writes no file"
      (with-tmp tmp
        (init! tmp)
        (let [id     (create! tmp "Alpha")
              _      (create! tmp "Beta")
              alpha  (str (fs/path tmp ".tickets" "alpha.md"))
              _      (fs/move (str (fs/path tmp ".tickets" (str id "--alpha.md"))) alpha)
              before (files tmp)
              {:keys [exit err]} (run-knot tmp "update" (subs id 4 14) "--add-tag" "hot")]
          (is (= 1 exit))
          (is (str/includes? err alpha))
          (is (str/includes? err (str id "--<slug>.md")))
          (is (= before (files tmp)))
          (testing "and under --json it is an error envelope"
            (let [{:keys [exit out]} (run-knot tmp "start" id "--json")]
              (is (= 1 exit))
              (is (false? (:ok (json/parse-string out true))))
              (is (= before (files tmp)))))
          (testing "delete refuses the same way"
            (let [{:keys [exit err]} (run-knot tmp "delete" id)]
              (is (= 1 exit))
              (is (str/includes? err alpha))
              (is (= before (files tmp))))))))

    (testing "Repro 2: a copy under a knot-shaped name: check reports it, writes refuse, show names the id once"
      (with-tmp tmp
        (init! tmp)
        (let [id   (create! tmp "Gamma")
              orig (str (fs/path tmp ".tickets" (str id "--gamma.md")))
              copy (str (fs/path tmp ".tickets" (str id "--gamma-copy.md")))
              _    (fs/copy orig copy)
              before (files tmp)
              chk  (run-knot tmp "check" "--json")
              [issue] (get-in (json/parse-string (:out chk) true) [:data :issues])]
          (is (= 1 (:exit chk)))
          (is (= "duplicate_id" (:code issue)))
          (is (str/includes? (:message issue) orig))
          (is (str/includes? (:message issue) copy))
          (is (= 1 (:exit (run-knot tmp "update" id "--add-tag" "hot"))))
          (is (= 1 (:exit (run-knot tmp "add-note" id "x"))))
          (is (= before (files tmp)))
          (let [{:keys [exit err]} (run-knot tmp "show" (subs id 4 14))]
            (is (= 1 exit))
            (is (= (str "knot: ambiguous id " (subs id 4 14) ": " id
                        " (2 files hold " id "; knot check lists them)")
                   (str/trim err)))))))

    (testing "a ticket renamed to another id's name: update and delete refuse and write nothing"
      (with-tmp tmp
        (init! tmp)
        (let [id     (create! tmp "Alpha")
              other  (str (fs/path tmp ".tickets" "kno-01zzzzzzzzzz--alpha.md"))
              _      (fs/move (str (fs/path tmp ".tickets" (str id "--alpha.md"))) other)
              before (files tmp)]
          (doseq [args [["update" id "--add-tag" "hot"] ["delete" id]]]
            (let [{:keys [exit err]} (apply run-knot tmp args)]
              (is (= 1 exit) (str args))
              (is (str/includes? err other) (str args " err=" err))
              (is (= before (files tmp)) (str args)))))))

    (testing "unlink refuses when its second ticket is misnamed, and writes neither"
      (with-tmp tmp
        (init! tmp)
        (let [a      (create! tmp "Alpha")
              b      (create! tmp "Beta")
              _      (run-knot tmp "link" a b)
              _      (fs/move (str (fs/path tmp ".tickets" (str a "--alpha.md")))
                              (str (fs/path tmp ".tickets" "alpha.md")))
              before (files tmp)]
          (is (= 1 (:exit (run-knot tmp "unlink" b a))))
          (is (= before (files tmp))))))

    (testing "delete --cascade stops at a misnamed referrer and keeps the target"
      (with-tmp tmp
        (init! tmp)
        (let [t   (create! tmp "Target")
              r   (create! tmp "Ref")
              _   (run-knot tmp "link" r t)
              _   (fs/move (str (fs/path tmp ".tickets" (str r "--ref.md")))
                           (str (fs/path tmp ".tickets" "kno-01zzzzzzzzzz--ref.md")))
              {:keys [exit]} (run-knot tmp "delete" t "--cascade")]
          (is (= 1 exit))
          (is (fs/exists? (fs/path tmp ".tickets" (str t "--target.md"))))
          (is (not (fs/exists? (fs/path tmp ".tickets" (str r ".md"))))
              "no stray file is written for the referrer"))))

    (testing "a renamed file plus <id>.md, the state Repro 1 used to leave, is reported and refused"
      (with-tmp tmp
        (init! tmp)
        (let [id   (create! tmp "Alpha")
              orig (str (fs/path tmp ".tickets" (str id "--alpha.md")))
              _    (fs/copy orig (str (fs/path tmp ".tickets" "alpha.md")))
              _    (fs/move orig (str (fs/path tmp ".tickets" (str id ".md"))))
              before (files tmp)
              codes (->> (run-knot tmp "check" "--json") :out
                         (#(json/parse-string % true)) :data :issues (map :code) set)]
          (is (contains? codes "duplicate_id"))
          (is (contains? codes "filename_id_mismatch"))
          (is (= 1 (:exit (run-knot tmp "update" id "--add-tag" "hot"))))
          (is (= before (files tmp))))))))

(deftest check-warns-on-hand-made-ticket-filename-test
  (testing "a hand-made notes.md is a warning and check still exits 0"
    (with-tmp tmp
      (run-knot tmp "init" "--prefix" "kno")
      (run-knot tmp "create" "First")
      (run-knot tmp "create" "Second")
      (is (= 0 (:exit (run-knot tmp "check"))))
      (spit (str (fs/path tmp ".tickets" "notes.md"))
            (str "---\nid: notes\ntitle: Hand-made notes ticket\nstatus: open\n"
                 "type: task\npriority: 2\nmode: hitl\n"
                 "created: '2026-12-08T19:00:00Z'\n---\n\nhand-made\n"))
      (let [{:keys [exit out]} (run-knot tmp "check" "--json")
            issues (-> out (json/parse-string true) :data :issues)]
        (is (= 0 exit))
        (is (= ["filename_not_id_shaped"] (map :code issues)))
        (is (= "warning" (:severity (first issues))))
        (is (str/ends-with? (:path (first issues)) "/notes.md"))))))

(deftest status-write-refuses-unlisted-target-test
  (with-tmp tmp
    (let [{:keys [out]} (run-knot tmp "create" "T")
          id (id-of out "t")]
      (doseq [args [["status" id "bogus" "--json"]
                    ["update" id "--status" "bogus" "--json"]]]
        (let [{:keys [exit out]} (apply run-knot tmp args)
              parsed (json/parse-string (str/trim out) true)]
          (is (= 1 exit) (str args))
          (is (= "invalid_argument" (get-in parsed [:error :code])) (str args))
          (is (str/includes? (get-in parsed [:error :message]) "in_progress") (str args))))
      (let [{:keys [exit err]} (run-knot tmp "status" id "bogus")]
        (is (= 1 exit))
        (is (str/includes? err ":statuses"))))))

(deftest config-without-intake-or-terminal-status-fails-to-load-test
  (doseq [[cfg key] [[{:statuses ["in_progress" "closed"]} ":statuses"]
                     [{:terminal-statuses #{}} ":terminal-statuses"]]]
    (with-tmp tmp
      (spit (str (fs/path tmp ".knot.edn")) (pr-str cfg))
      (fs/create-dirs (fs/path tmp ".tickets"))
      (doseq [args [["create" "X"] ["list"] ["close" "kno-01x"] ["reopen" "kno-01x"]]]
        (let [{:keys [exit err]} (apply run-knot tmp args)]
          (is (= 1 exit) (str cfg " " args))
          (is (str/includes? err key) (str cfg " " args))))
      (is (empty? (fs/list-dir (fs/path tmp ".tickets"))) "nothing was written"))))
