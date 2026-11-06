---
id: kno-01m6sf2n2ymm
title: Open a document from its id anywhere in Emacs
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.629841323Z'
updated: '2026-11-06T23:01:24.931438838Z'
closed: '2026-11-06T23:01:24.931438838Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
- settled
acceptance:
- title: knot-find-id-at-point on a document id opens the document buffer for the whole id
  done: true
- title: Document ids in knot buffers are buttons that open the document
  done: true
- title: Ticket ids still match and open tickets exactly as before, including at point adjacent to the id
  done: true
- title: ERT tests cover regexp matching of document and ticket ids and that find-id-at-point requests document show for a document id
  done: true
- title: emacs/README.md Global navigation covers document ids
  done: true
- title: bb test:elisp and the byte-compile/lint task pass
  done: true
deps:
- kno-01m6sf2mppw1
---

## Description

Today knot.el's id regexp stops at the owning ticket's part of a document id (`kno-01abc-dxahg`), so `knot-find-id-at-point` and the id buttons in knot buffers silently open the owner. Make a document id open the document instead.

An id match that carries a document suffix is document-shaped and opens the document buffer for the whole id. A match without one is a ticket id, matched and opened exactly as today. Recognition is by shape only, never by lookup, mirroring the CLI. This covers `knot-find-id-at-point` from any buffer and the id buttons in every knot buffer that buttonizes ids (show buffer body and notes, document buffer, delete-refusal popup), so a document id written in a ticket body, a note or another document becomes a working link. See the parent spec (kno-01m6sezsk00q).

### Decisions

- The document shape mirrors the CLI's `knot.doc/owner-of`: a ticket-id match followed by `-d<[0-9a-z]+>`, not any `-<suffix>`. The suffix group is optional and greedy inside the one regexp `knot-id--regexp` returns, so `kno-01abc-x` still matches the ticket `kno-01abc` as today.
- Point anywhere on a document id, its suffix included, or adjacent to it, yields the whole document id from `knot--id-at-point`.
- A document-shaped match opens through the existing `knot-document--open`, recording the calling buffer as back-buffer, as `knot-find-id-at-point` does for tickets. A document-shaped string naming no document surfaces the CLI's refusal as the `user-error` `knot-document--open` already signals; no lookup decides the shape.
- `knot-id-buttonize-region` makes a document-shaped match a button of the existing `knot-document` type (carrying `knot-document-id`), and a ticket match a `knot-id` button as today. No new button type.
- The show buffer's `## Documents` section keeps its own document buttons and stays outside the region buttonization; the comment there that blames the truncating regexp is reworded to the remaining reason.
- `knot-find-id-at-point`'s "No knot id at point" `user-error` and its docstring-level contract stay; docstrings that say "ticket id" are updated to cover document ids.
- Tests go in `emacs/knot-test.el` through the fake-knot seam (its info envelope sets the project prefix): regexp matching of a document id, a ticket id, and a ticket id followed by a non-document suffix; point on the suffix; `knot-find-id-at-point` on a document id records `document show <id>` in the fake's argv log; a document id in a show-buffer body becomes a `knot-document` button.

## Notes

**2026-11-06T23:01:24.931438838Z**

knot.el recognizes document ids by shape (<ticket id>-d<suffix>): knot-find-id-at-point opens the document buffer, region buttonization makes document ids knot-document buttons in show, document and delete-refusal buffers, and show-buffer RET on a document button in a criterion title opens the document rather than flipping the criterion. README Global navigation covers document ids.
