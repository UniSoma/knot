# knot.el

Emacs UI for the [knot](../README.md) CLI: tabulated-list views, a
markdown-view-mode show buffer, transient menus for every mutation,
capture buffers for long-form fields, and a dedicated dep-tree view.

## Install

The package is a single file (`knot.el`) and depends on
[`markdown-mode`](https://github.com/jrblevin/markdown-mode). With
`straight.el`:

```elisp
(use-package knot
  :straight (knot :type git :host github :repo "UniSoma/knot"
                  :files ("emacs/knot.el"))
  :commands (knot knot-list knot-show))
```

`M-x knot` opens the dispatch transient. Project detection mirrors
`magit-toplevel` — the buffer's `default-directory` is anchored to
the project root resolved by `knot info --json`.

## Global navigation

`knot-find-id-at-point` opens the show buffer for the ticket id
under point from any buffer — prose notes, source comments, magit
log, dired, anywhere the project's id shape (`<prefix>-01<base32>`)
appears as plain text. A document id (`<ticket id>-d<suffix>`, such
as `kno-01abc-dxahg`) opens its document buffer instead. The shape
alone decides, so a document id that names no document reports the
CLI's refusal. The same shapes are buttons in the show, document and
delete-refusal buffers, so a document id written in a ticket body, a
note or another document opens the document. Point may be on or
adjacent to the id, like `find-file-at-point`. Partial ids of both
shapes resolve via the CLI's partial-id contract. `q` in the
resulting buffer returns to the call site, including when that
buffer already existed from an earlier session. With no id at point
the command signals `user-error "No knot id at point"` rather than
prompting — use `M-x knot-show` (or `?` → `s`) for the prompt path.

Suggested global bind:

```elisp
(keymap-global-set "C-c k v" #'knot-find-id-at-point)
```

## Documents

The show buffer lists the documents a ticket owns in a `## Documents`
section after `## Linked`, one line per document as
`- <type> · <title> · <id>`, or `_(no documents)_` when it owns none.
`RET` on a document line opens a read-only document buffer: the
title, type, owner, created and updated times, then the
document's markdown body. `RET` on the owner's id opens its show
buffer, `q` returns to the buffer you came from, `g` refreshes,
and `?` opens the dispatch.

### Writing documents

- `+` on the `## Documents` section, or `D` in the show buffer's
  add transient, asks for a title, then a type, with the project's
  default document type preselected, and opens a capture buffer.
  `C-c C-c` runs `knot document add` with the buffer on stdin; an
  empty buffer creates an empty document. `C-c C-k` writes
  nothing. A blank title is refused before the capture opens.
- `e` in a document buffer opens its body in a capture buffer.
  `C-c C-c` runs `knot document replace` with the title and type
  the buffer showed when the capture opened. The replace undoes a
  retitle or retype committed in the meantime: last write wins.
- `,` in a document buffer opens a transient: `t` retitles, `y`
  retypes, and `e` edits the body. A retitle or retype fetches the
  document again and sends its current body unchanged.
- `-` on a document line in the show buffer, or `K` in a document
  buffer, deletes the document after a y/n naming its type and
  title. Deleting from the document buffer kills it and shows the
  owning ticket.

A document buffer shown in a window refreshes after any knot.el
command that changes its project, as a show buffer does; a buried
one waits for `g`. When a refresh finds the document deleted, the
buffer shows a notice in place of its contents.

Documents need knot CLI 0.15.0 or later. With an older CLI, knot.el
warns, and the section always reads `_(no documents)_`.

## Deferral

`z` in the list or show buffer defers the ticket at point, or
undefers it when it is already deferred. Defer asks for a summary,
recorded as a note when non-empty; undefer asks nothing. With marks
in the list buffer, `z` sends every marked id in one call and
refuses a marked set that mixes deferred and other tickets. A deferral
that cascades down `:parent` shows up on the refresh that follows.

The list views hide deferred tickets. `f` → `d` shows them in the
current list buffer: with no status filter the view asks for every
non-terminal status, and with one it adds the deferred status. The
header line reads `+deferred` while it is on. It is off in a new
list buffer, kept across `l` / `r` / `b` and `g`, ignored by the
closed view, and cleared by `F`. The deferred status renders in the
`knot-status-deferred` face.

When the project has deferral off, `z` and
`knot-list-toggle-deferred` signal
`knot: deferral is off in this project` and `f` hides `d`.

## Timestamps

The show buffer renders the `created`, `updated`, and `closed` fields
and the `## Notes` headers in your local timezone
(`2026-06-23 22:53 -0300`). Only a ticket in a terminal status carries
`closed`, so the line is absent on live tickets. It is the archive's
ordering key — see [Sorting](#sorting) — and the show buffer is where
you read it at full precision; the `Age` column only buckets it.
This is display only — tickets store UTC and the CLI emits UTC, so
the capture buffers opened by `b` (edit-body) and `n` (add-note) show
the stored UTC instants, since their text is committed back verbatim.

## Sorting

`o` opens the sort transient. Picking a key applies it client-side
over the cached rows — no fresh subprocess — using a natural
direction: descending for the time-valued keys (`created`, `updated`,
`closed`), ascending for the rest. `d` flips direction; `R` clears the
buffer-local sort so the view default applies again.

View defaults: `list`, `ready`, and `blocked` sort by priority
ascending; `closed` sorts by **close time descending**, reproducing
the order `knot closed` itself emits. Sorting the archive by `updated`
instead would let a post-close note or retag float a ticket above
tickets that were actually closed after it.

The `x` (closed) sort key appears only in the closed view — the CLI
stamps `closed` on terminal rows only, so elsewhere the key would
collapse every row to nil.

`created`, `updated`, and `closed` have no matching column, so the
column-header sort indicator stays blank while one of them is active;
the header-line `sort=` chip is the readout. `S` on a column header
still works and updates the chip.

## Age column

`Age` renders time since a row's `closed` stamp when it has one, and
time since `updated` otherwise. The choice follows the *row*, not the
view, so a closed ticket reads the same in the closed view and in a
live view narrowed by `--status closed`. For an archived ticket,
time-since-close is the meaningful age; its `updated` clock keeps
ticking on post-close edits that say nothing about when the work
ended.

One consequence worth knowing: `S` on the `Age` header sorts by
`updated` in every view, including `closed`. In the closed view that
reorders rows into a sequence the rendered cells no longer explain —
the header chip reads `sort=updated↓` to say so. The closed view's
default sort already gives you close-time order without touching the
header.

## Smooth scrolling

`knot-list-mode` and `knot-deps-mode` enable `pixel-scroll-precision-mode`
on entry so trackpad scrolling feels native. The mode is a global minor
mode and is CPU-intensive on some setups; opt out by setting
`knot-pixel-scroll` to `nil` before either buffer is created. Setting
the variable to `nil` after the mode is already active does not disable
it — knot only declines to turn it on.

```elisp
(setq knot-pixel-scroll nil)
```

## Transient discoverability

On Emacs 30.1, enable `(which-key-mode 1)` for free transient
discoverability — partial keypresses pop a key-completion buffer that
renders the existing transient group labels, so the dispatch / update
/ deps / links / tags transients are self-explanatory without
memorising bindings.

## Evil / Doom users

`knot-evil-mode` is an opt-in global minor mode that rewires knot.el's
read-only buffers for evil normal state. `evil` is a soft dependency;
the package loads without it, and toggling the mode on raises
`user-error` when evil is missing.

Activation is destructive in the evil-collection sense — the setup
function strips the colliding stock-Emacs bindings from each
`knot-*-mode-map` and adds the new bindings via `evil-define-key*`
into each mode's auxiliary keymap for normal state. The mode is
idempotent; toggling it off does not restore the original bindings
(reload `knot.el` to revert).

### Binding table

All bindings live in evil **normal state**. Visual state is unbound
(no bulk-action workflow). `knot-capture-mode` opens in **insert**
state; `C-c C-c` commits and `C-c C-k` discards regardless of state.

| Scope                  | Key          | Command                            |
|------------------------|--------------|------------------------------------|
| Global (read-only)     | `?`          | `knot` dispatch                    |
|                        | `gr`         | `knot-refresh`                     |
|                        | `q`          | context quit                       |
| `knot-list-mode`       | `RET`        | `knot-list-show-at-point`          |
|                        | `f`          | `knot-list-filter`                 |
|                        | `o`          | `knot-list-sort`                   |
|                        | `s`          | `knot-start`                       |
|                        | `x`          | `knot-close`                       |
|                        | `z`          | `knot-defer-toggle`                |
|                        | `K`          | `knot-delete`                      |
|                        | `M`          | `knot-update-from-show` (transient)|
|                        | `m`          | `knot-list-mark`                   |
|                        | `u`          | `knot-list-unmark`                 |
|                        | `U`          | `knot-list-unmark-all`             |
|                        | `D`          | `knot-deps-transient`              |
|                        | `L`          | `knot-links-transient`             |
|                        | `T`          | `knot-tags-transient`              |
| `knot-show-mode`       | `RET`        | context action                     |
|                        | `+`          | `knot-show-add-at-point`           |
|                        | `-`          | `knot-show-remove-at-point`        |
|                        | `r`          | `knot-show-retitle-ac`             |
|                        | `s`          | `knot-start`                       |
|                        | `x`          | `knot-close`                       |
|                        | `z`          | `knot-defer-toggle`                |
|                        | `K`          | `knot-delete`                      |
|                        | `M`          | `knot-update-from-show` (transient)|
|                        | `[` / `]`    | prev / next ticket                 |
|                        | `D`          | `knot-deps-transient`              |
|                        | `L`          | `knot-links-transient`             |
|                        | `T`          | `knot-tags-transient`              |
|                        | `E`          | `knot-show-edit-via-emacsclient`   |
| `knot-deps-mode`       | `TAB` / `<backtab>` | navigation                  |
|                        | `f`          | `knot-deps-toggle-full`            |
|                        | `q`          | `knot-deps-quit`                   |
| `knot-document-mode`   | `RET`        | `push-button`                      |
|                        | `TAB` / `<backtab>` | navigation                  |
|                        | `q`          | `knot-document-quit`               |
|                        | `M`          | `knot-document-transient`          |
|                        | `K`          | `knot-document-delete`             |

`m` / `u` / `U` add dired-style marks to `knot-list-mode` rows. `m`
marks the row at point and advances one line; `u` unmarks and
advances; `U` clears the entire set. With an active region, `m` and
`u` operate on every overlapping row and deactivate the mark.
Marked rows render a `*` in the padding column and the
`knot-marked` face on the row body; the header-line gains a
`[N marked]` chunk while the set is non-empty. The set is buffer-
local and survives refresh (`g` / `gr`), filter changes, and sort
changes — point is preserved across refresh on the same row id,
and ids that fall out of view (e.g. after a filter change or an
external mutation) silently drop. Switching view with `l` / `r` /
`b` / `c` clears the set, since the row set is conceptually
different across views.

When `knot-update-from-show` (`,` / `M`) is invoked in
`knot-list-mode` with marks non-empty, each frontmatter suffix
fans out across the marked set: the prompt prefixes a
`(N marked)` chunk and offers no default value, then one
`knot update --<flag> <value>` subprocess runs per id in display
order. Per-id `user-error` failures are caught and the loop
continues; a single `knot--after-mutation` refresh fires once at
the end. The minibuffer reports the outcome as `M: K ok` or
`M: K ok, F failed: <id> (reason), …`. Marks persist across the
run, and rows that fall out of the current view (e.g. status
flipped to closed under the `ready` view) auto-prune at refresh
time. With marks empty the existing single-id behavior applies
(operate on the row at point, current-value default still
prefills). `s` (start) and `x` (close) remain single-id; bulk
long-form mutation (`e d b n`) is intentionally excluded.

`+` in `knot-show-mode` is field- and section-aware. On the
`tags:` frontmatter line (the `knot-field` value span) it
dispatches to `knot-update-add-tags`. Otherwise it reads the
`knot-section` text property at point and dispatches:
`## Acceptance Criteria` → `knot-show-add-ac`, `## Blockers` →
`knot-deps-add`, `## Linked` → `knot-links-add`, `## Blocking` →
`knot-show-add-rdep` (adds a ticket that depends on the current
one), `## Documents` → `knot-show-add-document` (see
[Documents](#documents)). When point is outside any of those five
sections and not on the `tags:` line, `+` pops
`knot-show-add-transient` (`a` acceptance, `d` dep, `l` link, `t`
tag, `D` document). The five `+`-aware sections are always
rendered, with an italic placeholder when empty.

`-` calls `knot-show-remove-at-point`, the symmetric remover —
dispatching on the row's text property: the `tags:` line →
`knot-update-remove-tags`, a `## Blockers` row → `knot undep`, a
`## Blocking` row → reverse `knot undep`, a `## Linked` row →
`knot unlink`, an acceptance row → `--remove-ac`, a
`## Documents` line → `knot document delete`. `-` shadows
evil's `evil-previous-line-first-non-blank` motion in knot-show
buffers; use `k` for up-line.

`r` on an acceptance row calls `knot-show-retitle-ac`, which asks
for a new title starting from the current one and sends `knot update
--ac <n> --retitle`. The criterion keeps its position and its done
state. A blank title is refused, and an unchanged one writes
nothing. Retitling needs knot CLI 0.16.0 or later. Under `knot-evil-mode`, `r` shadows evil's `evil-replace`,
which has nothing to replace in a read-only buffer.

`K` in both `knot-list-mode` and `knot-show-mode` calls
`knot-delete` against the contextual id (row at point in list,
`knot-show--id` in show — marks are ignored, mirroring `s` / `x`).
A y/n confirm runs bare `knot delete`; on a `has_incoming_refs`
refusal a popup buffer (`*knot-delete: <id>*` in
`knot-delete-refusal-mode`) opens with the CLI's refusal message,
then lists referrers as `<id>  (:field)` and the ticket's
documents one id per line, each group only when non-empty, with
buttonized ids. A second y/n, counting both, offers `--cascade`.
Cascade `n` leaves the popup open so the user can `RET` into a
referrer or document, edit it, and re-invoke `K`; `q` dismisses
the popup. On success the deleted ticket's show buffer (if any) is
killed, its windows restoring via the back-buffer chain, and visible
list buffers refresh.

RET on the `tags:` line still invokes the full `knot-update-set-tags`
replace via `knot-show--field->command`; use `+` / `-` for deltas
and `RET` for a full replace, or pop `T` for the full transient.

The `M` transient owns every field mutation and opens from both
`knot-show-mode` and `knot-list-mode` (operating on the row at point
in the latter). Frontmatter suffixes (`s` status, `p` priority, `m`
mode, `t` type, `a` assignee, `P` parent) are always offered;
long-form suffixes (`e` description, `d` design, `b` body, `n` note)
are shown only in `knot-show-mode` — drill into a row via `RET` first
to edit long-form sections. The standalone show-mode bindings for
`e d b n` are dropped when `knot-evil-mode` is on; they collide with
evil operators and motions. In the document buffer the mode drops
`,` and `e` too, and `M` opens the document transient, whose `e`
edits the body.

Tags live behind their own top-level `T` transient
(`knot-tags-transient`), parallel to `D` deps / `L` links: `a`
`knot-update-add-tags` and `r` `knot-update-remove-tags` apply
deltas via `--add-tag` / `--remove-tag` (idempotent, repeatable,
with `completing-read-multiple` over the project-wide tag union
for add and over the current-or-marked tag union for remove);
`T` invokes the existing `knot-update-set-tags` for a full
`--tags` replace. All three honor `knot-list--marks` for fan-out;
empty input is a silent no-op.

The `f` transient (`knot-list-filter`) scopes the active view via the
same flags the CLI accepts: `m` mode, `t` type, `s` status, `T` tag,
`a` assignee, `p` priority (0..4), `P` parent, `c` component, `C`
closure, `l` limit, `A` acceptance-complete, `d` show deferred (see
[Deferral](#deferral)), `R` clear all. Empty input on any prompt
clears the filter for that dimension. Every filter composes
(intersects) with the rest and shows in the header-line as
`<flag>=<value>`.

The `P` parent prompt offers only umbrella tickets (those with
children, the same signal as the `CHLD` column) and, when point is on
an umbrella row, pre-fills that row's id so `,P RET` filters to it
immediately. `C-u ,P` widens the candidates to include
closed/archived umbrellas.

The `C` closure filter takes no prompt: it scopes the view to the
undirected transitive closure of seed tickets over parent/deps/links
— "everything related to these tickets." Seeds are the marked rows in
display order if any, otherwise the ticket under point (the same
marks-or-cursor rule the bulk operations use); any ticket is a valid
seed. It renders as `closure=<seeds>` in the header-line. `C-u C`
clears only the closure filter, leaving other active filters intact.

The `c` component filter is the closure's single-seed companion: it
scopes the view to the live-induced connected component of one seed
over parent/deps/links (closed tickets are non-conductive) — the
island the `CC` column reveals. It takes no prompt and one seed only:
the ticket under point, or the single marked row; more than one mark
is ambiguous and refuses with a message. It renders as
`component=<seed>` in the header-line. Component and closure are
mutually exclusive (the CLI rejects them together), so setting one
clears the other. `--component` is unavailable in the closed view, so
`c` there is a no-op with a message; a component filter carried into
the closed view is hidden and restored on return. `C-u c` clears only
the component filter.

The `CC` column (leading, leftmost) numbers the live-induced
connected components: rows sharing an ordinal belong to the same
island, largest component first. Singletons render `-`. Unlike the
CLI — which hides the column when every row is a singleton — knot.el
always shows it, matching the `CHLD`/`LEV`/`CPL` convention.

The `DOCS` column, between `CHLD` and `LEV`, names the document
types each row owns, comma-joined, and `-` on a row that owns none.
Unlike `CC`, `CHLD`, `LEV` and `CPL`, it appears only when some row
in the view owns a document, as in the CLI. It is not sortable.

A `knot start` or `knot close` refused because the ticket lacks a
document type the project requires for the target status
(`:required-docs`) shows the CLI's message followed by the missing
types, e.g. `knot: 1 required document type missing: spec`.

### Doom Emacs

Paste-ready snippet for `~/.doom.d/packages.el` + `config.el`:

```elisp
;; packages.el
(package! knot
  :recipe (:host github :repo "UniSoma/knot" :files ("emacs/knot.el")))
```

```elisp
;; config.el
(use-package! knot
  :commands (knot knot-list knot-show)
  :config
  (knot-evil-mode +1)
  (map! :map (knot-list-mode-map knot-show-mode-map
              knot-info-mode-map knot-deps-mode-map)
        :localleader
        :desc "Dispatch"  "?" #'knot
        :desc "Refresh"   "r" #'knot-refresh
        :desc "Start"     "s" #'knot-start
        :desc "Close"     "x" #'knot-close
        :desc "Modify"    "M" #'knot-update-from-show
        :desc "Deps"      "D" #'knot-deps-transient
        :desc "Links"     "L" #'knot-links-transient
        :desc "Tags"      "T" #'knot-tags-transient)
  (map! :map knot-list-mode-map
        :localleader
        :desc "Filter"    "f" #'knot-list-filter
        :desc "Sort"      "o" #'knot-list-sort))
```

Doom users typically alias `,` to localleader, so `,` is not bound by
`knot-evil-mode`; the `M` binding replaces the non-evil `,` keymap
entry that opens the update transient in both `knot-show-mode` and
`knot-list-mode`.
