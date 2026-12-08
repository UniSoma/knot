---
id: kno-01m9bj9ykgfs
title: 'knot create --description refuses a # or ## line inside a fenced code block'
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T19:32:50.928327166Z'
updated: '2026-12-08T21:23:30.875140886Z'
closed: '2026-12-08T21:02:23.171955235Z'
tags:
- cli
- settled
acceptance:
- title: A `# ` or `## ` line inside a fenced code block in `--description`, `--design` or note content is accepted by `create`, `update` and `add-note`, and the ticket file holds it verbatim
  done: true
- title: An unfenced `## ` line is still refused with the current message
  done: true
- title: '`update --description` and `--design` on a body whose section holds a fenced `## ` line replace the whole section and leave the fence intact'
  done: true
- title: Tests cover the repro on this ticket; any help text change ships in the same commit; `bb test` and `clj-kondo --lint src test` pass
  done: true
- title: '`--description`, `--design` and note content that end with a fence still open are refused by `create`, `update` and `add-note` with a message of their own, and no file is written'
  done: true
- title: '`check`''s reserved- and duplicate-section warnings and `update --body`''s reserved-heading refusal ignore a `## ` line inside a fenced code block'
  done: true
links:
- kno-01m9bnjrjm92
- kno-01m9bnjrzz99
- kno-01m9bp7v37bq
- kno-01m9brmjn910
- kno-01m9brmjxwtx
---

## Description

`knot create --description` (also `--design`, `update --description/--design`, and `add-note`) refuses any line starting with `# ` or `## `, even inside a fenced code block. Quoting a shell script with a comment, or `knot prime` output with its `## Project` heading, fails with:

    knot create: --description contains the heading "# a shell comment": a section ends at the next ## line, so headings inside a section must be ### or deeper. Use update --body to write whole sections.

Found by the follow-up ticket agent, which had to indent prime's `## Project` lines and a shell comment to get them in (record-only entry 10). This ticket has the same problem: the heading-shaped lines below are indented by two spaces.

The guard is not the only fence-unaware piece. `section-region` in `src/knot/cli.clj` ends a section at the next `^## ` line with no fence tracking, and `ticket/section-breaking-heading` (used by `validate-no-section-headings!`) matches H1/H2 lines the same way. A body written with `update --body` that holds a fenced `## ` line is split by the next `update --description`: the new description replaces everything up to the fenced line, leaving the rest of the fence (closing backticks included) behind as a stray section. So relaxing the guard alone would trade a refusal for silent corruption; the guard and the section splitter need the same fence rule.

Side note: the guard refuses H1 (`# `) too, though only `## ` ends a section.

### Repro (knot 0.16.0 at 2d5cbfc, 2026-12-08)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
knot create "fence" -d "$(printf '%s\n' '```sh' '# a shell comment' 'echo hi' '```')"      # exit 1, refused
knot create "fence" -d "$(printf '%s\n' '```' '## Project' '```')"                       # exit 1, refused
knot create "fence" -d "$(printf '%s\n' '```' '### Project' '```')"                      # ok
knot add-note <id> "$(printf '%s\n' '```' '# c' '```')"                                 # exit 1, refused
```

The splitter half, on the ticket the third call created:

```sh
knot update <id> --body "$(printf '%s\n' '  ## Description' '' '```' '  ## Project' 'foo' '```' '' 'tail line')"   # without the two-space indent
knot update <id> --description "new desc"
```

The file now reads (indent added here):

~~~
  ## Description

new desc

  ## Project
foo
```
tail line
~~~

### Decisions

Settled by the user on 2026-12-08 ("1. (a) 2. (a) 3. (a) 4. (a)", answering the four questions of the previous refine):

- Fence rule is CommonMark's: a line opening with three or more ```` ``` ```` or `~~~` starts a fence, and only a line of the same character at the same or greater length closes it.
- An unfenced `# ` line stays refused with the current message. Allowing it is kno-01m9bnjrjm92.
- One fence-aware line scanner in `knot.ticket` serves the write guard (`section-breaking-heading`) and every section reader: `body-sections`, `notes-region` and `duplicate-sections` in ticket.clj, `section-region` in cli.clj and in acceptance.clj.
- The section reader in `emacs/knot.el` stays out of this slice; it is kno-01m9bnjrzz99.

Settled by the user on 2026-12-08 ("15. (a)", answering the question the second refine raised):

- `--description`, `--design` and note content whose fence is still open at the end of the fragment are refused, with an error message of their own, so every section keeps its fences closed inside itself. Not accepted with the fence running on into the next section, and knot does not append the closing fence. No new `check` warning for unclosed fences already stored; that stays out of this slice.

