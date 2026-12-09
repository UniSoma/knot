---
id: kno-01m9dntar4b3
title: Leave a legacy Acceptance Criteria section with an open fence untouched in migrate-ac
status: closed
type: bug
priority: 3
mode: afk
created: '2026-12-09T15:12:42.243150601Z'
updated: '2026-12-09T17:09:57.106115935Z'
closed: '2026-12-09T15:22:55.294849730Z'
tags:
- cli
- settled
links:
- kno-01m9brmjn910
- kno-01m9dwh0qkm2
acceptance:
- title: 'On a ticket whose legacy ## Acceptance Criteria section holds a code fence left open, knot migrate-ac leaves the file byte-identical and still migrates every other ticket'
  done: true
- title: knot migrate-ac names each ticket it left untouched on stderr and exits 1; with none left it exits 0 as before
  done: true
- title: Under --json the data carries skipped (the left ids, [] when none) beside the counts, total == migrated + unchanged holds, and the envelope is ok:false when skipped is non-empty
  done: true
- title: knot help migrate-ac, the skill's json.md, CHANGELOG and the migrate-ac docstrings describe it, and .claude/skills/knot/ is regenerated
  done: true
---

## Description

`knot migrate-ac` lifts a legacy `## Acceptance Criteria` section into frontmatter and strips it from the body. When a code fence is left open inside that section, every `## ` line after the fence is fenced content, so the section runs to the end of the body. The migration strips all of it: every section after the open fence is deleted, and the command reports `Migrated 1 ticket` and exits 0.

After the fix, `migrate-ac` leaves a ticket whose body carries a legacy section and ends inside an open fence untouched on disk, still migrates every other ticket, names each ticket it left on stderr with the fence and the remedy (close the fence with `knot update --body` or `knot edit`, then re-run), and exits 1. With no such ticket it behaves as today and exits 0.

Found by the skeptic on kno-01m9brmjn910 (knot@7cbc395); still present on main at 01a10ae.

### Repro (knot 0.16.0 at 01a10ae, 2026-12-09)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
B=$(knot create b -d desc --json | jq -r .data.id)
F=$(ls .tickets/*.md)
printf '%s\n' '' '## Acceptance Criteria' '' '- [ ] one' '' '~~~' 'open' '' '## Design' '' 'keep me' '' '## Notes' '' 'note' >> "$F"
knot migrate-ac; echo "exit $?"   # Migrated 1 ticket (0 unchanged, 1 total). exit 0
cat "$F"                          # body is only ## Description; ## Design and ## Notes are gone
```

### Decisions

Settled by the user (2026-12-09, "File and refine/land Q6 and Q7", approving the fix direction relayed with it):

- `acceptance/migrate-ticket` leaves a body with an open fence untouched, and `migrate-ac` names those tickets and does not exit 0 silently as if it migrated them.

Assumed:

- The skip condition is a body that has a legacy section with at least one bullet (`parse-body-section` non-nil) and ends inside an open fence (`ticket/open-fence`). A fence left open before the heading fences the heading itself, so there is no section to migrate and the ticket counts as unchanged, as today.
- `migrate-ticket` returns the ticket unchanged in that case; `migrate-ac-cmd` adds `:skipped`, the sorted ids of those tickets, each also counted in `:unchanged`, so `total == migrated + unchanged` still holds. Other tickets are migrated and saved as today; nothing is rolled back.
- Exit 1 when `skipped` is non-empty, read from the user's "does not exit 0 silently". Under `--json` the data slot gains `skipped` (always present, `[]` when none) and the envelope carries `ok: false` with `data` when it is non-empty, following `knot check`'s precedent for an `ok:false` envelope that keeps its data. Plain text keeps the stdout summary line and adds one `knot migrate-ac: …` line per skipped ticket on stderr, in both modes.
- Surfaces: `knot help migrate-ac` (exit codes and a note), the skill's `references/json.md` `migrate-ac` row and its `ok`-discriminator paragraph (which calls `check` the one exception), and the docstrings of `migrate-ticket`, `migrate-ac-cmd`, `migrate-ac-handler` and `check-legacy-acceptance` ("aligned with what `migrate-ac` actually fixes") are rewritten; `.claude/skills/knot/` is regenerated with `knot skill install`. `knot prime` does not mention `migrate-ac`. `CONTEXT.md` stays: its section rule stays true. CHANGELOG gets an Unreleased line.
- `check`'s `legacy_acceptance_section` message stays as is: on such a ticket `open_fence` fires beside it and names the remedy.

Door sweep:

- Rule: `migrate-ac` refuses to strip a legacy `## Acceptance Criteria` section from a body that ends inside an open fence.
- Doors: `knot migrate-ac` (plain and `--json`) over live and archived tickets, through `cli/migrate-ac-cmd` to `acceptance/migrate-ticket`. No other caller of `migrate-ticket` or `strip-body-section` exists.
- Untrusted input the fix reads: the stored body of every ticket.
- Cost: one linear fence scan per ticket that has a legacy section.
- 1, trust: nothing about the stored body's fences. 2, boundary: ticket file on disk back into the same file. 3, check: in `acceptance/migrate-ticket`, the pure function that decides the rewrite, so the command cannot save a stripped body. 4, mechanism: a check. Making `section-region` refuse to run to the end of the body past an open fence would cover every caller, but `update --description`/`--design` and the note writers already refuse a stored open fence (kno-01m9brmjn910), so this is the last caller; named as information only.
- Refused-case tests: `migrate-ticket` returns an open-fence ticket unchanged; `migrate-ac-cmd` leaves that file byte-identical, migrates a sibling ticket in the same run and lists the id in `:skipped`; the CLI exits 1 naming the id on stderr, and `--json` emits `ok:false` with `skipped`. Regression: a run with no such ticket exits 0 with `skipped: []`.

Class sweep:

- Class: every write that removes or replaces a whole `## ` section of a stored body through a section region that an open fence extends to the end of the body.
- Searches: `rg -n "section-region|strip-body-section|replace-section|remove-section|drop-section" src/knot` and `rg -n "store/save!" src/knot`.
- Hits: `acceptance/strip-body-section` via `migrate-ticket` and `migrate-ac-cmd` **in**; `cli/replace-section` (`update -d`/`--design`) **out**, `update-cmd` already refuses a stored open fence before it (kno-01m9brmjn910); `ticket/notes-region` via `append-note` **out**, `add-note` and the `--summary` transitions refuse a stored open fence the same way; `acceptance/parse-body-section` in `check-legacy-acceptance` **out**, read-only; the other `store/save!` calls **out**, frontmatter-only or whole-body writes already swept under kno-01m9brmjn910.

## Notes

**2026-12-09T15:22:49.700915632Z**

Proposed amendment (land): the Door sweep's cost line understates the scans. migrate-ac runs the fence scan a few times per ticket (fence-blocks-migration? in migrate-ticket and again for :skipped, plus open-fence for the stderr line); still linear, one-off hidden command. Not changed in code.

**2026-12-09T15:22:55.294849730Z**

migrate-ac now leaves a ticket with a legacy Acceptance Criteria section untouched when its body ends inside an open code fence, migrates the rest, names each left ticket on stderr and exits 1; --json adds skipped ids with ok:false. Help, json.md, CHANGELOG and docstrings updated; skill copy regenerated. bb gate passed.
