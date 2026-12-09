# Landing

What a landing in this repo runs, and the project slots the `land` and `refine` skills read. A slot not listed here is left empty on purpose, and the skill's default applies.

## The gate

```bash
bb gate
```

It runs `clj-kondo --lint src test`, then the full `bb test` suite, then `bb lint:elisp` and `bb test:elisp` when `git status` shows a change under `emacs/`, and stops at the first failing step. It prints `gate: <step> failed (exit N)` and exits with that step's code. Read the exit code, not a `| tail` of the output.

The check that `.claude/skills/knot/` matches `resources/knot/skill/` is a test (`knot.skill-copy-test`), so the test step covers it.

The gate reads the working tree, not the index. Rerun it after any edit, ticket edits included. A result is stale once a file it read changes.

A test that fails in the gate: rerun its namespace alone before anything else. "The runner is parallel" in [testing.md](testing.md) lists the isolation gaps the parallel runner has.

## One namespace

```bash
bb test knot.store-test
```

Name one or more namespaces to run only those. With no names, `bb test` runs the whole suite. An unknown name exits 1.

## Tickets-only commits

A commit whose staged paths are all under `.tickets/` needs no gate. Commit it directly, naming the paths:

```bash
git add -A -- <ticket paths>
git commit -m "<message>" -- <ticket paths>
```

A close summary on such a commit says "Tickets only; no gate run."

## Static checks and formatting

- The fast static check, the one the gate runs before any test, is `clj-kondo --lint <paths>` over the `.clj` run paths.
- No static check reads prose.
- The formatter is `clj-paren-repair <files>` (cljfmt). See [linting-and-formatting.md](linting-and-formatting.md).

## Door sweep slots

- **Probe limits**: the skeptic runs crafted input against a temp-dir project, never against this repo's `.tickets/`. Tests that drive mutating commands do the same (see [testing.md](testing.md)).

## CONTEXT.md

A landing may rewrite a `CONTEXT.md` line that its change makes false, so that the line matches a decision the user settled (on the ticket or in an ADR). A new glossary term, or a changed meaning the user has not settled, still goes to the user.
