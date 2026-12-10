---
id: kno-01m9eyjbdmsp
title: A partial document id matching an unparseable document file resolves to the other match
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T03:04:52.404300530Z'
updated: '2026-12-10T03:15:46.688433656Z'
closed: '2026-12-10T03:15:46.688433656Z'
tags:
- review
- pre-release
- settled
acceptance:
- title: 'A partial document id matching a healthy document and an unparseable document-named file is ambiguous: document delete exits 1 and deletes nothing; document show --json returns ambiguous_doc listing both ids'
  done: true
- title: A test reproducing the wrong-document resolution fails before the fix and passes after
  done: true
- title: An id matching only an unparseable document-named file fails with that file's parse error, not document not found
  done: true
- title: An unparseable document file the selector cannot match leaves resolution of other documents unchanged
  done: true
- title: The resolve-doc docstring and the CHANGELOG [Unreleased] section describe the new behaviour
  done: true
- title: bb gate passes
  done: true
---

## Description



A partial document id that matches a healthy document and an unparseable document file resolves to the healthy document, with no warning, and the command writes to it with exit 0. Raised by the T1 lander (kno-01m9eq4w3g2v, commit c1a8785) in that ticket's class sweep; not in verify.md. Pre-existing since 25bb6c8. Follow-up 4 of the pre-release review 2026-12-10 (`wip/reviews/pre-release-2026-12-10/index.md`). The ticket-side twin was M2, fixed in c1a8785.

Cause: `store/resolve-doc` (src/knot/store.clj ~913) decides uniqueness over `load-all-docs`, whose `parse-or-skip` drops a document file whose frontmatter does not parse. A document file with no frontmatter keys is not dropped but read with every field missing, so its id is nil and it never matches either.

Repro (temp project): ticket T owns documents A and B; break A's YAML. `knot document show T-d` prints B, exit 0; `knot document delete T-d` deletes B, exit 0, and A stays. Before the fix the delete should have refused.

After the fix, an unparseable document file whose name is a document-shaped id (`<prefix>-<ticket-suffix>-d<tail>--<slug>.md`) still competes, under that filename id, when a document selector resolves:

- Several matches at the winning layer (exact id, then segment-wise prefix), one or more unparseable: the selector is ambiguous. `document show`, `document replace` and `document delete` exit 1 and write nothing; the message names the unparseable file and points at `knot check`; `--json` prints `ambiguous_doc` with every candidate id.
- The unparseable file is the only match: the command fails with that file's parse error instead of "document not found".
- No unparseable match: unchanged.

### Decisions

- User, 2026-12-10T02:32Z (approved): "file and land it". Mirror the M2 fix (kno-01m9eq4w3g2v) for documents as far as the decisions on M2 settle it.
- The change lives in `knot.store/resolve-doc`; `load-all-docs` and its other readers are unchanged.
- resolve-doc reads each corpus file once through `parse-file-reporting`, so a document whose frontmatter holds no keys counts as unparseable here too, as T8 (a3c1a33) made it count in `load-docs-for`.
- Only a document-shaped filename (`doc/id-of` returns an id) makes an unparseable file a candidate; any other unparseable file stays invisible, since nothing tells what id it held (M2 decision, carried over).
- An unparseable candidate carries its filename id, so it competes at the exact-id and prefix layers. It cannot compete at the title layer: its title is unreadable (the same residual as a corrupt `notes.md` for tickets).
- The ambiguous error keeps `:kind :ambiguous` and `:candidates`, which `cli/resolve-doc!` re-tags to `ambiguous_doc`; its message names the unparseable path(s) as a document file.
- A lone unparseable hit rethrows its parse error, as resolve-id does.
- No stderr warning is added for an unparseable document file the selector does not match: resolve-doc gave none before and the M2 decision only kept an existing one.
- Tests: a store test for the resolver cases and an end-to-end test (document delete by a shared partial id exits 1 and deletes nothing; document show --json is ambiguous_doc). Both fail before the fix.
- Surfaces: no command, flag or JSON shape changes (`ambiguous_doc` exists), so help and skill are untouched; the resolve-doc docstring and an unreleased CHANGELOG Fixed entry describe the new behaviour.


Door sweep: rule: a document selector resolves only when no unparseable document-named file also matches at the winning layer. Doors: `document show`, `document replace` and `document delete` reach `store/resolve-doc` through `cli/resolve-doc!` (cli.clj ~2653, ~2679, ~2703); `document show --type` goes through `resolve-doc-by-type` over `load-docs-for`, which already throws on a corrupt file. Refused-case tests: document delete by the shared partial id (end-to-end, exit 1, files unchanged), document show --json (ambiguous_doc), and the store-level resolver cases. Untrusted input: the typed selector and the document filenames and bytes on disk. Cost: none added; one parse pass over the corpus as before. Trust: an unparseable file's document-shaped filename as its claimed id. Boundary: document files on disk into the resolver. Check lives: `resolve-doc`. Mechanism: unparseable document-named files enter the candidate set, so uniqueness is not decided over a set shrunk by skipping.

Class sweep: every place that decides a document selector is unique, or absent, from a corpus read that drops unparseable document files.
- Searches: `rg -n "parse-or-skip|load-all-docs|resolve-doc|load-docs-for|try-load-doc|doc/id-of" src`.
- Mechanism: count an unparseable document-named file as a candidate under its filename id at the site. Class-wide alternative (information): a reporting document load shared by every uniqueness check.
- `store/resolve-doc` over `load-all-docs`/`parse-or-skip`: in.
- `cli/resolve-doc!` and its three callers: in, through `resolve-doc`.
- `store/resolve-doc-by-type` over `load-docs-for`: out, `load-docs-for` throws on an unparseable file (T8, a3c1a33).
- `load-all-docs-meta` in `ls`-family listings (cli.clj ~1838) and `prime` (cli.clj ~2177): out, they attach document types to rows and decide no uniqueness.
- `load-all-docs` other callers: none in src besides `resolve-doc`.
- `find-doc-path-anywhere` (id collision on `document add`): out, it globs filenames and sees every file.
- `check/try-load-doc`: out, it already reports an unparseable document.

## Notes

**2026-12-10T03:15:46.688433656Z**

resolve-doc now counts an unparseable document file named for a document id as a candidate under that id: a partial id it shares with a healthy document is ambiguous_doc naming the file, so document delete, replace and show exit 1 and write nothing; as the only match it throws the file's parse error. A document with no frontmatter keys counts too. New store and end-to-end tests failed before the fix. CHANGELOG amended. Follow-up candidates: a document whose frontmatter parses but has no string id still lets a partial id pick the other document, and a non-string id crashes every partial selector; a YAML parse error prints no --json envelope (ticket side too); load-all-docs has no caller left in src.
