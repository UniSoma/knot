---
id: kno-01m9bj9ykgfs
title: 'knot create --description refuses a # or ## line inside a fenced code block'
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T19:32:50.928327166Z'
updated: '2026-12-08T20:30:16.249710125Z'
tags:
- cli
- triage
acceptance:
- title: A `# ` or `## ` line inside a fenced code block in `--description`, `--design` or note content is accepted by `create`, `update` and `add-note`, and the ticket file holds it verbatim
  done: false
- title: An unfenced `## ` line is still refused with the current message
  done: false
- title: '`update --description` and `--design` on a body whose section holds a fenced `## ` line replace the whole section and leave the fence intact'
  done: false
- title: Tests cover the repro on this ticket; any help text change ships in the same commit; `bb test` and `clj-kondo --lint src test` pass
  done: false
links:
- kno-01m9bnjrjm92
- kno-01m9bnjrzz99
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
