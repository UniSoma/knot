---
id: kno-01m9er35apth
title: Write guards pass over a ticket file that fails to parse
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T01:11:43.190060283Z'
updated: '2026-12-10T01:25:26.314326247Z'
closed: '2026-12-10T01:25:26.314326247Z'
tags:
- review
- pre-release
- settled
acceptance:
- title: close on a parent whose child file fails to parse exits 1, names the file, and leaves every ticket file unchanged; a test for it fails before the fix
  done: true
- title: delete of a ticket that an unparseable ticket file depends on exits 1, names the file, and deletes nothing
  done: true
- title: dep exits 1 and writes nothing while a ticket file fails to parse
  done: true
- title: start, defer, undefer and update --status into a terminal status refuse the same way while a ticket file fails to parse
  done: true
- title: Read commands and the writes the decision does not name still skip the unparseable file with one warning (the end-to-end skip test passes for them)
  done: true
- title: The delete-cmd and dep-cmd docstrings and the unreleased CHANGELOG entry on unparseable files describe the new behaviour
  done: true
---

## Description

A guard that certifies an absence passes over a ticket file it could not read. `close` archives a parent whose child file is corrupt, `delete` removes a ticket that a corrupt ticket still lists in `deps`, and `dep` adds an edge without seeing a corrupt ticket's deps, each with exit 0 and one stderr warning. Pre-release review 2026-12-10, finding R1 (wip/reviews/pre-release-2026-12-10/verify.md, confirmed; skeptic.md L2). Shared cause with M2 (landed in c1a8785, kno-01m9eq4w3g2v): `load-all` skips unparseable files, which shrinks a set that decides safety.

Repro (verify.md R1, probe r1.sh): parent P with child C; C's frontmatter is corrupt. `knot close P` warns "skipped unparseable ticket file" and archives P, exit 0. With Y depending on X and Y corrupt, `knot delete X` deletes X, exit 0, and Y's file still lists X. Before d39aecb both commands exited 1 with the YAML error and wrote nothing. The `delete-cmd` docstring claims it refuses when "any other ticket ... names this id", which is false here.

After the fix, while any ticket file (live or archive) fails to parse:

- A status move refuses before any write when it is a close (into a terminal status), a start (into the active status, where the open-children gate runs), or a move into or out of the deferred status that cascades. That covers `close`, `start`, `status`, `reopen` of a deferred ticket, `defer`, `undefer` and `update --status`.
- `delete` refuses before any write, with or without `--cascade`.
- `dep <from> <to>` refuses before any write.
- The refusal exits 1, names each unparseable file and points at `knot check`.
- Read commands (`list`, `show`, `ready`, `blocked`, `closed`, `dep tree`, `prime` and the like) keep skipping the file with one warning. So do the writes the decision does not name: `update` without `--status`, `add-note`, `link`, `unlink`, `undep`, and a status move that is none of the kinds above (such as `status <id> open` on an open ticket, or `reopen` of a closed one).

### Decisions

