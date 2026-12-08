---
id: kno-01m9b132p63h
title: Extract the status transition pipeline from knot.cli into knot.transition
status: open
type: task
priority: 3
mode: hitl
created: '2026-12-08T14:31:59.942293913Z'
updated: '2026-12-08T18:19:46.751863510Z'
acceptance:
- title: A `knot.transition` namespace owns the gates, the deferral cascade planning and saving, and the transition plan; knot.cli keeps only argument handling and output
  done: false
- title: '`status`, `start`, `close`, `reopen`, `defer`, `undefer` and `update --status` all reach the transition through the same `knot.transition` entry point; `update-cmd` no longer repeats the gate sequence'
  done: false
- title: 'No behaviour change: `bb test` passes with only namespace references in the tests changed, and `clj-kondo --lint src test` is clean'
  done: false
---

## Description

src/knot/cli.clj is about 2590 lines, and e1bcea5 (kno-01m9axdf2et0) grew it by adding the deferral cascade beside the transition gates. The transition pipeline (the acceptance, open-children and required-docs gates, the deferral cascade, the summary note and the write) lives in `plan-status`/`apply-status!`, and `update-cmd` repeats the same gate sequence inline instead of calling it. A change to the transition has to be made twice, and the copy that gets missed becomes an ungated door.

Move the pipeline into a `knot.transition` namespace that every status write goes through.

## Notes

**2026-12-08T18:19:46.751863510Z**

Performance investigation 2026-12-08 (fix 4): `show`, `dep` and `link` parse the whole corpus two or three times per command, and `plan-status` always forces its delayed corpus load. At 5000 tickets each extra parse costs about 430 ms (about 130 ms once the parallel parse lands). Loading the corpus once per command belongs with this extraction: the transition entry point is where the corpus would be loaded once and passed down. Do it as part of this ticket, not as a separate change.
