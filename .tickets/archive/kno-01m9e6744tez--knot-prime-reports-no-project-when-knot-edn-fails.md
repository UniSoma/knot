---
id: kno-01m9e6744tez
title: knot prime reports 'no project' when .knot.edn fails to load
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-09T19:59:18.681683558Z'
updated: '2026-12-09T20:18:41.662898104Z'
closed: '2026-12-09T20:18:41.662898104Z'
links:
- kno-01m9e45bwaq9
tags:
- settled
acceptance:
- title: With a .knot.edn that fails to load, knot prime exits 0 and its text says the config failed to load, gives the loader's message and points at knot check, with no knot init line
  done: true
- title: knot prime --json in that project exits 0 with ok true, data.project.found true, data.project.config_error set to the loader's message, live_count and archive_count 0, and no parse_errors key
  done: true
- title: A directory with no project marker, an argument error and an unresolvable --parent still get the no-project primer
  done: true
- title: json.md (source and installed copy), knot help prime and CHANGELOG describe config_error
  done: true
---

## Description

`knot prime` tells the agent to run `knot init` when the project's `.knot.edn` fails to load. Prime's output is always loaded into agent sessions, so an agent in an existing project is told to create one.

Repro (lead, 2026-12-09T19:59Z, knot@03d50fc): in a fresh project after `knot init`, write `{:terminal-statuses #{}}` to `.knot.edn`. `knot prime </dev/null` prints "No Knot project was discovered from the current directory. Run `knot init` ..." and exits 0. `knot list` in the same project exits 1 with the config error.

After the fix, when a project marker is found but `.knot.edn` fails to load, `knot prime` still exits 0. Its text says the config failed to load, gives the loader's message, and points at `knot check`; it has no `knot init` line. `knot prime --json` stays `ok: true`, sets `data.project.found` to `true` and adds `data.project.config_error` with the loader's message; the counts are 0 and `parse_errors` is absent. A directory with no project marker, an argument error and an unresolvable `--parent` keep the no-project primer they get today.

### Decisions

- When `.knot.edn` fails to load, prime does option (A): exit 0; the text says the config failed to load, gives the loader's message and points at `knot check`, with no `knot init` line; `--json` stays `ok: true`, sets `data.project.found` to `true` and adds `data.project.config_error: "<message>"`, keeps the counts at 0 and leaves out `parse_errors` ("(a)", user, 2026-12-09T20:04Z, answering: "When .knot.edn fails to load, what should knot prime do? (A) Exit 0, as today. The text says the config failed to load, gives the loader's message and points at knot check, with no knot init line. --json stays ok:true and sets data.project.found to true (a marker was found). It adds a new field, data.project.config_error: \"<message>\", keeps the counts at 0 and leaves out parse_errors. (B) The same as (A), but found stays false next to config_error. (C) Exit 2 with config_invalid, as knot check does.").
- The config-load failure is told apart in `prime-handler` (src/knot/main.clj): project discovery's exception becomes a ctx carrying the message, which `cli/prime-cmd` renders through a third branch beside the no-project and found paths. The catch-all stays for argument-parsing and other failures, so the always-exit-0 SessionStart contract holds.
- `output/prime-text` gets a config-error preamble in place of the no-project one; `output/prime-json` emits `config_error` only on that branch, so the found and no-project shapes are unchanged.
- The new JSON field is a shape change: `references/json.md` (the `prime` row, source under resources/knot/skill/ and the installed copy via `knot skill install`), the `prime` help `:notes` and `:exit-codes` text, and CHANGELOG move in the same commit.
- Tests: an integration test drives `knot prime` and `knot prime --json` in a temp-dir project with an invalid `.knot.edn`; output/cli unit tests cover the new branch; the existing unresolvable-`--parent` fallback test keeps passing.

Class sweep:

- Class: a command that catches the exception project discovery throws when `.knot.edn` fails to load and reports something other than a config error.
- Searches: `rg -n "discover-ctx|config/discover" src/` (every caller of discovery) and `rg -n "catch (Exception|Throwable)" src/knot/main.clj` (every handler-level catch).
- Mechanism: catch the config-load failure at the prime handler and surface it. Class-wide alternative, information only: have `discover-ctx` return the failure as data for every caller.
- Siblings:
  - `prime-handler`: in (the ticket's case).
  - `check-handler`, `info-handler`: out; they already catch `config/discover`'s exception and emit `config_invalid`.
  - Every other `discover-ctx` caller (create, show, transition, edge, dep tree, list, link, unlink, delete, add-note, update, migrate-ac, edit, schema, skill install, the document handlers): out; none catches the exception, so it reaches the top-level catch in `-main`, which prints the loader's message and exits 1, as the repro's `knot list` shows.
  - `main.clj` catches at check/info/schema argument parsing (`(catch Exception e e)`): out; they wrap argument parsing, not discovery.
  - Prime's catch-all still turns a non-config, non-argument exception into the no-project primer: out; no repro shows one, and the quoted decision covers only a config that fails to load.

## Notes

**2026-12-09T20:18:41.662898104Z**

knot prime now reports a .knot.edn that fails to load: it exits 0, gives the loader's message and points at knot check, with no knot init line. --json sets project.found true and adds project.config_error, counts at 0 and no parse_errors. json.md (source and copy), prime help and CHANGELOG updated; integration, cli and output tests added.
