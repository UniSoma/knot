---
id: kno-01m9bjah8h57
title: Parallel knot calls through the bbin wrapper fail with "Could not locate knot/main.clj on classpath"
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T19:33:10.033509652Z'
updated: '2026-12-08T20:01:14.750691836Z'
tags:
- install
- triage
acceptance:
- title: 30 parallel `knot list` calls, repeated 10 times in a scratch project, give no classpath failures through the `knot` on PATH
  done: false
- title: The chosen fix (upstream bbin report or knot install change) is recorded on this ticket, with a link if upstream
  done: false
---

## Description

Two or more `knot` calls started at the same moment through the bbin wrapper on PATH (`/usr/local/share/bbin/bin/knot`, bbin 0.2.5) can fail with:

    Could not locate knot/main.bb, knot/main.clj or knot/main.cljc on classpath.

The refine of kno-01m9axdf2et0 hit it running two knot calls in parallel (record-only entry 4). Agents now run knot calls one at a time to avoid it.

### Cause (reproduced, see below)

The bbin `:local/root` wrapper writes its deps config to a temp file on every run and passes it to `bb --config`:

```clojure
(def tmp-edn
  (doto (fs/file (fs/temp-dir) (str (gensym (str "bbin-" (System/getProperty "user.name") "-"))))
    (spit (str "{:deps {local/deps {:local/root " (pr-str script-root) "}}}"))
    (fs/delete-on-exit)))
```

`gensym` counts from the same start in every fresh bb process, so every knot call uses the same file, `/tmp/bbin-developer-205` in the sandbox. `spit` truncates the file and then writes it. A second call whose `bb` reads the config inside that window sees an empty file, gets no `:local/root` dep, and so has no `src` on the classpath. Running `bb --deps-root <knot> --config <empty file> -m knot.main -- list` prints exactly the error above. `delete-on-exit` never fires because the wrapper ends in `process/exec`, so the file stays in `/tmp` between runs.

bbin main still has this template (`src/babashka/bbin/scripts/common.clj`, `(gensym "bbin")` with no user name), so the fix is upstream or in how knot is installed, not in knot's source. Other bbin wrappers (clj-surgeon, clj-nrepl-eval) have the same pattern; wrappers of the same template that land on the same gensym number would share a file with different contents.

### Repro (knot 0.16.0 at 2d5cbfc, 2026-12-08)

In a scratch knot project, waves of parallel `knot list`:

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
for r in $(seq 10); do for i in $(seq 30); do (knot list >/dev/null 2>err.$r.$i || echo FAIL) & done; wait; done | grep -c FAIL
```

- 10 at a time, 20 waves (200 calls): 0 failures.
- 30 at a time, 10 waves (300 calls): 4 failures, all with the error above.
- The window on its own: one loop rewriting a private config file 3000 times with `printf > file` while 40 sequential `bb --config <that file> -m knot.main -- list` calls ran: 5 of 40 failed with the same error.

So two parallel calls fail rarely; the odds grow with fan-out.

### Open questions

- Fix where: report to bbin (unique temp name via `fs/create-temp-file`, or write to a temp name and rename), install knot another way (a plain shell wrapper running `bb -cp <root>/src:<root>/resources -m knot.main`), or both?
- Until a fix lands, does the "one knot call at a time" rule live on the wiki (the user's call on entry 4), with no change to the knot skill?

## Notes

**2026-12-08T20:01:14.750691836Z**

The race is not knot-specific: on 2026-12-08 clj-surgeon, also installed through bbin, failed with "Could not locate clj_surgeon/core.clj on classpath" while other bb commands ran beside it. A fix should cover every bbin-installed tool (bbin's temp config naming, or how the tools are installed), not knot alone.
