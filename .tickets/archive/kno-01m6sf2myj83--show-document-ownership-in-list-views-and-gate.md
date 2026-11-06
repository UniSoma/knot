---
id: kno-01m6sf2myj83
title: Show document ownership in list views and gate refusals
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.514868125Z'
updated: '2026-11-06T23:32:00.781839100Z'
closed: '2026-11-06T23:32:00.781839100Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
- settled
acceptance:
- title: List views show a DOCS column from doc_types only when some row carries doc_types
  done: true
- title: The delete refusal popup lists owned documents beside referrers
  done: true
- title: A refusal with documents only no longer reads 0 referrers, and the cascade prompt counts referrers and documents
  done: true
- title: ERT tests cover the column present and absent, the documents-only refusal popup and prompt, and the gate message
  done: true
- title: bb test:elisp and the byte-compile/lint task pass
  done: true
- title: 'missing_required_docs on start or close surfaces as a user-error with the CLI message followed by the missing types, e.g. knot: 1 required document type missing: spec'
  done: true
- title: emacs/README.md describes the DOCS column and that, unlike CC/CHLD/LEV/CPL, it appears only when some row owns a document
  done: true
---

## Description

Surface document ownership where knot.el lists tickets and where the CLI refuses a write because of documents.

The list, ready, blocked and closed views gain a DOCS column naming the document types each row owns, read from the row's `doc_types`. The column appears only when some row in the rendered view carries `doc_types`, matching the CLI, and is not sortable. This makes DOCS the one knot.el list column that hides itself: CC, CHLD, LEV and CPL stay always shown.

A delete refused with `has_incoming_refs` lists the error's `documents` array in the refusal popup as its own group beside the referrers, and the cascade prompt counts both. A refusal with documents only must no longer read "0 referrers".

A start or close refused with `missing_required_docs` surfaces as a user-error carrying the CLI's message followed by the missing document types, e.g. `knot: 1 required document type missing: spec`. No `--force` path. The CLI does not change. See the parent spec (kno-01m6sezsk00q).

### Decisions

Settled by the user (2026-11-06), verbatim "go with b":

- On `missing_required_docs`, and for that error code only, knot.el appends the error's `missing_doc_types` to the user-error: `knot: <CLI message>: <types>`, e.g. `knot: 1 required document type missing: spec`. The CLI stays unchanged.

Assumed:

- The gate branch lives in `knot-cli--signal-failure` (emacs/knot.el), keyed on the error's `code`. That function already receives the whole error object from `knot-cli-call`, so no command needs to switch to `knot-cli-call-envelope` (this replaces the earlier refine's finding that the gate branch needs the envelope). `knot-start` and `knot-close` keep calling `knot-cli-call` unchanged. Because the branch is keyed on the code, a `--status` transition from the update transient that hits the same gate shows the same message; every other error code keeps today's text.
- Several missing types are joined with ", ", in the CLI's sorted order, as the CLI's bypass warning joins them.
- DOCS sits after CHLD and before LEV, the CLI's column order. Each cell holds the row's types comma-joined with no space, `-` on a row that owns none, both as the CLI renders them.
- `tabulated-list-format` is rebuilt on each render (`knot-list--rerender`) with DOCS present or absent, followed by `tabulated-list-init-header`. Column lookups stay by header name (as the CHLD lookup does), never by position. The DOCS width fits its longest cell, header included. Its sort flag is nil.
- The refusal popup's first line is the CLI's error message (e.g. "1 attached document prevents deletion of <id>"), replacing the locally counted "refused — N referrers" line. Under it, a "Referrers" group keeps today's `<id>  (:<field>)` rows and a "Documents" group lists one document id per line. Each group appears only when non-empty. Document ids are buttonized by the existing `knot-id-buttonize-region`, so RET opens the document buffer.
- The cascade prompt names only the non-zero counts, e.g. "<id> has 2 referrers and 1 document.  Cascade delete? ", "<id> has 1 document.  Cascade delete? ". The cascade success echo is unchanged: it reports cleaned referrers, and a documents-only cascade echoes "Deleted <id>.".
- Tests run through the existing fake-knot CLI helper in emacs/knot-test.el with canned `--json` envelopes. The gate envelope is `{"code":"missing_required_docs","message":"1 required document type missing","missing_doc_types":["spec"],"target":"in_progress"}`, the shape `src/knot/main.clj` emits.

## Notes

**2026-11-06T23:32:00.781839100Z**

knot.el list views show a DOCS column (only when some row owns a document), the delete refusal popup and cascade prompt cover owned documents, and a missing_required_docs refusal names the missing types
