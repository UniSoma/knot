---
id: kno-01m9bgwj8zqk
title: 'knot check: warn on a ticket file whose name is not knot-shaped'
status: closed
type: task
priority: 3
mode: afk
created: '2026-12-08T19:08:03.742303420Z'
updated: '2026-12-09T19:20:55.497026708Z'
closed: '2026-12-09T19:20:55.497026708Z'
tags:
- check
- perf
- triage
- settled
acceptance:
- title: '`knot check` reports a ticket file, live or archive, whose filename id part is not shaped like a knot id, naming its path, at warning severity, even when the name agrees with its frontmatter id'
  done: true
- title: The repro on this ticket (`notes.md` holding id `notes`) reports the new issue; a project whose ticket files are all knot-named reports none
  done: true
- title: '`knot check --help` notes and the skill source (`resources/knot/skill/references/json.md`) carry the code, `knot skill install` regenerates `.claude/skills/knot/` in the same commit, and CHANGELOG `[Unreleased]` has an entry'
  done: true
- title: A test covers the repro; `bb test` and `clj-kondo --lint src test` pass
  done: true
- title: 'The issue''s message names the file, says it turns filename id lookup off for every ticket in the project, and gives the fix: rename the file to `<id>--<slug>.md` when its frontmatter id is knot-shaped; otherwise give the ticket a knot-shaped id, update the tickets that reference it, and name the file for the new id, because renaming alone leaves a hand-made id that `filename_id_mismatch` then reports'
  done: true
- title: A project whose ticket ids are all hand-made gets one warning per ticket file; `knot check` still exits 0 when only warnings fire
  done: true
- title: Check test fixtures whose tests the new warning reaches use knot-shaped ids instead of hand-made ones
  done: true
links:
- kno-01m9be44r3hv
---

## Description

Since knot@e040ebd (kno-01m9be44r3hv), `store/resolve-id` answers a partial id from filenames only while every ticket file, live and archive, is named `<id>--<slug>.md` or `<id>.md` with an id part shaped like a knot id. One file that is not, such as a hand-made `notes.md` holding id `notes`, sends every partial-id lookup in the project back to the full frontmatter scan (about 16 ms against about 460 ms at 5000 tickets, measured on kno-01m9be44r3hv). Writes pay too: `store/ticket-file` parses every file whose name is not knot-shaped on each write.

`filename_id_mismatch` fires only when the filename's id part differs from the frontmatter id, so `notes.md` holding id `notes` passes `knot check` with no issue, and nothing tells the user why lookups slowed down.

After this ticket, `knot check` reports each ticket file, live or archive, whose filename id part is not shaped like a knot id (`<prefix>-` and 12 lowercase base32 characters) as a new warning, one issue per file, carrying its `path`. The message says the file turns filename id lookup off for the whole project and how to fix it. A file whose frontmatter id is knot-shaped is fixed by renaming it to `<id>--<slug>.md`. A file whose frontmatter id is hand-made (`notes`) is not: renamed alone, its new name disagrees with its id and `filename_id_mismatch` fires, so the message tells the user to give the ticket a knot-shaped id, update the tickets that reference the old one, and name the file for the new id. Exit codes are unchanged: a warning does not make `knot check` exit 1.

### Repro (knot@e040ebd, 2026-12-08)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@" </dev/null; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "First"; knot create "Second"
cat > .tickets/notes.md <<'EOF'
---
id: notes
title: Hand-made notes ticket
status: open
type: task
priority: 2
mode: hitl
created: '2026-12-08T19:00:00Z'
---

