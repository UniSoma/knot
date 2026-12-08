---
id: kno-01m9axdfbpqq
title: Defer and undefer from knot.el
status: closed
type: feature
priority: 3
mode: hitl
created: '2026-12-08T13:27:46.263149162Z'
updated: '2026-12-08T15:48:28.476169702Z'
closed: '2026-12-08T15:48:28.476169702Z'
tags:
- deferral
- emacs
acceptance:
- title: knot.el can defer and undefer the ticket at point
  done: true
- title: knot.el list buffers hide deferred tickets by default and can toggle them on
  done: true
deps:
- kno-01m9axdf2et0
---

## Description

knot.el support for the deferred status from ADR 0023: one key to defer and undefer from the list and show buffers, and deferred tickets hidden by default with a toggle to show them. A deferred count in knot.el is out of scope: knot.el has no prime surface and `info --json` carries no deferred count.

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

**2026-12-08T15:36:15.822481312Z**

Design settled (grilling session):

- **Defer/undefer key.** One command on `z` in the list and show buffers: defers the ticket at point, or undefers it when it is already in the deferred status (status read from the row or the show data). Under knot-evil-mode, `z` joins the strip list and binds to the same command.
- **Marks.** With marks in the list buffer, one `knot defer`/`undefer` call over every marked id. A marked set mixing deferred and non-deferred tickets is refused with a message instead of guessing the direction.
- **Summary.** Defer prompts `defer summary (empty for none): ` and passes `--summary` only when non-empty. Undefer prompts nothing.
- **Refresh.** `knot--after-mutation` after the call, so cascaded descendants show up; rows are never patched from the JSON.
- **Refusals.** Active descendant, required-docs gate and bad id surface as the usual `user-error` in the minibuffer, as start and close do. No popup.
- **Toggle.** `f` → `d` "show deferred" in the filter transient, no top-level key. Buffer-local, off in every new list buffer, kept across `l`/`r`/`b` and `g`. With no status filter it passes every non-terminal status; with a status filter it appends the deferred status (`--status open --status deferred`). The header line shows a `+deferred` chip. The closed view ignores it, the way it prunes `component`, and it comes back on return to a live view. `F` clears it along with the other filters.
- **Face.** New `knot-status-deferred` face inheriting `shadow`, picked by `knot-format-status` when the status equals `deferred_status`.
- **Deferral off.** When `allowed_values.deferred_status` is null or absent (an older CLI), `z` and the toggle stay bound but signal `user-error "knot: deferral is off in this project"` without calling the CLI; the `f d` entry is hidden with `:if`. `knot-minimum-cli-version` stays at 0.16.0.
- **Out of scope.** The deferred count (dropped from the description); the deps tree keeps ○ for deferred tickets, since a deferred ticket still blocks.

**2026-12-08T15:48:28.476169702Z**

knot.el defers and undefers with z in the list and show buffers (marks send one call; a mixed marked set is refused), and f d shows deferred tickets in the list buffer with a +deferred header chip and the knot-status-deferred face. Both refuse with a user-error when deferral is off; f d is hidden then.
