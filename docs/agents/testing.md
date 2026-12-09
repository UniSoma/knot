# Running Tests

Run the suite with the Babashka task runner:

```bash
bb test
```

The task globs `test/**/*_test.clj` and runs every namespace it finds. To run only some, name them: `bb test knot.store-test`. Before a commit, run `bb gate` (lint, then the full suite); see [landing.md](landing.md).

The Emacs client has its own ERT suite in `emacs/knot-test.el`, run by `bb test:elisp`. `bb gate` runs it, after `bb lint:elisp`, whenever `git status` shows a change under `emacs/`.

## The runner is parallel

`bb test` hands the namespaces to `script/knot/test_runner.clj`, which fans the individual test vars out over one worker per CPU. The suite is dominated by end-to-end tests that spawn a fresh `bb` per command — roughly 890 subprocesses at ~90ms each — so running them one at a time wasted almost all of the wall clock. Set `KNOT_TEST_THREADS` to override the worker count.

Fixtures, counters, and failure output behave exactly as `clojure.test/run-tests`: `:once` fixtures still wrap their whole namespace (and force that namespace to run its vars in order), `:each` fixtures still wrap every var, each var reports into its own counters ref, and failures are captured per var and replayed grouped by namespace.

**`with-redefs` rebinds a var process-wide, so it cannot run next to anything else.** The runner scans each test source for `with-redefs`, `alter-var-root`, and `System/setProperty`, and runs any namespace that uses one alone, in a serial phase that starts only once the parallel phase has fully drained. Introducing a different form of global mutation into a test means teaching `unsafe-ns?` about it — otherwise that test corrupts, or is corrupted by, whatever runs beside it.

Two blind spots in that scan are worth knowing. It reads only `*_test.clj` files, so a shared helper under `test/` that uses `with-redefs` is never seen. And it detects in-process mutation only: a test that shells out to a *mutating* command from the repo root (`help_test`'s `run-knot` passes no `:dir`, so it inherits the repo as cwd) would be classified safe while racing `schema_test`, which reads the real `.tickets/`. Today every such invocation is read-only. Drive mutating commands from a temp dir, as `integration_test` does.

## When the suite applies

`bb gate` gates commits that touch code: `src/`, `test/`, `script/`, `resources/`, `emacs/`, `.clj-kondo/`, `.claude/skills/knot/` (`knot.skill-copy-test` compares it with `resources/knot/skill/`), `bb.edn`, or `deps.edn`. `.githooks/pre-commit` checks the staged paths against this list; see [git-and-commits.md](git-and-commits.md#pre-commit-gate).

Documentation-only commits ship without it. Prose carries no coverage and no lint surface, so both tools report on a diff they cannot see: markdown files outside those paths, tickets under `.tickets/`, ADRs under `docs/adr/`, `CONTEXT.md`, `AGENTS.md` / `CLAUDE.md`, and the vendored skills under `.claude/skills/` other than `knot/`. A commit that mixes prose with code follows the code half — one touched `.clj` file puts the full suite back in play.

## Which knot runs

`knot` on PATH runs this checkout. At each sandbox start, `pre_start` in `.aishell/config.yaml` runs `bbin install .`, then `.aishell/plain-bbin-wrappers.bb` replaces the bbin wrapper with a plain `sh` one that runs `bb` with deps pointing at this directory through `:local/root` (see `$(which knot)`). bbin 0.2.5's own wrapper writes that deps config to a `/tmp` file with the same name in every process, so parallel knot calls failed (kno-01m9bjah8h57). Your uncommitted edits are what it runs, so comparing it with your working tree compares the tree with itself.

To compare against an earlier commit, check that commit out in a worktree and run its code from the repo root:

```bash
git worktree add --detach /tmp/knot-base <fixed point>
bb -cp /tmp/knot-base/src:/tmp/knot-base/resources -m knot.main <command>
git worktree remove /tmp/knot-base
```

The `-cp` code wins over this checkout's `src`. Keep `resources` on it: `help` topics and the skill load from there.

## Scripted repros

`add-note`, `document add` and `document replace` take their body from the text argument, else from stdin when stdin is not a TTY, else from the editor. An agent's shell gives knot a stdin that is not a TTY, so without a text argument these commands wait for stdin and the call hangs. Pass `</dev/null` to every knot call in a repro script: an empty stdin gives an empty body. `create` and `update` take their body from flags and never read stdin.

## The benchmark project

The cost numbers on tickets ("on proj-5000") are measured on a generated project:

```bash
bb gen:bench <dir>
```

It writes 5000 tickets into `<dir>`, 714 live and the rest closed in the archive, with deps, parents, links, tags and acceptance criteria, the same on every run. With no `<dir>` it makes a temp dir and prints its path; an existing `<dir>` must be empty. Any two ids differ within the first 6 characters after the prefix, so a partial id of 6 or more characters names one ticket. `knot check` on it reports a few deferred-parent and deferred-dependency warnings and no errors. Run commands from inside `<dir>`; "Which knot runs" above says how to measure an earlier commit.

## Cross-platform considerations

`windows-latest` is a blocking CI gate alongside `ubuntu-latest` and `macos-latest`. Tests must pass on all three; a Windows-only failure blocks the merge.

**Anti-pattern: don't bake POSIX separators into path-shape assertions.** Checks like `(str/includes? path "/archive/")` or regexes like `#".+/\.tickets/.+"` look right on Linux/macOS but fail on Windows, where paths come back with `\` separators. The shape — not the structural claim — is what's wrong.

**Use `fs/components` for structural path claims.** When you want to assert "this path lives under a directory called `archive`", compare path *segments*, not substrings of the rendered string:

```clojure
(is (some #{"archive"} (map str (fs/components path))))
```

`fs/components` returns `java.nio.file.Path` segments; `(map str ...)` coerces them so `#{"archive"}` matches. The check is platform-independent because separators never enter the comparison. To pin "parent is `<dir>`" strictly (rejecting siblings), use the explicit-separator form: `(str (fs/path root subdir) java.io.File/separator)` as the prefix.

**`--json` envelopes are POSIX-normalized; stdout paths stay native.** Any path field emitted inside a `--json` envelope flows through `babashka.fs/unixify` so the wire shape is stable across OSes — JSON consumers shouldn't have to branch on `os.name`. Stdout paths are deliberately native: humans copy-paste them into the local shell, where they need to round-trip through the OS-native separator. Tests that assert against `--json` paths can use plain string comparisons; tests against stdout paths must use `fs/components` or equivalent structural checks.

## Test file conventions

- File suffix: `_test.clj` (anything else is ignored by the glob).
- Namespace mirrors the directory layout under `test/` (e.g. `test/knot/store_test.clj` → `knot.store-test`).
