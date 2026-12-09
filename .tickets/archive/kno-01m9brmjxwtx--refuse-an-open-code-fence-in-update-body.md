---
id: kno-01m9brmjxwtx
title: Refuse an open code fence in update --body
status: closed
type: bug
priority: 2
mode: afk
created: '2026-12-08T21:23:30.875140886Z'
updated: '2026-12-09T13:42:48.519036498Z'
closed: '2026-12-09T13:42:48.519036498Z'
tags:
- cli
- settled
links:
- kno-01m9bj9ykgfs
acceptance:
- title: update --body with a body that leaves a code fence open exits 1 with the open-fence message naming the opening line, writes nothing, and emits invalid_argument under --json
  done: true
- title: 'update --body with every fence closed, a fenced ## line included, still writes the body'
  done: true
- title: knot check reports an open_fence warning naming the ticket whose body leaves a fence open, and none when every fence closes
  done: true
- title: update --help (--body), check --help and the skill's check-code table describe the --body refusal and the open_fence code
  done: true
---

## Description

`update --body` stores a body that leaves a code fence open, and `knot edit` lets one through the same way. Since the fence-aware section scanner (kno-01m9bj9ykgfs), a `## ` line after an open fence is fenced content, so the open fence swallows every later section. Each later write then goes wrong silently, and all of them exit 0:

- `update --design` and `add-note` find no `## Design` or `## Notes` section, so they append new ones after the open fence. Both land inside the fence, and `show --json` still reports only `description`.
- `update -d` replaces the description section, which now runs to the end of the file, so it deletes the stored notes, the design and everything else after the fence.
- `check` reports ok throughout.

After this slice:

- `update --body` refuses a body that leaves a fence open, before any write, with the message the section surfaces already use (`--body opens a code fence at "<line>" that it does not close ...`). It exits 1; with `--json` it emits `invalid_argument`. A body whose fences all close, a fenced `## ` line included, is still written.
- `knot check` flags a ticket file whose body leaves a fence open, so a file written by `knot edit`, a hand edit or a merge is caught on disk. This is the only guard for `knot edit`.
- `update --help` (the `--body` flag), `check --help` and the skill's check-code table say so.

### Repro (knot 0.16.0 at e28adc5, 2026-12-08)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
G=$(knot create g -d desc --json | jq -r .data.id)
knot update $G --body "$(printf '%s\n' '## Description' '' desc '' '```sh' 'echo unclosed' '' '## Notes' '' 'old note')"   # exit 0
knot update $G --design "new design"           # exit 0, appends ## Design after the open fence
knot add-note $G "new note"                     # exit 0, appends a second ## Notes after it
knot show $G --json | jq -c '.data.sections | keys'   # ["description"]
knot check                                      # ok
knot update $G -d "replaced desc"               # exit 0; the body is now only "## Description / replaced desc"
```

### Decisions

Settled by the user (2026-12-09, answer "(a)" on ~/wikis/knot/mandates/2026-12-09-refine-land-bugs-report.md):

- `update --body` refuses a body that leaves a code fence open, and `knot check` also flags an open code fence in a ticket file on disk (the only guard for `knot edit`), both in this ticket.

Assumed:

- The `--body` refusal reuses the open-fence half of the section fragment check in `knot.cli` (`ticket/open-fence` and the same message, labelled `--body`). The heading half does not apply to `--body`, so the open-fence half becomes its own private fn that `validate-section-fragment!` calls; `update-cmd` runs it on `:body` beside `validate-no-reserved-sections!`, before `resolve-ctx`, so nothing is read or written on refusal.
- The ex-data stays `{:open-fence <line>}`; `update-handler` already routes any ex-info to `invalid_argument` under `--json` and to stderr exit 1 otherwise, so no handler change.
- The check is a new per-ticket validator in `knot.check`, code `open_fence`, severity `warning`, one issue per ticket, its message naming the opening line and the fix (close the fence with `knot update --body` or `knot edit`). Warning follows its two body-structure siblings, `reserved_section` and `duplicate_section`, which also need a hand fix.
- Document bodies are opaque (never split into sections), so the check reads ticket bodies only.
- Docs that move with the code: the `--body` flag help, the `check` notes in `knot.help`, the check-code table in `resources/knot/skill/references/json.md` (then `knot skill install`), and the CHANGELOG. `CONTEXT.md`'s Body entry stays true as written and is not edited. `emacs/knot.el` sends `--body` through the CLI, so it inherits the refusal; it lists no check codes.

Door sweep:

- Rule: no write leaves a ticket body with a code fence open at its end.
- Doors to the asset (a ticket body on disk):
  - `update --body`: in; refused-case test (red before the fix).
  - `create -d / --design`, `update -d / --design`: already refused by `validate-section-fragment!`; out, covered by existing tests.
  - `add-note` text, stdin and editor input: already refused (the check runs on the resolved content); out.
  - `close`, `status <terminal>`, `update --status --summary`, `defer --summary`: fold into kno-01m9brmjn910, which already covers this exact gap.
  - `knot edit`, hand edits, merges, and `emacs/knot.el` buffers saved directly: no write-time path exists; caught by the new `open_fence` check (in; test through `check/run` and the CLI).
  - `emacs/knot.el`'s `--body` command: goes through the CLI door above; in by construction.
  - `document add` / `document replace`: document bodies are opaque, no sections; out.
  - `migrate-ac`: rewrites a stored body only; a fence already open there is the on-disk case the check flags; out.
- Class sweep: the class is every write path that stores body text a later section scan reads, without checking that its fences close. Searches: `rg -n "validate-section-fragment!|open-fence" src` (hits: create-cmd, update-cmd -d/--design, add-note-cmd guarded; update --body unguarded) and `rg -n "append-note|replace-section|:body opts" src/knot/cli.clj` (hits: plan-status and update-cmd's summary append, unguarded, fold into kno-01m9brmjn910; replace-section and update-body, fed only by guarded inputs or `--body`). Default mechanism: the open-fence check at each unguarded write; the class-wide mechanism would be one check inside `store/save!` on every body, named here as information only, not adopted.
- What the fix reads from untrusted input: the `--body` string, and each ticket body on disk during `check`.
- Cost one caller can impose: one linear line scan per `--body` write and per ticket per `check`, the same scan the section reader already runs.
- 1. Trust: nothing in the `--body` value; a body on disk is trusted only as far as `check` reports it.
- 2. Boundary: the CLI argument entering the ticket file; a file edited outside knot entering the tracker.
- 3. Check lives: `knot.cli/update-cmd`'s validation prelude for `--body`; a `knot.check` per-ticket validator for files on disk.
- 4. Mechanism: a check, not a mechanism: `knot edit` and hand edits write outside knot, so no write-time mechanism reaches every door. A change outside the slice that would stop the damage, sectional writes refusing a stored body whose fence is open, is named for the lander to settle as a finding.

## Notes

**2026-12-09T13:42:48.519036498Z**

update --body refuses a body that leaves a code fence open (exit 1, invalid_argument under --json), and knot check warns open_fence on a ticket body left open on disk. Help, the skill's check-code table and the CHANGELOG say so. Follow-up candidate: sectional writes still splice into a stored body whose fence is already open.