- User, 2026-12-10T00:55Z (approved): "(a)": `close` and other status moves that cascade or check open children, `delete` and `dep` refuse while any ticket file fails to parse; read commands (list, show, ready, prime and the like) keep skipping with one warning.
- This partly reverses decision Q2(a) on kno-01m9bqhg82f2 (the unparseable-file skip ticket, landed in d39aecb; user, 2026-12-09, "(a)"), which had `dep`, `delete` and every status transition skip the file with one warning. The skip stays for reads and for writes outside the named guards.
- Which status moves refuse, read from the quote: every move into a terminal status (`close` is named, whatever its source), every move into the active status (the open-children gate's start case), and the moves `plan-cascade` cascades (into the deferred status, or from it to the intake status). The guard cannot know a ticket has no children without reading every file, so the kind of move decides, not whether children exist.
- `dep` refuses on every call while a file fails to parse, including when the edge is already present, as the quote names `dep` without a condition.
- A new public fn in `knot.store` beside `load-all-reporting` loads every ticket and throws `ex-info` with `:kind :unparseable-tickets` and `:paths` when any file fails to parse; it prints no skip warning. `plan-status`, `update-cmd`'s `--status` path, `delete-cmd` and `dep-cmd` read the corpus through it for the guarded moves; every other `load-all` caller is unchanged.
- One helper in `knot.cli` decides whether a move is guarded; `plan-status` and `update-cmd` share it, and `plan-cascade` and it share one reading of when a move cascades.
- The refusal is raised before the first write of the command, so it writes nothing; for `defer`/`undefer` over several ids every plan is made before `run-plans!` writes, so one refusal writes nothing.
- No new JSON error code: the refusal reaches the handlers as an unrecognised `ex-info`, as `:misnamed-ticket-file` does today. Transitions and `defer`/`undefer` under `--json` print the `invalid_argument` envelope; `delete` and `dep` print `knot: <message>` on stderr and exit 1 in both modes. No command, flag or JSON shape changes, so help and the skill are untouched.
- Message: `<n> ticket file(s) fail(s) to parse, so this command can't check every ticket: <paths>; run knot check for details`.
- CONTEXT.md's "Unparseable ticket file" entry becomes false; the landing rewrites that line to match this decision, as docs/agents/landing.md allows. The `delete-cmd` and `dep-cmd` docstrings and the unreleased CHANGELOG entry on unparseable files are amended.
- Tests: end-to-end tests in `test/knot/integration_test.clj` for the R1 repro (close a parent over a corrupt child; delete a ticket a corrupt ticket depends on; dep) asserting exit 1, the file named, and every ticket file byte-identical; they fail before the fix. `unparseable-ticket-skipped-end-to-end-test` moves the guarded commands out of its skip list into a refusal case and keeps the rest. A store test covers the new fn.

Door sweep: rule: a write whose guard certifies an absence over the corpus (no open child, no live descendant in the active status, no referrer, no cycle) refuses while any ticket file fails to parse.
- Doors: `status-cmd` (`status`, `start`, `close`, `reopen`) through `plan-status`; `defer-cmd`/`undefer-cmd` through `plan-status` and `run-plans!`; `update-cmd` with `--status` (its own gate and `plan-cascade` call); `delete-cmd` (refusal and `--cascade`); `dep-cmd`. Each gets a refused-case test.
- Class sweep: below.
- Untrusted input: the ticket files on disk. The fix reads every ticket file once, as `load-all` does now.
- Cost: none added; one parse pass, as before.
- Trust: a ticket file that parses. Boundary: files on disk into the guard's corpus. Check lives: the corpus load of each guarded path, through the one store fn. Mechanism: the guarded paths cannot obtain a corpus with a file missing; it is a check at load, since the skip itself is the decided read behaviour.

Class sweep: every guard that certifies an absence over a corpus read that drops unparseable files.
- Searches: `clj-surgeon :op :match-form :file src/knot/cli.clj :match '(store/load-all _ _)'` (7 hits), the same for `load-all-reporting` (1 hit), and `store/load-all` in src/knot/main.clj (0 hits).
- Mechanism: route each guarded load through the refusing store fn. Class-wide alternative (information): make `load-all` refuse and give reads a skipping fn; it inverts the default but touches every reader.
- `plan-status` (open-children gate, `plan-cascade`): in.
- `update-cmd` `--status` path (open-children gate, `plan-cascade`): in.
- `delete-cmd` (`incoming-refs`): in.
- `dep-cmd` (cycle check): in.
- `show-cmd`, `view-cmd`, `dep-tree-cmd`: out, reads; the quote keeps the skip.
- `prime-cmd` (`load-all-reporting`): out, reports the file.
- `resolve-id` fallback: out, decides uniqueness, settled by kno-01m9eq4w3g2v.
- `knot.check` cycle and unknown-id checks: out, they report the file as an error.
- Required-documents gate (`load-docs-meta-for`): out, it certifies presence, so a skipped document makes it refuse, not pass.

## Notes

**2026-12-10T01:25:26.314326247Z**

Status moves into a terminal or the active status, deferral cascades, delete and dep now load the corpus through store/load-all-strict and refuse, writing nothing, while any ticket file fails to parse; reads and other writes still skip it with one warning. New end-to-end tests (close of an in-progress parent over a corrupt child, delete over a corrupt dependent, every guarded door) failed before the fix. CHANGELOG, CONTEXT.md and the cli docstrings amended. Follow-up candidate, not filed: a file with no frontmatter fence (CRLF, BOM) parses to empty frontmatter and passes every guard unseen.
