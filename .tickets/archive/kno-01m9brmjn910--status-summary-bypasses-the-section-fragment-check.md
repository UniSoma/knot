---
id: kno-01m9brmjn910
title: Run the section fragment check on --summary and refuse sectional writes onto an open fence
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T21:23:30.600816605Z'
updated: '2026-12-09T15:12:42.243150601Z'
closed: '2026-12-09T14:22:39.776840975Z'
tags:
- cli
- settled
links:
- kno-01m9bj9ykgfs
- kno-01m9dntar4b3
acceptance:
- title: 'close, status <id> <terminal>, update --status <terminal> and defer exit 1 and write nothing when --summary carries a # or ## line outside a fence or leaves a fence open'
  done: true
- title: On a stored body that ends inside an open fence, update --description, update --design, add-note and a transition with --summary exit 1 and write nothing, with the section surfaces' open-fence message
  done: true
- title: update --body and a transition without --summary still succeed on a body with an open fence
  done: true
- title: Under --json each new refusal is an invalid_argument envelope
  done: true
- title: knot help, the check-open-fence docstring and the skill's json.md describe the refusals, and .claude/skills/knot/ is regenerated
  done: true
---

## Description

Status transitions that take `--summary` (`close`, `status <id> <terminal>`, `update --status <terminal>`, `defer`) append it to `## Notes` without the section fragment check `add-note` runs. An unfenced `#`/`##` line or a code fence left open is stored as is: the `##` line opens a sibling section, and an open fence swallows every section written after it. They run the same check `add-note` runs and refuse, exit 1, before any write.

A second door, folded in at the user's request: a stored body can already end inside an open fence, after `knot edit`, a hand edit or a merge (`knot check` warns `open_fence`). On such a body `update --description`, `update --design` and `add-note` exit 0 today: `--description` deletes everything after the fence, and `--design` and the note land inside it. A transition's `--summary` lands inside it the same way. Each of these refuses, exit 1, before any write, with the open-fence message the section surfaces already use. `update --body` and `knot edit` stay open, so the fence can still be closed, and a transition without `--summary` writes no section and still succeeds.

Together: no sectional write lands on an open fence or produces one.

There is no `--note` flag on any transition in 0.16.0 (`--note` is an unknown option on `start` and `status`), so `--summary` is the only transition surface.

