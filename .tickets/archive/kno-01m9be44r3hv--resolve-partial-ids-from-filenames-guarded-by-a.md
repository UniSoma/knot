---
id: kno-01m9be44r3hv
title: Resolve partial ids from filenames, guarded by a full-scan fallback
status: closed
type: task
priority: 2
mode: afk
created: '2026-12-08T18:19:46.307674101Z'
updated: '2026-12-08T19:08:03.742303420Z'
closed: '2026-12-08T18:52:01.712308819Z'
tags:
- perf
- settled
acceptance:
- title: A partial id resolves from filenames and parses only the matched file when every ticket file is named `<id>--<slug>.md` or `<id>.md`; exact, full-prefix and suffix-prefix layers, not-found and ambiguous outcomes match the full scan
  done: true
- title: When any ticket file is not named for an id, or the matched file's frontmatter id differs from its filename id, resolution falls back to the full frontmatter scan
  done: true
- title: 'A test covers the reproduced hazard: two tickets share a prefix and one file is hand-renamed; resolving the shared prefix reports `ambiguous_id`, as the full scan does, instead of returning the other ticket'
  done: true
- title: A new `knot check` rule reports each ticket file not named for an id and each file whose filename id disagrees with its frontmatter id; help and the skill source carry the new code and `knot skill install` regenerates `.claude/skills/knot/` in the same commit
  done: true
- title: '`store/resolve-id` of a partial id on proj-5000 takes under 20 ms in-process (from about 460 ms); `update <id> --add-tag --json` on proj-5000 runs under 250 ms wall (from about 580 ms)'
  done: true
- title: Read commands on proj-5000 print output byte-identical to knot@32b8500; `bb test` and `clj-kondo --lint src test` pass
  done: true
links:
- kno-01m9bgwbqg5c
- kno-01m9bgwj8zqk
---

## Description

`store/resolve-id` turns a partial id into a ticket by parsing every ticket file, live and archive, and filtering on frontmatter `:id`: about 460 ms at 5000 tickets for every command that takes an id. Knot names every ticket file `<id>--<slug>.md` (or `<id>.md` when the slug is blank, see `store/ticket-path`), so the filenames already carry the ids.

Resolve the partial id against the filenames instead, with the same three layers (exact id, prefix of the full id, prefix of the post-prefix part) and the same not-found and ambiguous outcomes, then parse only the matched file and confirm its frontmatter id equals the id in its filename. The investigation prototype took resolution from 121 ms to 1.8 ms at 1500 tickets.

The guard: filename lookup is only safe while every ticket file is named for its id. If any ticket file in the live or archive directory is not named `<id>--<slug>.md` or `<id>.md`, or the matched file's frontmatter id disagrees with its filename, resolution falls back to today's full frontmatter scan. Without the guard a hand-renamed file goes missing from the lookup: with two tickets sharing a prefix and one file renamed, the full scan reports `ambiguous_id` while an unguarded filename lookup silently returns the other ticket (reproduced by the investigation).

