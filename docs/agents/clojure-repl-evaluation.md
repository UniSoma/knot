# Clojure REPL Evaluation

The command `clj-nrepl-eval` is installed on your path for evaluating Clojure code via nREPL.

**Default port: 7888.** The dev container's `.aishell/config.yaml` runs `bb nrepl-server 7888` on entry, so the REPL is normally already up — use it directly without discovery.

`bb nrepl-server` runs the `nrepl-server` task in `bb.edn`, which shadows the built-in and puts `test/` on the classpath, so test namespaces load with no setup: `(require 'knot.version-test) (clojure.test/run-tests 'knot.version-test)`.

**Evaluate code:**

`clj-nrepl-eval -p 7888 "<clojure-code>"`

With timeout (milliseconds):

`clj-nrepl-eval -p 7888 --timeout 5000 "<clojure-code>"`

## Fallback when 7888 is not reachable

If you get connection refused on 7888, start a REPL yourself, then retry:

```bash
bb nrepl-server 7888 &
clj-nrepl-eval -p 7888 "<clojure-code>"
```

If you can't bind to 7888 (already in use by something else), discover whatever port is live:

`clj-nrepl-eval --discover-ports`

## REPL session

The session persists between evaluations — namespaces and state are maintained. Always use `:reload` when requiring namespaces to pick up changes.

## clj-surgeon caveats

`:cat` returns a different shape for `:form` and `:forms`. `:form name` puts `:source` at the top level; `:forms '[name]'`, even with one name, puts it under `:forms`, one map per name. Reading `:source` off a `:forms` result gives `nil`; read `(map :source (:forms result))`.

A name that matches more than one top-level form, such as a `declare` and its `defn`, fails with `:error-type :ambiguous-form` and exit 1; clj-surgeon never picks one. Its `:matches` list each form's `:line`: rerun with `:line <n>` in place of `:form`. `format-age-days` in `src/knot/output.clj` shows both.

clj-surgeon runs `bb` in the working directory, so a `bb.edn` that does not parse fails every call there. Run it from another directory with an absolute `:file`.

clj-surgeon reads `.clj`/`.cljs`/`.cljc` only. On `bb.edn` or any other EDN file, `:ls` exits 0 with `:form-count 0` and `:cat :form` fails with `:error-type :form-not-found`, its remedies pointing back to `:ls`. Read EDN files as plain text.
