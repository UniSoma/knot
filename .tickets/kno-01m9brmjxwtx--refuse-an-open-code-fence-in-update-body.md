---
id: kno-01m9brmjxwtx
title: Refuse an open code fence in update --body
status: open
type: bug
priority: 2
mode: afk
created: '2026-12-08T21:23:30.875140886Z'
updated: '2026-12-08T21:23:30.875140886Z'
tags:
- cli
links:
- kno-01m9bj9ykgfs
---

## Description

`update --body` stores a body that leaves a code fence open, and `knot edit` lets one through the same way. Since the fence-aware section scanner (kno-01m9bj9ykgfs), a `## ` line after an open fence is fenced content, so the open fence swallows every later section. Each later write then goes wrong silently, and all of them exit 0:

- `update --design` and `add-note` find no `## Design` or `## Notes` section, so they append new ones after the open fence. Both land inside the fence, and `show --json` still reports only `description`.
- `update -d` replaces the description section, which now runs to the end of the file, so it deletes the stored notes, the design and everything else after the fence.
- `check` reports ok throughout.

`update --body` should refuse a body that leaves a fence open, with the message the section surfaces already use. `knot edit` writes the file directly, so no write-time check reaches it; whether `check` should flag an open fence on disk is open.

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
