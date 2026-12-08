---
id: kno-01m9be44hmne
title: Compute LEV, CPL and CHLD once per listing
status: closed
type: task
priority: 2
mode: afk
created: '2026-12-08T18:19:46.100042760Z'
updated: '2026-12-08T18:30:43.620178912Z'
closed: '2026-12-08T18:30:43.620178912Z'
tags:
- perf
- settled
acceptance:
- title: LEV, CPL and CHLD are each computed from indexes built once per listing call, not once per row
  done: true
- title: '`ls --json`, `ready --json`, `blocked --json`, `closed --json` and `ls --status closed --json` on proj-5000 print output byte-identical to knot@32b8500'
  done: true
- title: '`ls --json` and `ready --json` on proj-5000 each run under 700 ms wall (from about 4.8 s and 3.5 s at knot@32b8500)'
  done: true
- title: '`show` still renders CHLD for a single umbrella; `bb test` and `clj-kondo --lint src test` pass'
  done: true
---

## Description

Listings get slower with the square of the corpus. `listing/attach-per-row` calls `query/leverage` and `query/coupling` once per row, and each call rebuilds a whole-corpus index (and leverage a whole-corpus reverse-deps map); `attach-children-progress` scans the corpus once per row through `query/children-progress`. On the synthetic 5000-ticket project (scratchpad perf/proj-5000) the listing step alone takes about 4.2 s for `ls` and 2.9 s for `ready`; `ls --json` runs 4.8 s wall and `ready --json` 3.5 s against the installed knot at 32b8500.

Build the indexes once per listing and read each row's value from them, the approach ADR 0018 took for LVL (`attach-from-map` over `query/levels`) and `connected-components` already follows. The performance investigation (2026-12-08) prototyped this and measured the listing step at 23 ms (186x) for `ls` and 26 ms for `ready` at 5000 tickets, rows identical.

Scope: inside the current design (full reparse, no index file, no daemon). The metrics' semantics do not change: live-induced graph, closed intermediaries non-conductive, broken refs dropped for LEV and CPL, closed rows get nil.

### Decisions

- `query/leverage` and `query/coupling` change to `[tickets terminal-statuses]` and return an `{id → count}` map over every live ticket, building the id index and the reverse-deps adjacency once, the shape `query/levels` has (ADR 0018). The per-id signatures go; `query_test` reads the map.
- `query/children-progress` changes to `[tickets terminal-statuses]` and returns `{parent-id → [terminal total]}` from one pass over the corpus; a non-umbrella has no entry.
- In `knot.listing`, `attach-per-row` gives way to an attach that builds the map once and still gives a closed row `nil` by the row's own status, so a closed row stays `-`/`null` even when a live ticket shares its id. `attach-children-progress` keeps its public signature, since `show` calls it for one ticket.
- The 700 ms bound is a measured claim, not a check the code runs: measure `ls --json` and `ready --json` on proj-5000 (5000 tickets, 714 live) through the CLI at landing and record the numbers on the ticket.
- Byte-identity is checked by diffing the repo's output against the installed knot (0.16.0, same output as knot@32b8500) on proj-5000 for the five listing invocations.

Class sweep:

- Class: a per-ticket value that a listing computes by calling a whole-corpus query once per row, so a listing costs rows × corpus.
- Search: `rg -n "query/(leverage|coupling|children-progress|blocking|children|inverses|broken-refs|closure-set|live-component)" src`, plus the per-ticket validators in `knot.check`.
- Mechanism: build each index once per listing and read rows from it (default). Class-wide alternative, for information: one shared graph value per corpus passed to every metric; not adopted.
- `listing.clj` CHLD (`query/children-progress` per row): in.
- `listing.clj` LEV (`query/leverage` per row): in.
- `listing.clj` CPL (`query/coupling` per row, which also calls `query/blocking` per id): in.
- `listing.clj` `closure-filter` (`query/closure-set`) and `component-filter` (`query/live-component`): out, each runs once per listing.
- `cli.clj` `show` (`broken-refs`, `inverses`, `attach-children-progress`, `children`): out, one ticket per command, not per row.
- `knot.check` per-ticket validators: out, they read `:all-ids` and `:status-by-id` built once in the check context.

## Notes

**2026-12-08T18:30:42.274945676Z**

Measured at landing on proj-5000 (5000 tickets, 714 live), median of 3 wall runs through bb -cp src:resources -m knot.main: ls --json 563 ms, ready --json 578 ms; installed knot 0.16.0 on the same machine: 5318 ms and 3653 ms. Output of ls/ready/blocked/closed/ls --status closed (--json and table), show, dep tree, prime --json and check --json is byte-identical to the installed knot.

**2026-12-08T18:30:43.620178912Z**

LEV, CPL and CHLD now come from maps built once per listing: query/leverage, query/coupling and query/children-progress return id-keyed maps. ls --json on proj-5000 went from 5.3 s to 0.56 s, ready --json from 3.7 s to 0.58 s, output unchanged.
