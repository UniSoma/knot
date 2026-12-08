---
id: kno-01m9bgwbqg5c
title: 'knot check: report duplicate ids; update on a hand-renamed ticket writes a second file'
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T19:07:57.040009886Z'
updated: '2026-12-08T19:07:57.040009886Z'
tags:
- check
- triage
acceptance:
- title: '`knot check` reports each id held by more than one ticket file, live or archive, and names the path of every file holding it'
  done: false
- title: Repro 2 on this ticket (a copy under a knot-shaped name) reports the duplicate; so does the state Repro 1 leaves after its `update`
  done: false
- title: 'Repro 1: `update` on the hand-renamed ticket no longer leaves two files holding the same id'
  done: false
- title: '`knot check --help` notes and the skill source carry the new code, `knot skill install` regenerates `.claude/skills/knot/` in the same commit, and CHANGELOG `[Unreleased]` has an entry'
  done: false
- title: Tests cover both repros; `bb test` and `clj-kondo --lint src test` pass
  done: false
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

### Open questions

- Code name and severity for the duplicate-id rule; one issue per id listing every path, or one per file?
- Does a live file and an archived file with the same id count as a duplicate under the same code, or a different one?
- `update` on a ticket whose file is not named for its id: refuse with an error pointing at the rename, write the existing file in place under its hand-made name, or rename it to `<id>--<slug>.md` as part of the write? Which other id-addressed writes share the path (`start`, `close`, `status`, `add-note`, `dep`, `link`, …) and are they in scope?
- When a duplicate already exists, which file do writes target?
- Should `ls` and `show` change for duplicates (the ambiguous message lists the same id twice), or is `knot check` the only report?
