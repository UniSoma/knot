---
id: kno-01m6sezsk00q
title: Bring documents to the Emacs package
status: closed
type: epic
priority: 2
mode: afk
created: '2026-11-06T22:17:08.960016834Z'
updated: '2026-11-06T23:32:42.656885232Z'
closed: '2026-11-06T23:32:42.656885232Z'
tags:
- emacs
- documents
---

## Problem Statement

The knot CLI (0.15.0) lets a ticket own **Documents**: typed markdown records such as a spec, a plan or a design write-up, too large or too separate to live in the ticket body. The Emacs package (knot.el) knows nothing about them. A user working in Emacs cannot see that a ticket owns documents, cannot read one, and cannot add, edit or delete one. They have to drop to the shell.

knot.el also already misbehaves where documents reach it:

- **Delete refusal.** A delete refused only because the ticket owns documents opens a refusal popup that says "0 referrers", and the cascade prompt counts 0. The user can't tell why the delete was refused.
- **Document ids.** A document id in any buffer (`kno-01abc-d7f3k`) is matched only up to the owning ticket's part. Find-id-at-point and the id buttons then open the owning ticket without saying so.

## Solution

Make documents first-class in knot.el, always reached through their owning ticket:

- **Show buffer.** A ticket's show buffer gains a `## Documents` section, a **Derived section** listing each document's type, title and id.
- **Document buffer.** RET on a document opens a read-only document buffer showing its header and body. From there the user can edit the body, retitle or retype it, and delete it.
- **Adding.** `+` on the Documents section adds a new document: title, type, then a capture buffer for the body.
- **List views.** These gain a DOCS column naming the **Document types** each ticket owns.
- **Delete refusal.** The popup lists owned documents alongside referrers.
- **Required documents.** The required-documents **Transition gate** surfaces like the other gates.
- **Document ids.** Ids anywhere in Emacs open the document itself.

## User Stories

1. As a knot.el user, I want a ticket's show buffer to list the documents it owns, so that I know a spec or plan exists without leaving Emacs.
2. As a knot.el user, I want each listed document to show its type, title and id, so that I can tell documents apart without opening them.
3. As a knot.el user, I want the Documents section to say `_(no documents)_` when the ticket owns none, so that I can tell "none" from "not loaded".
4. As a knot.el user, I want the Documents section to appear after Linked, with the other derived sections, so that the show buffer keeps one consistent layout.
5. As a knot.el user, I want to press RET on a document line to open that document, so that reading one is a single keystroke.
6. As a knot.el user, I want the document buffer to show title, type, owning ticket, created and updated above the body, so that I have the document's context while reading.
7. As a knot.el user, I want the document body rendered as markdown, read-only, so that it reads like the show buffer and I can't edit it by accident.
8. As a knot.el user, I want the owning ticket in the document buffer to be a button, so that I can jump back to the ticket.
9. As a knot.el user, I want `q` in the document buffer to return me where I came from, so that navigation matches the show buffer.
10. As a knot.el user, I want `g` in the document buffer to refresh it from the CLI, so that I see changes an agent made.
11. As a knot.el user, I want open document buffers to refresh after any knot mutation in the project, so that they never show stale content.
12. As a knot.el user, I want a document buffer whose document was deleted elsewhere to say so in place, so that my window layout survives and I know what happened.
13. As a knot.el user, I want `+` on the Documents section to start adding a document, so that adding works like adding deps, links and criteria.
14. As a knot.el user, I want to be prompted for the new document's title, so that it is named before I write it.
15. As a knot.el user, I want to pick the document type with completion from the project's allowed types, preselecting the project default, so that I can't enter a type the CLI would refuse.
16. As a knot.el user, I want a capture buffer to write the new document's body in, so that I can write long-form markdown comfortably.
17. As a knot.el user, I want committing an empty capture buffer to create an empty document, so that I can create the document now and fill it in later.
18. As a knot.el user, I want discarding the capture buffer to create nothing, so that I can back out.
19. As a knot.el user, I want adding a document also offered in the show buffer's add transient, so that it can be found from the menu.
20. As a knot.el user, I want `e` in the document buffer to open its body in a capture buffer, so that I can edit it.
21. As a knot.el user, I want committing an edited body to keep the document's title and type, so that editing the body changes only the body.
22. As a knot.el user, I want `,` in the document buffer to open a transient for retitling or retyping, so that I can change metadata without retyping the body.
23. As a knot.el user, I want a retitle or retype to keep the document's current body, including changes made after I opened the buffer, so that changing metadata never reverts the body.
24. As a knot.el user, I want the new type in a retype picked with completion from the allowed types, so that I can't enter an invalid one.
25. As a knot.el user, I want `-` on a document line in the show buffer to delete that document after confirmation, so that removing works like removing deps and links.
26. As a knot.el user, I want `K` in the document buffer to delete the document after confirmation, so that delete uses the same key as in list and show buffers.
27. As a knot.el user, I want the delete confirmation to name the document's type and title, so that I know what I am deleting without decoding an id.
28. As a knot.el user, I want deleting from the document buffer to close it and return me to the owning ticket, so that I'm not left looking at a dead buffer.
29. As a knot.el user, I want the list, ready, blocked and closed views to show a DOCS column with the document types each ticket owns, so that I can see which tickets already have a spec before picking work.
30. As a knot.el user, I want the DOCS column shown only when some row in the view owns a document, so that views without documents don't spend width on an empty column.
31. As a knot.el user, I want a delete refused because the ticket owns documents to list those documents in the refusal popup, so that I know why it was refused.
32. As a knot.el user, I want the cascade prompt to count both referrers and documents, so that I know everything `--cascade` will remove or rewrite.
33. As a knot.el user, I want a start or close blocked by the required-documents gate to show the CLI's message, so that I know which document types to add.
34. As a knot.el user, I want a document id anywhere in Emacs (ticket body, note, source comment, magit log) to open the document with find-id-at-point, so that a document can be linked by id.
35. As a knot.el user, I want document ids in knot buffers to be buttons that open the document, so that pasted document ids work as links.
36. As a knot.el user, I want ticket ids to keep opening tickets exactly as before, so that recognizing document ids doesn't change any ticket link.
37. As a knot.el user with an older knot CLI, I want a warning that the CLI is below the version knot.el needs, so that a missing Documents section isn't mistaken for "this ticket owns none".
38. As an evil user, I want the document buffer's keys available in normal state, so that I can use it without leaving evil.
39. As a knot.el user, I want the package README to describe the Documents section, the document buffer's keys and the CLI version requirement, so that I can find the feature without reading the source.

