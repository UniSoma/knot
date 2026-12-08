---
id: kno-01m9axdf2et0
title: Defer tickets that are sound but not for now
status: closed
type: feature
priority: 2
mode: afk
created: '2026-12-08T13:27:45.998745021Z'
updated: '2026-12-08T14:27:47.916494299Z'
closed: '2026-12-08T14:27:47.916494299Z'
tags:
- deferral
- settled
acceptance:
- title: '`knot defer <id>...` and `knot undefer <id>...` move tickets into and out of the deferred status; undefer returns them to the intake status; `defer` takes an optional `--summary` that is recorded as a note'
  done: true
- title: Moving an umbrella into the deferred status cascades down `:parent` to every live descendant, whichever command makes the move (`defer`, `status`, `update --status`); moving it out cascades back; `:deps` and `:links` are never followed
  done: true
- title: The cascade is refused, and nothing is written, when any descendant is in the active status
  done: true
- title: A deferred ticket can be closed directly (the gates treat it as intake → terminal) or started directly; neither cascades
  done: true
- title: '`list`, `ready` and `blocked` leave deferred tickets out unless `--status` names the deferred status'
  done: true
- title: A deferred ticket still blocks its dependents, holds its umbrella open under the open-children gate, and counts in LEV, LVL, CPL and CC; Ready stays structural
  done: true
- title: '`knot prime` leaves deferred tickets out of Ready and reports a `deferred: N` count in the header'
  done: true
- title: '`knot check` warns about a non-deferred live child under a deferred umbrella, and about a non-deferred ticket whose `:deps` include a deferred one'
  done: true
- title: The default `:statuses` for new projects includes the deferred status; this repo's `.knot.edn` adds it
  done: true
- title: Help text and `:notes`, help topics (lifecycle, graph), the skill source plus `knot skill install`, and the JSON schema all change in the same commit
  done: true
- title: A `:deferred-status` config key names the deferred status. Set explicitly, it must be listed in `:statuses`; unset, it is "deferred" when `:statuses` lists "deferred", and deferral is off otherwise. When on, it can't be terminal, the active status or the intake status. `knot info` reports the deferred status, or that deferral is off
  done: true
- title: With deferral off, the config loads, `defer` and `undefer` refuse with an error that says how to turn deferral on, and `list`, `ready`, `blocked` and `knot prime` behave as before
  done: true
- title: '`undefer` on a ticket that isn''t deferred is refused with an invalid_argument error, and nothing is written'
  done: true
---

## Description

Projects collect tickets that are sound but months away. Add a deferred status: a deferred ticket stays live and stays in the deps graph, but the default views leave it out.

A project turns deferral on by listing the deferred status in `:statuses`. `knot defer` moves tickets into it and `knot undefer` moves them back to the intake status. Deferring an umbrella defers its whole live subtree down `:parent`, and undeferring brings the subtree back. `list`, `ready`, `blocked` and `knot prime`'s Ready section hide deferred tickets unless `--status` asks for them, and prime counts them so they never vanish. A deferred ticket still blocks its dependents, holds its umbrella open, and counts in the graph metrics. A project whose `:statuses` doesn't list the deferred status, as every project made by an older `knot init` does, keeps working as today: deferral is off, and `defer`/`undefer` say how to turn it on.

The design is in docs/adr/0023-deferred-is-a-live-non-actionable-status.md, amended 2026-12-08 for projects without the status. The vocabulary is in CONTEXT.md under **Deferred**, **Ready** and **Blocked**.

### Decisions

Settled by the user (2026-12-08T14:04Z), option B, "off when absent". The user approved this text, now in ADR 0023:

> Amended 2026-12-08: when `:deferred-status` is not set and `:statuses` doesn't list `"deferred"`, deferral is off. The config loads, `defer` and `undefer` refuse with an error that says how to turn it on, the views don't change, and `knot info` reports deferral as off. A `:deferred-status` the user sets explicitly must appear in `:statuses`.

