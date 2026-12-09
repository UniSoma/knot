---
id: kno-01m9b132em60
title: Refuse status writes whose target is not in :statuses
status: closed
type: feature
priority: 3
mode: afk
created: '2026-12-08T14:31:59.700633729Z'
updated: '2026-12-09T19:23:23.913865135Z'
closed: '2026-12-09T18:58:15.606989715Z'
tags:
- deferral
- settled
acceptance:
- title: '`status` and `update --status` refuse a target that is not listed in `:statuses` with an `invalid_argument` error naming the allowed statuses, and nothing is written'
  done: true
- title: With deferral off, `status <id> deferred` and `update --status deferred` are refused; the regression test in test/knot/defer_test.clj asserts the refusal instead of the write
  done: true
- title: A ticket already in an unlisted status can still be moved to a listed one, and `knot check` keeps reporting `invalid_status` for hand edits
  done: true
- title: The help `:notes` of `status` and `update`, the `invalid_argument` row in the skill's json.md, and the installed skill copy change in the same commit
  done: true
- title: '`close` and `reopen` are refused the same way when their fallback target (`closed` / `open`) is not in `:statuses`, and nothing is written'
  done: true
links:
- kno-01m9e45bwaq9
---

## Description

`knot status <id> <s>` and `knot update --status <s>` write any status string. Only `knot check` notices afterwards, as `invalid_status`. The landing of kno-01m9axdf2et0 (e1bcea5) found this: its door sweep assumed `status <id> deferred` with deferral off was refused as an invalid status, but the write goes through, and test/knot/defer_test.clj asserts that it does.

Refuse the write at the transition instead, so a typo or a status from another project's config can't land in a ticket file. A status write whose target is not in the project's `:statuses` exits 1 with `invalid_argument` (under `--json`, the error envelope), names the allowed statuses, and writes nothing. Transitions between listed statuses stay any-to-any. A ticket that already holds an unlisted status, from a hand edit or an older knot, can still move to a listed one; `knot check` keeps reporting such a ticket as `invalid_status`.

`close` and `reopen` go through the same transition. Their target comes from config, but when no listed status fits they fall back to `closed` and `open`; that fallback, when unlisted, is refused the same way.

### Decisions

Settled by refine --auto (2026-12-09); no yours-tier decision was open.

- The check lives in `knot.cli`: one private helper called by `status-cmd` and `update-cmd` (only when `:status` is given), beside the existing `--summary`-on-a-non-terminal-target check, before the ticket is resolved. So a bad target is refused before not-found is reported, as the `--summary` check already is.
- It reads the merged config's `:statuses` (validated by `config/validate!`) and compares the target by string equality. Nothing else is trusted.
- The refusal is an `ex-info` carrying `{:invalid-argument :unknown-status :status <s> :statuses [...]}`, so the `status` and `update` handlers route it to the `invalid_argument` envelope through their existing fallthrough. No new error code. The message names the target and the allowed statuses in `:statuses` order.
- Only the target is checked, never the source status, so a ticket in an unlisted status can leave it.
- The tests that wrote an unlisted status through `status-cmd` as setup (the deferral-off views test in defer_test.clj) write it into the ticket file directly instead. cli_test.clj's "status-cmd allows arbitrary status names (any-to-any in v0)" becomes a refused-case test; the original spec (issues/0003) said "any configured status".
- CHANGELOG gets a `### Changed` entry under Unreleased.

Door sweep:

- Rule: a ticket's status is written only when the target is listed in `:statuses`.
- Doors: `status`; `update --status`; `start`, `close`, `reopen` (they call `status-cmd`); `defer` and `undefer` (`plan-status` directly); `create` (writes the intake status); `edit` and a hand edit of the file; the Emacs client, which shells out to these commands.
- What the fix reads from untrusted input: the target string from argv.
- Cost one caller can impose: one set lookup per call.
- 1. Trusted: the merged, validated config's `:statuses`.
- 2. Boundary: CLI argv into the ticket file's frontmatter.
- 3. Check lives: `status-cmd` and `update-cmd`, as above.
- 4. A check, not a mechanism. Refusing an unlisted status in `store/save!` would make the bug impossible, but it would also refuse every other update to a ticket that already holds an unlisted status, which this ticket keeps working.

Class sweep:

- Class: every command path that writes a ticket's `:status` frontmatter field, and the value it writes.
- Searches: `rg -n ":status" src/knot/cli.clj`, `clj-surgeon :ls` of cli.clj for callers of `status-cmd` and `plan-status`, `rg -n "first-intake-status|first-terminal-status" src`.
- Mechanism: the check above at `status-cmd` and `update-cmd`. The class-wide one is the `store/save!` refusal in field 4, not adopted.
- `status`: in.
- `update --status`: in.
- `close` fallback `closed` (reached when `:terminal-statuses` is `#{}`, which config allows): in, through `status-cmd`.
- `reopen` fallback `open` (reached when no status is neither active, deferred nor terminal): in, through `status-cmd`.
- `start`: out. Its target is `:active-status`, which `config/validate!` requires to be in `:statuses`.
- `defer`: out. Its target is `:deferred-status`, which config validation requires to be listed.
- `undefer`: out. With deferral on, config validation ensures a listed intake status exists before the deferred status.
- `create` fallback `open` (same config as reopen's fallback): to file. Refusing it at create would make create always fail in that project; the fix is a config rule that requires an intake and a terminal status, which also removes the close and reopen fallbacks.
- `edit` and hand edits: out. They are hand edits by design; `knot check` reports them (acceptance criterion 3).

## Notes

**2026-12-09T18:58:15.606989715Z**

status and update --status refuse a target not in :statuses with invalid_argument and write nothing; close and reopen refuse an unlisted fallback the same way. Help notes, json.md and CHANGELOG updated.
