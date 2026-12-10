---
id: kno-01m9eskax5f4
title: A refused defer, undefer or cascading status move writes some tickets before it fails
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T01:38:01.765552885Z'
updated: '2026-12-10T01:52:15.234598178Z'
closed: '2026-12-10T01:52:15.234598178Z'
acceptance:
- title: knot defer P whose child file is misnamed exits 1 with the misnamed-file refusal and changes no file; the same holds for status P deferred, update P --status deferred (child duplicated live+archive) and undefer P (child misnamed after defer)
  done: true
- title: knot defer A B with B misnamed exits 1 (and --json prints ok:false) and leaves A unchanged
  done: true
- title: 'Healthy moves behave as before: defer on an umbrella cascades and undefer brings it back, defer with an in-progress descendant is refused, defer of two healthy ids then close and reopen succeed'
  done: true
- title: A test in test/knot/defer_test.clj plants a misnamed and a duplicated file in the written set and fails before the fix
  done: true
- title: bb gate passes
  done: true
tags:
- settled
---

## Description

`defer`, `undefer`, `status` and `update --status` can write some tickets of a multi-file move and then fail. The plan (`plan-status`, `plan-cascade` in `src/knot/cli.clj`) checks the gates and the active-descendant rule, but never locates the files it will write. `store/save!` does that at write time through `store/ticket-file`, so the first ticket is already saved when a misnamed descendant (a child moved to `notes.md`), a descendant held by two files (a live and an archive copy), or a later misnamed named id throws. Examples from the probe: `knot defer P` with the child in `notes.md` exits 1 and leaves P deferred over an open child; `knot defer A B --json` with B in `bee.md` prints `ok:false` and leaves A deferred. Each partial write breaks the ADR 0023 cascade invariant.

This contradicts claims the code already makes: the `defer-cmd` and `undefer-cmd` docstrings ("Every id and every descendant is checked before the first write, so a refused call writes nothing"), the `run-plans!` docstring ("Every plan was made, and so checked, before this first write") and `knot help defer`.

After this ticket, the plan locates every file it will write, the named ticket and each moved descendant, with `store/ticket-file` before returning. A misnamed or duplicated file anywhere in the written set refuses the whole call with the existing error and exit 1, and no file changes.

Finding M3 of the pre-release review 2026-12-10 (`wip/reviews/pre-release-2026-12-10/verify.md`, `skeptic.md`; probe `/tmp/knot-verify/probes/m3.sh`). Introduced by e1bcea5 and 5ba1496. A named id held by two files is already refused by `resolve-id` before any write; that sub-case is not part of this ticket.

### Decisions

Settled by the user (2026-12-10T00:55Z, approved): "fix now": defer, undefer, status and update --status (and every cascading move) resolve and check every ticket file the plan writes before writing any, so a misnamed or duplicated descendant refuses the whole call with nothing written, as `knot help defer` and the defer/undefer/run-plans! docstrings already promise (src/knot/cli.clj ~645-650 and ~723 per verify).

Assumed:

- The check sits in the two plan functions in `src/knot/cli.clj`. `plan-cascade` calls `store/ticket-file` for each descendant it moves, after the gates and before it returns; this covers `status`, `update --status`, `reopen` and both commands' cascades. `plan-status` calls it for the named ticket; this covers the second and later ids of `defer` and `undefer`, whose plans are all made before `run-plans!` writes. No new function, error kind, message or exit code: the refusal is the existing `:misnamed-ticket-file` or `:duplicate-id` throw from `ticket-file`, now raised at plan time.
- The plan does not carry the located path; `save!` locates it again. Cost: one extra locate per written file, the same lookup `save!` already runs.
- Step failure: every locate runs before the first write. A file renamed by another process between the plan and the write can still stop a call halfway; that race is out, as it is for every other knot write.
- The failing-first test goes in `test/knot/defer_test.clj` beside `defer-refuses-every-id-before-writing-any-test`. It drives `defer-cmd` and `status-cmd` with a misnamed child, `update-cmd --status` with a child held live and in the archive, `undefer-cmd` with a child misnamed after the defer, and `defer-cmd` on two ids with the second misnamed. Each case asserts the refusal kind and an unchanged tickets directory.
- Docs: the `defer-cmd`, `undefer-cmd` and `run-plans!` docstrings and `knot help defer` become true with no edit. The `plan-cascade` and `plan-status` docstrings say they locate every file they will write. CHANGELOG [Unreleased]: the `duplicate_id` entry gains a clause that a defer, undefer or cascading move refuses the whole call, writing nothing, when any ticket it would write sits in such a file. The help, prime and skill surfaces do not change: no command, flag, JSON shape or error code changes.

