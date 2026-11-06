---
id: kno-01m6sf2mv245
title: Add, edit, retitle and delete documents from Emacs
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.376939866Z'
updated: '2026-11-06T23:12:56.221934090Z'
closed: '2026-11-06T23:12:56.221934090Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
- settled
acceptance:
- title: + on the Documents section prompts title, then type with completion preselecting default_doc_type, then opens a capture buffer
  done: true
- title: Committing the add capture runs document add with --title and --type and the body on stdin; an empty body creates an empty document
  done: true
- title: Discarding the add capture runs no CLI write
  done: true
- title: The show buffer's add transient offers adding a document
  done: true
- title: e in the document buffer commits document replace with the original title and type and the edited body on stdin
  done: true
- title: '- on a document line and K in the document buffer run document delete after a y/n naming type and title'
  done: true
- title: Deleting from the document buffer kills it and returns to the owning ticket's show buffer
  done: true
- title: ERT tests assert the argv and stdin of add, replace (body and metadata) and delete via the fake knot
  done: true
- title: emacs/README.md documents the write keys
  done: true
- title: ', in the document buffer opens a transient to retitle, retype or edit the body; a retitle or retype re-fetches the document and sends its current body unchanged'
  done: true
- title: With knot-evil-mode on, the document buffer drops , and e, M opens the document transient and K deletes
  done: true
- title: bb test:elisp and bb lint:elisp pass
  done: true
- title: A blank title is refused before the add capture opens
  done: true
deps:
- kno-01m6sf2mppw1
---

## Description

Write documents from knot.el, through the owning ticket's show buffer and the document buffer that kno-01m6sf2mppw1 added.

- **Add.** `+` on the `## Documents` section, or the new entry in the show buffer's add transient, reads a title, then a type by completion over the project's allowed document types with the default document type preselected, then opens a capture buffer. `C-c C-c` runs `knot document add <ticket> --title … --type …` with the body on stdin, never argv. A blank body commits an empty document. `C-c C-k` writes nothing. A blank title is refused before the capture opens.
- **Edit body.** `e` in the document buffer opens the body in a capture buffer. On commit it runs `knot document replace <id>` with the title and type the buffer showed when the capture opened and the new body on stdin. Last write wins, as for ticket bodies.
- **Retitle / retype.** `,` in the document buffer opens a transient: retitle, retype (completion over the allowed types), and edit body (the same command as `e`). A retitle or retype re-fetches the document at commit and replaces with the fetched body and the fetched value of the field it does not change, so a metadata change never reverts a body or metadata edit made since the buffer rendered.
- **Delete.** `-` on a document line in the show buffer and `K` in the document buffer run `knot document delete <id>` after a y/n naming the document's type and title. Deleting from the document buffer kills it and shows the owning ticket's show buffer.
- **Evil.** With `knot-evil-mode` on, the document buffer follows the show buffer: `,` and `e` are dropped, `M` opens the document transient (which carries the body edit), `K` deletes.
- After every write, visible knot.el buffers for the project refresh, as for other mutations.

See the parent spec kno-01m6sezsk00q for the wider design.

### Decisions

Carried from the parent spec (all kept, none retired): body on stdin for add and replace; blank body is a valid empty document; edit-body replace uses the title and type snapshotted at capture open, last write wins; retitle/retype re-fetch the body at commit; delete confirms with type and title; existing capture mechanism reused, header line naming the document; evil tables gain document-mode entries.

Reconciled against HEAD 7a4b348 (assumed tier, following existing code):

- The CLI surface holds as assumed on knot 0.15.0: `document add` reads stdin when it is not a tty and commits an empty stdin as an empty document; `document replace` requires both `--title` and `--type` and replaces the body with stdin; `document delete <id>` needs no flag; an empty `--title` is refused (`invalid_argument`). `knot-cli-call` already appends `--json` and pipes a non-nil string (including `""`) via `call-process-region`, so the commit always passes the body string, never nil.
- Allowed types and default come from the cached info envelope: `allowed_values.doc_types` and `defaults.default_doc_type`.
- `+` dispatch: `knot-show-add-at-point` gains a `documents` arm on the `knot-section` property the read path already sets over the section. The add transient (`knot-show-add-transient`) gains a document entry.
- `-` dispatch: `knot-show-remove-at-point` gains an arm on the `knot-document-id` text property the read path already puts on each document line; the y/n is built from that line's type and title.
- Document captures live in the knot-capture module as two new capture kinds (add, replace), committed through `knot-capture-commit`'s existing dispatch. The capture buffer holds what the commit needs (owning ticket for add; document id, title and type snapshot for replace). Buffer names follow the existing per-project, per-worktree pattern, keyed by ticket id for add and document id for replace; a second add on the same ticket reuses (and clears) the one add buffer, as notes do today.
- A CLI refusal on commit signals `user-error` before the capture buffer is killed, so the draft survives (existing capture behavior). After a successful commit, refresh runs through `knot--after-mutation` from the originating buffer, whether that is a show buffer or a document buffer; the current refresh callback only accepts a show-buffer origin and widens to the document mode.
- The document buffer keeps the rendered `document show` data buffer-locally (title, type, owning ticket, body) for the `e` prefill, the snapshot, and the delete prompt.
- Retitle reads the new title with the current title as initial input and refuses blank; retype reads with `completing-read` (require-match) over the allowed types, default the current type. Both re-fetch with `document show <id>` at commit; a `doc_not_found` there surfaces as `user-error`.
- Delete from the document buffer: run the CLI delete first; on refusal signal `user-error` and leave the buffer alone; on success kill the document buffer, open the owner's show buffer with `knot-show--open`, then run `knot--after-mutation`. `e`, `,` and `K` on a buffer showing the deleted notice surface the CLI's `doc_not_found` as `user-error`.
- After an add, point stays in the show buffer; the new document is not opened.
- Two writes open at once on one document: an edit-body capture committed after a retitle reverts that retitle (snapshot, last write wins, per parent spec); a retitle committed after an edit-body commit keeps the new body (re-fetch). Stale-write detection stays out of scope.
- Evil: the document mode's dropped-key list gains `,` and `e`; its bindings gain `M` for the document transient and `K` for delete, mirroring the show buffer, where `,`/`e` collide with evil and long-form edits live under `M`.
- Tests: ERT in `emacs/knot-test.el` through the fake knot's argv/stdin log (`knot-test--calls`), asserting add (with and without body, discard writes nothing, blank title refused), replace from `e` (snapshot title/type, new body on stdin), retitle and retype (re-fetched body sent unchanged), delete from both entry points (argv, and the document buffer killed with the owner's show buffer current), and the evil bindings.

## Notes

**2026-11-06T23:12:56.221934090Z**

knot.el writes documents: + on ## Documents and D in the add transient add one through a capture (body on stdin), e edits the body with the snapshotted title and type, , opens a retitle/retype/body transient whose metadata changes re-fetch the body, and - on a document line or K in the document buffer delete after a y/n. Evil drops , and e in the document buffer and binds M and K.
