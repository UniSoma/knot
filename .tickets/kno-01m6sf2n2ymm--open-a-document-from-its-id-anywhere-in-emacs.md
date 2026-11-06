---
id: kno-01m6sf2n2ymm
title: Open a document from its id anywhere in Emacs
status: open
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.629841323Z'
updated: '2026-11-06T22:18:42.629841323Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
acceptance:
- title: knot-find-id-at-point on a document id opens the document buffer for the whole id
  done: false
- title: Document ids in knot buffers are buttons that open the document
  done: false
- title: Ticket ids still match and open tickets exactly as before, including at point adjacent to the id
  done: false
- title: ERT tests cover regexp matching of document and ticket ids and that find-id-at-point requests document show for a document id
  done: false
- title: emacs/README.md Global navigation covers document ids
  done: false
- title: bb test:elisp and the byte-compile/lint task pass
  done: false
deps:
- kno-01m6sf2mppw1
---

## Description

Today the id regexp ends at the owning ticket's part of a document id (kno-01abc-d7f3k), so find-id-at-point and id buttons silently open the owner. Extend the regexp to accept an optional trailing -<suffix> segment. A match carrying the suffix is document-shaped and opens the document buffer; one without is a ticket id handled exactly as today. Recognition is by shape only, never by lookup, mirroring the CLI. Applies to knot-find-id-at-point and to buttonization in every knot buffer, so a document id written in a ticket body or note becomes a working link. See the parent spec.
