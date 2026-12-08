---
id: kno-01m9bqhg82f2
title: knot ls/show fail on one corrupt ticket file
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T21:04:21.249162112Z'
updated: '2026-12-08T21:04:21.249162112Z'
tags:
- triage
links:
- kno-01m9bgwjn1sg
---

## Description

In an initialised project where one ticket file has frontmatter that does not parse, `knot ls` and `knot show <id-of-a-good-ticket>` both fail with the YAML parse error, exit 1, though `knot check` reports the one bad file as frontmatter_parse_error. One corrupt file takes down listing and showing every unrelated ticket.

Split from kno-01m9bgwjn1sg (decision 9, user, 2026-12-08), which fixes only `knot prime`. The repro on that ticket reproduces this too.