### Repro (knot 0.16.0 at e28adc5, 2026-12-08)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
B=$(knot create b -d desc --json | jq -r .data.id)
C=$(knot create c -d desc --json | jq -r .data.id)
D=$(knot create d -d desc --json | jq -r .data.id)
knot add-note $B "$(printf '%s\n' x '## Sneaky')"                                    # exit 1, refused
knot add-note $B "$(printf '%s\n' x '```')"                                         # exit 1, refused
knot status $B closed --summary "$(printf '%s\n' done '## Stray')"                   # exit 0
knot show $B --json | jq -c '.data.sections | keys'                                  # ["description","notes","stray"]
knot update $C --status closed --summary "$(printf '%s\n' done '```' 'open fence')"  # exit 0, Notes ends inside an open fence
knot defer $D --summary "$(printf '%s\n' later '# H1')"                              # exit 0
knot check                                                                           # ok
```

### Decisions

Settled by the user (2026-12-09, answer "(a)" to question 5, "can't we fold this fix here?", in ~/wikis/knot/mandates/2026-12-09-refine-land-bugs-report.md):

- Fold the stored-open-fence door into this ticket: `update -d`, `update --design` and `add-note` refuse (exit 1, before any write, with the message the section surfaces already use) when the stored body already has a code fence left open.

Assumed:

- Reuse `validate-section-fragment!` and `validate-closed-fences!` in `src/knot/cli.clj` (from kno-01m9brmjxwtx, knot@9fd1974); no new validator. The stored-body refusal is `validate-closed-fences!` over the stored body with its own label, so its message keeps the section surfaces' wording.
- The transition check lives in `plan-status`, which `status`, `close`, `reopen`, `start` and `defer` all go through, ahead of the gates: a refused call writes nothing, and `defer` over several ids refuses them all before the first write. `update-cmd` runs the same check itself when `--status` and a non-blank `--summary` are given.
- Only a write that would land is checked: a blank `--summary`, `update --summary` without `--status`, and blank `add-note` content (a no-op) skip the stored-body check. `update --description ""` still rewrites the body by dropping a section, so it is checked.
- No new ex-data key or JSON code: the refusals carry `:offending-heading` or `:open-fence`, which every handler already maps to `invalid_argument` under `--json` and to a `knot …: <message>` line on stderr, exit 1.
- Surfaces: `knot help check`'s `open_fence` note, `add-note`'s help note and `check-open-fence`'s docstring become false and are rewritten; the help notes of the commands taking `--summary` and the skill's `references/json.md` `invalid_argument` row name the new refusals; `.claude/skills/knot/` is regenerated with `knot skill install`. `CONTEXT.md` stays as is: what it says stays true.

Door sweep:

- Rule: a sectional write, text written into one `## ` section of a stored body, is refused when the text would end the section or leave a fence open, or when the stored body already ends inside an open fence.
- Doors: `close --summary`, `status <id> <terminal> --summary`, `update --status <terminal> --summary`, `defer --summary` (one or many ids), `update --description`, `update --design`, `add-note` (text argument, stdin and editor all resolve to one content string before the check). `update --body` is the whole-body surface with its own fence check, and stays open on a stored open fence as the remedy; `knot edit` hands the whole file to an editor and is out, `knot check` warns after it.
- Class sweep. Class: every command path that writes text into, or replaces, one `## ` section of a stored ticket body. Searches: `rg -n "append-note|replace-section|update-body|build-body|section-region" src/knot` and `rg -n "store/save!" src/knot`. Hits: `plan-status` (append-note) **in**; `update-cmd` (append-note for `--summary`, `update-body` to `replace-section` for `-d`/`--design`) **in**; `add-note-cmd` **in**; `create-cmd`/`build-body` **out**, it builds a new body with no stored one and already checks its fragments; `acceptance/migrate-ticket` via `migrate-ac-cmd` **out**, a one-shot migration that only removes a legacy section and writes no caller text; the `store/save!` calls in `dep`, `undep`, `link`, `unlink`, `delete --cascade` and the create parent edge **out**, frontmatter only; `edit-cmd` **out**, whole-file editor as above.
- Untrusted input the fix reads: the `--summary`, note, `--description` and `--design` text, and the stored body.
- Cost: one linear fence scan of the text and of the stored body per written ticket; `defer` scans each named ticket once.
- 1, trust: nothing about the text's headings or fences, nor about the stored body's fences. 2, boundary: CLI argument, stdin or editor into a ticket file under the tickets dir. 3, check: in the `src/knot/cli.clj` command functions beside the existing fragment checks (`plan-status`, `update-cmd`, `add-note-cmd`), before any save. 4, mechanism: a check, not a mechanism. Refusing in `ticket/append-note`/`replace-section` or in `store/save!` would make the class impossible, but `save!` also serves `update --body` and `knot edit`, which must stay able to close a fence; named as information only.
- Refused-case tests: one per door, asserting exit or `ex-data` and an unchanged file: `##`, `#` and open-fence `--summary` on `close`, `status`, `update --status` and `defer`; a stored open fence under `update -d`, `update --design`, `add-note` and `close --summary`; plus a regression that `update --body` closes a stored fence and a summary-less `close` succeeds on one.

## Notes

**2026-12-09T14:22:39.776840975Z**

Transitions taking --summary (close, status, update --status, defer) now run add-note's section fragment check and refuse before any write. update -d, update --design, add-note and a transition's --summary refuse a stored body that already ends inside an open fence; update --body (also with a transition) and a summary-less transition stay open. Help notes, json.md invalid_argument row, the skill copy and CHANGELOG say so. bb gate passed.
