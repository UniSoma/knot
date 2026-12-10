---
id: kno-01m9evvaenvf
title: Name the stored-fence remedy in the transition refusal, fix two config docstrings, mark the deferred-status upgrade BREAKING
status: closed
type: task
priority: 2
mode: afk
created: '2026-12-10T02:17:20.597125013Z'
updated: '2026-12-10T02:23:51.977797488Z'
closed: '2026-12-10T02:23:51.977797488Z'
tags:
- review
- pre-release
- settled
acceptance:
- title: close --summary, status --summary and defer --summary over a stored open fence refuse with a message naming `knot update --body` or `knot edit`; a test asserting it fails before the fix
  done: true
- title: Every other open-fence refusal message is unchanged (existing fence tests pass)
  done: true
- title: The active-status-issue and deferred-status-issue docstrings no longer claim knot.check surfaces the issue from the CLI
  done: true
- title: CHANGELOG [Unreleased] marks as BREAKING that a project listing its own "deferred" status (terminal, first, or mid-list) changes behaviour on upgrade, and says to set :deferred-status nil or list the intake status first
  done: true
- title: bb gate exits 0
  done: true
---

## Description

Three findings from the pre-release review (wip/reviews/pre-release-2026-12-10/verify.md) that need words, not behaviour changes.

R10: `close --summary` (and `status`/`defer` with `--summary`) on a ticket whose stored body already ends inside an open code fence refuses with "the ticket body opens a code fence at ... that it does not close: a section must close its own fences. Add the closing fence." A stored fence cannot be closed by the command that refused, so the message should name the remedy that `knot help close`/`defer` and the CHANGELOG already give: close a stored fence with `knot update --body` or `knot edit`. The refusal itself, and what it writes (nothing), stay as they are.

R5: the docstrings of `config/active-status-issue` and `config/deferred-status-issue` say `knot.check` surfaces the issue. From the CLI it never does: config load runs `validate!` first, which throws, and `knot check` reports `config_invalid`. The docstrings should say so: used by `validate!`, which throws; `knot.check` reports it only when called with an unvalidated config.

M4 (= R6): a project whose `.knot.edn` already lists its own "deferred" status changes behaviour on upgrade, and the CHANGELOG does not mark it BREAKING. Terminal "deferred", or "deferred" as the first status that is neither active nor terminal (the intake status), makes every command exit 1. "deferred" further down the list silently turns deferral on, so its tickets drop out of `list`, `ready`, `blocked` and prime's Ready. The [Unreleased] CHANGELOG gets a BREAKING entry naming the three cases and what to set: `:deferred-status nil`, or list the intake status before "deferred". The code stays as it is.

### Decisions

Settled by the user (2026-12-10T00:55Z):

- M4: "agree" — add a BREAKING entry to the CHANGELOG and leave the code alone.
- R5 and R10: "agree with the recommendations" — R5: reword the docstrings verify names (`deferred-status-issue`, and `active-status-issue` whose claim it copies). R10: the `close --summary` refusal over a stored open fence names the remedy, "close a stored fence with `knot update --body` or `knot edit`", at the `validate-closed-fences!` call in `plan-status` (src/knot/cli.clj).

Assumed:

- R10: `validate-closed-fences!` takes an optional remedy sentence that replaces "Add the closing fence."; only the `plan-status` call passes it, so `close`, `status` and `defer` (both route through `plan-status`) name the remedy, and every other caller's message is unchanged.
- R10: the failing-first test extends `stored-open-fence-guard-test` in test/knot/cli_test.clj to assert the remedy on `close --summary`, `status --summary` and `defer --summary`.
- R5: the `knot.check` wrappers' own docstrings (`active-status-issues`, `deferred-status-issues`) say only what they do when called, which stays true; they are not reworded. The dead check paths stay (the decision rewords, it does not delete).
- M4: the existing Added entry "`:deferred-status nil` turns deferral off" moves under Changed as the BREAKING entry, as verify recommends, so the escape and the break are stated once.
- No help topic, prime text or skill guide changes: `knot help close`/`defer` already name the remedy, and no surface quotes the refusal text or the docstrings.

Class sweep:

- R10 class: every refusal of a write whose stored ticket body already ends inside an open fence. Search `rg -n 'validate-closed-fences! "the ticket body"' src`: cli.clj `plan-status` (`status-cmd` and its sugar `close`, `start`, `reopen`, and `defer`) — in; `add-note-cmd` and `update-cmd` (`--description`, `--design`, `--status --summary`) — out: the quoted decision names only the `plan-status` call, and their help notes already name `--body` as the remedy; filing a follow-up is reported to the user instead.
- R5 class: docstrings that claim `knot.check` surfaces a config issue. Search `rg -n 'knot\.check' src/knot/config.clj`: lines for `active-status-issue` and `deferred-status-issue` — both in. No other hit.
- M4: a CHANGELOG change; no siblings.

## Notes

**2026-12-10T02:23:51.977797488Z**

Closing --summary over a stored open fence (close, status, defer, all through plan-status) now ends "Close a stored fence with `knot update --body` or `knot edit`." (validate-closed-fences! takes an optional remedy sentence; other callers unchanged). Reworded the active-status-issue and deferred-status-issue docstrings: validate! throws, so knot check reports config_invalid, and knot.check reports the issue only for an unvalidated config. CHANGELOG [Unreleased]: a BREAKING entry under Changed for projects that already list their own "deferred" status (terminal or intake: config fails to load; later in the list: deferral turns on silently), saying to set :deferred-status nil or list the intake status first; the Added :deferred-status nil entry folded into it. New test in stored-open-fence-guard-test, red before the fix.