A new `knot check` rule flags any ticket file whose name does not follow the pattern, and any file whose filename id disagrees with its frontmatter id, so the user learns why lookups slowed down and can fix the name. Such a file is already a fault today: knot's id-addressed writes find a ticket's file by its name, so `knot update` on a hand-renamed ticket writes a second file with the same id, and `knot check` reports nothing. Per ADR 0017 the new check code goes on the surfaces where check codes are catalogued (help notes and the bundled skill's references), regenerated with `knot skill install` in the same commit.

Out of scope: an index or cache file, skipping archive parsing.

### Decisions

Settled by the user (2026-12-08, mandate relayed by the coordinator): "filename id lookup with a guard. If any ticket file is not named `<id>--slug.md`, lookups fall back to the full scan. A new `knot check` rule flags such files and any file whose name disagrees with its frontmatter id." Ruled out by the user: an index or cache file, skipping archive parsing, filename lookup without the guard.

- A public `store/filename-id` reads the id from a ticket filename: `<id>--<slug>.md` or `<id>.md`, where the id passes `ticket/id-shaped?`; anything else gives nil. `resolve-id` and the check rule both call it. The bare `<id>.md` conforms because knot writes it itself when the slug is blank (`store/ticket-path`); flagging it would make `knot check` report knot's own files.
- The ticket files are the set `load-all` reads: every `*.md` in the live and archive directories that `doc/id-of` does not claim.
- `resolve-id` lists those filenames first. When every one has a filename id, it runs the same three layers over the filename ids; on exactly one hit it parses that file and returns it if its frontmatter id equals its filename id. Every other outcome (a nonconforming filename, no hit, several hits, a mismatch) runs today's full frontmatter scan, so the not-found and ambiguous errors come from the scan unchanged. A miss therefore still costs a full scan, as does a forward ref that `try-resolve-id` keeps verbatim.
- The layer logic (exact, full-id prefix, suffix prefix, strict layer order) is one private function over ids that both paths call.
- Known limit, inside the user's design: a file hand-renamed to another id-shaped name passes the shape guard and is invisible to the filename layers unless it is the file matched; the check rule reports it.
- The check rule is one per-ticket code, `filename_id_mismatch`, severity error, carrying `path`, with two messages: the name is not `<id>--<slug>.md` or `<id>.md`, or the filename id differs from the frontmatter id. One code for both, as `terminal_outside_archive` covers both directions. Error, not warning, because the fault already corrupts data: `update` on a hand-renamed ticket wrote a second file with the same id (reproduced 2026-12-08). A ticket with no frontmatter id is skipped; `missing_required_field` reports it.
- Surfaces (ADR 0017): the check-code table and the list of codes carrying `path` in `resources/knot/skill/references/json.md`, a `knot check --help` note saying what the code means and that the fix is to rename the file, `knot skill install` to regenerate `.claude/skills/knot/`, and a CHANGELOG `[Unreleased]` entry. ADR 0016's code list is a declared snapshot and stays as it is.
- Tests: the reproduced hazard (two tickets sharing a prefix, one file renamed to a non-id name; resolving the prefix throws `:ambiguous` with both ids); the filename path for each layer; the fallback on a filename/frontmatter mismatch; and the check rule's two messages.
- The 20 ms and 250 ms bounds are measured claims, not checks the code runs: measure `resolve-id` in-process and `update <partial> --add-tag --json` through the CLI on proj-5000 at landing and record the numbers on the ticket.

Class sweep:

- Class: a lookup of one ticket or document by id that parses the whole corpus to find it.
- Search: `rg -n "load-all|load-all-docs" src`, then each caller that keeps one item.
- Mechanism: filenames first, shape guard, full-scan fallback, applied at each lookup (default). Class-wide alternative, for information: an id-to-path index file; ruled out by the user.
- `store/resolve-id`: in.
- `store/try-resolve-id`: in through `resolve-id`.
- `store/load-one`, `store/find-existing-path`: out, they already find a full id by filename glob.
- `cli.clj` `show`, `dep`, `link`, `plan-status` loading the corpus after resolving: out, they need the whole corpus for inverses and gates; loading it once per command is noted on kno-01m9b132p63h.
- `store/resolve-doc` (scans `load-all-docs` for a document id): dropped, below the ticket bar: documents are few per project and the investigation measured no cost for them.

## Notes

**2026-12-08T18:46:44.268697992Z**

Amendment (proposed at landing, for the user to confirm): the Decisions say store/filename-id returns nil unless the id part is shaped like a knot id, and that the check rule calls it. Kept literally, knot check would report every file whose id is hand-made but whose name matches it (`a.md` holding id `a`) with a false message, and 6 existing check tests with such fixtures failed. As landed, store/filename-id returns the raw `<id>` part of the name; resolve-id's guard additionally requires every part to be id-shaped (ticket/id-shaped?), so lookup behaviour is as decided; and filename_id_mismatch fires only when that part differs from the frontmatter id, with the 'is not named <id>--<slug>.md' message when the part is not id-shaped and 'is named for <other id>' when it is. A project whose ids are not knot-shaped therefore resolves by full scan without a check issue. Also: ticket-files lists the two directories with fs/list-dir instead of fs/glob (same set: non-hidden *.md), because the glob plus sort cost 30 ms of the 20 ms budget.

**2026-12-08T18:51:59.751881331Z**

Measured at landing on proj-5000 (5000 tickets): store/resolve-id of an 8-character partial id in-process 14-19 ms over 7 warm runs (41-47 ms before ticket-files moved from fs/glob to fs/list-dir; about 460 ms with the full scan). update <partial> --add-tag --json 144 ms median of 3 wall runs through bb -cp src:resources -m knot.main (707 ms on the installed knot 0.16.0). Read commands on proj-5000 are byte-identical to the installed knot, and the corrupt-ticket scratch project prints the same output and exit codes for ls, ls --json, ready, show, start and check --json.

**2026-12-08T18:52:01.712308819Z**

resolve-id answers from filenames when every ticket file is named for an id-shaped id and one file matches with an agreeing frontmatter id, else falls back to the full scan; knot check reports filename_id_mismatch (error) for a file not named for its id. resolve-id on proj-5000 went from about 460 ms to about 16 ms; update <partial> from 707 ms to 144 ms. An amendment to the filename-id Decision is noted above for the user to confirm.
