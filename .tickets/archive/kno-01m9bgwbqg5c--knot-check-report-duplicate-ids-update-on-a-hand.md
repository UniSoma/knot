---
id: kno-01m9bgwbqg5c
title: 'knot check: report duplicate ids; update on a hand-renamed ticket writes a second file'
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T19:07:57.040009886Z'
updated: '2026-12-09T01:25:56.497490192Z'
closed: '2026-12-08T21:43:33.367015381Z'
tags:
- check
- triage
- settled
acceptance:
- title: '`knot check` reports each id held by more than one ticket file, live or archive, and names the path of every file holding it'
  done: true
- title: Repro 2 on this ticket (a copy under a knot-shaped name) reports the duplicate; so does the state Repro 1 leaves after its `update`
  done: true
- title: '`knot check --help` notes and the skill source carry the new code, `knot skill install` regenerates `.claude/skills/knot/` in the same commit, and CHANGELOG `[Unreleased]` has an entry'
  done: true
- title: Tests cover both repros; `bb test` and `clj-kondo --lint src test` pass
  done: true
- title: 'Repro 1: `update` on the hand-renamed ticket refuses with an error naming the file and the rename to `<id>--<slug>.md`, and writes no file; `edit` and `delete` on it refuse the same way'
  done: true
- title: A write to an id held by more than one file (Repro 2, the state Repro 1 left, a live and an archive copy) refuses and changes no file
  done: true
- title: '`show` on an id held by two files names that id once in its ambiguous-id message'
  done: true
links:
- kno-01m9be44r3hv
---

## Description

`knot check` has no rule for two ticket files holding the same frontmatter id, and `knot update` on a ticket whose file was hand-renamed writes a second file with that id instead of updating the first.

Id-addressed writes find a ticket's file by name: `store/find-by-id-glob-all` matches `<id>.md` or `<id>--*.md`. A file renamed to `alpha.md` is not found, so `update` writes a new `<id>.md` (no slug) beside it. From then on `ls` lists the ticket twice and `show` reports the id as ambiguous against itself. Since knot@e040ebd (kno-01m9be44r3hv), `filename_id_mismatch` reports the renamed file, before and after the update, but no check reports the two files sharing an id. A plain copy under a knot-shaped name (`<id>--gamma-copy.md`) produces no issue at all.

Found by the landing agent of kno-01m9be44r3hv; its Decisions record the update reproduction as the reason `filename_id_mismatch` is an error.

