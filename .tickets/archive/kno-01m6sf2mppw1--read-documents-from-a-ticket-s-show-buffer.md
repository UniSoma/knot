---
id: kno-01m6sf2mppw1
title: Read documents from a ticket's show buffer
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.262416600Z'
updated: '2026-11-06T22:52:16.781357392Z'
closed: '2026-11-06T22:52:16.781357392Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
- settled
acceptance:
- title: 'Show buffer renders ## Documents after ## Linked from data.documents, one line per document with type, title and id'
  done: true
- title: Show buffer renders _(no documents)_ when the ticket owns none
  done: true
- title: RET on a document line opens the document buffer for that id
  done: true
- title: Document buffer renders title, type, owner button, created/updated and the markdown body, read-only
  done: true
- title: q, g and ? work in the document buffer; RET on the owner button opens the owning ticket
  done: true
- title: A refresh that gets doc_not_found renders a deleted notice in place
  done: true
- title: knot-minimum-cli-version is 0.15.0
  done: true
- title: Evil bindings and initial state cover the document mode
  done: true
- title: The fake-knot test helper records argv and stdin; ERT tests cover the section (with and without documents), RET, the document buffer and the deleted notice
  done: true
- title: emacs/README.md gains a Documents section covering the show-buffer section and reading a document
  done: true
- title: Document buffers shown in a window refresh after any knot mutation in their project, and g refreshes any document buffer
  done: true
- title: bb test:elisp and bb lint:elisp pass
  done: true
---

## Description

Make the Documents a ticket owns visible and readable in knot.el. The show buffer gains a `## Documents` derived section after `## Linked`, one line per document (type · title · id), or `_(no documents)_` when the ticket owns none. RET on a document line opens a read-only document buffer fed by `knot document show --json`: a header with title, type, created/updated and the owning ticket as a button, then the markdown body. `q` returns where you came from, `g` refreshes, `?` opens the dispatch. A visible document buffer refreshes after any knot mutation in its project, as show buffers do; a refresh that gets `doc_not_found` renders a "document deleted" notice in place instead of erroring or killing the buffer. knot.el's minimum CLI version rises to 0.15.0 so an older CLI warns instead of rendering a misleading empty section.

### Decisions

Carried from the parent spec kno-01m6sezsk00q (plan commit 643381b):

- The section renders from `data.documents` of the `show` envelope (always present on CLI 0.15.0+; entries `{id, title, type}`, metadata only). Each document line carries a document-id text property, as dep and link rows do, and the section span carries `knot-section` `documents`, so the later write slice can dispatch `+` and `-` on it.
- The document buffer is a new read-only major mode derived from `markdown-view-mode`, one buffer per document, named on the project-scoped `*knot-…: <project><worktree> · <id>*` pattern the show buffer uses. It is filled from `knot document show <id> --json`, the only envelope with a body; it never visits the document file.
- The document mode joins `knot--buffer-modes` and the `knot--refresh-current-buffer` dispatch, so `g` (`knot-refresh`) and `knot--after-mutation` reach it. That walker refreshes only buffers shown in a window; buried document buffers wait for `g`, as show buffers do today.
- No stepping between sibling documents; no entry in the top-level dispatch.
- `knot-minimum-cli-version` becomes `"0.15.0"`.
- Tests use the CLI process boundary only: the fake-knot helper in `emacs/knot-test.el` is extended to log the argv and stdin it received to a temp file. Assertions are on buffer text, text properties at point, and the recorded argv. Private helpers are not tested directly.

Settled in this refine (assumed tier, following existing knot.el conventions):

- Document lines render as `- <type> · <title> · <id>`.
- Ticket-id buttonization (`knot-id-buttonize-region`) does not run over the Documents section. Today the id regexp stops at the owner part of a document id, so a document line's id would become a button to the owning ticket and win RET's precedence in `knot-show-RET`. The document id on the line is instead a dedicated button that opens the document buffer, and `knot-show-RET` also dispatches on the document-id property for the rest of the line. Making document ids buttons in every buffer stays with kno-01m6sf2n2ymm.
- `doc_not_found` is detected by calling `knot-cli-call-envelope` and branching on `error.code`, as the `has_incoming_refs` path does; `knot-cli-call` drops the code. Any other `ok:false` still raises `user-error`. On first open, `doc_not_found` is a `user-error` and creates no buffer; only a refresh of an existing buffer renders the deleted notice, which names the document id and keeps the buffer and its window.
- Header layout follows the show buffer: `# <title>`, then `**type:**`, `**ticket:**` (owner id), `**created:**` and `**updated:**` through `knot-show--format-instant`, a blank line, then the body. Ticket ids in header and body are buttonized with `knot-id-buttonize-region`, which makes the owner line the owner button. The document buffer sets `default-directory` to the project root, as the show buffer does, so the mutation walker matches it to its project.
- `q` follows `knot-show-quit`: switch to the recorded back-buffer when live, else `quit-window`, then kill the document buffer. Opening from a show buffer records that show buffer as the back-buffer. `knot-id--button-action` records the calling buffer as back-buffer from the document mode too, so `q` in the owner's show buffer returns to the document.
- Document-mode keymap: `?` `knot`, `g` `knot-refresh`, `q` quit, RET pushes the button at point, TAB / backtab move between buttons, parented on `special-mode-map` like the show map.
- Evil: `knot-evil--stock-keys` strips `g` from the document map; `knot-evil--bindings` gains `?`, `gr`, `q`, RET, TAB and backtab for it; `knot-evil--initial-states` gains the document mode in `normal`. The README's evil binding table gains the document mode's rows.
- The README gains a `## Documents` section after `## Global navigation`, covering the show-buffer section, the document buffer and its keys, and the 0.15.0 CLI requirement.

## Notes

**2026-11-06T22:52:16.781357392Z**

knot.el shows a ## Documents section in the show buffer and opens documents in a read-only knot-document-mode buffer (owner button, q/g/?, refresh on mutation, deleted notice on doc_not_found). Minimum CLI 0.15.0; evil bindings, README section, and ERT coverage via a fake knot that records argv and stdin.