Assumed (follow ADR 0023 and the code's conventions):

- When deferral is on, whether by an explicit `:deferred-status` or by `"deferred"` in `:statuses`, ADR 0023's validation applies to the effective deferred status: listed in `:statuses`, not terminal, not the active status, not the intake status. The amendment carves out only the absent case, so a project that lists `"deferred"` as a terminal status fails to load with that validation message.
- Validation lives in `knot.config` beside `active-status-issue`, as a pure `deferred-status-issue` that `validate!` throws on and `knot check` surfaces, matching the active-status pattern. Deferral off is a nil effective deferred status in the merged config, so every consumer asks one key.
- `knot info` JSON reports `allowed_values.deferred_status`: the status, or `null` when deferral is off; text output says "off". This follows the existing nil-for-unset fields (`skill_dir`, `default_assignee`).
- The refusal when deferral is off is an `invalid_argument` error whose message names the fix: add `"deferred"` to `:statuses` in .knot.edn (or set `:deferred-status` to a listed status).
- `first-intake-status` skips the deferred status, so `create`, `reopen` and `undefer` never land a ticket in it. The new default `:statuses` is `["open" "in_progress" "deferred" "closed"]`; `knot init` writes it.
- An in-progress ticket can itself be deferred; the cascade is still refused when any descendant is in the active status.
- Only a move between the deferred status and the intake status cascades. `start` or `close` from deferred never cascades; `reopen` of a deferred ticket is a deferred → intake move and cascades like `undefer`.
- `undefer` on a ticket that isn't deferred is an `invalid_argument` error. `defer` on an already deferred ticket is a no-op success, like the existing same-status transitions.
- Every refusal (deferral off, a descendant in progress, a gate) is checked for every id and every descendant before any file is written; a refused call writes nothing.
- The cascade lives with the transition in the shared status path that `status-cmd` and `update-cmd` both reach, so `defer`, `status`, `update --status`, `reopen` and `undefer` all get it from one place.
- Prime JSON adds `deferred_count` beside `live_count` and `archive_count` in the project header; text prime shows `deferred: N`. With deferral off the count is omitted.
- Status colouring follows the existing role rule: the deferred status is neither active nor terminal, so it renders like the intake status.

Door sweep:

- Rule: a ticket enters or leaves the deferred status only when deferral is on, and an umbrella's move into or out of it carries its live descendants unless one of them is in progress.
- Doors: `knot defer`, `knot undefer`, `knot status <id> <deferred>`, `knot update --status`, `knot reopen` (deferred → intake), `knot start`/`close` from deferred (no cascade, existing gates), and hand edits or `knot edit`, which `knot check`'s two warnings cover. `create --parent` under a deferred umbrella, `update --parent` and `dep` onto a deferred ticket are allowed; the same check warnings cover them, as the ADR says.
- Refused-case tests, one per door in the slice: `defer` and `undefer` with deferral off (error, nothing written); a cascade over an in-progress descendant through `defer`, `status` and `update --status` (error, no file changed); `undefer` on a non-deferred ticket (invalid_argument); `status <id> deferred` with deferral off is already refused as an invalid status (regression test).
- Untrusted input: ticket ids and status names from argv, and `.knot.edn`. What one caller can make the fix cost: one read of the live subtree per call, bounded by the live ticket count, the same as the open-children gate.
- Trust: the config as loaded and validated. Boundary: argv and .knot.edn into the status transition. The check lives in the shared transition path, before the write. Mechanism: one transition path for every status write keeps the cascade from being skipped; hand edits stay a `check` warning, as the ADR chooses.

Class sweep:

- Class: every view that hides tickets by status by default, and every path that writes a ticket's status.
- Searches: `rg -n "terminal-statuses" src/knot/query.clj src/knot/cli.clj` (view filters), `rg -n "status-cmd|:status target" src/knot/cli.clj` (status writes).
- Mechanism: the default view filter gains the deferred status; the class-wide alternative, a single "visible by default" predicate in `knot.query`, is what the default filter already is, so the change goes there.
- Siblings: `list`, `ready`, `blocked`, prime Ready: **in**. `--closure` and `--component` on those views: **in**, through the same filter. prime In Progress and `closed`: **out**, they select by active or terminal status, which the deferred status never is. `dep tree` and `show`: **out**, they render one subtree or ticket, not a default view. `start`, `close`, `reopen`, `status`, `update --status`: **in**, all reach the shared transition path. knot.el: **fold into kno-01m9axdfbpqq**, which already covers it.

## Notes

**2026-12-08T14:25:44.009515130Z**

Proposed amendment (land): the door sweep says "`status <id> deferred` with deferral off is already refused as an invalid status (regression test)". It isn't: `status` and `update --status` write any status string, and only `knot check` flags it (invalid_status). Code kept to the criteria: with deferral off, "deferred" is an unknown status, nothing cascades and the views behave as before; the regression test asserts that. Options: narrow the sweep line to what the code does, or file a ticket to refuse status writes whose target is not in :statuses.

**2026-12-08T14:25:44.316317234Z**

Proposed amendment (land): "Status colouring follows the existing role rule ... so it renders like the intake status." Under the existing rule the deferred status is neither the first non-active non-terminal status nor active nor terminal, so it renders as :other (uncoloured), not like intake. Code kept to the existing rule (no change).

**2026-12-08T14:25:44.646455751Z**

Proposed amendment (land): the Decision "Only a move between the deferred status and the intake status cascades" was read for moves out of deferred. AC2 ("Moving an umbrella into the deferred status cascades") governs moves in, so every move into the deferred status cascades, from in_progress or a custom stage too. Moves out cascade only to the intake status.

**2026-12-08T14:25:44.942518805Z**

Proposed amendment (land): no Decision covers terminal -> deferred. `knot defer <closed-id>` behaves like `status <id> deferred`: the file leaves the archive and the cascade reaches its live descendants. Options: keep it (status already allows any transition) or refuse a terminal source in defer.

**2026-12-08T14:27:47.916494299Z**

Shipped knot defer/undefer and the deferred status: a :deferred-status config key (deferral off when :statuses lacks it), the write-time cascade down :parent through defer, status, update --status and reopen, hidden-by-default views with a prime deferred count, two knot check warnings, knot info reporting, and the help, skill and schema surfaces.