The second refine found a seventh fence-unaware reader, `reserved-sections` in ticket.clj (used by `update --body` and `check`). It falls under the shared scanner of the third decision above, beside `body-sections`, `notes-region`, `duplicate-sections` and the two `section-region`s.

Assumed (third refine, 2026-12-08):

- A fence opens on a line of three or more backticks or tildes indented at most three spaces, as CommonMark allows; a backtick fence's info string holds no backtick. It closes on a line of the same character, at least as long, indented at most three spaces, with only whitespace after. A heading still counts only at column 0, as `body-heading-pat` reads it today.
- A fragment can trip both refusals. The heading refusal is checked first and keeps its message; the open-fence refusal names the input and the line that opened the fence, in the same style: `<label> opens a code fence at "<line>" that it does not close: a section must close its own fences. Add the closing fence.`
- `update --body` takes no open-fence refusal (decision 15 names the three fragment inputs). An open fence in a whole body runs to the end of the body, as CommonMark reads it.
- The help `:notes` and flag text for `create`, `update` and `add-note` say that a `## ` line inside a fenced code block does not end the section and that a fragment must close its fences, in the same commit.

Door sweep:

- Rule: a fragment written into one section (`--description`, `--design`, note content) is refused when it holds an H1 or H2 line outside a fenced code block, or when it ends with a fence still open. `update --body` is refused when it holds a reserved heading outside a fence.
- Doors: `create -d/--design` and `update -d/--design` (`validate-no-section-headings!` in cli.clj); `add-note` by argument, stdin and editor, all through `resolve-note-content` into the same check; `update --body` through `validate-no-reserved-sections!`, which reads `reserved-sections`. The `--summary` and `--note` of `status`, `close`, `start` and `update --status` append a note through `plan-status` and the update path with no section check at all: outside this slice, see the class sweep.
- The fix reads only the lines of the fragment or body. It costs one pass over those lines, the same order as the regex scans it replaces; no asset is bounded.
- Trust: nothing in the fragment beyond its lines. Boundary: CLI argument, stdin or editor text into the ticket file. The check stays in `validate-no-section-headings!` in cli.clj, over the shared scanner in `knot.ticket` (decision 3). The scanner makes the guard and every reader agree on what a heading is; the refusals stay checks, since refusing is the rule.
- Refused-case tests: an unfenced `## ` line through `create -d`, `update --design` and `add-note` (regression, green today); an open fence through `create -d`, `create --design`, `update -d`, `update --design` and `add-note` (red today, since today they are accepted); a reserved heading outside a fence in `update --body` (regression). All run against a temp-dir project.

Class sweep:

- Class: every place knot finds the `## ` or `# ` lines of a ticket body or a fragment by matching lines one at a time, with no notion of a fenced code block.
- Search `rg -n '\^##|\(\?m\)\^#|body-heading-pat' src`: `body-heading-pat` with `body-sections`, `reserved-sections` and `duplicate-sections`, `notes-region`, and `section-breaking-heading-pat` in ticket.clj; `section-region` in cli.clj and acceptance.clj. All **in**, through the shared scanner of decision 3; `check`'s reserved- and duplicate-section warnings and `show --json` sections follow from them.
- Search `rg -n 'starts-with\?[^)]*"#' src`: `strip-editor-comments` in main.clj. **To file**, filed as kno-01m9bp7v37bq.
- `emacs/knot.el` section reader and its `^## Description` search at line 3703: **out**, kno-01m9bnjrzz99 (decision 4).
- Search `rg -n 'append-note' src`: the `--summary` / `--note` path in `plan-status` and `update --status` appends a note with no section check. **To file**: adding a refusal to a door that has none is a new rule, not this slice's mechanism.
- Line patterns inside one section, `bullet-line-pat` in acceptance.clj (legacy `## Acceptance Criteria` migration) and the note-header pattern in `latest-note-content`: **out**, below the ticket bar. Each needs a fenced line of exactly that shape inside that section.

## Notes

**2026-12-08T21:02:22.912262884Z**

Proposed amendment (land review, 2026-12-08): decision 15's "every section keeps its fences closed inside itself" holds only for the three fragment inputs. `update --body`, `knot edit` and the `--summary`/`--note` of status transitions can still store an open fence, after which `update -d/--design` and `add-note` append a new section inside the fence and exit 0. Options: refuse an open fence in `--body` and the `--summary`/`--note` path too, or refuse a sectional write into a body that ends inside a fence. Left for the user; the code meets every criterion as written.

**2026-12-08T21:02:23.171955235Z**

Fenced code blocks no longer end a section. One CommonMark fence scanner in knot.ticket serves the write guard and every section reader (body-sections, reserved-sections, duplicate-sections, notes-region, and section-region for update and the AC migration). --description, --design and note content that leave a fence open are refused with their own message. Help text for create, update and add-note says so. Gate: bb gate passed.
