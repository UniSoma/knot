---
id: kno-01m6sf2mppw1
title: Read documents from a ticket's show buffer
status: open
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.262416600Z'
updated: '2026-11-06T22:18:42.262416600Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
acceptance:
- title: 'Show buffer renders ## Documents after ## Linked from data.documents, one line per document with type, title and id'
  done: false
- title: Show buffer renders _(no documents)_ when the ticket owns none
  done: false
- title: RET on a document line opens the document buffer for that id
  done: false
- title: Document buffer renders title, type, owner button, created/updated and the markdown body, read-only
  done: false
- title: q, g and ? work in the document buffer; RET on the owner button opens the owning ticket
  done: false
- title: Open document buffers refresh after any knot mutation in the project
  done: false
- title: A refresh that gets doc_not_found renders a deleted notice in place
  done: false
- title: knot-minimum-cli-version is 0.15.0
  done: false
- title: Evil bindings and initial state cover the document mode
  done: false
- title: The fake-knot test helper records argv and stdin; ERT tests cover the section (with and without documents), RET, the document buffer and the deleted notice
  done: false
- title: emacs/README.md gains a Documents section covering the show-buffer section and reading a document
  done: false
- title: bb test:elisp and the byte-compile/lint task pass
  done: false
---

## Description

Make the Documents a ticket owns visible and readable in knot.el. The show buffer gains a `## Documents` derived section after `## Linked`, one line per document (type · title · id), or `_(no documents)_` when the ticket owns none. RET on a document line opens a read-only document buffer (a markdown-view-mode derivative fed by `knot document show --json`): a header with title, type, created/updated and the owning ticket as a button, then the body. `q` returns where you came from, `g` refreshes, `?` opens the dispatch. The document mode joins the modes refreshed after any mutation; a refresh that gets `doc_not_found` renders a 'document deleted' notice in place instead of erroring or killing the buffer. knot.el's minimum CLI version rises to 0.15.0 so an older CLI warns instead of rendering a misleading empty section. See the parent spec for the full decisions.
