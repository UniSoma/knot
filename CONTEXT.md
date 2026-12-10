# Knot — Domain Context

> Glossary of domain terms used in this codebase. Filled in lazily as `/grill-with-docs` (or equivalent) resolves terminology questions during work. Empty is fine — proceed silently if nothing here applies.

## Language

### Release verification gates

**CI test**:
The `bb test` suite run by `.github/workflows/ci.yml` on push to `main` and on every PR. Covers unit and integration tests across ubuntu/macos/windows. Gates merge, not release.
_Avoid_: "the test suite" without qualifier — ambiguous with the release gate.

**Pre-push smoke**:
The local single-platform check in `/release` Step 9 that a freshly built host **Release binary** starts and reports the expected version. Runs on the maintainer's machine before `git push --tags`. Prevention layer.

**Release gate**:
The tag-triggered workflow that builds every **Release binary**, smoke-tests each one (and the bbin install) on its own platform, and publishes the GitHub Release only when all of them pass. A tag whose gate fails has no Release.
_Avoid_: "release-tag smoke" (the retired detection-only workflow it replaced), "the CI workflow" without qualifier.

**Release binary**:
One babashka runtime for a given OS/arch with the knot uberjar appended, shipped as a release asset. Knot publishes one per platform babashka publishes.
_Avoid_: "native binary" — suggests GraalVM native-image or jolt, which it is not.

### Ticket relationships

