---
id: kno-01m9b15pg9kg
title: Turn deferral off with an explicit :deferred-status nil
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T14:33:25.768959863Z'
updated: '2026-12-08T14:41:35.672027692Z'
closed: '2026-12-08T14:41:35.672027692Z'
tags:
- deferral
- settled
acceptance:
- title: 'An explicit `:deferred-status nil` in .knot.edn turns deferral off whatever `:statuses` lists: the config loads, `defer` and `undefer` refuse as they do with deferral off, the views behave as before, and `knot info` reports deferral off'
  done: true
- title: A project that lists "deferred" as a terminal status and sets `:deferred-status nil` loads, and "deferred" behaves as an ordinary terminal status
  done: true
- title: 'With `:deferred-status` unset, the e1bcea5 rule is unchanged: "deferred" when `:statuses` lists it, off otherwise, and a terminal "deferred" still fails to load with the validation message'
  done: true
- title: The help, the `knot init` config template, the skill source plus `knot skill install`, and ADR 0023's amendment line say how to turn deferral off with `:deferred-status nil`
  done: true
---

## Description

A project that lists "deferred" in `:statuses` has deferral on since e1bcea5 (kno-01m9axdf2et0), and has no way to turn it off: an explicit `:deferred-status nil` in `.knot.edn` is read the same as an unset key, so it settles back to "deferred". Worse, a project that lists "deferred" as a terminal status fails to load, because a terminal deferred status is invalid, and every command dies on the config error.

An explicit `:deferred-status nil` turns deferral off, whatever `:statuses` lists. The config loads, "deferred" (if listed) is an ordinary status in whatever role `:statuses` and `:terminal-statuses` give it, `defer` and `undefer` refuse as they do with deferral off, `list`, `ready`, `blocked` and `knot prime` behave as before (no deferred filter, no `deferred_count`), `knot check` raises neither `invalid_deferred_status` nor the two deferral warnings, and `knot info` reports deferral off. An unset key keeps the e1bcea5 rule.

### Decisions

Settled by the user (2026-12-08): an explicit `:deferred-status nil` turns deferral off, whatever `:statuses` lists, so a project that lists "deferred" as a terminal status can load and can turn deferral off. The user approved this line for ADR 0023, added as a new paragraph after its first amendment:

> Amended 2026-12-08: an explicit `:deferred-status nil` also turns deferral off, whatever `:statuses` lists.

Assumed (follow the code's conventions):

- The distinction lives in `knot.config/with-deferred-status`: it settles the key only when the map does not contain `:deferred-status` (`contains?`, not `some?`), the way `:default-assignee` already tells an explicit nil from an unset key. `load-config` already drops the default's key before merging the file, so only a key the file sets survives; `cli/resolve-ctx` receives the loaded config with the key always present and keeps it. A ctx built without the key (tests, the no-project fallback) is still settled.
- `deferred-status-issue` already returns nil for a nil deferred status, so no validation change is needed; the terminal-"deferred" project loads because the issue is never raised.
- The deferral-off refusal keeps its `invalid_argument` code and gains the explicit-nil case in its fix text: it also tells the user to remove `:deferred-status nil` from .knot.edn. The `defer` help `:notes` line says the same.
- Docs move with the code: the `knot init` template comment on `:deferred-status`, README's `:statuses` and `:deferred-status` rows, the skill's references/lifecycle.md deferral paragraph (then `knot skill install`), and a CHANGELOG Unreleased line. CONTEXT.md's **Deferred** sentence ("only when it lists one") stays true and is not changed.
- Tests go in test/knot/defer_test.clj beside `deferred-status-config-test`: explicit nil with "deferred" listed loads with deferral off; explicit nil with "deferred" terminal loads; unset with "deferred" terminal still throws; and `defer` under explicit nil refuses with `invalid_argument`, writing nothing.

Door sweep:

- Rule: a project's `.knot.edn` decides whether deferral is on; an explicit `:deferred-status nil` is off, an unset key follows `:statuses`.
- Doors: every reader of the effective deferred status goes through `with-deferred-status`: `config/defaults` (no-project fallback), `config/load-config` (every command, `knot check` via `config/discover`), and `cli/resolve-ctx` (every cli command). Consumers (`plan-cascade`, `require-deferral!`, `undefer-cmd`, `query/hide-deferred`, prime's `deferred_count`, `info`, `check-deferred-neighbours`, `deferred-status-issue`) all read the settled nil and already treat it as off.
- Refused-case tests: `defer` and `undefer` with explicit nil and "deferred" listed are refused with `invalid_argument` and write nothing; the unset terminal-"deferred" config is still refused at load (regression, green at the fixed point).
- Untrusted input: `.knot.edn`. What one caller can make the fix cost: nothing; it is one key lookup per config load.
- Trust: the config as loaded and validated. Boundary: `.knot.edn` into the merged config. Check location: `with-deferred-status`, the one place the key is settled. Mechanism: the single settling function makes every door agree; no per-consumer check.

Class sweep:

- Class: every config key whose explicit nil must mean something different from leaving the key unset.
- Searches: `rg -n "with-deferred-status" src test` (3 call sites: `defaults`, `load-config`, `resolve-ctx`, all **in** through the one function); `rg -n "contains\? .*:default-assignee|some\? \(:" src/knot/config.clj src/knot/cli.clj` for other nil-vs-unset keys.
- Siblings: `:default-assignee` **out**, it already uses `contains?`; `:afk-mode` and `:docs-dir` **out**, their defaults are nil or a plain merge keeps an explicit nil, so nil and unset already mean what their docs say.

## Notes

**2026-12-08T14:39:16.024804335Z**

Proposed amendment (land): the class sweep says `:afk-mode` defaults to nil; its default is "afk". Its out verdict still holds: a plain merge keeps an explicit nil, and output.clj reads it with contains?. The cold skeptic also named siblings the searches missed, all out: `:prefix`, `:skill-dir` and `:project-name` already treat nil and unset alike, and every other key refuses an explicit nil at load.

**2026-12-08T14:41:35.672027692Z**

An explicit :deferred-status nil now turns deferral off whatever :statuses lists, so a project with its own "deferred" status, even a terminal one, loads with deferral off. with-deferred-status keeps any key the config carries; the refusal and validation messages, defer help, init template, README, CHANGELOG and lifecycle skill reference say how, and ADR 0023 carries the amendment line.
