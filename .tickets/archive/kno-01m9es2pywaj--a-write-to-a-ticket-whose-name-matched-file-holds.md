---
id: kno-01m9es2pywaj
title: A write to a ticket whose name-matched file holds another ticket overwrites or deletes that file
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T01:28:57.052383859Z'
updated: '2026-12-10T02:13:30.654747363Z'
closed: '2026-12-10T02:13:30.654747363Z'
acceptance:
- title: With two ticket files whose names are swapped, update, add-note, close and delete on either id exit 1 with the misnamed-file refusal naming the file that holds it, and change no file
  done: true
- title: A name-matched file whose frontmatter id is missing or does not parse still counts as holding the id, as before, and ordinary writes (update, close, reopen, bare <id>.md files, a hand-made id in a file named for it) behave as before
  done: true
- title: bb gate passes
  done: true
- title: A test in test/knot/store_test.clj reproduces the swap and fails before the fix
  done: true
tags:
- settled
---

## Description

Two ticket files can end up with swapped names after a hand rename or a bad merge: the file named for ticket A holds ticket B, and the file named for B holds A. Today every id-addressed write on A then lands on B's file and exits 0. `update`, `add-note` and `edit` overwrite B with A. `close` archives A and leaves an open copy of A in B's file. `delete A` deletes B's file. B is lost. `knot show A` reads the right ticket, because id resolution falls back to the frontmatter scan, so only the write side is wrong.

After this ticket, the write locator keeps a file named for an id only when the frontmatter of that file holds the id, or holds no readable id. With swapped names, the locator finds A in B's file through the frontmatter scan and refuses with the existing misnamed-file error (`ticket <A> is in <path>, which is not named for its id; rename it ...`), exit 1, no file changed. The same holds for B. Then the claims the range already makes are true: the CHANGELOG [Unreleased] `duplicate_id` entry, CONTEXT.md "Archive routing" ("a ticket whose file is not named for its id ... cannot be written until the files are put right") and the `ticket-file` docstring.

The bug predates the range: the base `save!` located files by a filename glob and clobbers the same way. Finding M1 of the pre-release review 2026-12-10 (`wip/reviews/pre-release-2026-12-10/verify.md`, `skeptic.md`; probe `/tmp/knot-verify/probes/m1.sh`). It shares a cause with R2 and R3 (a filename trusted as an index), which stay out of scope.

### Decisions

Settled by the user (2026-12-10T00:55Z, approved): "fix now": a ticket file named for an id is kept by the holding-path lookup (src/knot/store.clj ~84-88) only when its frontmatter id matches, so update/add-note/close/delete on A never write to or delete B's file when two files have swapped names.

Assumed:

- The change sits in `store/holding-paths` (`src/knot/store.clj`), which `ticket-file` calls. A name-matched file is kept when its frontmatter id is the id asked for, is missing, or cannot be read because the file does not parse. A missing or unreadable id still counts as a holder, as today. Otherwise the existing every-file scan runs and `ticket-file` refuses with `:misnamed-ticket-file`. No new error kind and no new message.
- Cost: one extra parse per write, of the name-matched file only.
- One-way case (A in `alpha-kept.md`, a copy of B in the file named for A): the write on A refuses with the duplicate-id error naming both files, as at 58407d9 (rule (a) below).
- The failing-first test goes in `test/knot/store_test.clj` beside `save-refuses-unlocatable-ticket-test` and drives `update-cmd`, `add-note`, `close` and `delete-cmd` on A after a swap. It asserts the `:misnamed-ticket-file` kind and an unchanged tickets directory.
- Docs: a CHANGELOG [Unreleased] Fixed line for the clobber. The `holding-paths` docstring states the new rule. CONTEXT.md and the `ticket-file` docstring become true with no edit. The help, prime and skill surfaces do not change: no command, flag, JSON shape or error code changes.

Door sweep:

