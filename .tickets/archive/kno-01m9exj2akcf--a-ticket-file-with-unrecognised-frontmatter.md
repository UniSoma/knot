---
id: kno-01m9exj2akcf
title: A ticket file with unrecognised frontmatter markers passes the write guards as an empty ticket
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T02:47:14.515729782Z'
updated: '2026-12-10T03:01:30.996723620Z'
closed: '2026-12-10T03:01:30.996723620Z'
acceptance:
- title: 'A ticket file with CRLF line endings, a byte-order mark, a leading blank line, or no content counts as unparseable: close of a parent over such a child exits 1, names the file and changes no ticket file; an end-to-end test for it fails before the fix'
  done: true
- title: delete of a ticket whose owner directory holds a document file with unrecognised markers exits 1 and deletes nothing
  done: true
- title: CONTEXT.md, the CHANGELOG [Unreleased] section and the docstrings that describe the no-fence reading say what the fix does
  done: true
- title: bb gate passes
  done: true
- title: knot check reports such a file, and one whose frontmatter block is empty, as frontmatter_parse_error, and knot prime names it under Unparseable tickets
  done: true
tags:
- settled
---

## Description

A ticket file whose frontmatter markers knot does not recognise reads as a ticket with empty frontmatter instead of counting as unparseable. `knot.ticket/parse` matches the literal fences `"---\n"` and `"\n---\n"`; a file that does not start with them (CRLF line endings, a byte-order mark, a leading blank line, an empty file) parses to `{:frontmatter {} :body <whole file>}` with no error. `store/load-all-strict` (58407d9) therefore sees no parse error, and every write guard passes over the file with no warning.

Repro (temp project): parent P with child C; convert C's file to CRLF; `knot close P` archives P, exit 0, with C still open on disk. `knot check` reports C only as three `missing_required_field` errors, and `knot prime` counts it as a ticket rather than naming it under Unparseable tickets. `delete`'s attached-documents check has the same gap: a document file in the ticket's owner directory with unrecognised markers parses to empty frontmatter, `query/documents-for` drops it for lacking `ticket`, and `delete` proceeds and leaves the file behind.

After the fix, a ticket file whose frontmatter is not a non-empty map (no recognised fence pair, an empty block, or YAML that is not a mapping) fails to parse, with a message that says the file has no frontmatter block and that knot reads a `---` line, LF line endings and no byte-order mark. It is then an unparseable ticket file everywhere one already is: the guarded writes refuse naming it, reads skip it with one warning, `knot check` reports `frontmatter_parse_error`, `knot prime` names it under Unparseable tickets, and a command whose id resolves to it fails. A document file of that shape in a ticket's owner directory fails the per-ticket document load the same way a document with malformed YAML already does, so `delete` exits 1 and deletes nothing, and `show`, `document list` and `document show --type` on that ticket fail as they do for malformed YAML today.

Pre-existing. Raised by the T2 lander (kno-01m9er35apth, commit 58407d9), not in verify.md; the T2 review suggested treating empty frontmatter as a parse error in `store/parse-file-reporting`. Follow-up 3 of the pre-release review 2026-12-10 (`wip/reviews/pre-release-2026-12-10/index.md`).

### Decisions

