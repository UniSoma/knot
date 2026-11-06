---
id: kno-01m6sf2mv245
title: Add, edit, retitle and delete documents from Emacs
status: open
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.376939866Z'
updated: '2026-11-06T22:18:42.376939866Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
acceptance:
- title: + on the Documents section prompts title, then type with completion preselecting default_doc_type, then opens a capture buffer
  done: false
- title: Committing the add capture runs document add with --title and --type and the body on stdin; an empty body creates an empty document
  done: false
- title: Discarding the add capture runs no CLI write
  done: false
- title: The show buffer's add transient offers adding a document
  done: false
- title: e in the document buffer commits document replace with the original title and type and the edited body on stdin
  done: false
- title: ', in the document buffer retitles or retypes, re-fetching the body and sending it unchanged'
  done: false
- title: '- on a document line and K in the document buffer run document delete after a y/n naming type and title'
  done: false
- title: Deleting from the document buffer kills it and returns to the owning ticket's show buffer
  done: false
- title: Evil bindings cover e, , and K in the document mode
  done: false
- title: ERT tests assert the argv and stdin of add, replace (body and metadata) and delete via the fake knot
  done: false
- title: emacs/README.md documents the write keys
  done: false
- title: bb test:elisp and the byte-compile/lint task pass
  done: false
deps:
- kno-01m6sf2mppw1
---

## Description

Write documents from knot.el. `+` on the Documents section (and an entry in the show buffer's add transient) reads a title, then a type by completion over info's doc_types preselecting default_doc_type, then opens a capture buffer; C-c C-c runs `knot document add <ticket> --title … --type … --json` with the body on stdin (never argv). A blank body commits an empty document; discarding creates nothing. In the document buffer, `e` opens the body in a capture buffer and commits `knot document replace <id>` with the title and type the buffer showed when the capture opened and the new body on stdin (last write wins, as for ticket bodies). `,` opens a transient to retitle or retype; each re-fetches the current body at commit and replaces with it, so metadata changes never revert body edits. `-` on a document line in the show buffer and `K` in the document buffer delete after a y/n naming type and title; deleting from the document buffer kills it and returns to the owning ticket's show buffer. See the parent spec.