## Implementation Decisions

- **Scope.** The whole document surface of the CLI is covered: read, add, replace (body, title, type), delete, the DOCS column, the delete-refusal popup and the required-documents gate. Two existing faults are in scope: the document-blind delete refusal and the truncated match on document ids.
- **Show-buffer section.** A `## Documents` derived section renders after `## Linked` from `data.documents` in the `show` envelope (always present on CLI 0.15.0+; entries `{id, title, type}`, metadata only). Each line carries a document-id text property, as deps and links do, and the section carries a section property so `+` can dispatch on it. The empty placeholder is `_(no documents)_`.
- **Document buffer.** A new read-only major mode derived from `markdown-view-mode`, one buffer per document, named on the existing project-scoped buffer-name pattern. It is filled from `knot document show <id> --json`, the only envelope that carries a body. It is not a visit of the document file: no envelope carries a path, and the CLI owns every write. Keys: `q` back, `g` refresh, `e` edit body, `,` metadata transient, `K` delete, `?` dispatch, RET on the owner button opens the ticket. There is no stepping between sibling documents.
- **Refresh propagation.** The document mode joins the list of modes refreshed after a mutation. A refresh that gets `doc_not_found` renders a "document deleted" notice in place and does not error or kill the buffer.
- **Add.** `+` on the Documents section (and an entry in the show buffer's add transient): read a title, then the type with completion over the `info` envelope's `doc_types`, preselecting `default_doc_type`. Then open a capture buffer. On commit, run `knot document add <ticket> --title … --type … --json` with the body on **stdin**, never argv, because documents are large by design. A blank body is valid and commits an empty document. Unlike a note, it is not refused.
- **Edit body.** `e` opens a capture buffer prefilled with the body. On commit, run `knot document replace <id> --title <t> --type <y>` with the body on stdin, using the title and type the buffer showed when the capture opened. Replace is all-or-nothing, so a concurrent retitle by another writer is reverted. Last write wins, as with ticket body edits today; stale-write detection waits on the CLI's optimistic-concurrency work.
- **Retitle / retype.** `,` opens a transient with title and type. Each reads the new value, re-fetches the current body (`document show --json`) at commit time, and runs `replace` with that body. A metadata change therefore never reverts body edits made since the buffer rendered.
- **Delete.** `-` on a document line in the show buffer and `K` in the document buffer run `knot document delete <id>` after a y/n prompt naming the document's type and title. Deleting from the document buffer kills it and returns to the owning ticket's show buffer.
- **Capture buffers.** The existing capture mechanism is reused. Document captures send the body on stdin. The header line names the document (type, title or "new document") rather than a ticket field.
- **DOCS column.** The list, ready, blocked and closed views add a DOCS column from each row's `doc_types`. The column appears only when some row in the rendered view carries `doc_types`, matching the CLI. It is not sortable.
- **Delete refusal.** A `has_incoming_refs` refusal renders its `documents` array as its own group beside `referrers`, and the cascade prompt counts both. A refusal with no referrers and only documents is the case that must read correctly.
- **Required-documents gate.** `missing_required_docs` on start or close surfaces as a `user-error` carrying the CLI's message, the same treatment as the acceptance and open-children gates. knot.el offers no `--force` path for any gate.
- **Document ids.** The id regexp accepts an optional trailing `-<suffix>` segment. A match carrying the suffix is document-shaped and opens the document buffer. One without is a ticket id, handled as today. Recognition is by shape only, never by lookup, which mirrors the CLI's own rule. It covers both find-id-at-point and buttonization in every knot buffer.
- **Minimum CLI version.** Raised to 0.15.0, so an older CLI produces the version warning instead of a misleading empty Documents section.
- **Evil.** The evil binding and initial-state tables gain entries for the document mode, following the existing modes.
- **Entry points.** Documents are reached only through their owning ticket: the show buffer, or a document id at point. There is no entry in the top-level dispatch and no project-wide document browser. Every CLI document command is scoped to a ticket too.
- **Glossary.** CONTEXT.md now defines **Document**, **Document type** and **Required documents**, and counts the required-documents gate among the **Transition gates** and `## Documents` among the **Derived sections**. No ADR is needed: every decision here follows an existing CLI rule or knot.el pattern.

## Testing Decisions

- **One seam: the CLI process boundary.** Tests bind the knot executable to a fake shell script (the existing fake-knot test helper) that returns canned `--json` envelopes. The helper is extended to log the argv and stdin it received to a temp file, so tests can assert on what knot.el sent. Nothing inside knot.el is stubbed beyond minibuffer input.
- **Test external behavior only.** Assertions are on rendered buffer text, on the text properties under point that drive RET, `+` and `-`, and on the argv and stdin the fake CLI recorded. Private helpers are not tested directly.
- **What gets tested:**
  - The show buffer renders the Documents section from an envelope with documents and with none.
  - RET on a document line requests `document show` for that id.
  - The document buffer renders header and body, and renders the deleted notice on `doc_not_found`.
  - Add sends `document add` with title, type and the body on stdin, including an empty body.
  - Edit sends `replace` with the original title and type and the new body on stdin.
  - Retitle re-fetches the body and sends it unchanged.
  - Delete from either entry point sends `document delete`.
  - The DOCS column is present only when some row has `doc_types`.
  - The refusal popup with documents only lists them, and the cascade prompt counts them.
  - The document-id regexp matches whole document ids and leaves ticket-id matching unchanged.
- **Prior art.** The existing ERT suite already stubs the CLI this way, including its stdin path. It runs with `bb test:elisp`. The byte-compile and package-lint task must also pass.

## Out of Scope

- A project-wide document browser or a document entry in the top-level dispatch.
- Stepping between sibling documents in the document buffer.
- Detecting or refusing stale writes (optimistic concurrency); that is CLI work tracked separately.
- A `--force` path for any transition gate, or an "add the missing document now" shortcut on the required-documents gate.
- Editing a document file directly through emacsclient; the CLI has no `document edit` command.
- Sorting or filtering list views by document type.
- Any change to the CLI or its JSON shapes.

## Further Notes

- The CLI documents its document JSON shapes, error codes and `info` fields in the bundled skill's JSON reference; treat a live envelope as authoritative where the two disagree.
- Delivery is four tracer-bullet slices under this umbrella: read path first, then the write path and id-at-point (both depending on it), with listing and gates independent.

## Notes

**2026-11-06T23:32:42.656885232Z**

All four children landed: kno-01m6sf2mppw1 (7a4b348, read documents from the show buffer), kno-01m6sf2n2ymm (8fb293f, open a document from its id), kno-01m6sf2mv245 (101fcb1, add/edit/retitle/delete documents), kno-01m6sf2myj83 (a837edf, DOCS column, refusal popup, gate message naming missing types).
