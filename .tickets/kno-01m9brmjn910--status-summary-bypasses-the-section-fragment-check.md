---
id: kno-01m9brmjn910
title: status --summary bypasses the section fragment check
status: open
type: bug
priority: 2
mode: afk
created: '2026-12-08T21:23:30.600816605Z'
updated: '2026-12-08T21:23:30.600816605Z'
tags:
- cli
links:
- kno-01m9bj9ykgfs
---

## Description

Status transitions that take `--summary` (`close`, `status <id> <terminal>`, `update --status <terminal>`, `defer`) append it to `## Notes` without the section fragment check `add-note` runs. An unfenced `#`/`##` line or a code fence left open is stored as is: the `##` line opens a sibling section, and an open fence swallows every section written after it. They should run the same check `add-note` runs and refuse before the write.

There is no `--note` flag on any transition in 0.16.0 (`--note` is an unknown option on `start` and `status`), so `--summary` is the only surface.

### Repro (knot 0.16.0 at e28adc5, 2026-12-08)

```sh
S=$(mktemp -d) && cd "$S" && git init -q && knot init
B=$(knot create b -d desc --json | jq -r .data.id)
C=$(knot create c -d desc --json | jq -r .data.id)
D=$(knot create d -d desc --json | jq -r .data.id)
knot add-note $B "$(printf '%s\n' x '## Sneaky')"                                    # exit 1, refused
knot add-note $B "$(printf '%s\n' x '```')"                                         # exit 1, refused
knot status $B closed --summary "$(printf '%s\n' done '## Stray')"                   # exit 0
knot show $B --json | jq -c '.data.sections | keys'                                  # ["description","notes","stray"]
knot update $C --status closed --summary "$(printf '%s\n' done '```' 'open fence')"  # exit 0, Notes ends inside an open fence
knot defer $D --summary "$(printf '%s\n' later '# H1')"                              # exit 0
knot check                                                                           # ok
```
