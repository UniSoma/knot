---
id: kno-01m9bgwjn1sg
title: knot prime prints "No Knot project was discovered" when one ticket is corrupt
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T19:08:04.129098771Z'
updated: '2026-12-08T21:20:37.099884047Z'
closed: '2026-12-08T21:20:37.099884047Z'
tags:
- prime
- triage
- settled
acceptance:
- title: '`knot prime` in an initialised project with one unparseable ticket file does not print the no-project primer; its output says the project was found, counts the tickets that parse, names the file that failed to parse, and exits 0'
  done: true
- title: '`knot prime --json` in that project prints `ok:true` with `data.project.found` true and `data.project.parse_errors` holding `{path, message}` for the bad file; exit 0'
  done: true
- title: '`knot prime` in a directory with no project prints the same output as today'
  done: true
- title: A test covers the repro on this ticket for text and `--json`; any JSON shape change is carried on the help and skill surfaces in the same commit; `bb test` and `clj-kondo --lint src test` pass
  done: true
- title: '`knot prime --json` whose run fails for any other reason (such as an unresolvable `--parent`) prints the no-project JSON envelope, not text; exit 0'
  done: true
links:
- kno-01m9bqhg82f2
---

## Description

In an initialised project where one ticket file has frontmatter that does not parse, `knot prime` prints the no-project primer: "No Knot project was discovered from the current directory. Run `knot init`…", prefix empty, live 0, archive 0, exit 0. The `--json` flag is dropped too: `knot prime --json` prints the same text primer, not an envelope. An agent whose SessionStart hook runs `knot prime` is told the project does not exist and may run `knot init`.

Cause (checked in the code at 9a6234b): the prime branch in `knot.main` wraps the whole command in `(catch Exception _ (cli/prime-cmd {:project-found? false} {}))`, with the comment that SessionStart safety means prime must never exit non-zero. `cli/prime-cmd` loads the corpus with `store/load-all`, which throws on the first file that does not parse; that failure lands in the catch, which renders the no-project primer with empty opts, so `:json?` is lost.

Found by the landing agent of kno-01m9be44r3hv; not caused by that change.

### Repro (knot@e040ebd, 2026-12-08)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@"; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "Good one"; knot create "Will be corrupt"
printf -- '---\nid: [unclosed\ntitle: "broken\n---\nbody\n' > .tickets/*--will-be-corrupt.md
knot prime; echo "exit $?"
knot prime --json; echo "exit $?"
knot check; knot ls; echo "exit $?"
```

Observed (`$S` is the scratch directory):

```
$ knot prime            # (## headings indented here to fit the ticket body) same output for knot prime --json; all on stdout, nothing on stderr
No Knot project was discovered from the current directory. Run `knot init`
in the project root to create a `.knot.edn` config and `.tickets/` directory
before issuing other Knot commands.

  ## Project

prefix: 
live: 0
archive: 0

  ## Ready
exit 0

$ knot check
error     frontmatter_parse_error  —    frontmatter parse error at $S/.tickets/kno-01m9bgrr2q00--will-be-corrupt.md: while parsing a flow sequence ...
1 issues (1 errors, 0 warnings) — scanned: live=2 archive=0     [exit 1]

$ knot ls
knot: while parsing a flow sequence
 in 'reader', line 1, column 5:
    id: [unclosed
...                                                               [exit 1]
```

For comparison, `knot prime --json` in a directory with no project prints `{"schema_version":1,"ok":true,"data":{...,"project":{"found":false,"prefix":"","live_count":0,"archive_count":0},...}}`. Also seen in the same project: `knot show <good-ticket-id>` fails with the same YAML error, exit 1.

### Decisions

Settled by the user (2026-12-08, "6. (a) 7. (a) 8. (a) 9. (a)", answering the open questions of the earlier refine):

- Degrade, don't fail: when some ticket files do not parse, `knot prime` renders the primer from the tickets that parse (project found, real prefix and counts) plus a notice naming each file that failed and its parse message; not an error exit as `ls` gives.
- Exit 0 in that case, keeping the SessionStart contract that `prime` always exits 0.
- `--json` stays `ok:true` and gains `data.project.parse_errors: [{path, message}]`; not `ok:false` with `frontmatter_parse_error`. The help and skill surfaces carry the new field in the same commit (ADR 0017).
- `--json` is parsed before the catch-all, so the catch-all's fallback honours it and `prime --json` never answers with text for any other unexpected failure.
- Out of scope: `ls` and `show <good-id>` failing on one unrelated corrupt file; filed as kno-01m9bqhg82f2.

Assumed (refine, 2026-12-08):

- Prime loads the corpus tolerantly through a new `knot.store` function beside `load-all` over the same `ticket-files` listing, returning the parsed tickets and `{:path :message}` for each file that failed; `load-all` keeps throwing for every other caller. It sits at the filesystem boundary that owns `load-all`; `knot.check/scan`'s own tolerant loader stays as it is (it also loads documents and counts by directory).
- Live, archive and deferred counts cover the tickets that parsed; a failed file is counted only in `parse_errors`.
- `parse_errors` paths are absolute, as ADR 0016 and `knot check` give them; `message` is the parser's whole message.
- `data.project.parse_errors` is present whenever `found` is true (`[]` when every file parses) and absent on the no-project envelope, so that output stays as today.
- Text: when any file failed, a notice right after `## Project` names each path with the first line of its message and points at `knot check`; with no failures the text primer is unchanged.
- The catch-all's `--json` comes from a scan of the raw argv for the `--json` token, made before any parsing that can throw; the fallback stays the no-project primer, rendered as JSON when that token is present.
- `prime-handler`'s and `prime-cmd`'s docstrings, the prime help `:notes`/exit-code text if made false, and the `prime` row of `resources/knot/skill/references/json.md` (then `knot skill install`) move in the same commit.

Class sweep:

- Class A: a corpus read that throws on one unparseable ticket file and so takes down a command whose output does not depend on that file. Search: `rg -n "store/load-all " src` hits `prime-cmd` (in: the tolerant load above), `show-cmd`, `view-cmd` (ls/ready/blocked/closed) (to file: already filed as kno-01m9bqhg82f2 by the user's decision), and `plan-status`, `dep-cmd`, `delete-cmd`, `update-cmd`, `dep-tree-cmd` (to file: same class as kno-01m9bqhg82f2 but outside its title; whether to widen it is left to the user). `load-all-docs-meta` (prime's document read) is out: it already skips an unparseable document via `parse-or-skip`.
- Class B: a degrade-on-failure fallback that drops flags it parsed. Search: `rg -n "catch Exception|catch Throwable" src/knot/main.clj src/knot/cli.clj`. `prime-handler` is in. The others (`link-handler`, `unlink-handler`, `check-handler`, `info-handler`, `schema-handler`, `-main`, `cli/create-cmd`, `cli/delete-cmd`, `cli/parse-instant-ms`, `cli/read-skill-md`) are out: none renders a fallback answer; they exit with an error, which json.md documents may reach stderr even under `--json`, or return nil for an optional value.
- Mechanism: the per-site fix above. The class-wide one (a tolerant `load-all` for every command) is kno-01m9bqhg82f2's design, not this slice's.

## Notes

**2026-12-08T21:20:37.099884047Z**

knot prime loads the corpus with store/load-all-reporting, so a ticket file that does not parse is left out and named under ## Unparseable tickets, or in data.project.parse_errors [{path, message}] under --json; exit 0. The catch-all reads --json from raw argv first, so its no-project fallback answers --json with JSON. Help notes and json.md (prime row, path table) carry the new field. Follow-up kno-01m9bqhg82f2 covers ls/show.
