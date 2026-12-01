---
id: kno-01m8qeak8q5w
title: Retitle an acceptance criterion in place with update --ac --retitle
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-30T23:58:29.143714674Z'
updated: '2026-12-01T00:11:52.750139345Z'
closed: '2026-12-01T00:11:52.750139345Z'
tags:
- acceptance
- settled
acceptance:
- title: '`knot update <id> --ac <n> --retitle "new"` replaces criterion n''s title in place: same position, same done state, ordinals of other criteria unchanged.'
  done: true
- title: The selector accepts an exact title as well as an ordinal, with the same resolution rules as `--ac` flips.
  done: true
- title: '`--ac <n> --retitle "new" --done` (and `--undone`) applies the retitle and the flip in one write.'
  done: true
- title: '`--retitle` with zero or more than one `--ac` exits 1 with nothing written.'
  done: true
- title: Retitling to another criterion's exact title exits 1 with nothing written; retitling to the current title exits 0 and changes nothing.
  done: true
- title: 'Apply order add → retitle/flip → remove is documented and covered: a retitle can target a criterion added in the same call.'
  done: true
- title: '`--json` mode reports the failures above in the standard error envelope.'
  done: true
- title: '`knot update --help` documents `--retitle`, and the all-digits-title note points to it.'
  done: true
- title: Bundled skill source and installed copy updated with the retitle route; `bb test` passes the skill-sync check.
  done: true
- title: CHANGELOG [Unreleased] entry under Added.
  done: true
- title: Unit and integration coverage for the happy path and each refusal; `bb test` and `clj-kondo --lint src test` clean.
  done: true
---

## Description

Rewording an acceptance criterion today takes `--add-ac "new" --remove-ac <n>`. That saves in one write, but the criterion moves to the end of the list, comes back unchecked, and every ordinal after it shifts. Ordinals are what `knot show` prints and what agents pass to `--ac`, so a reword can quietly point a later `--ac 3 --done` at a different criterion. The help for `update` already says to "rename" a criterion with an all-digits title, but the only way to do that is `knot edit`.

Add an in-place retitle to `knot update`. The criterion keeps its position and its done state.

## Design

Settled in a grilling session (2026-11-30):

- **Shape:** `knot update <id> --ac <selector> --retitle "<new title>"`. The selector is the existing `--ac` one (1-based ordinal or exact title). `--retitle` is a verb on it, like `--done`/`--undone`, so `--ac 2 --retitle "…" --done` rewords and checks in one call.
- **Exactly one `--ac`:** `--retitle` with zero or several `--ac` values exits 1 and writes nothing.
- **Done state kept.** If the new wording changes what is accepted, the caller adds `--undone` in the same call.
- **Title stays unique:** retitling to another criterion's exact title exits 1 and writes nothing, matching `--add-ac`'s exact-title idempotence. Retitling to the criterion's own current title is a no-op (exit 0). A title selector matching several criteria (possible only through hand edits) exits 1.
- **Apply order:** add → retitle and flip (one step, one selector) → remove. `--add-ac "x" --ac <last> --retitle "y"` retitles the criterion just added. A `--remove-ac` naming the old title in the same call finds nothing and exits 1.
- **Out of scope:** insert-at-position and reordering criteria.
- **JSON shape unchanged:** the envelope is still the post-mutation ticket.
- **Surfaces move in the same commit (ADR 0017/0019):** `update` help (the `--retitle` flag, the `--ac` description and `:notes`; the "Rename it to address it by name" note now names `--retitle`), the skill source under resources/knot/skill/ plus `knot skill install` (the "retitle" routing row), the show provenance comment for the acceptance section if it lists write flags, and CHANGELOG [Unreleased].

## Notes

**2026-12-01T00:00:01.655489090Z**

Design decisions settled by the user in conversation ("Agree to all", Jonas, 2026-11-30).

**2026-12-01T00:11:52.516966166Z**

AC 5: a no-op retitle leaves the criteria unchanged; the save still bumps `updated`, as every `knot update` save does (same as an idempotent --add-ac). Assumed beyond Design: a blank --retitle is refused, following --add-ac's blank-reject. The ticket's 'same resolution rules as --ac flips' criterion holds for ordinal/title reading; the Design's refusal of an ambiguous title selector applies to retitle only.

**2026-12-01T00:11:52.750139345Z**

knot update --ac <sel> --retitle "<title>" rewords one acceptance criterion in place: position and done state kept, so other ordinals don't move. Exactly one --ac (ordinal or exact title); composes with --done/--undone in the same write; runs with the flip in the apply order add -> flip and retitle -> remove. Refuses (exit 1, nothing written, invalid_argument under --json) a title another criterion holds, an ambiguous title selector, a blank title, and zero or several --ac. Help (--retitle flag, --ac desc, apply-order and all-digits notes, example), skill routing row and writes.md guidance, and CHANGELOG moved in the same commit.
