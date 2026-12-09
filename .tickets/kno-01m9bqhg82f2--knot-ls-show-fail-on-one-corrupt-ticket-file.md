---
id: kno-01m9bqhg82f2
title: Commands other than check and prime fail on one unparseable ticket file
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T21:04:21.249162112Z'
updated: '2026-12-09T01:25:46.412655588Z'
tags:
- triage
links:
- kno-01m9bgwjn1sg
---

## Description

In an initialised project where one ticket file has frontmatter that does not parse, most commands fail with the YAML parse error and exit 1, even when the command names only unrelated tickets. `knot check` reports the one bad file as `frontmatter_parse_error`, and `knot prime` leaves it out and names it (knot@e28adc5, `store/load-all-reporting`), but every other command that loads the corpus, or meets the file while locating a ticket, is taken down by it.

Split from kno-01m9bgwjn1sg (decision 9, user, 2026-12-08), which fixes only `knot prime`. The repro on that ticket reproduces this too.

### Repro (knot@5ba1496, 2026-12-09)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@"; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "Alpha"; knot create "Beta"; knot create "Gamma"
printf -- '---\nid: kno-01zzzzzzzzzz\ntitle: [broken\n---\nbody\n' > .tickets/kno-01zzzzzzzzzz--broken.md
```

Observed, each command naming only the good tickets (A, B, C):

- `check`: exit 1, one `frontmatter_parse_error` naming the file (expected).
- `prime`: exit 0 (fixed by kno-01m9bgwjn1sg).
- Fail with `knot: while parsing a flow sequence ...`, exit 1: `ls`, `ready`, `blocked`, `closed`, `show A`, `dep A B`, `dep tree A`, `delete C`, and every status transition through `plan-status` (`start`, `status`, `close`, `reopen`, `defer`, and `update A --status ...`).
- Succeed: `update A --add-tag` / `--title` (full or partial id, with or without `--json`), `add-note A`, `link A B`, `undep A B`.
- With the bad file renamed to `.tickets/broken.md` (not named for an id), `update A --add-tag`, `add-note A` and `link A B` also fail with the parse error: the write locator `store/ticket-file` parses every file not named for an id-shaped id.

### Decisions

Settled by the user (2026-12-08, answering question 19 with "19. (a) widen it"):

- The ticket covers every command that fails on one unrelated unparseable ticket file, not only `ls` and `show`: also `dep`, `dep tree`, `update`, `delete` and the plan-status view, plus the others the repro lists. They share one tolerant parse with `knot check` and with the tolerant loader `knot prime` gained in knot@e28adc5 (`store/load-all-reporting` in `src/knot/store.clj`).
