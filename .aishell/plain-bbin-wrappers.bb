#!/usr/bin/env bb
;; Rewrites bbin wrappers as plain sh wrappers.
;;
;; bbin 0.2.5's wrapper writes its deps config to a /tmp file named by gensym,
;; and gensym gives the same name in every process, so parallel calls race on
;; that file and some fail (knot ticket kno-01m9bjah8h57). The plain wrapper
;; runs the same bb command against a config file written once, here.
;;
;; Usage: bb .aishell/plain-bbin-wrappers.bb <name>...
;; Each <name> is a wrapper in $BABASHKA_BBIN_BIN_DIR that bbin just wrote.
;; Its config goes to the bin dir's sibling config/<name>.edn.

(require '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[edamame.core :as e])

(def bin-dir (or (System/getenv "BABASHKA_BBIN_BIN_DIR")
                 (str (fs/home) "/.local/bin")))
(def config-dir (str (fs/parent (fs/absolutize bin-dir)) "/config"))

(defn wrapper-defs
  "The (def name value) forms of a bbin wrapper, as a map of name to value."
  [text]
  (into {}
        (for [form (e/parse-string-all text {:all true})
              :when (and (seq? form) (= 'def (first form)))]
          [(second form) (nth form 2)])))

(defn deps-edn
  "The deps config bbin's wrapper would write: the git lib and coords for a
   git install, local/deps over the root for a local one."
  [{:syms [script-root script-lib script-coords]}]
  (binding [*print-namespace-maps* false]
    (pr-str {:deps (if script-lib
                     {(second script-lib) script-coords} ; script-lib is (quote sym)
                     {'local/deps {:local/root script-root}})})))

(defn plain-wrapper [root config main-opts]
  (str "#!/bin/sh\n"
       "# Written by .aishell/plain-bbin-wrappers.bb over the bbin wrapper, whose\n"
       "# shared /tmp config made parallel calls fail (knot kno-01m9bjah8h57).\n"
       "exec bb --deps-root " root " --config " config " "
       (str/join " " main-opts) " -- \"$@\"\n"))

(doseq [name *command-line-args*]
  (let [wrapper (str bin-dir "/" name)
        text    (slurp wrapper)]
    (if (str/starts-with? text "#!/bin/sh")
      (println "plain-bbin-wrappers:" wrapper "is already plain")
      (let [{:syms [script-root script-main-opts] :as defs} (wrapper-defs text)
            config (str config-dir "/" name ".edn")]
        (when-not (and (string? script-root) (vector? script-main-opts))
          (throw (ex-info (str wrapper ": no script-root or script-main-opts; not a bbin 0.2.5 wrapper?") {})))
        (fs/create-dirs config-dir)
        (spit config (deps-edn defs))
        (spit wrapper (plain-wrapper script-root config script-main-opts))
        (println "plain-bbin-wrappers:" wrapper "->" config)))))
