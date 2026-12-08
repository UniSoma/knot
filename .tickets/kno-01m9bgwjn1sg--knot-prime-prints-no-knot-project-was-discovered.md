---
id: kno-01m9bgwjn1sg
title: knot prime prints "No Knot project was discovered" when one ticket is corrupt
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T19:08:04.129098771Z'
updated: '2026-12-08T19:08:04.129098771Z'
tags:
- prime
- triage
acceptance:
- title: '`knot prime` in an initialised project with one unparseable ticket file does not print the no-project primer; its output says the project was found and names the file that failed to parse'
  done: false
- title: '`knot prime --json` in that project prints a JSON envelope, not the text primer'
  done: false
- title: '`knot prime` in a directory with no project prints the same output as today'
  done: false
- title: A test covers the repro on this ticket for text and `--json`; any JSON shape change is carried on the help and skill surfaces in the same commit; `bb test` and `clj-kondo --lint src test` pass
  done: false
---

## Description

In an initialised project where one ticket file has frontmatter that does not parse, `knot prime` prints the no-project primer: "No Knot project was discovered from the current directory. Run `knot init`…", prefix empty, live 0, archive 0, exit 0. The `--json` flag is dropped too: `knot prime --json` prints the same text primer, not an envelope. An agent whose SessionStart hook runs `knot prime` is told the project does not exist and may run `knot init`.

Likely cause (not verified beyond reading): the prime branch in `knot.main` wraps the whole command in `(catch Exception _ (cli/prime-cmd {:project-found? false} {}))`, with the comment that SessionStart safety means prime must never exit non-zero. A parse failure from loading the corpus lands in that catch, which renders the no-project primer with empty opts, so `:json?` is lost.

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

### Open questions

- Degrade or fail: render the primer from the tickets that parse plus a notice naming the bad file, or exit with an error as `ls` does? The catch exists to keep a SessionStart hook from breaking the session.
- Exit code in this case, given the SessionStart contract.
- `--json` shape: `ok:false` with an error code such as `frontmatter_parse_error`, or `ok:true` with a field listing unparseable files? A JSON shape change moves the help and skill surfaces in the same commit (ADR 0017).
- Should the catch-all keep the parsed `--json` flag for any other unexpected failure, so prime never answers `--json` with text?
- In or out: `ls` and `show` of an unrelated good ticket failing on one corrupt file.
