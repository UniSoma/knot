---
id: kno-01m9bp7v37bq
title: 'add-note''s editor drops # lines inside a fenced code block'
status: open
type: bug
priority: 3
mode: hitl
created: '2026-12-08T20:41:36.102961059Z'
updated: '2026-12-08T20:41:36.102961059Z'
tags:
- cli
links:
- kno-01m9bj9ykgfs
---

## Description

`knot add-note <id>` with no text opens `$EDITOR`, and `strip-editor-comments` in `src/knot/main.clj` drops every line that starts with `#` from what the editor saved, fenced or not. A shell comment inside a fenced code block in a note composed in the editor disappears without a warning; the same note passed as an argument or on stdin keeps it.

Found while refining kno-01m9bj9ykgfs, which makes the CLI's section readers and write guard fence-aware but leaves this editor path alone.
