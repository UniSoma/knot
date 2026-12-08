---
id: kno-01m9be44ztfx
title: Parse ticket files in parallel, keeping order and error messages
status: closed
type: task
priority: 2
mode: afk
created: '2026-12-08T18:19:46.554737140Z'
updated: '2026-12-08T18:41:26.125215139Z'
closed: '2026-12-08T18:41:26.125215139Z'
tags:
- perf
- settled
acceptance:
- title: '`store/load-all` and `knot check`''s scan parse ticket files in parallel and return them in the same filename order as before'
  done: true
- title: A corrupt ticket file fails every command with the same stderr message, `--json` error envelope and exit code as knot@32b8500; a test pins this for a file whose frontmatter does not parse
  done: true
- title: '`store/load-all` on proj-5000 takes under 200 ms in-process (from about 430 ms); `ls --json` on proj-5000 runs under 450 ms wall once the LEV/CPL/CHLD fix has landed'
  done: true
- title: Read commands on proj-5000 print output byte-identical to knot@32b8500; `bb test` and `clj-kondo --lint src test` pass
  done: true
---

## Description

`store/load-all` reads and parses every ticket file one after another. At 5000 tickets it costs about 430 ms in-process, most of it YAML parsing (180 ms) and slurp (140 ms), and every listing, `show`, `start`, `close`, `dep` and `link` pays it at least once.

Parse the files in parallel chunks, in `load-all` and in `knot check`'s own tolerant scan, which reads the same files one by one, and keep the filename order the sequential version guarantees. The investigation prototype (8 chunks via `pmap`) took `load-all` from 427 ms to 127 ms at 5000 tickets and from 127 ms to 48 ms at 1500.

A corrupt ticket must fail exactly as it does today: a parse exception thrown on a worker thread must reach the caller as the same exception, with the same message and ex-data, not wrapped in a `java.util.concurrent.ExecutionException`, so every command's error output and exit code stay unchanged.

Scope: inside the current design (full reparse, no cache, no archive skipping).

### Decisions

- One public function in `knot.store` maps a function over a collection in parallel chunks and returns a vector in input order; `load-all` and `check/scan`'s per-file load both call it. Chunk size is `max(64, n / available processors)`, so a small project parses in one chunk on one thread.
- An exception thrown inside a chunk reaches the caller as the original throwable: when the parallel map's deref wraps it (`java.util.concurrent.ExecutionException`), the function rethrows the cause. A test pins that `load-all` over a project with a corrupt file throws the same class, message and ex-data as `ticket/parse` does on that file's text.
- `load-all` becomes eager and returns a vector. Every caller consumes the whole corpus today (each binds it in a `let` or `delay` and filters, counts or indexes it), so a corrupt file still fails the same commands; it now throws when `load-all` is called, before any output is written.
- `check/scan` keeps catching per file, so a corrupt file stays a `frontmatter_parse_error` issue, and its `:parse-errors` stay in filename order.
- The 200 ms and 450 ms bounds are measured claims, not checks the code runs: measure `load-all` in-process and `ls --json` through the CLI on proj-5000 at landing and record the numbers on the ticket.
- The error-output criterion is checked against a scratch project with one corrupt ticket, comparing `ls`, `ls --json`, `ready`, `show`, `start` and `check --json` between the installed knot and the repo's code.

Class sweep:

- Class: a whole-corpus read that slurps and parses every file under the tickets directory one file at a time.
- Search: `rg -n "slurp|ticket/parse|parse-or-skip|read-frontmatter-head" src`.
- Mechanism: the shared order-keeping parallel map above, called at each site (default). Class-wide alternative, for information: one corpus loader that every command and `check` go through; not adopted (that is the load-once work noted on kno-01m9b132p63h).
- `store/load-all`: in.
- `check/scan` → `try-load-file` over live and archive: in.
- `store/resolve-id` (calls `load-all`): in through `load-all`.
- `store/load-one`, `store/save!` and the other single-file reads: out, one file per call.
- `store/load-all-docs`, `store/load-all-docs-meta`, `check/try-load-doc`: dropped, below the ticket bar: documents are few per project (this repo has 0) and the investigation measured no cost for them.

## Notes

**2026-12-08T18:41:24.787087443Z**

Measured at landing on proj-5000 (5000 tickets): store/load-all in-process 143-179 ms over 5 warm runs (about 430 ms before); ls --json 324 ms median of 3 wall runs through bb -cp src:resources -m knot.main (5318 ms on the installed knot 0.16.0, 563 ms after the LEV/CPL/CHLD fix alone). On a scratch project with one ticket whose YAML frontmatter does not parse, ls, ls --json, ready, show (full and partial id), show --json, start --json and check --json print the same output with the same exit codes as the installed knot. Read commands on proj-5000 are byte-identical to the installed knot.

**2026-12-08T18:41:26.125215139Z**

load-all and check's scan now parse ticket files in parallel chunks through store/map-in-parallel, in filename order, rethrowing a worker's exception unwrapped. load-all on proj-5000 went from about 430 ms to about 160 ms; ls --json from 563 ms to 324 ms.
