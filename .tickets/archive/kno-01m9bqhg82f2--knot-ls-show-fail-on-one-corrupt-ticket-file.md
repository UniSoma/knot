---
id: kno-01m9bqhg82f2
title: Commands other than check and prime skip an unrelated unparseable ticket file with a warning
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T21:04:21.249162112Z'
updated: '2026-12-09T14:36:13.232198673Z'
closed: '2026-12-09T14:36:13.232198673Z'
tags:
- settled
links:
- kno-01m9bgwjn1sg
acceptance:
- title: With one unrelated unparseable ticket file named for an id, ls, ready, blocked, closed, show, dep, dep tree, delete and every status transition (start, status, close, reopen, defer, update --status) exit as they would without the file, print one stderr warning naming it, and print the same stdout, --json included, as with the file removed
  done: true
- title: With the unparseable file not named for an id, update, add-note, link and unlink on other tickets also succeed, warn once naming it, and print the same stdout as with the file removed
  done: true
- title: A command whose id resolves to the unparseable ticket itself still exits 1
  done: true
- title: knot check still reports frontmatter_parse_error and exits 1, and knot prime still exits 0 with parse_errors and prints no new stderr warning
  done: true
---

## Description

In an initialised project where one ticket file has frontmatter that does not parse, every command that reads that file while loading the corpus or resolving an id fails with the YAML parse error and exits 1, even when it names only unrelated tickets. `knot check` reports the file as `frontmatter_parse_error`, and `knot prime` leaves it out and names it under `parse_errors` (knot@e28adc5).

After this ticket, every other command skips such a file when it meets it: it prints one warning on stderr naming the file, exits as it would without the file, and prints on stdout what it would print with the file removed (no new JSON field). A command whose id resolves to the broken ticket itself still fails. `check` and `prime` keep their behaviour.

Split from kno-01m9bgwjn1sg (decision 9, user, 2026-12-08), which fixed only `knot prime`.

### Repro (knot@7cbc395, 2026-12-09)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@"; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "Alpha"; knot create "Beta"; knot create "Gamma"
printf -- '---\nid: kno-01zzzzzzzzzz\ntitle: [broken\n---\nbody\n' > .tickets/kno-01zzzzzzzzzz--broken.md
```

Observed, each command naming only the good tickets (A, B, C):

- `check`: exit 1, one `frontmatter_parse_error` naming the file (expected). `prime`: exit 0 (expected).
- Fail with `knot: while parsing a flow sequence ...`, exit 1: `ls`, `ready`, `blocked`, `closed`, `show A`, `dep A B`, `dep tree A`, `delete C`, and every status transition (`start`, `status`, `close`, `reopen`, `defer`, `update A --status ...`).
- Succeed, because they locate their tickets by filename and never open the broken file: `update A --add-tag`, `add-note A`, `link A B`, `unlink A B`, `undep A B`.
- With the bad file renamed to `.tickets/broken.md` (not named for an id), `update A --add-tag`, `add-note A` and `link A B` fail too: id resolution falls back to parsing every file when one is not named for an id.

### Decisions

Settled by the user (2026-12-08, answering question 19 with "19. (a) widen it"):

- The ticket covers every command that fails on one unrelated unparseable ticket file, not only `ls` and `show`: also `dep`, `dep tree`, `update`, `delete` and the plan-status view, plus the others the repro lists. They share one tolerant parse with `knot check` and with the tolerant loader `knot prime` gained in knot@e28adc5 (`store/load-all-reporting` in `src/knot/store.clj`).

Settled by the user (2026-12-09, answering with "(a)" on the refine-land-bugs mandate question):

- Commands other than check and prime skip an unrelated unparseable ticket file, print one warning on stderr naming the file, exit 0, and leave the JSON on stdout unchanged (no new JSON field). A command that names the broken ticket itself still fails. `knot prime` keeps its existing `parse_errors`. The widened scope, every command in the repro including the write locator `store/ticket-file`, stands.

Assumed:

- The one tolerant parse is a per-file function in `knot.store` that returns the ticket or `{:path :message}`. `load-all-reporting`, `load-all`, the every-file fallback of `resolve-id`, and `knot.check`'s ticket loader all go through it.
- `load-all` and the `resolve-id` fallback skip each file that does not parse and warn; `load-all-reporting` (prime) and the check loader do not warn, so check and prime print no new stderr line.
- The warning reads `knot: skipped unparseable ticket file <path>; run knot check for details`. It names the path, not the multi-line YAML message. Each path is warned at most once per process, so a command that loads the corpus twice still prints one line.
- The warning comes from the reads that meet the file. A command that locates its tickets by filename alone never opens the broken file and prints no warning; that keeps the filename fast path of `resolve-id` and `ticket-file` as it is.
- "Names the broken ticket itself" is decided by resolution. An id whose filename match is the broken file still fails with the parse error, as today (`resolve-from-filenames` parses only that file). With the broken file not named for an id, its frontmatter id cannot be read, so an id that only it held resolves to nothing and fails as `ticket not found`, after the warning.
- `store/ticket-file` (`holding-paths`) already treats a file that does not parse as holding nothing; it needs no change. The renamed-file failures in the repro come from the `resolve-id` fallback, not from `ticket-file`.
- Tests drive the real `knot.main` path against a temp-dir project, for an id-named and a renamed broken file, and compare stdout with and without the file.
- Door sweep: none. The slice adds no access or ingress rule; it changes how reads treat a file that already sits in the store.

Class sweep:

- Class: every read that parses ticket files the caller did not name, where one file that does not parse throws and takes the command down.
- Searches: `rg -n "parse-file|ticket/parse|map-in-parallel" src` and `rg -n "store/load-all|store/resolve-id|store/try-resolve-id|store/ticket-file|store/load-one" src`.
- Mechanism: the shared tolerant per-file parse above, used at each corpus read. Two corpus reads exist (`load-all`, the `resolve-id` fallback), so the class-wide mechanism and the default coincide.
- Siblings:
  - `store/load-all` (callers in `cli.clj`: show, transitions and plan-status, dep cycle check, update, delete, listings, dep tree): **in**.
  - `store/resolve-id` every-file fallback (also reached through `try-resolve-id` and `main.clj`'s resolvers): **in**.
  - `store/load-all-reporting` (prime): **in**, moved onto the shared parse; behaviour unchanged.
  - `check.clj` `try-load-file`: **in**, moved onto the shared parse; behaviour unchanged.
  - `store/holding-paths` / `ticket-file`: **out**, already catches the parse error.
  - `resolve-from-filenames`, `load-one`, `save!`'s prior-status read, `cli.clj`'s reload of a just-written file: **out**, each parses only the file of the ticket the caller named.
  - `load-all-docs`, `load-all-docs-meta`: **out**, already skip a document that does not parse (`parse-or-skip`).
  - `load-docs-for`, `load-docs-meta-for`, `document show` reads: **out**, they read documents of the ticket or document the caller named, not unrelated ticket files.

## Notes

**2026-12-09T14:36:13.232198673Z**

Commands other than check and prime now skip an unrelated unparseable ticket file with one stderr warning naming it (once per process), leaving stdout and --json unchanged. load-all and the resolve-id every-file scan go through one tolerant parse (store/parse-file-reporting), which load-all-reporting and knot check's loader share; prime binds store/*warn-unparseable?* false so it prints no warning. A command whose id resolves to the broken ticket still fails. Tests: integration unparseable-ticket-skipped-end-to-end-test, store load-all test; CONTEXT.md and CHANGELOG updated.
