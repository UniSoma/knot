---
id: kno-01m9bnjrzz99
title: 'knot.el section reader splits on a fenced ## line'
status: closed
type: bug
priority: 3
mode: afk
created: '2026-12-08T20:30:05.823093012Z'
updated: '2026-12-09T15:00:06.060444580Z'
closed: '2026-12-09T15:00:06.060444580Z'
tags:
- emacs
- settled
links:
- kno-01m9bj9ykgfs
- kno-01m9bnjrjm92
acceptance:
- title: 'knot-capture--extract-section ignores a ## line inside a backtick or tilde fence when it ends a section, covered by an ERT test'
  done: true
- title: 'knot-capture--extract-section skips a fenced ## <Section> line that comes before the real heading, covered by an ERT test'
  done: true
- title: 'A fence closes only on the same character at the same or greater length: a shorter run or the other character leaves it open, covered by an ERT test'
  done: true
- title: 'knot-show--goto-description parks point on the real ## Description heading, not a fenced one earlier in the buffer, covered by an ERT test'
  done: true
- title: bb lint:elisp and bb test:elisp pass
  done: true
---


## Description

knot.el reads ticket sections in two places, and neither knows about fenced code blocks. The capture buffer's section reader (used to prefill the Description and Design edits) takes the first `## <Section>` line it finds and ends the section at the next `## ` line, so a `## ` line inside a fence splits the section, and a fenced `## Description` line earlier in the body is taken as the heading. The show buffer's "park point on the Description heading" step after `knot create` has the same fault: a fenced `## Description` line earlier in the buffer catches it first.

Both readers apply the CLI's CommonMark fence rule: a fence opens on a line of three or more backticks or tildes, indented at most three spaces (a backtick fence's info string holds no backtick), and closes on a line of the same character at the same or greater length, indented at most three spaces, with only whitespace after. A `## ` line inside a fence is content, never a heading. kno-01m9bj9ykgfs made the CLI readers fence-aware; the user left knot.el out of that slice and filed it here (2026-12-08).

### Decisions

Settled by the user (2026-12-09), verbatim answer "(a)" to the question in ~/wikis/knot/mandates/2026-12-09-refine-land-bugs-report.md:

- Cover the fix with ERT tests in `emacs/knot-test.el`.
- Apply the CLI's CommonMark fence rule (``` or ~~~, three or more, closed by the same character at the same or greater length) to the section reader (`knot-capture--extract-section`) and to the `^## Description` search (`knot-show--goto-description`).
- Evidence: `bb lint:elisp` (byte-compile and package-lint) and `bb test:elisp` (the ERT suite).

Assumed:

- One private helper in `emacs/knot.el` owns the fence rule; both readers call it. It mirrors the rule of `scan-fences` in `src/knot/ticket.clj`, not its code.
- The section reader skips fenced lines both when it looks for the `## <Section>` heading and when it looks for the next `## ` line that ends the section.
- A fence still open at the end of the text runs to the end (CommonMark), so a section that opens a fence and never closes it reads to the end of the body.
- Fence delimiter lines count as fenced, as in the CLI.
- Lines split on `\n` only, as the readers' current `^` anchors do.
- No change to the CLI, `knot prime`, the help topics, the skill or `emacs/README.md`: none of them describes how knot.el finds a section.

Class sweep:

- Class: every place in knot.el that finds a `## ` heading line in ticket body text by a line-anchored match.
- Searches: `grep -n '"\^##\|"## ' emacs/knot.el` and `grep -n 're-search-forward "\^\|string-match "\^\|looking-at "\^#' emacs/knot.el`.
- Mechanism: a fence-aware line scan at each reader's site (default). The class-wide alternative, one shared heading finder every reader uses, coincides here because the helper above is shared by both readers.
- `knot-capture--extract-section`, heading match `^## <Section>`: in.
- `knot-capture--extract-section`, end match `^## `: in.
- `knot-show--goto-description`, `^## Description\b`: in.
- `knot-show--render` and the relationship and documents renderers (`(insert "## ...")`): out, they write headings, they do not find them.
- `knot-show--localize-body-notes` (`knot-show--note-header-re`): out, it matches a bold instant line, not a `## ` heading, and only changes how a note header is displayed.
- Show-buffer fontification: out, markdown-mode reads fences itself.


## Notes

**2026-12-08T20:41:36.301193702Z**

emacs/knot.el:3703 belongs here too: it finds the description with a `^## Description` search with no fence tracking, so a fenced `## Description` line earlier in the body would catch it first (found by the second refine of kno-01m9bj9ykgfs, 2026-12-08).

**2026-12-09T15:00:06.060444580Z**

knot.el's section reader and its Description search now skip ## lines inside fenced code blocks (backtick or tilde, three or more, closed by the same character at the same or greater length), mirroring the CLI's fence rule. Five ERT tests in emacs/knot-test.el cover it; bb lint:elisp and bb test:elisp (60/60) pass.
