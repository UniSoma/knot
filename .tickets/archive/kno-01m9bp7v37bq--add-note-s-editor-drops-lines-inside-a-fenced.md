---
id: kno-01m9bp7v37bq
title: 'add-note''s editor drops # lines inside a fenced code block'
status: closed
type: bug
priority: 3
mode: afk
created: '2026-12-08T20:41:36.102961059Z'
updated: '2026-12-09T15:30:45.451838066Z'
closed: '2026-12-09T14:48:17.175809289Z'
tags:
- cli
- settled
links:
- kno-01m9bj9ykgfs
- kno-01m9dpvcjcry
acceptance:
- title: 'A # line inside a fenced code block in an editor-composed note is kept'
  done: true
- title: 'A # line outside a fence, the editor header and the context line are still dropped'
  done: true
---

## Description

`knot add-note <id>` with no text opens `$EDITOR` on a temp file whose `#` lines are comments, and drops every line that starts with `#` from what the editor saved, fenced or not. A shell comment inside a fenced code block in a note composed in the editor disappears without a warning; the same note passed as an argument or on stdin keeps it.

After this ticket the editor path drops a `#` line only outside a fenced code block, under the same CommonMark fence rule the note guard and section readers use. A `#` line inside a fence reaches the note as written. The editor header and the context line still drop, and `knot document add`/`update`, which share the editor path, get the same behavior.

Found while refining kno-01m9bj9ykgfs, which makes the CLI's section readers and write guard fence-aware but leaves this editor path alone.

### Decisions

Settled by the user (2026-12-09, answer "(a)" on ~/wikis/knot/mandates/2026-12-09-refine-land-bugs-report.md):

- The add-note editor path (`strip-editor-comments` in `src/knot/main.clj`) strips `#` lines only outside code fences, using the existing fence scanner in `knot.ticket` (added by kno-01m9bj9ykgfs, knot@9a6234b); a `#` line inside a fenced block is kept.

Assumed:

- `knot.ticket` gains one public fn that removes the lines outside a fence that a predicate matches, built on `scan-fences`, so the line and fence rules stay in one namespace; `strip-editor-comments` calls it with a starts-with-`#` predicate.
- A `#` line after a fence the user leaves open counts as fenced and is kept; the note guard then refuses the open fence, as it does for argument and stdin input.
- The editor header text says lines starting with `#` outside a code fence are ignored, so it stays true.
- Tests: `knot.ticket` unit tests for the new fn (fenced `#` kept, unfenced dropped, open fence keeps the rest); `strip-editor-comments` stays private and is covered through the new fn.
- No help, prime or skill change: no surface states the stripping rule. `docs/prd/knot-v0.md` quotes the old header as history and stays.
- Retired from the old ticket: nothing; it carried no Decisions.

Class sweep:

- Class: every path that drops or interprets a `#`-prefixed line of user-composed text line by line.
- Searches: `rg -n 'starts-with\? [a-z]+ "#"' src` → `main.clj` `strip-editor-comments` only; `rg -n '"#|#"|\^#' src` → `ticket.clj` `section-breaking-heading-pat` (already fence-aware via `scan-fences`), `body-heading-pat` (fence-aware via `body-headings`/`section-region`), the rest are regexes over ids, slugs and `##` writers; `rg -n "editor-fn-for-note" src` → `add-note-handler` and `document-body-opts`.
- Mechanism: `strip-editor-comments` goes through the fence scanner; it is the one function every editor-composed body crosses, so the default fix is also the class-wide one.
- `add-note` editor path: in.
- `document add`/`document update` editor path: in (same function).
- `section-breaking-heading`, `body-headings`, `section-region`: out, already fence-aware.
- A markdown `# Heading` outside a fence in a document composed in the editor is still dropped as a comment, though document bodies are opaque: to file, it needs its own design for the editor comment convention.

## Notes

**2026-12-09T14:48:17.175809289Z**

The editor path of add-note and document add/update now drops a # line only outside a fenced code block: knot.ticket/remove-unfenced-lines cuts lines on scan-fences offsets (each unfenced line now carries :end), and strip-editor-comments calls it, keeping its LF join. The editor header says lines outside a code fence are ignored. Tested in knot.ticket-test and through a real $EDITOR session; bb gate passed.
