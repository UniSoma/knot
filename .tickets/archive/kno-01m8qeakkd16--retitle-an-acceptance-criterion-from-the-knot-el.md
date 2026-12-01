---
id: kno-01m8qeakkd16
title: Retitle an acceptance criterion from the knot.el show buffer
status: closed
type: feature
priority: 2
mode: afk
created: '2026-11-30T23:58:29.450240964Z'
updated: '2026-12-01T00:22:48.217264159Z'
closed: '2026-12-01T00:22:48.217264159Z'
tags:
- emacs
- acceptance
- settled
acceptance:
- title: On a criterion line in a show buffer, the retitle command prompts with the current title and, on a changed non-empty input, retitles that criterion via `--ac <ordinal> --retitle`.
  done: true
- title: Position and done state of the criterion are unchanged after the retitle, and every visible knot.el buffer for the project refreshes.
  done: true
- title: Invoked off a criterion line it raises a user-error; empty or unchanged input writes nothing.
  done: true
- title: A CLI refusal (e.g. duplicate title) is shown to the user and leaves the buffer unchanged.
  done: true
- title: The binding is listed in the show-buffer transient/help and in emacs/README.md beside flip and remove.
  done: true
- title: ERT coverage in knot-test.el; `bb lint:elisp` (byte-compile + package-lint) and `bb test` clean.
  done: true
deps:
- kno-01m8qeak8q5w
---

## Description

knot.el can flip a criterion with RET and remove one with the general remove key, but it can't reword one. Once `knot update --ac <sel> --retitle` exists, add a show-buffer action on a criterion line that prompts for the new title with the current one filled in, then calls the CLI.

## Design

- Works on the acceptance-criterion line at point (the `knot-ac-title` text property that flip and remove already read). Off a criterion line it raises a user-error, the same way flip does.
- The prompt starts with the current title. An empty or unchanged input writes nothing.
- Calls `knot update <id> --ac <ordinal> --retitle <new>` by ordinal, so a title with all digits or duplicated by hand edits still resolves. Then runs `knot--after-mutation` like every other mutating command.
- The CLI's refusals (duplicate title) come back to the user as the CLI's error message, as other knot.el calls already do.
- Key binding: pick one that doesn't clash in the show buffer's per-line acceptance keymap, and list it in the show-buffer help/transient and the README key table next to the other criterion actions.
- Raise `knot-minimum-cli-version` only if the version-check convention calls for it for a new flag.

## Notes

**2026-12-01T00:22:48.217264159Z**

Show buffer gains r on a criterion line: it prompts with the current title and sends knot update --ac <position> --retitle, so the criterion keeps its place and done state. Blank input is refused, unchanged input writes nothing, CLI refusals surface as the CLI's message. Bound in the stock and evil show maps, listed in emacs/README.md and C-h m. knot-minimum-cli-version stays 0.15.0 until a release ships --retitle.
