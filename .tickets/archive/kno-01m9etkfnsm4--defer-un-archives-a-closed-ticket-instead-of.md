---
id: kno-01m9etkfnsm4
title: defer un-archives a closed ticket instead of refusing it
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T01:55:35.225141299Z'
updated: '2026-12-10T02:04:53.776414597Z'
closed: '2026-12-10T02:04:53.776414597Z'
tags:
- review
- defer
- settled
acceptance:
- title: A test calling defer-cmd on a closed ticket expects an invalid_argument refusal naming the id, and fails before the fix
  done: true
- title: Any terminal status is refused, and a multi-id call with one terminal ticket writes nothing
  done: true
- title: The refusal reads "<id> is closed; reopen it first"
  done: true
- title: defer help :notes and CHANGELOG describe the refusal; CONTEXT.md and docstrings it makes false are corrected
  done: true
- title: bb gate passes
  done: true
- title: json.md's invalid_argument row and lifecycle.md's Deferral section name the refusal
  done: true
---

## Description

`knot defer <id>` on a ticket in a terminal status un-archives it today: the file moves from the archive back to the live directory as deferred, its close time is cleared, and the command exits 0 with no warning (pre-release review 2026-12-10, finding R12 = skeptic L1, wip/reviews/pre-release-2026-12-10/verify.md; probe /tmp/knot-verify/probes/r12.sh; introduced in e1bcea5). `undefer` already refuses a ticket that isn't deferred.

After this ticket, `knot defer` refuses a named ticket in any terminal status with invalid_argument and the message "<id> is closed; reopen it first". Every named id is checked before the first write, so a call naming one terminal ticket among others writes nothing. `status <id> deferred` and `update --status deferred` keep their behaviour.

### Decisions

Settled by the user (2026-12-10T00:55Z): "agree with the recommendations": `knot defer <closed-id>` refuses with "<id> is closed; reopen it first" instead of un-archiving it to deferred, mirroring undefer-cmd's :not-deferred refusal. Any terminal status counts as closed for this check. Behaviour change: update the defer command's help :notes and the CHANGELOG, and check CONTEXT.md:110 for a line it makes false.

Assumed:
- The check lives in `defer-cmd` (src/knot/cli.clj), as a `doseq` over the resolved tickets ahead of the `plan-status` calls, the shape of `undefer-cmd`'s check. It throws `ex-info` with `{:invalid-argument :terminal :id id}`; main maps `:invalid-argument` to the `invalid_argument` envelope already.
- The message is the literal "<id> is closed; reopen it first" whatever the terminal status is named, per the quote.
- `plan-status` stays without a source rule: `status` and `update --status` share it and keep un-archiving.
- Docs that move: `defer` help `:notes` (src/knot/help.clj), CHANGELOG [Unreleased] (folded into the `defer` Added entry, since `defer` is unreleased), json.md's `invalid_argument` row, lifecycle.md's Deferral section, the `defer-cmd` docstring, and the regenerated .claude/skills/knot copy. CONTEXT.md:110's corollary ("any command that can set a non-terminal status on an archived ticket un-archives it") becomes false for `defer`; reword it to name `defer` as the exception.
- Tests go in test/knot/defer_test.clj, written red first.

Door sweep:
- Rule: `defer` refuses a ticket whose stored status is terminal.
- Doors to the asset (a terminal ticket moved into the deferred status): `knot defer` (in; refused-case test: defer-cmd on a closed ticket, and on a ticket in a second terminal status, expects `:terminal` and an unchanged snapshot); `knot.el`'s defer command (in by construction: it calls `knot defer`); `status <id> deferred` and `update --status deferred` (out: the quoted decision names `knot defer` only, and the status primitive keeps CONTEXT.md's un-archiving corollary); the defer cascade (out: `live-descendants` drops terminal tickets, so a cascade never writes one).
- What the fix reads from untrusted input: the stored `status` of each named ticket, as `store/resolve-id` loads it.
- Cost one caller can make the fix pay: one set lookup per named id; nothing new is read.
- 1. Trusted: the loaded frontmatter status and the configured `:terminal-statuses`. 2. Boundary: CLI ids to the ticket store. 3. The check lives in `defer-cmd`, before any plan or write. 4. A check, not a mechanism: `plan-status` is shared with `status`, which must still admit a terminal source.

Class sweep:
- Class: a deferral command that moves a ticket without a rule on its source status.
- Search: `rg -n "plan-status resolved" src/knot/cli.clj` → `defer-cmd` (in), `undefer-cmd` (out: already refuses any non-deferred source), `status-cmd` (out: the quoted decision names `defer` only).
- Mechanism: the per-command source check; the class-wide alternative, a source rule inside `plan-status`, would change `status` and is not adopted.

## Notes

**2026-12-10T02:04:53.558293115Z**

CONTEXT.md:110 names both defer and undefer as refusing a terminal ticket, not defer alone as the assumed Decision worded it: the skeptic and context review showed 'defer is the exception' was false, since undefer refuses one too. Proposed amendment to that Decision line. Context review also proposes a sentence for the Deferred entry (CONTEXT.md:48), left unwritten as glossary text beyond the Decisions; draft at /tmp/land-kno-01m9etkfnsm4-CONTEXT.md.draft.

**2026-12-10T02:04:53.776414597Z**

defer refuses a ticket in any terminal status with invalid_argument "<id> is closed; reopen it first", checking every named id before any write; status and update --status still un-archive. Test defer-refuses-a-ticket-in-a-terminal-status-test (red before the fix). Help notes, CHANGELOG, json.md, lifecycle.md (and skill copy), CONTEXT.md:110 and the defer-cmd docstring updated. bb gate passed.
