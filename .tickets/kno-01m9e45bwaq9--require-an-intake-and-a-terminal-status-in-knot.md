---
id: kno-01m9e45bwaq9
title: Require an intake and a terminal status in .knot.edn so create, close and reopen never fall back to a hard-coded status
status: open
type: feature
priority: 3
mode: hitl
created: '2026-12-09T19:23:23.913865135Z'
updated: '2026-12-09T19:23:23.913865135Z'
links:
- kno-01m9b132em60
---

## Description

The landing of kno-01m9b132em60 (knot@ebe9172) found two config shapes that pass `config/validate!` today but leave `create`, `close` or `reopen` falling back to a hard-coded status.

- With `{:statuses ["in_progress" "closed"]}`, `create` writes `open`, which `knot check` then reports as `invalid_status`. `reopen` is now refused, so a closed ticket can't return to its creation status.
- A listed fallback in the wrong role still goes through. With `:terminal-statuses #{}`, `close` writes `closed`, which is not terminal. With `{:statuses ["in_progress" "open"] :terminal-statuses #{"open"}}`, `reopen` archives the ticket and `create` writes straight into the archive.

Require `.knot.edn` to define an intake status and a terminal status, so these commands always find a configured target and the `open` / `closed` fallbacks go away.
