---
id: kno-01m9axdf2et0
title: Defer tickets that are sound but not for now
status: open
type: feature
priority: 2
mode: hitl
created: '2026-12-08T13:27:45.998745021Z'
updated: '2026-12-08T13:27:45.998745021Z'
tags:
- deferral
acceptance:
- title: 'A `:deferred-status` config key (default "deferred") is validated: it must be listed in `:statuses` and can''t be terminal, the active status or the intake status; `knot info` reports it'
  done: false
- title: '`knot defer <id>...` and `knot undefer <id>...` move tickets into and out of the deferred status; undefer returns them to the intake status; `defer` takes an optional `--summary` that is recorded as a note'
  done: false
- title: Moving an umbrella into the deferred status cascades down `:parent` to every live descendant, whichever command makes the move (`defer`, `status`, `update --status`); moving it out cascades back; `:deps` and `:links` are never followed
  done: false
- title: The cascade is refused, and nothing is written, when any descendant is in the active status
  done: false
- title: A deferred ticket can be closed directly (the gates treat it as intake → terminal) or started directly; neither cascades
  done: false
- title: '`list`, `ready` and `blocked` leave deferred tickets out unless `--status` names the deferred status'
  done: false
- title: A deferred ticket still blocks its dependents, holds its umbrella open under the open-children gate, and counts in LEV, LVL, CPL and CC; Ready stays structural
  done: false
- title: '`knot prime` leaves deferred tickets out of Ready and reports a `deferred: N` count in the header'
  done: false
- title: '`knot check` warns about a non-deferred live child under a deferred umbrella, and about a non-deferred ticket whose `:deps` include a deferred one'
  done: false
- title: The default `:statuses` for new projects includes the deferred status; this repo's `.knot.edn` adds it
  done: false
- title: Help text and `:notes`, help topics (lifecycle, graph), the skill source plus `knot skill install`, and the JSON schema all change in the same commit
  done: false
---

## Description

Projects collect tickets that are sound but months away. Add a deferred status: live, still part of the deps graph, and left out of the default views.

The design is settled in docs/adr/0023-deferred-is-a-live-non-actionable-status.md. The vocabulary is in CONTEXT.md under **Deferred**, **Ready** and **Blocked**.
