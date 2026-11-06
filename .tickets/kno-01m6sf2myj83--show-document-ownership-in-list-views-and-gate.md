---
id: kno-01m6sf2myj83
title: Show document ownership in list views and gate refusals
status: open
type: feature
priority: 2
mode: afk
created: '2026-11-06T22:18:42.514868125Z'
updated: '2026-11-06T22:18:42.514868125Z'
parent: kno-01m6sezsk00q
tags:
- emacs
- documents
acceptance:
- title: List views show a DOCS column from doc_types only when some row carries doc_types
  done: false
- title: The delete refusal popup lists owned documents beside referrers
  done: false
- title: A refusal with documents only no longer reads 0 referrers, and the cascade prompt counts referrers and documents
  done: false
- title: missing_required_docs on start or close surfaces as a user-error with the CLI message
  done: false
- title: ERT tests cover the column present and absent, the documents-only refusal popup and prompt, and the gate message
  done: false
- title: emacs/README.md mentions the DOCS column
  done: false
- title: bb test:elisp and the byte-compile/lint task pass
  done: false
---

## Description

Surface document ownership where knot.el lists tickets and where the CLI refuses a write because of documents. The list, ready, blocked and closed views gain a DOCS column naming the document types each row owns (from doc_types), shown only when some row in the rendered view carries doc_types, matching the CLI; not sortable. A delete refused with has_incoming_refs lists the error's documents array in the refusal popup as its own group beside the referrers, and the cascade prompt counts both — a refusal with documents only must no longer read '0 referrers'. A start or close refused with missing_required_docs surfaces as a user-error carrying the CLI's message, like the acceptance and open-children gates; no --force path. See the parent spec.
