---
id: kno-01m9axdfbpqq
title: Defer and undefer from knot.el
status: open
type: feature
priority: 3
mode: hitl
created: '2026-12-08T13:27:46.263149162Z'
updated: '2026-12-08T13:27:46.263149162Z'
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
