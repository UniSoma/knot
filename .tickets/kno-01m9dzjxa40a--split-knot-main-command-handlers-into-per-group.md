---
id: kno-01m9dzjxa40a
title: Split knot.main command handlers into per-group namespaces
status: open
type: task
priority: 2
mode: hitl
created: '2026-12-09T18:03:24.867825764Z'
updated: '2026-12-09T18:03:24.867825764Z'
acceptance:
- title: src/knot/main.clj and each new namespace are under 1000 lines
  done: false
- title: Handlers live in per-group namespaces; knot.main keeps dispatch only
  done: false
- title: bb gate passes with no behaviour change
  done: false
---

## Description

src/knot/main.clj is 1798 lines against the 1000-line file limit, flagged by the depth review on knot@1a4f0d9. Split its command handlers into per-group namespaces so agents read and edit smaller files.

Groups visible in the current outline (`clj-surgeon :op :ls :file src/knot/main.clj`):

- argv parsing and flag extraction (spec, extract-body-flags, extract-value-flags, delta normalizers), lines 17-299
- error and envelope emitters (emit-*-envelope!, emit-json-failure!, emit-gate-failure!), lines 301-411
- filter and id resolution for list-shaped commands (filter-opts-from-cli, resolve-*-filter!), lines 474-598
- ticket lifecycle handlers (create, show, init, transition, deferral, delete, update, migrate-ac)
- graph handlers (edge, dep, dep-tree, link, unlink)
- editor plumbing and note/edit handlers (spawn-editor!, editor-fn-for-*, add-note, edit), lines 949-1092 and 1254-1265
- project handlers (check, info, schema, prime)
- help and skill handlers, document handlers, and the top-level dispatch

The grouping above is a starting point, not a decision: settle the namespace boundaries (and whether the shared parsing/emitter helpers get their own namespace) before moving code. Use clj-surgeon's extract ops so callers and quoted vars are proven. No behaviour change; `bb gate` passes unchanged.

src/knot/cli.clj (2631 lines) is also over the limit; it is out of scope here.

Source: record-only entry 33 (2026-12-09).
