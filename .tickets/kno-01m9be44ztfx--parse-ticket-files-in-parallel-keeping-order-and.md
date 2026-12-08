---
id: kno-01m9be44ztfx
title: Parse ticket files in parallel, keeping order and error messages
status: open
type: task
priority: 2
mode: hitl
created: '2026-12-08T18:19:46.554737140Z'
updated: '2026-12-08T18:19:46.554737140Z'
tags:
- perf
acceptance:
- title: '`store/load-all` parses ticket files in parallel and returns them in the same filename order as before'
  done: false
- title: A corrupt ticket file fails every command with the same stderr message, `--json` error envelope and exit code as knot@32b8500; a test pins this for a file whose frontmatter does not parse
  done: false
- title: '`store/load-all` on proj-5000 takes under 200 ms in-process (from about 430 ms); `ls --json` on proj-5000 runs under 450 ms wall once the LEV/CPL/CHLD fix has landed'
  done: false
- title: Read commands on proj-5000 print output byte-identical to knot@32b8500; `bb test` and `clj-kondo --lint src test` pass
  done: false
---

## Description

`store/load-all` reads and parses every ticket file one after another. At 5000 tickets it costs about 430 ms in-process, most of it YAML parsing (180 ms) and slurp (140 ms), and every listing, `show`, `start`, `close`, `dep` and `link` pays it at least once.

Parse the files in parallel chunks and keep the filename order the sequential version guarantees. The investigation prototype (8 chunks via `pmap`) took `load-all` from 427 ms to 127 ms at 5000 tickets and from 127 ms to 48 ms at 1500.

A corrupt ticket must fail exactly as it does today: a parse exception thrown on a worker thread must reach the caller as the same exception, with the same message and ex-data, not wrapped in a `java.util.concurrent.ExecutionException`, so every command's error output and exit code stay unchanged.

Scope: inside the current design (full reparse, no cache, no archive skipping).
