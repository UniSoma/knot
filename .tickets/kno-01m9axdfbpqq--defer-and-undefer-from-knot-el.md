---
id: kno-01m9axdfbpqq
title: Defer and undefer from knot.el
status: open
type: feature
priority: 3
mode: hitl
created: '2026-12-08T13:27:46.263149162Z'
updated: '2026-12-08T14:32:37.499472463Z'
tags:
- deferral
- emacs
acceptance:
- title: knot.el can defer and undefer the ticket at point
  done: false
- title: knot.el list buffers hide deferred tickets by default and can toggle them on
  done: false
deps:
- kno-01m9axdf2et0
---

## Description

knot.el support for the deferred status from ADR 0023: a key to defer and undefer from the list and show buffers, deferred tickets hidden by default with a way to show them, and the prime deferred count where knot.el shows project state.

## Notes

**2026-12-08T14:32:37.499472463Z**

Deferral as landed in e1bcea5 (kno-01m9axdf2et0, ADR 0023), what knot.el has to drive and parse:

- Commands: `knot defer <id>... [--summary <text>] [--json]` and `knot undefer <id>... [--json]`. Both take several ids. `--summary` (defer only) is recorded as a note on each named ticket. Undefer returns a ticket to the intake status (the first status that is neither active, deferred nor terminal). `status <id> deferred`, `update --status deferred` and `reopen` of a deferred ticket make the same moves.
- Cascade: moving an umbrella into the deferred status carries every live descendant down `:parent`; moving it back to intake carries every deferred descendant back. The move is refused, and nothing is written, while any descendant is in the active status. Every id is checked before the first write.
- Deferral off: a project whose `:statuses` doesn't list "deferred" (and sets no `:deferred-status`) has no deferred status. Read it from `knot info --json`: `data.allowed_values.deferred_status` is the status name, or `null` when off (text `info` prints "Deferred status: off"). knot.el should hide or disable its defer keys and toggle when it is null.
- Error codes, all as `{"schema_version":1,"ok":false,"error":{"code","message"}}` with no extra fields:
  - `invalid_argument`: deferral off ("deferral is off in this project, so defer has nothing to do: add \"deferred\" to :statuses ..."); undefer of a ticket that isn't deferred ("<id> is open, not deferred; only a deferred ticket can be undeferred"); a descendant in the active status ("can't move <id> into deferred while a descendant is in in_progress: <ids>", the ids only in the message).
  - `not_found`, `ambiguous_id` (with `candidates`) for a bad id; `missing_required_docs` (`missing_doc_types`, `target`) when `:required-docs` gates the deferred or intake status.
- JSON shapes: `defer --json` and `undefer --json` return `data` as a ticket array, one body-less entry per named ticket, `status` set to the deferred or intake status. Cascaded descendants are written but not listed, so refresh the buffer instead of patching rows. No `meta`.
- Views: `list`, `ready` and `blocked` leave deferred tickets out unless `--status deferred` (the deferred status) is passed; the toggle should add it. `knot prime --json` reports `data.project.deferred_count`, absent when deferral is off. `knot check` adds two warnings, `child_of_deferred` and `depends_on_deferred`.
