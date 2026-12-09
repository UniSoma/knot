---
id: kno-01m9e45bwaq9
title: Require an intake and a terminal status in .knot.edn so create, close and reopen never fall back to a hard-coded status
status: closed
type: feature
priority: 3
mode: afk
created: '2026-12-09T19:23:23.913865135Z'
updated: '2026-12-09T19:59:18.681683558Z'
closed: '2026-12-09T19:42:30.493838658Z'
links:
- kno-01m9b132em60
- kno-01m9e6744tez
tags:
- settled
acceptance:
- title: 'A .knot.edn whose :statuses has no intake status ({:statuses ["in_progress" "closed"]}, or {:statuses ["in_progress" "open"] :terminal-statuses #{"open"}}) fails config load for every command, exit 1, with a message naming :statuses and how to add an intake status'
  done: true
- title: 'A .knot.edn with :terminal-statuses #{} fails config load, exit 1, with a message naming :terminal-statuses and how to add a terminal status'
  done: true
- title: create and reopen target the configured intake status and close the first configured terminal status, with no hard-coded open or closed fallback left in src/knot/cli.clj
  done: true
- title: The close and reopen help notes, the skill json.md invalid_argument row (and its installed copy), the README config table and the knot init template match the new rule, and the CHANGELOG marks the change as breaking and names the fix
  done: true
---

## Description

The landing of kno-01m9b132em60 (knot@ebe9172) found config shapes that pass `config/validate!` today but leave `create`, `close` or `reopen` falling back to a hard-coded status.

- With `{:statuses ["in_progress" "closed"]}`, `create` writes `open`, which `knot check` then reports as `invalid_status`. `reopen` is refused, so a closed ticket can't return to its creation status.
- A listed fallback in the wrong role still goes through. With `:terminal-statuses #{}`, `close` writes `closed`, which is not terminal. With `{:statuses ["in_progress" "open"] :terminal-statuses #{"open"}}`, `reopen` archives the ticket and `create` writes straight into the archive.

A `.knot.edn` must now define an intake status (a status in `:statuses` that is not the active status, the deferred status or terminal) and at least one terminal status. A config that lacks either fails to load, so every command exits 1 before it reads or writes a ticket, with a message that names the key and how to fix it. `create` and `reopen` always target the configured intake status and `close` the first configured terminal status; the hard-coded `open` and `closed` fallbacks are gone. This is a breaking change for a project whose config lacks either status, and the CHANGELOG says so and names the fix.

### Decisions

- A `.knot.edn` with no intake status or no terminal status fails config load for every command, with a message naming the fix. The user settled it on 2026-12-09T19:30Z. Question: "When an existing project's .knot.edn defines no intake status or no terminal status, which should it get? (A) Config load fails for every command, with a message naming the fix (recommended: it follows the existing convention). (B) The config loads with a warning, create, close and reopen refuse with invalid_argument, and knot check reports it. (C) Require only an intake status and keep :terminal-statuses #{} legal as a never-archive workflow." Answer: "(A)" (user, 2026-12-09T19:30Z).
- Both checks live in `knot.config/validate!`, the one loader every command crosses through `load-config`. The empty-terminal check sits with the existing `:terminal-statuses` check; the intake check runs after `deferred-status-issue`, so the deferred status is already valid and `first-intake-status` with or without it gives the same answer.
- No new `knot check` issue code: `knot check` can't load such a config, so the code would be unreachable from the CLI, and the check-code table in the skill's `json.md` stays as is.
- The `invalid_argument` JSON envelope shape is unchanged (a Decision on kno-01m9b132em60 keeps it); no command emits a new error code.
- `close-cmd` and `reopen-cmd` lose their fallback and the docstring lines about it; `create-cmd` loses its `"open"` fallback. `first-intake-status` keeps returning nil for an unvalidated config.
- Surfaces that this makes false move in the same commit: the `close` and `reopen` help `:notes` about the fallback, the `close` / `reopen` fallback clause in the `invalid_argument` row of the skill's `json.md` (then `knot skill install`), and the README config table rows for `:statuses` and `:terminal-statuses`. The `knot init` template comments for `:statuses` and `:terminal-statuses` say each needs its status. `CONTEXT.md`'s **Intake status** entry stays true and is untouched.
- The tests: config tests that the three shapes above fail `load-config` with messages naming `:statuses` / `:terminal-statuses`, and one integration test that a command run in a temp project with such a `.knot.edn` exits 1 with that message. The cli tests of the close / reopen fallback refusal (from knot@ebe9172) go, since the fallback goes.

Door sweep:

- Rule: a `.knot.edn` that defines no intake status or no terminal status does not load.
- Doors: every command, through `main/discover-ctx` → `config/discover` → `load-config` → `validate!`, the only reader of `.knot.edn` in `src` (`rg -n 'edn/read' src`: one hit, `config.clj`). With no `.knot.edn`, `config/defaults` applies, which defines both. `knot init` writes the defaults. In-process callers that pass a ctx straight to `knot.cli` fns (tests) bypass the loader; they are not a user door.
- Untrusted input the fix reads: the `:statuses`, `:terminal-statuses`, `:active-status` and `:deferred-status` values of `.knot.edn`, already shape-checked earlier in `validate!`.
- Cost one caller can impose: one pass over `:statuses` per load.
- 1 Trust: the merged config after `validate!`. 2 Boundary: `.knot.edn` into `load-config`. 3 Check: `validate!`. 4 Mechanism: a load-time invariant at the single loader, so the command-level fallbacks become dead code and are removed; it is a check, not a type, matching how `:active-status` and `:deferred-status` are enforced.
- Refused-case tests: each door is the same loader, so the config tests plus the one integration test cover it.

Class sweep:

- Class: every command that picks a status by role from config (intake, terminal) and falls back to a hard-coded status name when the config defines none.
- Searches: `rg -n '"open"|"closed"' src` and `rg -n 'first-intake-status|first-terminal-status' src`.
- Mechanism: the default (require both roles in config, remove each fallback) is also the class-wide one, since the loader is the single entry point.
- `create-cmd` fallback `"open"` (src/knot/cli.clj): in.
- `close-cmd` fallback `"closed"`: in.
- `reopen-cmd` fallback `"open"`: in.
- `undefer-cmd`, `plan-cascade` (deferral cascade) and `start`: out; they have no fallback, and validation already guarantees the intake and active statuses they read.
- `main.clj` `"closed"` hit: out; it is the `closed` view's command name, not a status.
- `deferred-status-issue`'s call to `first-intake-status`: out; it is the validation itself.

## Notes

**2026-12-09T19:39:49.934655305Z**

Proposed amendment (landing review): the description and criterion 1 say every command exits 1 on such a config. The code keeps the Decision (config load fails for every command), but two commands keep their own contracts for any config that fails to load: knot check reports config_invalid and exits 2, and knot prime exits 0 with the no-project primer. Proposed wording: "fails config load for every command; commands exit 1 with a message naming the key, knot check reports config_invalid (exit 2)". The CHANGELOG entry already says that.

**2026-12-09T19:42:30.493838658Z**

A .knot.edn with no intake status or an empty :terminal-statuses now fails config load with a message naming the key and the fix; create, close and reopen lost their hard-coded open/closed fallbacks. Help notes, json.md, README, the init template and a BREAKING CHANGELOG entry moved with it.
