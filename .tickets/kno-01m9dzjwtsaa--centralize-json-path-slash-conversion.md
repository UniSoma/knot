---
id: kno-01m9dzjwtsaa
title: Centralize JSON path slash conversion
status: open
type: task
priority: 2
mode: hitl
created: '2026-12-09T18:03:24.377150128Z'
updated: '2026-12-09T18:03:24.377150128Z'
acceptance:
- title: One function or boundary owns fs/unixify for every JSON envelope path field; no emitter calls it directly
  done: false
- title: json_contract_test.clj fs/absolute? pins still pass at every path field
  done: false
- title: ADR 0016's per-site decision is superseded or amended in docs/adr/
  done: false
---

## Description

ADR 0016 left `fs/unixify` at each JSON path emitter instead of one serialization boundary, and named its own trigger: "if a sixth arrives, that is the signal to centralize." The prime land (knot@e28adc5) added the prime project path, so the signal has fired.

Conversion sites today (each a `fs/unixify` call on a path headed for the `--json` envelope):

1. `knot.cli/archive-meta` (src/knot/cli.clj:369): `meta.archived_to` on the transition commands.
2. `knot.cli/delete-cmd` (src/knot/cli.clj:1187): `data.deleted.path` on `delete`.
3. `knot.cli/jsonify-issue` (src/knot/cli.clj:1854): `data.issues[].path` on `check`.
4. `knot.cli/info-data` (src/knot/cli.clj:2213-2221): the `data.paths.*` keys on `info`.
5. `knot.cli/skill-install-cmd` (src/knot/cli.clj:2192): `data.dir` on `skill install`.
6. `knot.output/jsonify-prime-project` (src/knot/output.clj:1072): the prime project path, added by knot@e28adc5.

`knot.cli/document-delete-cmd` (src/knot/cli.clj:2608, `data.deleted.path` on document delete) is a seventh emitter of the same kind, so the count is past the ADR's threshold either way.

Each site is correct only if its author remembered the rule, which is how `check` came to be the straggler ADR 0016 fixed. Move the conversion to one place (a path-rendering helper or the envelope boundary) so a new path field gets the POSIX form without a per-site call. The `fs/absolute?` pins in json_contract_test.clj stay as the guard. Record the change against ADR 0016's Consequences (a new ADR or an amendment), since that ADR states the per-site layout was deliberate.

Source: record-only entry 23 (2026-12-08).
