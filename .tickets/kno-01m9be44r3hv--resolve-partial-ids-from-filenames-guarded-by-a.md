---
id: kno-01m9be44r3hv
title: Resolve partial ids from filenames, guarded by a full-scan fallback
status: open
type: task
priority: 2
mode: hitl
created: '2026-12-08T18:19:46.307674101Z'
updated: '2026-12-08T18:19:46.307674101Z'
tags:
- perf
acceptance:
- title: A partial id resolves from filenames and parses only the matched file when every ticket file is named `<id>--<slug>.md` or `<id>.md`; exact, full-prefix and suffix-prefix layers, not-found and ambiguous outcomes match the full scan
  done: false
- title: When any ticket file is not named for an id, or the matched file's frontmatter id differs from its filename id, resolution falls back to the full frontmatter scan
  done: false
- title: 'A test covers the reproduced hazard: two tickets share a prefix and one file is hand-renamed; resolving the shared prefix reports `ambiguous_id`, as the full scan does, instead of returning the other ticket'
  done: false
- title: A new `knot check` rule reports each ticket file not named for an id and each file whose filename id disagrees with its frontmatter id; help and the skill source carry the new code and `knot skill install` regenerates `.claude/skills/knot/` in the same commit
  done: false
- title: '`store/resolve-id` of a partial id on proj-5000 takes under 20 ms in-process (from about 460 ms); `update <id> --add-tag --json` on proj-5000 runs under 250 ms wall (from about 580 ms)'
  done: false
- title: Read commands on proj-5000 print output byte-identical to knot@32b8500; `bb test` and `clj-kondo --lint src test` pass
  done: false
---

## Description

`store/resolve-id` turns a partial id into a ticket by parsing every ticket file, live and archive, and filtering on frontmatter `:id`: about 460 ms at 5000 tickets for every command that takes an id. Knot names every ticket file `<id>--<slug>.md` (or `<id>.md` when the slug is blank, see `store/ticket-path`), so the filenames already carry the ids.

Resolve the partial id against the filenames instead, with the same three layers (exact id, prefix of the full id, prefix of the post-prefix part) and the same not-found and ambiguous outcomes, then parse only the matched file and confirm its frontmatter id equals the id in its filename. The investigation prototype took resolution from 121 ms to 1.8 ms at 1500 tickets.

The guard: filename lookup is only safe while every ticket file is named for its id. If any ticket file in the live or archive directory is not named `<id>--<slug>.md` or `<id>.md`, or the matched file's frontmatter id disagrees with its filename, resolution falls back to today's full frontmatter scan. Without the guard a hand-renamed file goes missing from the lookup: with two tickets sharing a prefix and one file renamed, the full scan reports `ambiguous_id` while an unguarded filename lookup silently returns the other ticket (reproduced by the investigation).

A new `knot check` rule flags any ticket file whose name does not follow the pattern, and any file whose filename id disagrees with its frontmatter id, so the user learns why lookups slowed down and can fix the name. Per ADR 0017 the new check code goes on the surfaces where check codes are catalogued (help notes and the bundled skill's references), regenerated with `knot skill install` in the same commit.

Out of scope: an index or cache file, skipping archive parsing.
