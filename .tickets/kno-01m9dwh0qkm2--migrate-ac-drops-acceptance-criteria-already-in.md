---
id: kno-01m9dwh0qkm2
title: migrate-ac drops acceptance criteria already in frontmatter
status: open
type: bug
priority: 3
mode: hitl
created: '2026-12-09T17:09:57.106115935Z'
updated: '2026-12-09T17:09:57.106115935Z'
tags:
- cli
links:
- kno-01m9dntar4b3
---

## Description

`knot migrate-ac` replaces the acceptance criteria already in a ticket's frontmatter with the list from its legacy `## Acceptance Criteria` body section. The existing criteria are lost, and the run still reports the ticket as migrated with exit 0.

Found by the skeptic on kno-01m9dntar4b3 (knot@bf0e6e4). Reproduced on main at 1a4f0d9.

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