**Parent / Children**:
A *composition* relationship — the parent is the umbrella that names a piece of work and carries its narrative; children are the pieces that belong under it. A child has exactly one parent (or none). An umbrella may have its own independent work (integration, docs, closure summary) beyond what any child delivers.
_Avoid_: "blocks" (that's `deps`), "sub-task" without specifying composition vs sequencing.

**Umbrella progress**:
The `terminal / total` tally of an umbrella's **direct** children (children-of-children are not counted). Surfaced as the `CHLD` column in listings (`list`/`ready`/`blocked`/`closed`) and as `## Children (d/t)` on `show`; emitted as `children_total`/`children_terminal` in `--json`. "Terminal" counts every closed child including `Won't do:` closures — it measures "off the umbrella's plate," not "successfully completed." Asserts nothing about readiness: an umbrella at `0/5` can still be `ready` (its own work is what's ready, not its children).
_Avoid_: "completion %", "percent done" (implies success-only and a 0–100 scale we don't render), "open-children column" (that's the gating signal ADR 0003 rejected — this is a pure rollup).

**Deps**:
A *sequencing* relationship — every id in a ticket's `:deps` must reach a terminal status before the ticket is `ready`. Missing referents count as non-terminal (broken-ref-as-blocker).
_Avoid_: "parent of", "depends on the umbrella" (umbrella ≠ blocker).

**Links**:
A loose "see also" relationship between tickets — no readiness, composition, or hierarchy semantics. Used for "related context" only.

**Ready**:
A live (non-terminal) ticket whose every `:deps` entry is in a terminal status. Computed; not a stored field. Parent/children do not affect readiness, and neither does deferral: a **Deferred** ticket whose deps are all terminal is ready. It is only hidden from the default views, so `ready ⇔ level 0` stays exact.

**Blocked**:
A live ticket with at least one non-terminal `:deps` entry. A **Deferred** dep is non-terminal, so it blocks like any other.

**Deferred**:
A live ticket parked on purpose: sound, but not to be worked now. A project has a deferred status only when it lists one in its statuses; without it, deferral is off and nothing can be deferred. It sits in the project's deferred status, a lifecycle position like any other status, so a ticket can't be deferred and in progress at once. Deferred is not terminal: the ticket stays in the live directory, still blocks its dependents through `:deps`, still holds its umbrella open, and still counts in the live graph metrics. What deferral changes is what the views show by default: they leave deferred tickets out unless the deferred status is asked for by name. Deferring an umbrella defers its whole live subtree, and undeferring it brings the subtree back. Each ticket carries its own deferred status, and no ticket inherits it from its parent at read time. Undeferring returns a ticket to the intake status. A ticket can also be started or closed straight from deferred. The `defer` command takes only a live ticket: a ticket in a terminal status is reopened first, though setting the deferred status directly still moves it out of the archive.
_Avoid_: "stash" / "stashed" (suggests git's stack and pop), "icebox", "someday", "parked" as the status name (fine in prose), "archived" (deferred tickets are live; the archive holds only terminal ones), "snoozed" (there is no wake-up date; a ticket leaves deferral only by an explicit transition).

**Referrer**:
A live or archived ticket that names another ticket's id in any of its relationship fields (`:parent`, `:deps`, `:links`). The inverse of those three fields, viewed from the referenced ticket's side. Surfaced by `knot delete <id>` as the `has_incoming_refs` envelope: a target's referrers either block the bare delete or get rewritten by `--cascade`.
_Avoid_: "incoming ref" (non-noun, splits the vocabulary), "blocker" (that's a `:deps` semantic specifically), "back-reference" (drifts toward implementation).

**Closure**:
The undirected transitive closure of one or more seed tickets over the `:parent`, `:deps`, and `:links` axes — every ticket reachable from a seed by walking any of those edges in either direction, plus the seeds themselves. Computed over the full corpus (archive included) so the membership set is graph-faithful regardless of status; per-command display filters then decide which members appear. Surfaced as `--closure <id>[,<id>…]` on `list`/`ready`/`closed`/`blocked`, with `--via parent,deps,links` to narrow the participating axes.
_Avoid_: "subgraph" (drifts toward implementation), "neighborhood" (suggests 1-hop), "related set" / "connected component" (loses the transitive-from-a-seed framing).

**Leverage**:
The number of *live* tickets that transitively depend on a given ticket through `:deps`, computed over the **live-induced** deps subgraph — the size of its directed forward unblocking cone, the ticket itself excluded. Measures how much downstream work is ultimately gated by the ticket: closing a high-leverage ticket moves the most other work toward `ready` and dissolves the most of the deps graph's "waiting" structure. A plain count over the live-induced subgraph — closed tickets are both excluded from the tally *and* non-conductive (a since-closed intermediary severs the chain, so it cannot carry waiting through itself) — not depth-, priority-, or edge-weighted. An axis *orthogonal* to readiness — it is neither a component of `ready`/`blocked` nor gated by them; a deps-leaf with a large cone is simultaneously `ready` and highest-leverage.
_Avoid_: "centrality" / "degree" (undirected, all-axes — leverage is directed and `:deps`-only), "priority" (intrinsic value; leverage is purely structural), "marginal unblock" / "immediate unblock" (the count that become `ready` the instant it closes — a different, scheduling-oriented scalar), "heatmap" (a *presentation* of leverage, not the metric itself).

**Level**:
For a live ticket, the length of the longest chain of *live* blockers beneath it through `:deps`, computed over the **live-induced** deps subgraph — `0` when every dep is terminal (the ticket is **Ready**), `n` when some chain of `n` still-open deps must close first. Answers "how many rounds of closes away is this?"; partitioning a set of tickets by level yields the order in which an orchestrator can run them (level 0 now, level 1 once level 0 closes, and so on). Whole-graph, not umbrella-scoped: a blocker outside the parent still counts, because it still gates. A closed intermediary severs the chain, exactly as in **Leverage**. A missing referent is a live leaf blocker (level ≥ 1 — keeps `ready ⇔ level 0` exact); a ticket with no *finite* longest chain has no level (`null` / `-`) — which covers both sitting on a live `:deps` cycle and merely depending through one, because a cycle is a data error `knot check` reports, not a schedule. Surfaced as the `LVL` column / `level` JSON field on `list`/`ready`/`blocked` (never on `closed`, which holds no live rows), so `knot blocked --parent <id> --json | jq 'group_by(.level)'` is the wave order and no `waves` command is needed. An axis *orthogonal* to leverage — leverage looks *forward* (the cone of live work this ticket gates), level looks *backward* (the depth of live work gating this ticket); a ticket can be level 0 and highest-leverage at once.
_Avoid_: "cycle member" (level is absent whenever no finite chain exists, which is a wider set than the cycle itself), "depth" (ambiguous with the parent/children tree), "wave" (the orchestrator's name for "the set of tickets sharing a level" — a consumer term, not a ticket property), "leverage" (the opposite direction), "blocked count" (the number of direct open deps, not the chain length), "tier" / "rank" (imply priority).

**Coupling**:
For a live ticket, the count of *distinct live tickets* it is directly connected to through `:deps` (in either direction) or `:links`, computed over the **live-induced** graph — its undirected 1-hop degree over those two axes, deduped across them. Measures local entanglement: how much surrounding live context you must hold to reason about the ticket, so a high-coupling row marks where complexity concentrates in the open backlog. `:parent` is deliberately excluded (umbrella structure is organized load already carried by **Umbrella progress**, not tangle) and closed neighbors do not count (a resolved dep is not current load). An axis *orthogonal* to leverage: leverage is directed, `:deps`-only, and forward ("what work this gates"); coupling is undirected, `:deps`+`:links`, and local ("how tangled this is to think about").
_Avoid_: "centrality" / "betweenness" (path-based and opaque; coupling is a plain 1-hop degree), "articulation point" / "cut vertex" (the prescriptive cut-finder deferred to v2; coupling is the diagnostic gradient), "complexity" (overloaded with effort/estimation — coupling is purely structural), "leverage" (the orthogonal directed-`:deps` cone), "closure" (a full-corpus membership filter; coupling is a live-induced per-row count).

**Connected components**:
The partition of the **live-induced** undirected graph — over all three axes (`:parent` ∪ `:deps` ∪ `:links`) — into maximal mutually-reachable clusters, where closed tickets are non-conductive (not nodes; edges incident to them dropped, so a cluster joined only through a closed bridge splits). Names which tickets form *one body of work*: two rows in the same component are reachable from each other through live relationships. Surfaced as the leading `CC` column / `cc` JSON field, where each ≥2-member component gets a throwaway global ordinal (size-descending, largest = 1, ties by min member id) and singletons render `-` / `null`. Membership and size are *filter-independent* (computed over all live tickets, never re-partitioned per view). A whole-island grouping, distinct from coupling's per-row local degree and leverage's directed forward cone.
_Avoid_: "closure" (a full-corpus *single-seed* membership filter where closed tickets still conduct — connected components are whole-backlog, live-induced; the scope asymmetry is deliberate), "coupling" (a per-row 1-hop scalar, not a partition), "cluster id" / "stable id" (the ordinal is a within-snapshot reading aid recomputed every invocation, not an identifier), "island" as a UI term (use "component").

**Component filter**:
The action-companion to **Connected components**: `--component <id>` on `list`/`ready`/`blocked` admits exactly the tickets in the same live-induced component as the seed — where the `CC` column *reveals* the live islands, `--component` *isolates* one to work on it. It restricts the **traversal** (closed = non-conductive), so it sees the same partition the `CC` column promises, and is therefore a distinct flag from `--closure` — not a live mode of it: `--closure` walks the full corpus where a closed ticket still conducts, so a live `A`—closed `C`—live `B` chain is one closure but two live components. Shape is fixed (ADR 0014): a single id resolved by partial match (never an ordinal — ordinals are throwaway), all axes (no `--via`), seed must be live (a closed seed is a fail-fast error, not a silent empty), and mutually exclusive with `--closure` (both → fail-fast). Membership is computed over the full live corpus and intersected before the display filters, so `--component X --tag p0` is `(X's live component) ∩ (p0-tagged)`; the `CC` column is left untouched (it renders the cluster's constant global ordinal). Not on `closed` — the archive holds no live components.
_Avoid_: conflating it with **Closure** ("live closure", "`--closure --live`" — the closed-bridge case makes them different graphs, ADR 0014), "component <ordinal>" (the seed is an id, never the throwaway `CC` ordinal), "isolate the subgraph" (drifts toward implementation; say "isolate the component").

**View**:
One of the four listings — `list`, `ready`, `blocked`, `closed` — as a whole: the set of tickets it starts from (live, **Ready**, **Blocked**, or terminal), narrowed by a scope (**Closure**, **Component filter**, or parent) and by the display filters, then truncated by `--limit`. The four views share one shape and differ only in where they start; every flag they accept means the same thing on each. A view is *live* when it starts from live tickets (`list`, `ready`, `blocked`) and *terminal* when it starts from the archive (`closed`). The computed graph metrics — **Leverage**, **Coupling**, **Level**, **Connected components** — are attached only by live views, and within a live view only to live rows: a closed row that a live view surfaces (`list --status closed`) carries no metric, because it is not a node of the live-induced graph. **Umbrella progress** is not a graph metric and appears on every view.
_Avoid_: "source" (the code's name for where a view starts, not the view itself), "listing" as a countable noun ("the four listings" — say "the four views"; "listing" is the act), "report" / "query" (a view is a command's output shape, not an ad-hoc question), "the closed list" (say "the closed view" — "list" is a different view).

### Ticket lifecycle

**Intake status**:
The status a new ticket starts in, and the one a reopened or undeferred ticket returns to: the first of the project's statuses that is neither the active status, the deferred status, nor terminal.
_Avoid_: "open" as the name of the lane (it is only the default intake status); "backlog".

**Acceptance criterion**:
One checkable line in a ticket's `acceptance` list, a title and a done state, which the acceptance gate requires checked before the ticket can go terminal. A criterion is addressed by its position (the number `knot show` prints beside it) or by its exact title, which no other criterion on the same ticket carries; rewording it keeps both its position and its done state.
_Avoid_: "checkbox" or "AC item" for the stored criterion (the checkbox is the `show` render, see **Derived section**); "renaming" a criterion by removing and re-adding it (that is a new criterion, appended unchecked, and every later position shifts).

**Transition gate**:
A check a status transition must pass before it is written: the *acceptance gate* on active→terminal (every frontmatter criterion checked), the *open-children gate* on active→terminal and *→active (no child in a non-terminal status), and the *required-documents gate* on entry into any status the project lists under **Required documents**. A gate is *cleared* by satisfying it or *bypassed* with `--force`, and it fires on the transition, not the command — `close`, `start`, `status`, and `update --status` all meet the same gate. Distinct from **Deps**, which block readiness rather than transitions, and from the release verification gates above, which gate merges and releases rather than tickets.
_Avoid_: "gates" for what deps do to readiness (say "blocks"); "validation" for a gate (that's `check`, which reads and never blocks a write); "lock".

**Override record**:
The `--summary` a bypassed **Transition gate** demands on a terminal transition — the reason the gate was overridden, landing as the closing summary note. It is the summary in a second role, not a second field: a close that bypasses nothing owes no record, and `--force` on a start leaves only a stderr trace because start is provisional.
_Avoid_: "force reason" / "override reason" (say "override record"); treating `--force` as requiring a summary by itself.

### Ticket timestamps

**Close time**:
The instant a ticket reached a terminal status, stamped once at close and emitted as the `closed` field on terminal rows (`knot closed --json`, `knot show --json`). Distinct from two other things the bare word "closed" names in this codebase: the **status value** `closed`, and the **`closed` view / command** that lists terminal tickets. Close time is the archive's natural ordering key — `knot closed` sorts by it descending (stamp-less tickets last), and it is what "how long ago was this finished?" means. Not to be read off `updated`: `updated` keeps moving on post-close notes, retags, and edits, so the two diverge on any ticket touched after it closed (in this repo, roughly a third of the archive).
_Avoid_: "closed date" when the status or the view is meant — say "terminal status" or "the closed view"; "last touched" as a synonym (that's `updated`).

### Ticket storage

**Archive routing**:
A ticket's status *determines* which directory holds its file: terminal statuses live under the archive, everything else in the live directory. Status and location are one fact, not two — every write re-derives the location from the status, so a ticket cannot be closed-but-live or open-but-archived, and no command "archives a ticket" as a separate act from setting a terminal status. One file holds a ticket, and its name carries the ticket's id; a ticket whose file is not named for its id, or whose id more than one file holds, cannot be written until the files are put right, and `knot check` reports both. This is why a ticket's location is always readable off its status, and why reporting a path back to a caller (`meta.archived_to`, ADR 0015) is a convenience rather than a channel carrying information the status doesn't already have. The corollary runs both ways: any command that can set a non-terminal status on an archived ticket un-archives it, whether or not that was the caller's intent; `defer` and `undefer` refuse a ticket in a terminal status instead. Those reported paths are **locators**, not identifiers (ADR 0016): a ticket is *addressed* by its **id**, which is portable and stable across retitles, closes, machines, and clones, while a path merely *locates* its file on one machine.
_Avoid_: "archiving" / "un-archiving" as actions a command performs (they are consequences of a status change — say "closing" or "reopening"); "archived" as a status value (the status is terminal, e.g. `closed`; archived describes where the file sits); treating the archive as immutable history (it is an ordinary directory — `reopen`, `add-note`, `update`, and `delete --cascade` all write into it); a path as a way to name a ticket (no command takes one — say "the id" when you mean the address, "the path" only when you mean the file's location); "duplicate ticket" (say "duplicate id").

**Unparseable ticket file**:
a file in the tickets directory whose frontmatter does not parse or holds no keys. A file with CRLF line endings, a byte-order mark, a leading blank line or no content holds none. `knot check` reports it as `frontmatter_parse_error`. `knot prime` leaves it out of every count and section and names it under `## Unparseable tickets`, or in `project.parse_errors` under `--json`. Every other command that meets it skips it and prints one stderr warning naming the file, except a write that must read every ticket to decide (a move into a terminal or the active status, a move into the deferred status or out of it to the intake status, `delete`, `dep`): that write refuses while the file is there. A command whose id resolves to it still fails, and an id that matches both the id in the file's name and another ticket is ambiguous.

### Ticket body

**Body section**:
The markdown body is a flat list of sections: every `## ` line outside a fenced code block opens one, under any name, and it runs to the next such line. `###` and deeper nest *inside* a section — a section never contains another section. Knot's write surfaces own one section each (`--description` writes `## Description`, `--design` writes `## Design`, `add-note` appends inside `## Notes`), so content handed to them is refused before the write when it carries its own `#`/`##` heading outside a fence, which would open siblings rather than nest, or leaves a fence open, which would swallow the sections after it. `--body` is the one whole-body surface, where `## ` headings are the point.
_Avoid_: "the description" as a synonym for the body (it is one section of it); "subsection" for a sibling `## ` heading (say "section" — the nesting a body has is `###` inside a section).

**Derived section**:
One of the six sections `knot show` prints that no body holds: `## Acceptance Criteria` comes from the `acceptance` field, `## Blockers` and `## Linked` from `deps` and `links`, `## Blocking` and `## Children` from other tickets' `deps` and `parent` read backwards, and `## Documents` from the **Documents** that name the ticket as their owner. `knot show` synthesizes them at render time, after a blank line and under an HTML comment naming the source field and the flag that writes it; `--json` carries the same six as structured keys and keeps `sections` body-only. A render is therefore not a round trip: the same heading written back into the body is a second copy that drifts from the field the moment the field moves, which is why the write surface refuses the five names and `check` flags the ones already on disk.
_Avoid_: "the acceptance section" for something stored (the checklist is display-only — the criteria live in frontmatter); "computed section" or "inverse section" in prose (both are the code's names, and *inverse* covers only the four graph sections, not the checklist); treating a `show` render as a body you can paste back.

### Ticket documents

**Document**:
A markdown record — title, **Document type**, body — owned by exactly one ticket, for material too large or too separate to live in the ticket body (a spec, a plan, a design write-up). Ownership is stored only on the document's side, in its own `ticket` field, and read backwards to list a ticket's documents, the way **Children** are read from `parent`; the ticket stores no list, so there is none to drift. A document's id nests its owner's (`kno-01kqa9sh-d7f3k`) so the owner is readable at a glance, but the `ticket` field decides where they disagree. A document has no status and no relationships of its own: it lives and dies with its owner, which cannot be deleted while it owns any without `--cascade`.
_Avoid_: "attachment" (suggests an arbitrary binary file — a document is always markdown with a type); "doc" as a separate term in prose (fine as shorthand in code and columns); treating a ticket id as a document selector (a bare ticket id never resolves to one of its documents).

**Document type**:
The kind of a **Document**, drawn from the project's allow-list in `.knot.edn` (`:doc-types`), with a project default when none is given. The allow-list is load-bearing because **Required documents** act on it, not merely a typo guard.
_Avoid_: "category", "kind" as synonyms; ticket `type` (a separate field with its own allow-list).

**Required documents**:
The **Document types** a ticket must own before it may enter a given status, set per status in `.knot.edn` (`:required-docs`). Enforced as the *required-documents gate*, one of the **Transition gates**, and bypassable with `--force` like the others.
_Avoid_: "mandatory attachments"; reading it as a `check` rule (it blocks a transition; `check` never blocks a write).

## Relationships

- **CI test** gates merge to `main`; **pre-push smoke** runs locally during `/release` before push; the **release gate** runs post-push on tag and decides whether the Release is published. All three are independent gates with distinct triggers and consumers — none implies the other.
- **Parent** and **Deps** are orthogonal axes. A child may or may not also be a dep of its parent; a dep may or may not also be a child. If a child must finish before the parent's own work proceeds, it goes in the parent's `:deps` *explicitly* — composition does not imply sequencing.
- An umbrella ticket can legitimately appear in `ready` while it has open **Children**: the umbrella's own work (integration, docs, summary) is what's ready, not the children.
- **Links** never participate in readiness.
- A **Document** belongs to exactly one ticket and never participates in readiness; its only effect on a ticket's lifecycle is through **Required documents**.

## Example dialogue

> **Dev:** "Should the v0.4 release-plan ticket be hidden from `ready` until all its children close?"
> **Maintainer:** "No — the release plan *is* its own work (writing the summary, cutting the tag). Children are what it groups, not what gates it. If a specific child has to land before I can cut the tag, that child goes in the plan ticket's `:deps`."

## Flagged ambiguities

- "the three leverages" for `knot --help` / `knot prime` / the bundled skill — proposed and rejected (2026-08-13). **Leverage** is this glossary's ticket metric (the directed forward unblocking cone); reusing it for knot's documentation architecture puts a second, unrelated meaning on a sharpened term. Those three are the **context surfaces** — *pull*, *push*, and *pointer*, named for when their material enters context. They are documentation vocabulary, not ticket vocabulary, so they are defined in [ADR 0017](docs/adr/0017-three-context-surfaces-pull-push-pointer.md), as amended by [ADR 0019](docs/adr/0019-cli-ships-the-pointer-help-topics-and-skill-install.md), rather than here. *Topic* — a concept guide printed by `knot help <topic>` — is documentation vocabulary for the same reason and lives in 0019.
- "parent blocks parent" — proposed and rejected (2026-05-14). Conflates composition with sequencing; loses the "umbrella has own work" and "optional follow-up child" cases. Sequencing belongs in `:deps`.