- Rule: a write to ticket id X goes only to the one file that both is named for X and holds X. Otherwise it refuses (existing rule; this ticket closes the case where a name match holds another id).
- Doors, all through `store/ticket-file`: `save!` (update, add-note, every transition, link/unlink, dep writes), `load-one` (delete --cascade referrers, --json echoes), `delete-cmd`'s own `ticket-file` call, and `edit-cmd`'s `ticket-file` call before the editor opens. All are **in**: the fix is in the shared locator. Refused-case tests: update, add-note, close and delete on a swapped pair.
- Untrusted input the fix reads: the frontmatter id of the name-matched file, which is parsed with the same `parse-file` the locator already uses for the other files.
- Cost one caller can cause: one extra parse per write.
- Trust: the frontmatter id, not the filename. Boundary: the tickets directory on disk into `knot.store`. Check location: `holding-paths`, the one locator every write goes through. Mechanism: the shared locator makes the clobber impossible for every write door, not a per-command check.

Class sweep:

- Class: every lookup that takes a ticket file's name as proof of which ticket it holds.
- Searches: `rg -n "ticket-file|holding-paths|load-one|filename-id|resolve-from-filenames" src`.
- Mechanism: the default (verify the frontmatter id of the name-matched file in `holding-paths`) is also the class-wide fix for writes, because every write locates its file there.
- Siblings:
  - `store/holding-paths` and `ticket-file` (`save!`, `load-one`, `delete-cmd`, `edit-cmd`, and the `cli.clj` `load-one` callers): **in**.
  - `store/resolve-from-filenames`: **out**. It already parses the matched file and falls back when the frontmatter id differs. Its partial-id limit is review finding R2, which the mandate leaves out.
  - `store/resolve-id` fallback that maps a parse error to its filename id: **out**. It counts candidates for reads (landed in c1a8785) and writes nothing.
  - `check.clj` `check-filename-id`: **out**. It reports the mismatch and writes nothing.
  - `slug-of-filename` in `save!`: **out**. It reads the slug only from the file `ticket-file` returns, which this fix verifies.
  - Copy of A under another id's name next to A's correct file (review R3): **out**. Documented in the CHANGELOG, the fix does not change it, and the mandate leaves it out.

Amendment found at landing, settled by the user (2026-12-10T02:00Z): "(a)". Option (a) as put to the user: "a file named for A that holds another readable id doesn't count as A's file, but it still counts toward the duplicate-id refusal when A's real file also exists, and it is returned as before when no file holds A. Close and reopen then refuse as before, edit writes in place as before, the swap still refuses, and there is no new message." It settles the open decision the first landing raised.

- The gap it settles: the settled rule, kept literally, drops a file named for the id that holds another readable id. `save!` still computes its target path from the id and moves onto it with REPLACE_EXISTING, so a write can land on that dropped file. Measured on the first landing diff, each exit 0 where 58407d9 refused with the duplicate-id error: (F1) close B, `mv` B's archived file to `archive/<A>--alpha.md`, then `knot close <A>`: B is overwritten and gone. (F2) the same in reverse through `reopen`. (F3) `knot edit <A>` whose editor changes the `id:` line writes a second file `<A>.md` where 58407d9 rewrote the file in place.
- Rejected option (b): keep `holding-paths` as first worded and add a `save!` guard with a new refusal message, deciding separately whether `edit` refuses an id change.
- How the code reads (a): when the first rule finds a holder, every file named for the id is returned with it, as at 58407d9; otherwise the every-file scan's holders are returned; when it finds none, the files named for the id are returned.

## Notes

**2026-12-10T01:36:53.817523321Z**

amendment stop on: With two ticket files whose names are swapped, update, add-note, close and delete on either id exit 1 with the misnamed-file refusal naming the file that holds it, and change no file. Cold skeptic found that the literal rule lets close/reopen overwrite a foreign file sitting at the ticket's target path (F1, F2, high, regression from 58407d9) and edit with a changed id write a second file (F3). Work set aside at /tmp/land-kno-01m9es2pywaj.patch at step 5 (fix what came back); open decision under ### Decisions.

**2026-12-10T02:13:30.654747363Z**

A file named for a ticket's id that holds another readable id no longer counts as that ticket's file (rule (a), settled 2026-12-10T02:00Z). With two files' names swapped, update, add-note, close and delete refuse with the misnamed-file error and change no file. Such a file still joins the duplicate-id refusal when the ticket's own file exists, so close and reopen onto it refuse as before, and it is returned alone when no file holds the id, so edit that changes the id line rewrites in place. Tests in test/knot/store_test.clj; CHANGELOG Fixed line.
