---
id: kno-01m9bgwj8zqk
title: 'knot check: warn on a ticket file whose name is not knot-shaped'
status: open
type: task
priority: 3
mode: hitl
created: '2026-12-08T19:08:03.742303420Z'
updated: '2026-12-08T19:08:03.742303420Z'
tags:
- check
- perf
- triage
acceptance:
- title: '`knot check` reports a ticket file, live or archive, whose filename id part is not shaped like a knot id, naming its path, at warning severity, even when the name agrees with its frontmatter id'
  done: false
- title: The issue's message says the file turns filename id lookup off for the project and that renaming the file fixes it
  done: false
- title: The repro on this ticket (`notes.md` holding id `notes`) reports the new issue; a project whose ticket files are all knot-named reports none
  done: false
- title: '`knot check --help` notes and the skill source (`resources/knot/skill/references/json.md`) carry the code, `knot skill install` regenerates `.claude/skills/knot/` in the same commit, and CHANGELOG `[Unreleased]` has an entry'
  done: false
- title: A test covers the repro; `bb test` and `clj-kondo --lint src test` pass
  done: false
links:
- kno-01m9be44r3hv
---

## Description

Since knot@e040ebd (kno-01m9be44r3hv), `store/resolve-id` answers a partial id from filenames only while every ticket file, live and archive, is named `<id>--<slug>.md` or `<id>.md` with an id part shaped like a knot id. One file that is not, such as a hand-made `notes.md` holding id `notes`, sends every partial-id lookup in the project back to the full frontmatter scan (about 16 ms against about 460 ms at 5000 tickets, per the measurements on kno-01m9be44r3hv).

The check rule was loosened while landing (amendment note on kno-01m9be44r3hv): `filename_id_mismatch` fires only when the filename's id part differs from the frontmatter id, because the strict rule flagged the hand-made ids in 6 check tests' fixtures. So `notes.md` holding id `notes` passes `knot check` with no issue, and nothing tells the user why lookups slowed down. This ticket is option (b) from the landing report: a warning naming such a file.

### Repro (knot@e040ebd, 2026-12-08)

```sh
KNOT=/home/jonasrodrigues/projects/knot
knot() { bb -cp "$KNOT/src:$KNOT/resources" -m knot.main "$@"; }   # the current code, not the installed binary
S=$(mktemp -d) && cd "$S" && git init -q . && knot init --prefix kno
knot create "First"; knot create "Second"
bb -cp "$KNOT/src:$KNOT/resources" -e '(require (quote knot.store)) (let [ps (#'"'"'knot.store/ticket-files "." ".tickets")] (prn :filename-path-hit (some? (#'"'"'knot.store/resolve-from-filenames ps "01m9bgr18"))))'   # probe: filename path answers First's partial id?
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
bb -cp "$KNOT/src:$KNOT/resources" -e '(require (quote knot.store)) (let [ps (#'"'"'knot.store/ticket-files "." ".tickets")] (prn :filename-path-hit (some? (#'"'"'knot.store/resolve-from-filenames ps "01m9bgr18"))))'
```

Observed:

```
:filename-path-hit true                      # before notes.md
$ ls .tickets
kno-01m9bgr18svd--first.md
kno-01m9bgr1f0fv--second.md
notes.md
$ knot check
knot check: ok — scanned: live=3 archive=0     [exit 0]
$ knot check --json
{"schema_version":1,"ok":true,"data":{"issues":[],"scanned":{"live":3,"archive":0,"docs":0}}}   [exit 0]
:filename-path-hit false                     # after notes.md: every partial lookup runs the full scan
```

### Open questions

- A new code, or a warning-severity form of `filename_id_mismatch` (one code carrying two severities)?
- One issue per offending file, or one project-level issue listing every file? A project whose ids are all hand-made (imported tickets, test fixtures) would get one warning per ticket.
- Should a project whose ids are all hand-made be warned at all, given the fast path can never apply to it?
- The check test fixtures with hand-made ids: convert them to knot-shaped ids (option (c) in the landing report), or let those tests accept the new warning?
- Is `knot check` enough, or should `resolve-id` also say on stderr when it falls back?
