---
id: kno-01m9ewxv0rj0
title: A cascading status move writes a stale copy of a descendant over its real file
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T02:36:11.672528986Z'
updated: '2026-12-10T02:44:05.409652685Z'
closed: '2026-12-10T02:44:05.409652685Z'
acceptance:
- title: With a copy of child C under another id's name, knot defer P keeps the note add-note wrote to C's own file, exits 0, defers P and C in their own files and leaves the copy unchanged; undefer P likewise
  done: true
- title: A test in test/knot/defer_test.clj plants the copy and fails before the fix
  done: true
- title: Healthy cascades, the active-descendant refusal and the misnamed or duplicated descendant refusals behave as before
  done: true
- title: bb gate passes
  done: true
tags:
- settled
---

## Description

A cascading status move writes a stale copy of a descendant over the descendant's real file and exits 0. Take an umbrella P with child C, and a copy of C left in a file named for another id (`zz-01zzzzzzzzzz--copy.md`), as a hand copy or a bad merge leaves it. `knot add-note C "keep me"` writes C's own file, as the CHANGELOG says such a copy allows ("A copy under a name for a different id does not block writes; only `knot check` finds it"). Then `knot defer P` exits 0, and C's file no longer holds the note: the file now holds the copy's content with status deferred.

`plan-cascade` (`src/knot/cli.clj`) takes the descendants from the whole corpus through `live-descendants`, which returns both copies of C. Both are moved, and `save-cascade!` saves each through `store/save!`, which locates C's own file with `store/ticket-file` each time. The copy saved last wins. The same applies to `undefer`, `status`, `update --status` and `reopen` whenever they cascade.

After this ticket, a cascade reads each descendant that has a second copy from the file `store/ticket-file` locates, the file every write to it uses, and moves that copy alone. The copy under the other id's name is left as it is, as a direct write to C leaves it, and `knot check` still reports it.

Raised by the landing of kno-01m9eskax5f4 (commit 28ea727) during the pre-release review 2026-12-10; not in `wip/reviews/pre-release-2026-12-10/verify.md`. Pre-existing. Related: M1 (854c0e0, `store/holding-paths` rule (a)) and R3 in verify.md (a copy named for another ticket's id does not block writes, documented in the CHANGELOG).

### Decisions

Settled by the user (2026-12-10T02:32Z, approved): "file and land it".

The user did not choose between refusing the cascade and choosing which copy to write. The existing contract settles it: the CHANGELOG [Unreleased] `duplicate_id` entry says "A copy under a name for a different id does not block writes; only `knot check` finds it" (review finding R3, documented). A refusal would make such a copy block a cascading write, so the cascade writes the copy that `store/ticket-file` locates, the one every direct write to the ticket uses. Rule (a) of 854c0e0 governs a file named for the ticket's own id and is unchanged here.

Assumed:

- The fix sits in `plan-cascade` (`src/knot/cli.clj`). After the first `live-descendants` walk, each descendant id that the corpus holds more than once has every copy in the corpus replaced by the ticket `store/load-one` reads, and the walk runs again on that corpus. The active-descendant check, the required-docs gate, the moved list and the existing `ticket-file` locate all use the second walk. A copy whose located file is terminal or no longer under the umbrella drops out of the cascade on that walk.
- Ids held more than once outside the subtree are not reloaded, so a duplicate elsewhere in the project does not refuse an unrelated cascade.
- No new error kind, message or exit code. A descendant held by two files named for its id still refuses through `load-one`'s `:duplicate-id` throw, as `ticket-file` refuses it today; a misnamed descendant still refuses with `:misnamed-ticket-file`. Both throw in the plan, before any write.
- Step failure: unchanged from 28ea727. Every read and locate runs in the plan, before the first write.
- Cost: one extra parse per descendant id that has a second copy; none on a healthy project.
- The failing-first test goes in `test/knot/defer_test.clj` beside `moves-locate-every-file-before-writing-any-test`. It plants a copy of child C under `zz-01zzzzzzzzzz--copy.md`, adds a note to C through `add-note`, runs `defer-cmd` on the umbrella and then `undefer-cmd`, and asserts C's own file keeps the note with the expected status and the copy's bytes are unchanged.
- Docs: the `plan-cascade` docstring says it reads a descendant with a second copy from its located file. CHANGELOG [Unreleased] Fixed gains one line. The help, prime and skill surfaces do not change: no command, flag, JSON shape or error code changes. CONTEXT.md and ADR 0023 stay true.

Door sweep: not triggered. The slice adds no rule that refuses or allows; it changes which copy a cascade writes.

Class sweep:

- Class: every write that takes a ticket's content from the whole corpus, where one id can appear in more than one file, and saves it through `store/save!`, which writes the one file `store/ticket-file` locates.
- Searches: `rg -n "store/save!|save-cascade!|apply-status!|move-corpus|load-all" src`.
- Mechanism: the default (read each duplicated descendant from its located file in the plan) fixes every status-move sibling. The class-wide mechanism, a corpus loader that yields one entry per id from the file `ticket-file` locates, would change every reader of `load-all`; out of scope.
- Siblings:
  - `save-cascade!` via `apply-status!` (`status`, `start`, `close`, `reopen`), `run-plans!` (`defer`, `undefer`) and `update-cmd`'s cascade: **in**. All take their cascade from `plan-cascade`.
  - `create-cmd` reciprocal links, `unlink-cmd`, `delete-cmd --cascade` referrers: **out**. Each loads the ticket it writes through `store/load-one`, which reads the located file.
  - `link-cmd`, `dep-cmd`, the named ticket of a status move: **out**. Each writes the ticket `store/resolve-id` loaded for a named id, not a corpus entry; the corpus feeds only the cycle and open-children checks.
  - `migrate-ac-cmd`: **to file**. It saves every corpus ticket from `check/scan` that needs migrating, so a copy under another id's name that needs migrating is saved over the real file. It needs its own choice of which copy to migrate, and the mandate rules out other remedies.

## Notes

**2026-12-10T02:44:05.409652685Z**

A cascading move now reads a descendant that the corpus holds more than once from the file store/ticket-file locates (new located-descendants, called by plan-cascade), so a copy under another id's name no longer overwrites the real file, and the copy is left as it is. Failing-first test cascade-leaves-a-copy-of-a-descendant-alone-test in defer_test.clj (2 failures before, 0 after); probe: note kept after defer, a stale in_progress copy no longer blocks, a stale copy of a closed child is not moved; m3.sh unchanged; CHANGELOG Fixed line; bb gate passed. Open: migrate-ac-cmd saves a stale copy the same way (to file).
