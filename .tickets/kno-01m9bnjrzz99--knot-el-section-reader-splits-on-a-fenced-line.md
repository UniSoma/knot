---
id: kno-01m9bnjrzz99
title: 'knot.el section reader splits on a fenced ## line'
status: open
type: bug
priority: 3
mode: hitl
created: '2026-12-08T20:30:05.823093012Z'
updated: '2026-12-08T20:41:43.242325188Z'
tags:
- emacs
links:
- kno-01m9bj9ykgfs
- kno-01m9bnjrjm92
---


## Description

The section reader in `emacs/knot.el` (around lines 2799-2808) ends a section at the next `## ` line with no fence tracking, so a `## ` line inside a fenced code block splits the section. kno-01m9bj9ykgfs makes the CLI readers fence-aware (CommonMark fences: ``` or ~~~, three or more, closed by the same character at the same or greater length); the user chose to leave knot.el out of that slice and file it here (2026-12-08). Apply the same fence rule in knot.el.

## Notes

**2026-12-08T20:41:36.301193702Z**

emacs/knot.el:3703 belongs here too: it finds the description with a `^## Description` search with no fence tracking, so a fenced `## Description` line earlier in the body would catch it first (found by the second refine of kno-01m9bj9ykgfs, 2026-12-08).