Door sweep:

- Rule: a status move writes no file unless every file it will write is located, named for its id and held by that file alone.
- Doors: `defer`, `undefer`, `status` (and `start`/`close`/`reopen`, which move through `plan-status`), `update --status`. All are **in**: `defer`/`undefer`/`status` build plans through `plan-status`, and `update-cmd` calls `plan-cascade` directly. Refused-case tests: the five cases in the test above.
- Untrusted input the fix reads: ticket file names and frontmatter ids on disk, read by the same `holding-paths` lookup `save!` uses.
- Cost one caller can cause: one locate per ticket the plan writes, bounded by the subtree size.
- Trust: the located file, not the order of writes. Boundary: the tickets directory into `knot.cli`'s plan. Check location: the plan functions, which every status move builds before writing. Mechanism: a check, not a mechanism; making the plan return the located paths and `save!` take a path would make the gap impossible, but changes `save!`'s interface for every writer, which the decision does not ask for.

Class sweep:

- Class: every command that writes more than one ticket file and locates a later file only inside the `save!` that writes it.
- Searches: `rg -n "store/save!|save-cascade!|apply-status!|run-plans!|plan-cascade|plan-status" src`.
- Mechanism: the default (locate in the plan) fixes every status-move sibling. The class-wide mechanism is the one named in the door sweep, out of scope.
- Siblings:
  - `apply-status!`/`save-cascade!` via `status-cmd`, `run-plans!` via `defer-cmd`/`undefer-cmd`, `update-cmd`'s cascade: **in**.
  - `create-cmd` reciprocal links: **out**. It rolls back the links and the new file on any throw.
  - `unlink-cmd`: **out**. It loads the second ticket through `load-one`, which locates its file, before the first write.
  - `link-cmd`: **out**. A multi-id link can save the first ticket and then refuse on a misnamed later id, but the user's decision names status moves only and the mandate rules out other remedies; verify.md records link's partial write as outside M3.
  - `delete-cmd --cascade` referrers: **out**. Its docstring states that a refusing referrer keeps the referrers already rewritten.
  - `dep-cmd`, `undep-cmd`, `add-note-cmd`, `edit-cmd`, `migrate-ac-cmd`: **out**. Each writes one file per call.

## Notes

**2026-12-10T01:52:15.127711842Z**

Landing review: the class sweep line that puts migrate-ac-cmd out as one file per call is wrong; it walks every ticket and saves each, so a misnamed file late in directory order leaves earlier tickets rewritten (exit 1, rerun is idempotent). It stays out: the decision names status moves only. Open, not fixed here: a second copy of a descendant under another id-shaped name (not counted by ticket-file) is carried by live-descendants into the cascade, and save-cascade! writes the stale copy over the real file, exit 0; pre-existing, needs its own design.

**2026-12-10T01:52:15.234598178Z**

Status moves now locate every file they will write before writing any: plan-cascade calls store/ticket-file for each moved descendant and plan-status for the named ticket, so defer, undefer, status and update --status refuse a misnamed or duplicated file in the written set with nothing written. Failing-first test moves-locate-every-file-before-writing-any-test in defer_test.clj (5 failures before, 0 after); CHANGELOG duplicate_id entry extended; m3.sh probe refuses every case with listings unchanged; bb gate passed.
