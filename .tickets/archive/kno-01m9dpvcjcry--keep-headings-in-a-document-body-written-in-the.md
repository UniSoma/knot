---
id: kno-01m9dpvcjcry
title: 'Keep # headings in a document body written in the editor'
status: closed
type: bug
priority: 3
mode: afk
created: '2026-12-09T15:30:45.451838066Z'
updated: '2026-12-09T15:38:25.033770385Z'
closed: '2026-12-09T15:38:25.033770385Z'
tags:
- cli
- settled
links:
- kno-01m9bp7v37bq
acceptance:
- title: 'knot document add with the body from the editor stores every line the user wrote, a # Heading and a ## Section outside a fence included'
  done: true
- title: 'knot document replace with the body from the editor stores every line the user wrote, a # Heading and a ## Section outside a fence included'
  done: true
- title: The header lines knot writes into the document editor file do not reach the body when left as written
  done: true
- title: 'The add-note editor keeps its header and drops unfenced # lines as it did at bf0e6e4'
  done: true
- title: knot help document add and knot help document replace say the editor keeps every line but its own header, and CHANGELOG records the fix
  done: true
---

## Description

`knot document add` and `knot document replace`, when the body comes from `$VISUAL`/`$EDITOR`, drop every line that starts with `#` outside a code fence, so a markdown `# Heading` or `## Section` written in the editor never reaches the document. The document commands reuse the add-note editor, which reads each such line as a comment. A document body is opaque: the argument and stdin layers keep it verbatim, and `knot help document add` says the ticket-body heading rules do not apply to it.

After the fix, a body written in the editor reaches the document with every line the user wrote, headings included. Only the header lines knot itself writes at the top of the editor file are removed. The add-note editor keeps its header and its comment rule.

Found during kno-01m9bp7v37bq.

### Repro (knot 0.16.0 at bf0e6e4, 2026-12-09)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
T=$(knot create Owner --json </dev/null | jq -r .data.id)
printf '%s\n' '#!/bin/sh' "printf '# Design\\n\\nSome prose.\\n\\n## Details\\n\\nMore.\\n' >> \"\$1\"" > ed.sh && chmod +x ed.sh
EDITOR=$PWD/ed.sh VISUAL= script -qec "knot document add $T --title Spec" /dev/null </dev/null
cat .tickets/docs/$T/*.md   # body is "Some prose." and "More."; "# Design" and "## Details" are gone
```

`knot document replace <doc> --title Spec --type other` through the same editor loses the same two lines.

### Decisions

Settled by the user (2026-12-09, "File and refine/land Q6 and Q7", approving the direction relayed with it: "document bodies are meant to be opaque; file it as a bug"):

- The document editor path removes none of the user's lines. Only the add-note editor keeps reading unfenced `#` lines as comments.

Assumed:

- The document commands get their own editor-fn in `knot.main`, beside `editor-fn-for-note`; `document-body-opts` uses it. `editor-fn-for-note`, `editor-header` and `strip-editor-comments` stay as they are, so the add-note header and its comment rule do not change. The temp-file-and-spawn steps the two editor-fns share may move into one private helper.
- The document editor tells its header from the body by exact text, not by a comment marker: it writes a fixed header line, the context line (`# Adding a document to <id>.` / `# Replacing document <id>.`) and a blank line, and on return removes those two header lines only when the file still starts with them as written (line endings `\n` or `\r\n`), then one blank line after them if present. A file that does not start with them is the body whole. Any other line, `#` or not, fenced or not, is body.
- The fixed header line says what happens and no longer says `#` lines are ignored, for example `# knot removes these two lines; everything below them is the document body.`
- The rest of the file is returned verbatim, trailing newline included; the old path dropped it through `split-lines`/`join`. A blank result is still a valid empty document, as today.
- Tests drive the document editor-fn with `spawn-editor!` redefined to a fn that appends to the temp file, so no TTY is needed: an appended `# Design` and `## Details` survive; the header lines left as written do not reach the body; an edited header line stays in the body. `document-body-input-layers-test` keeps covering the argument and stdin layers.
- Surfaces: `knot help document add`'s opacity note and a `knot help document replace` note say the editor keeps every line but its own header; CHANGELOG gets an Unreleased Fixed line. `knot prime`, the skill's sources, README and CONTEXT.md say nothing about the document editor, so they stay; `knot skill install` is re-run only if a skill source moves.

Door sweep: the change widens what enters the document store through one door; it adds no refusal.

- Rule: a document body enters the store as the user wrote it, whichever layer it arrives by; only knot's own editor header is removed.
- Doors: the text argument and stdin (verbatim today, covered by `document-body-input-layers-test`), the editor on `document add` and the editor on `document replace` (the fix).
- What the fix reads from untrusted input: the temp file's text after the editor exits. Cost: one file read, as today.
- 1. Trusted: nothing; the body gets no structural check, as for the other layers. 2. Boundary: editor temp file to document file. 3. Where: the document editor-fn in `knot.main`. 4. Mechanism: the header is written and removed by the same fn, by exact text, so no user line can match a comment rule.
- Refused-case tests: none, no door refuses. Regression: the argument and stdin layers keep a body verbatim (existing test).

Class sweep:

- Class: every editor path whose returned text knot post-processes before it stores it.
- Searches: `rg -n "editor-fn-for-note|strip-editor-comments|remove-unfenced-lines" src` — `add-note-handler`, `document-body-opts` (used by `document-add-handler` and `document-replace-handler`), `strip-editor-comments`; `rg -n "editor-fn" src` adds `editor-fn-for-edit` (`knot edit`); `rg -n -i "document" emacs/knot.el` (knot.el document buffers).
- Mechanism: a document-only editor-fn whose header is removed by exact text. Class-wide alternative, information only: one exact-header rule for both editors, which would change the add-note header and comment rule.
- `document add` editor: in. `document replace` editor: in.
- `add-note` editor: out — a note lands inside a ticket body, where knot's section rules apply and the `#` comment convention is documented in its header; the settled direction covers documents only.
- `knot edit`: out — it opens the ticket file itself and post-processes nothing.
- knot.el document buffers: out — they only render `document show`; knot.el writes no document body.

## Notes

**2026-12-09T15:36:44.824938750Z**

Proposed amendments from the landing review (not applied): (1) the header is matched byte for byte, so an editor that adds a UTF-8 BOM or trailing blanks to the header lines leaves both header lines in the body; tolerating a leading BOM and trailing [ \t]* per header line would close that, but the Decision says 'as written'. (2) The class sweep's reason for leaving knot.el out is wrong: knot.el does write document bodies (knot-capture-commit / knot-document--write for document-add and document-replace) but sends them on stdin unchanged, which keeps them verbatim, so the outcome (out) stands.

**2026-12-09T15:38:25.033770385Z**

document add and document replace now open the editor through their own editor-fn, which removes only the two header lines it writes (when left unchanged) and the blank line after them, so # and ## lines in a document body survive; the add-note editor is unchanged. Tests: knot.main-test (editor path with spawn-editor! redefined), a help-test pin on the new notes; help notes and CHANGELOG updated; bb gate passed.
