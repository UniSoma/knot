---
id: kno-01m9bnjrjm92
title: 'Allow an unfenced # line in --description, --design and note content'
status: open
type: feature
priority: 3
mode: hitl
created: '2026-12-08T20:30:05.396060481Z'
updated: '2026-12-08T20:30:16.249710125Z'
tags:
- cli
- triage
links:
- kno-01m9bj9ykgfs
- kno-01m9bnjrzz99
---

## Description

Only `## ` ends a section, yet `validate-no-section-headings!` also refuses an unfenced `# ` line in `--description`, `--design` and `add-note` content. Split out of kno-01m9bj9ykgfs, where the user chose to keep the H1 refusal for that slice (2026-12-08). Decide whether an unfenced H1 should be accepted, and what `show` and the section readers do with it.