- User, 2026-12-10T02:32Z (approved): "file and land it".
- CRLF and BOM files are not normalised: they count as unparseable. Settled by the existing LF-only decision: `.gitattributes` pins `eol=lf` because `knot.ticket/parse` matches literal LF fences (CHANGELOG "Windows CI on the bb test runner"), and CONTEXT.md defines an unparseable ticket file as one whose frontmatter does not parse.
- The check is "frontmatter is a non-empty map", so an empty fenced block and non-mapping YAML fall with the unrecognised markers; one condition covers the T2 suggestion (empty frontmatter) and the markers case.
- The check lives in `knot.store`, at the two loaders the class sweep puts in: `parse-file` (every ticket read: `load-one`, `load-all`, `load-all-reporting`, `load-all-strict`, `parse-file-reporting` and so `knot check`, `holding-paths`) and `load-docs-for`. `knot.ticket/parse` keeps its contract; one private store helper does the check for both loaders.
- It throws `ex-info` with no new `:kind`; the refusal reaches handlers as YAML parse errors do today. No command, flag or JSON shape changes, so help and the skill are untouched.
- `holding-paths` keeps its result: a name-matched file with no frontmatter counted as holding the id through a missing id, and now does through an unreadable one.
- Docs: CONTEXT.md's "Unparseable ticket file" entry names the no-frontmatter case; the unreleased CHANGELOG gets a Fixed entry; the `parse-file` and `load-docs-for` docstrings say they throw on it.
- Tests: an end-to-end test in `test/knot/integration_test.clj` closes a parent over a CRLF child and asserts exit 1, the path named and every ticket file byte-identical; it fails before the fix. A store test covers each shape (CRLF, BOM, leading blank line, empty file, empty block) through `parse-file-reporting`, and a delete test covers a CRLF document in the owner directory.

Door sweep: rule: a stored ticket or document file whose frontmatter is not a non-empty map does not parse.
- Doors: the guarded writes through `load-all-strict` (`close`, `start`, `status`, `reopen`, `defer`, `undefer`, `update --status`, `delete`, `dep`), refused-case test: close of a parent over a CRLF child; `delete`'s attached-documents check through `load-docs-for`, refused-case test: delete with a CRLF document; `knot check` and `knot prime` through `parse-file-reporting`, tested by the store test and a check assertion.
- Untrusted input: the bytes of ticket and document files on disk; the fix reads nothing beyond what the parse already reads.
- Cost: none added; one map check per parsed file.
- Trust: a file whose frontmatter parses to a non-empty map. Boundary: file on disk into a parsed ticket or document. Check lives: the store's two file loaders named above. Mechanism: a check at load. Class-wide alternative (information): make `knot.ticket/parse` throw on no frontmatter, which would also reach the readers marked out below.

Class sweep: every reader of a stored ticket or document file that accepts a file with no frontmatter map as a valid record.
- Searches: `grep -rn "ticket/parse" src` (10 hits), `grep -rn "load-docs-for\|load-all-docs" src`.
- `store/parse-file` (store.clj:44): in.
- `store/load-docs-for` (store.clj:655), callers `show-cmd`, `delete-cmd`, `document-list-cmd`, `resolve-doc-by-type`: in.
- `store/save!` prior-status read (store.clj:252): out, it reads the file the write already located and loaded through `parse-file`.
- `store/save-doc!` prior read (store.clj:855) and the cli reloads at cli.clj:1341, :2633, :2694: out, each reads a file knot just wrote or resolved.
- `load-docs-meta-for` (store.clj:743, required-documents gate): out, it certifies presence, so a document with no frontmatter makes it refuse, not pass.
- `load-all-docs` / `load-all-docs-meta` (corpus doc reads, `resolve-doc`): out, reads; `resolve-doc` skipping an unparseable document is review follow-up 4, filed and landed separately.
- `knot.check` `try-load-doc` (check.clj:708): out, it already reports such a document as an error (`missing_required_field`).

## Notes

**2026-12-10T03:01:30.996723620Z**

A ticket or document file whose frontmatter yields no keys (CRLF line endings, a byte-order mark, a leading blank line, no content, an empty or non-mapping block) now fails to parse in store/parse-file, which load-docs-for also uses. close over such a child refuses naming it, check reports frontmatter_parse_error, prime lists it, and delete refuses over such a document. New end-to-end and store tests failed before the fix. CHANGELOG, CONTEXT.md, the json.md error-code row and both docstrings amended. Follow-up candidates: knot edit saves an editor-written CRLF file as a ticket with only updated; per-file parse errors from show, delete and document commands do not name the file; delete passes over a keyed document with no ticket field.
