---
id: kno-01m9eq4w3g2v
title: A partial id matching an unparseable ticket file resolves to the other match
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-10T00:55:10.704669210Z'
updated: '2026-12-10T01:07:01.845993568Z'
closed: '2026-12-10T01:07:01.845993568Z'
tags:
- review
- pre-release
- settled
acceptance:
- title: 'A partial id matching a healthy ticket and an unparseable id-named ticket file is ambiguous: close exits 1 and writes nothing; show --json returns ambiguous_id listing both ids'
  done: true
- title: A test reproducing the wrong-ticket resolution fails before the fix and passes after
  done: true
- title: An unrelated unparseable file still leaves commands about other tickets working, with one warning (the existing end-to-end test passes)
  done: true
- title: The resolve-id docstring and the CHANGELOG entry on unparseable files describe the new behaviour
  done: true
- title: With a file not named for an id present, an id matching only an unparseable id-named file fails with that file's parse error, not ticket not found
  done: true
---

## Description

A partial id that matches a healthy ticket and an unparseable ticket file resolves to the healthy ticket, and the command writes to it with exit 0. Pre-release review 2026-12-10, finding M2 (wip/reviews/pre-release-2026-12-10/verify.md, confirmed; skeptic.md M2). Shared cause with R1 and L2: skipping unparseable files shrinks a set that decides uniqueness.

Repro: tickets A and B share the prefix P; A's frontmatter is corrupt. `knot close P` warns "skipped unparseable ticket file <A>" and closes B, exit 0. `knot show P --json` returns B. Before d39aecb the same call exited 1 and wrote nothing.

After the fix, an unparseable ticket file whose name is a knot-shaped id still competes, under that filename id, when a command resolves an id:

- Several matches at the winning layer, one or more unparseable: the id is ambiguous. The command exits 1 and writes nothing; the message names the unparseable file and points at `knot check`; `--json` prints `ambiguous_id` with every candidate id.
- The unparseable file is the only match (the lookup read every ticket because some file is not named for an id): the command fails with that file's parse error, as it already does when every file is named for an id, instead of "ticket not found".
- No unparseable match: unchanged. The unrelated file is skipped with one stderr warning.

Every command that takes an id gets this through the one resolver, including the lenient `dep`/`link` targets, which still throw on an ambiguous id.

### Decisions

- User, 2026-12-10T00:55Z (approved): "fix now": in resolve-id's fallback (src/knot/store.clj ~520-529), an unparseable file whose filename matches the input counts as a candidate, so the id is ambiguous instead of resolving to the healthy ticket.
- The change lives in `knot.store/resolve-id`'s fallback; the fast filename path (`resolve-from-filenames`) already sees unparseable files and is unchanged.
- The fallback parses each file once: the unparseable files come from the same parse pass that yields the tickets, with the existing once-per-process skip warning kept.
- Only an id-shaped filename makes an unparseable file a candidate; a corrupt `notes.md` stays invisible, since nothing tells what id it held (verify.md M2 residual).
- An unparseable candidate carries its filename id, so a corrupt file named for an id a healthy file also holds makes that id ambiguous too.
- The ambiguous error keeps `:kind :ambiguous` and `:candidates` (so every `ambiguous_id` envelope path in `knot.main` carries it unchanged); its message names the unparseable path(s).
- A lone unparseable hit rethrows its parse error, following the filename path's convention.
- Tests: a store-level test for the resolver cases and an end-to-end case in `unparseable-ticket-skipped-end-to-end-test` (close by a shared partial id exits 1, files unchanged; show --json is ambiguous_id). Both fail before the fix.
- Surfaces: no command, flag or JSON shape changes (`ambiguous_id` exists), so help and skill are untouched; the unreleased CHANGELOG entry on unparseable files and the resolve-id docstring are amended.

Door sweep: rule: an id resolves only when no unparseable id-named file also matches at the winning layer. Doors: every id-taking command reaches `resolve-id` (directly, via `try-resolve-id`, `cli`'s not-found wrapper, `main/resolve-ids` for `--parent`/`--closure`/`--component` and prime `--parent`); `resolve-from-filenames` already refuses (single corrupt hit throws, several fall back); `holding-paths` takes a resolved full id (M1, separate remedy). Untrusted input: the typed id and the filenames on disk. Cost: none added; one parse pass as before. Trust: an unparseable file's filename as its claimed id. Boundary: files on disk into the resolver. Check lives: `resolve-id` fallback. Mechanism: unparseable files enter the candidate set, so uniqueness cannot be decided over a set shrunk by skipping.

Class sweep: every place that decides an id is unique, or absent, from a corpus read that drops unparseable files.
- Searches: `grep -n "parse-skipping\|load-all\b\|resolve-id\|winning-layer" src/knot/*.clj`; `grep -n "parse-or-skip\|load-all-docs\|resolve-doc" src/knot/store.clj`.
- Mechanism: count an unparseable file as a candidate under its filename id at the site. Class-wide alternative (information): a reporting load shared by every uniqueness or safety check.
- `resolve-id` fallback: in.
- `try-resolve-id`, `cli` resolve wrappers, `main/resolve-ids`: in, through `resolve-id`.
- `resolve-from-filenames`: out, sees every file by name and throws on a corrupt single hit.
- `resolve-doc` over `load-all-docs`/`parse-or-skip` (store.clj): to file; a partial document id matching a corrupt document file resolves to the other match, silently, pre-existing since 25bb6c8; the user's decision names resolve-id only.
- `resolve-doc-by-type` over `load-docs-for`: out, `load-docs-for` throws on a corrupt file.
- `load-all` in `plan-status`, `delete-cmd`, `dep` cycle check (open-children, referrer, cycle guards): out, findings R1/L2, a separate remedy that needs the user (reverses decision Q2(a)).
- `holding-paths`: out, takes a full id; finding M1, a separate remedy.

## Notes

**2026-12-10T01:07:01.845993568Z**

resolve-id's fallback now counts an unparseable ticket file named for an id-shaped id as a candidate under that id: a partial id it shares with a healthy ticket throws ambiguous_id naming the file and writes nothing; as the only match it throws the file's parse error. New store and end-to-end tests failed before the fix. CHANGELOG and CONTEXT.md amended. Follow-up candidate, not filed: resolve-doc over load-all-docs skips an unparseable document file the same way.
