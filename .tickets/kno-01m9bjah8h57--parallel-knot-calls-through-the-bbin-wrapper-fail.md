---
id: kno-01m9bjah8h57
title: Parallel knot calls through the bbin wrapper fail with "Could not locate knot/main.clj on classpath"
status: open
type: bug
priority: 2
mode: hitl
created: '2026-12-08T19:33:10.033509652Z'
updated: '2026-12-08T20:34:41.485999111Z'
tags:
- install
- triage
acceptance:
- title: 30 parallel `knot list` calls, repeated 10 times in a scratch project, give no classpath failures through the `knot` on PATH
  done: true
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

- Until a fix lands, does the "one knot call at a time" rule live on the wiki (the user's call on entry 4), with no change to the knot skill?

### Decisions

Settled by the user (2026-12-08, in the session, answering "where should the fix go: (a) report upstream, (b) replace the sandbox's bbin wrappers with plain shell wrappers, (c) both"): "(c) you save the text in the wiki, under a section of stuff I need to do. I'll post an issue on the bbin repo later".

- Both. The sandbox's bbin wrappers for knot, clj-surgeon, clj-nrepl-eval, clj-paren-repair and clj-paren-repair-claude-hook in `/usr/local/share/bbin/bin/` become plain `sh` wrappers: `exec bb --deps-root <root> --config /usr/local/share/bbin/config/<name>.edn -m <ns> -- "$@"`. Each config file holds the deps map the bbin wrapper wrote to `/tmp`, so the classpath stays the same, and nothing rewrites the file at run time.
- The bbin issue text is drafted by the agent and posted by the user; its link goes on this ticket once it exists.
- knot's source does not change.
- The replacement lives in the container only: the `pre_start` step `bbin install .` in `.aishell/config.yaml` rewrites knot's wrapper at each sandbox start, and the `bbin install` lines in `.aishell/Dockerfile` restore the clj-* wrappers when the image is rebuilt.
- Make the replacement durable (user, 2026-12-08, picking option (b) of "pre_start writes the plain knot wrapper, a Dockerfile step after the managed block replaces the clj-* wrappers, and docs/agents/testing.md's 'Which knot runs' line is corrected"). `.aishell/plain-bbin-wrappers.bb` rewrites named bbin wrappers into the plain form, reading the root, main opts and deps from what bbin wrote. `pre_start` runs it for knot after `bbin install .`, and a Dockerfile step after the managed clojure block runs it for the four clj-* wrappers.

## Notes

**2026-12-08T20:01:14.750691836Z**

The race is not knot-specific: on 2026-12-08 clj-surgeon, also installed through bbin, failed with "Could not locate clj_surgeon/core.clj on classpath" while other bb commands ran beside it. A fix should cover every bbin-installed tool (bbin's temp config naming, or how the tools are installed), not knot alone.

**2026-12-08T20:34:41.485999111Z**

Wrappers made durable through .aishell/plain-bbin-wrappers.bb (pre_start for knot, a Dockerfile step for the clj-* tools). With the plain knot wrapper that pre_start now writes, 10 waves of 30 parallel `knot list` in a scratch project gave 0 failures in 300 calls. The image rebuild is not yet verified from inside the sandbox.
