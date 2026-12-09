---
id: kno-01m9e6744tez
title: knot prime reports 'no project' when .knot.edn fails to load
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-09T19:59:18.681683558Z'
updated: '2026-12-09T19:59:18.681683558Z'
links:
- kno-01m9e45bwaq9
---

## Description

`knot prime` tells the agent to run `knot init` when the project's `.knot.edn` fails to load.

Repro (lead, 2026-12-09T19:59Z, knot@03d50fc): in a fresh project after `knot init`, write `{:terminal-statuses #{}}` to `.knot.edn`. `knot prime </dev/null` prints "No Knot project was discovered from the current directory. Run `knot init` ..." and exits 0. `knot list` in the same project exits 1 with the config error.

Expected: prime says the config failed to load and names the error, not "run knot init".

Any invalid config did this before knot@03d50fc; that commit makes more existing configs fail to load. The landing agent pointed at `prime-handler` in src/knot/main.clj, whose catch-all degrades every exception to the no-project primer.

Prime's output is always loaded into agent sessions, so an agent in an existing project would be told to run `knot init`.