### Repro 1: hand-renamed file, then update (knot@e040ebd, 2026-12-08)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@"; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "Alpha"; knot create "Beta"          # Alpha is kno-01m9bgrshxfw in this run
mv .tickets/kno-01m9bgrshxfw--alpha.md .tickets/alpha.md
knot check
knot update 01m9bgrshx --add-tag hot --json | jq -c '{ok, id: .data.id, tags: .data.tags}'
ls .tickets; grep -H '^id:' .tickets/*.md
knot check --json; knot ls; knot show 01m9bgrshx; echo "exit $?"
```

Observed (`$S` is the scratch directory):

```
$ knot check      # before the update
error  filename_id_mismatch  kno-01m9bgrshxfw  alpha.md is not named <id>--<slug>.md for ticket kno-01m9bgrshxfw | path=$S/.tickets/alpha.md
1 issues (1 errors, 0 warnings) — scanned: live=2 archive=0

$ knot update 01m9bgrshx --add-tag hot --json | jq -c ...
{"ok":true,"id":"kno-01m9bgrshxfw","tags":["hot"]}

$ ls .tickets; grep -H '^id:' .tickets/*.md
alpha.md
kno-01m9bgrshxfw.md
kno-01m9bgrsqwtj--beta.md
.tickets/alpha.md:id: kno-01m9bgrshxfw
.tickets/kno-01m9bgrshxfw.md:id: kno-01m9bgrshxfw          # the new file carries the tag; alpha.md does not
.tickets/kno-01m9bgrsqwtj--beta.md:id: kno-01m9bgrsqwtj

$ knot check --json   # after the update: still only the rename, nothing about the duplicate
{"schema_version":1,"ok":false,"data":{"issues":[{"severity":"error","code":"filename_id_mismatch","ids":["kno-01m9bgrshxfw"],"path":"$S/.tickets/alpha.md","message":"alpha.md is not named <id>--<slug>.md for ticket kno-01m9bgrshxfw"}],"scanned":{"live":3,"archive":0,"docs":0}}}

$ knot ls
kno-01m9bgrshxfw  open  2  hitl  task  0d  0  0  0  Alpha
kno-01m9bgrshxfw  open  2  hitl  task  0d  0  0  0  Alpha
kno-01m9bgrsqwtj  open  2  hitl  task  0d  0  0  0  Beta

$ knot show 01m9bgrshx
knot: ambiguous id 01m9bgrshx: kno-01m9bgrshxfw, kno-01m9bgrshxfw
exit 1
```

### Repro 2: copy under a knot-shaped name

```sh
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "Gamma"                               # kno-01m9bgsds1x0 in this run
cp .tickets/kno-01m9bgsds1x0--gamma.md .tickets/kno-01m9bgsds1x0--gamma-copy.md
knot check --json; knot ls
```

Observed:

```
{"schema_version":1,"ok":true,"data":{"issues":[],"scanned":{"live":2,"archive":0,"docs":0}}}     [exit 0]
kno-01m9bgsds1x0  open  2  hitl  task  0d  0  0  0  Gamma
kno-01m9bgsds1x0  open  2  hitl  task  0d  0  0  0  Gamma
```

### Decisions

Settled by the user (2026-12-08, answering the refine's questions 10-13 with "10. (a) 11. (a) 12. (a) 13. (a)"):

- Every id-addressed write (`update`, `start`, `close`, `status`, `add-note`, `dep`, `link`, and the rest) on a ticket whose file is not named for its id refuses with an error that points at the rename. It does not write the file in place under its hand-made name, and it does not rename the file as part of the write.
- New `knot check` code `duplicate_id`, severity error: one issue per id, listing the path of every file holding it. A live file and an archive file with the same id report under the same code.
- A write to an id held by more than one file refuses. It does not pick the first match or the newest file.
- `ls` stays as it is. `show`'s ambiguous-id message lists each id once, so a duplicate no longer reads as ambiguous against itself.

Assumed (refine, 2026-12-08):

- One public locator in `knot.store` returns the one file holding an id. It takes the files named for the id (`<id>.md`, `<id>--*.md`, live and archive) plus every ticket file whose name is not named for an id-shaped id and whose frontmatter id is the id (only those files are parsed). One file named for the id: that path. One file not named for it: throws, naming the path and the rename to `<id>--<slug>.md`. More than one file: throws, naming every path. No file: nil.
- `store/save!` calls the locator before it writes, so every write through it refuses as above; with nil it writes a new file as today. `delete` and `edit` call the locator instead of `find-existing-path`, so they refuse the same way instead of failing on a nil path.
- `save!`'s trailing sweep that deleted every other file holding the id goes: decision 3 refuses that state instead of keeping one copy. The single-file location self-heal (a closed ticket in the live directory, an open one in the archive) stays. The `straggler sweep` comments in `knot.doc` and `knot.store` that name it are reworded or dropped.
- `ambiguous!` lists each candidate id once, in the message and in `candidates`. When two files hold one id, the message says that id is held by more than one file and that `knot check` lists them. The error stays `ambiguous_id`.
- The refusals are `ex-info`s with their own `:kind`. Under `--json` they reach each handler's existing fallback, `invalid_argument`; no new error code. Without `--json` the handler prints `knot <cmd>: <message>` and exits 1.
- Failure order: a refusal stops the save that meets it before that save writes. A command that writes several tickets (`link`, `unlink`, a cascade, `create --link`) keeps the saves it already made, as it does for any other failure mid-command today; `create` still rolls back and `delete --cascade` still prints its breadcrumb.
- `duplicate_id` is a whole-corpus check beside `dep_cycle` and `duplicate_doc_id`: an `ids` filter does not narrow it. It follows `duplicate_doc_id`'s shape: `ids [id]`, the paths in the message, no `path` key.
- Surfaces (ADR 0017): a `duplicate_id` row in the check-code table of `resources/knot/skill/references/json.md`; a `knot check --help` note for `duplicate_id`, and the `filename_id_mismatch` note reworded, since an update no longer leaves a second file but refuses until the file is renamed; `knot skill install` regenerates `.claude/skills/knot/`; one CHANGELOG `[Unreleased]` entry.
- Cost: each save lists the live and archive directories once and parses only the files not named for an id-shaped id. Not bounded by a check; measure `update <partial> --add-tag --json` on proj-5000 at landing and record it beside kno-01m9be44r3hv's 144 ms.

Door sweep:

- Rule: a write to ticket id X proceeds only when exactly one file holds X and that file is named for X.
- Doors: every `store/save!` caller (`update`, `start`, `status`, `close`, `reopen`, `defer`, `undefer` and their cascades, `dep`, `undep`, `link`, `unlink`, `add-note`, `create`'s reciprocal `--link`, `delete --cascade`'s referrers, `migrate-ac`); `edit`; `delete`.
- Class sweep: below.
- Untrusted input the fix reads: the names in the two ticket directories, and the frontmatter of each file not named for an id-shaped id.
- Cost one caller can make: one directory listing per save, plus one parse per file not named for an id-shaped id, which `filename_id_mismatch` reports one by one.
- Trusts: a file named for id-shaped id Y holds Y (the known limit kno-01m9be44r3hv recorded; `filename_id_mismatch` and `duplicate_id` report a breach).
- Boundary: the ticket directories on disk, into a ticket write.
- Check lives in the store locator, which `save!`, `edit` and `delete` call.
- Mechanism: a check, not a mechanism. The class-wide alternative, an id-to-path index, was ruled out by the user on kno-01m9be44r3hv; parsing every file on each write undoes that ticket's speed-up.
- Refused-case tests: `save!` with the one holder misnamed, with two files named for the id, with a live and an archive copy, and with a named file plus a misnamed one, each asserting the `:kind` and that no file changed; CLI `update` on Repro 1 (refused, no new file) and on Repro 2 (refused, both files unchanged); CLI `edit` and `delete` on a misnamed ticket; `show` on Repro 2 naming the id once.

Class sweep:

- Class: a write addressed to one ticket id that finds the ticket's file by its name.
- Search: `rg -n "find-existing-path|find-all-paths|store/save!|store/delete!|store/load-one" src`.
- Mechanism: the locator refusal at each write (default). Class-wide alternative, for information: an id-to-path index; ruled out by the user on kno-01m9be44r3hv.
- `store/save!` and its 20 callers in `cli.clj`: in, through `save!`.
- `cli/edit-cmd` (`find-existing-path`, then the editor): in.
- `cli/delete-cmd` (`find-existing-path`, then `store/delete!`): in.
- `store/load-one` / `find-existing-path`: out, reads; a write after a `load-one` that returned nil reaches `save!`, which refuses.
- `store/save-new!`: out, it mints a fresh id.
- `store/save-doc!`, `delete-doc!`: out, documents resolve by frontmatter id and write the `:path` they resolved, so a renamed document is written in place and two files with one document id are already refused as ambiguous and reported as `duplicate_doc_id`.
- A second file named for another id-shaped id but holding X: out, the known limit recorded on kno-01m9be44r3hv; `knot check` reports it under both codes.

## Notes

**2026-12-08T21:32:42.178949979Z**

Amendment (proposed at landing, for the user to confirm): the Decisions say the refusals reach each handler's existing fallback, `invalid_argument`. That holds for update, start, close, status, reopen, defer and link. add-note, dep, delete and edit have no --json fallback for an unclassified error: under --json they print nothing on stdout and the `knot: <message>` line on stderr, exit 1, as for any other unclassified error today. The code keeps each handler's existing fallback, as the Decision's main clause says; json.md's invalid_argument row names only the commands that use it.

**2026-12-08T21:32:42.300839757Z**

Measured at landing on a generated 5000-ticket project (scratchpad, every file knot-shaped): `update <full id> --add-tag x --json` through `bb -cp src:resources -m knot.main`, 3 wall runs each: fixed point 522fffb 195/248/265 ms, this change 266/256/248 ms. The extra directory listing per save is inside the run-to-run noise at this size.

**2026-12-08T21:39:02.811642536Z**

Correction to the amendment note above: undefer and unlink also route the refusal to invalid_argument (json.md's row now names them). Also, without --json, close, status, reopen, add-note, edit and delete print `knot: <message>`, not `knot <cmd>: <message>` as the Decisions say; that is each handler's existing prefix, unchanged. Second amendment (made at landing, against the assumed locator lines): the cold skeptic showed a ticket renamed to another id's knot-shaped name was invisible to the locator, so update wrote a second file and delete hit a nil path, against decision 10. When no file named for the id holds it, the locator now parses every ticket file before answering nil, so that rename refuses too; a second copy under another id's name beside a correctly named file is still seen only by knot check. load-one now reads through the same locator, so unlink's second ticket and delete --cascade's referrers refuse instead of skipping a write or writing a stray file; find-existing-path and find-all-paths are gone.

**2026-12-08T21:43:33.367015381Z**

Every ticket write now locates its file through store/ticket-file and refuses, writing nothing, when the file holding the id is not named for it (pointing at the rename) or when more than one file holds the id; load-one, edit and delete use the same locator, and save!'s sweep that deleted extra copies is gone. knot check reports duplicate_id (error, live and archive, every path in the message), and show's ambiguous-id message names a duplicated id once. A copy named for a different knot id beside the correctly named file is seen only by knot check. Surfaces: check --help notes, json.md check-code and invalid_argument rows, skill copy regenerated, CHANGELOG.

**2026-12-09T01:25:56.497490192Z**

The user accepted the amendments noted on this ticket ("21. (a)", user, 2026-12-08): the read-every-file lookup for id-shaped renames (the locator parses every ticket file before answering nil when no file named for the id holds it) and load-one's refusal through the same locator; and add-note, dep, delete and edit keeping their existing --json error handling instead of invalid_argument.
