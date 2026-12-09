---
id: kno-01m9dwh0qkm2
title: migrate-ac drops acceptance criteria already in frontmatter
status: closed
type: bug
priority: 3
mode: afk
created: '2026-12-09T17:09:57.106115935Z'
updated: '2026-12-09T18:45:19.520911620Z'
closed: '2026-12-09T18:45:19.520911620Z'
tags:
- cli
- settled
links:
- kno-01m9dntar4b3
acceptance:
- title: migrate-ac on a ticket with frontmatter criteria and a legacy section keeps every frontmatter criterion with its done state and appends the legacy entries after them
  done: true
- title: A legacy entry whose title matches a frontmatter criterion is not added a second time
  done: true
- title: A ticket with no frontmatter criteria migrates exactly as before
  done: true
- title: The migrate-ac help notes and CHANGELOG say legacy items join the existing criteria
  done: true
---

## Description

`knot migrate-ac` replaces the acceptance criteria already in a ticket's frontmatter with the list from its legacy `## Acceptance Criteria` body section. The existing criteria are lost, and the run still reports the ticket as migrated with exit 0.

Found by the skeptic on kno-01m9dntar4b3 (knot@bf0e6e4). Reproduced on main at 1a4f0d9 and again at 6c0a70a.

### Repro

In a fresh project:

1. `knot create repro`
2. `knot update <id> --add-ac keepme`
3. Append to the ticket body:

   ```
   ## Acceptance Criteria

   - [ ] legacy-one
   - [x] legacy-two
   ```

4. `knot migrate-ac`

### Observed

`Migrated 1 ticket (0 unchanged, 1 total).`, exit 0. Frontmatter `acceptance` is now only `legacy-one` (open) and `legacy-two` (done). `keepme` is gone, and the legacy section is stripped from the body, so nothing on disk holds it anymore.

### Expected

`keepme` survives the migration. The legacy items are added to the existing frontmatter criteria rather than replacing them.

### Decisions

- The merge lives in `acceptance/migrate-ticket`, the one function that builds the migrated ticket; `migrate-ac-cmd` and its counts, `skipped` list, exit codes and JSON shape stay as they are.
- The migrated list is the frontmatter criteria first, in their order and `done` state, then the legacy entries in section order.
- A legacy entry whose title exactly matches a frontmatter criterion is dropped, and the frontmatter entry keeps its `done` state, as `--add-ac` skips a title already present (`apply-ac-adds`). Legacy entries are not deduped among themselves: with no frontmatter criteria the result is the same as today.
- A ticket whose legacy entries all match frontmatter titles still counts as migrated: its body section is stripped and nothing is lost.
- The `migrate-ac` help `:notes` gains one sentence saying legacy items join the existing criteria; the `migrate-ticket` docstring says the same. CHANGELOG gets a Fixed line. `json.md` and `knot prime` need no change: no shape or command moves.
- Tests: `acceptance_test` covers the merge, the dedupe and the no-frontmatter case at the function; one CLI test drives the repro end to end (frontmatter written with `--add-ac`, legacy section hand-written to the file, since `--body` refuses that heading).

Class sweep:

- **Class**: a write that sets a ticket's frontmatter `:acceptance` list from another source when the ticket may already hold criteria, replacing the list instead of merging into it.
- **Search**: `rg -n ":acceptance" src/knot/*.clj`, read for every `assoc` of `:acceptance`.
- **Mechanism**: merge into the existing list at the site. A shared "append criteria" helper used by both `apply-ac-adds` and `migrate-ticket` would make the class one function; not adopted, the two have different inputs (titles vs `{:title :done}` entries).
- **Siblings**:
  - `acceptance.clj` `migrate-ticket` (`assoc frontmatter :acceptance parsed`): **in**, the ticket's case.
  - `cli.clj` create path (`build-frontmatter` `:acceptance`, `from-titles`): **out**, a new ticket has no prior criteria.
  - `cli.clj` `apply-ac-adds`: **out**, already appends and keeps existing entries.
  - `cli.clj` `apply-ac-removes`, the `--ac` flip and `apply-ac-retitle`: **out**, they edit the existing list in place by design.
  - No other command lifts a body section into frontmatter (`rg -n -i "migrat|lift" src/knot/*.clj`): `legacy_documents_section` is a manual fix.

## Notes

**2026-12-09T18:45:19.520911620Z**

migrate-ac now appends a ticket's legacy Acceptance Criteria items after the criteria already in frontmatter instead of replacing them; an item whose title a frontmatter criterion already carries is skipped and that criterion keeps its done state. Tests in acceptance_test and cli_test, help note and CHANGELOG Fixed line.