hand-made
EOF
knot check; knot check --json
```

Observed: `knot check: ok — scanned: live=3 archive=0` [exit 0] and `{"schema_version":1,"ok":true,"data":{"issues":[],"scanned":{"live":3,"archive":0,"docs":0}}}`, while a probe of `store/resolve-from-filenames` for First's partial id goes from a hit before `notes.md` to nil after it.

### Decisions

Settled by the user (2026-12-09T19:09Z, "All as recommended"), answering the open questions this ticket carried:

1. "A new issue code, not a warning form of filename_id_mismatch: one code, one severity."
2. "One issue per offending file, like every other check issue."
3. "Yes, warn a project whose ids are all hand-made too."
4. "Convert the check test fixtures with hand-made ids to knot-shaped ids."
5. "No stderr notice from resolve-id on fallback; knot check is enough."

Assumed:

- The code is `filename_not_id_shaped`, severity `warning`, with `ids [<frontmatter id>]` and `path`.
- The rule lives in a new per-ticket validator in `knot.check` beside `check-filename-id`, added to `per-ticket-validators`. It reads the id part with `store/filename-id` and tests it with `ticket/id-shaped?`, the same two functions `store/resolve-from-filenames` guards on, so check and lookup cannot disagree on what turns the fast path off. No new seam or interface.
- It fires whenever the filename id part is not id-shaped, whether or not the name agrees with the frontmatter id, as criterion 1 says. A hand-renamed `notes.md` holding `kno-01abc0000001` therefore draws both `filename_id_mismatch` (error) and this warning; renaming it to its id clears both.
- Like `check-filename-id`, it skips a ticket with no `:id` or no `:path`; `missing_required_field` already names that file.
- The message branches on whether the frontmatter id is id-shaped: shaped, "rename it to `<id>--<slug>.md`"; not shaped, "give the ticket a knot-shaped id, update the tickets that reference it, and name the file for the new id". Both name the file and say it turns filename id lookup off for every ticket in the project.
- Decision 4 covers the fixtures in `test/knot/check_test.clj` and any other test whose assertions the new warning reaches (a full issue list, `ok`, a clean-run text): their hand-made ids become knot-shaped ids. Fixtures whose tests filter by another code stay as they are.
- `knot check --help` gets a note for the code in the style of the `filename_id_mismatch` note; `resources/knot/skill/references/json.md` gets a table row and the code joins the list of codes carrying `path`; CHANGELOG `[Unreleased]` gets an Added entry.
- No door sweep: the check reports, it refuses and allows nothing.

Class sweep:

- **Class**: every ticket-file condition that makes knot's filename-addressed lookups (`resolve-id`'s filename path, `store/holding-paths` for writes) parse files beyond the one named, and whether `knot check` names it.
- **Searches**: `rg -n "id-shaped\?" src` → `store.clj` `holding-paths` (writes parse each non-id-shaped file), `store.clj` `resolve-from-filenames` (guard), `store.clj` not-found message, `check.clj` `check-filename-id` message; and the fall-through branches of `resolve-from-filenames` read in the code.
- **Mechanism**: one check issue per offending file, reusing the guard's own predicate. A class-wide mechanism would be a write-time refusal of non-knot-shaped files; the user's decision 3 keeps hand-made projects working, so that is not taken.
- **Siblings**:
  - a filename id part not id-shaped (the `resolve-from-filenames` guard, and `holding-paths` parsing such files on every write): **in**, this ticket.
  - the matched file's frontmatter id differs from its filename: **out**, already `filename_id_mismatch`.
  - more than one file holds the matched id: **out**, already `duplicate_id`.
  - the winning layer holds several files or none (a genuinely ambiguous or unknown partial id): **out**, a property of the lookup input, not of any file; the full scan is the defined answer.
  - the not-found message's `id-shaped?` call: **out**, message wording only, no lookup cost.
  - hidden files, non-`.md` files and misfiled documents: **out**, `ticket-files` excludes them, so they never turn the fast path off.

## Notes

**2026-12-09T19:20:55.497026708Z**

knot check reports each ticket file, live or archive, whose filename id part is not shaped like a knot id as filename_not_id_shaped (warning, one per file, with path). The message names the fix: rename the file when its id is knot-shaped, else give the ticket a knot-shaped id first. Check help notes, the skill's json.md, the installed skill copy and the CHANGELOG carry the code; doc-test fixtures in check_test.clj with hand-made ticket ids now use knot-shaped ones. bb gate passed.
