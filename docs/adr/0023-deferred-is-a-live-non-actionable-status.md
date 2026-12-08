# Deferred is a live status that the views hide by default

Projects collect tickets that are sound but months away: ideas for later, epics planned for next year. Until now the only ways to keep them out of `ready` and `knot prime` were a tag the views can't exclude by default, or deleting the ticket. Deleting one loses it. This repo did exactly that with its `future`-tagged concurrency ticket.

We add a **deferred** status, named by a single `:deferred-status` config key (default `"deferred"`). Like `:active-status`, it must appear in `:statuses`, and it can't be terminal, the active status or the intake status. A deferred ticket is **live**: it stays in the live directory, blocks its dependents through `:deps`, holds its umbrella open under the open-children gate, and counts in LEV, LVL, CPL and CC. Deferral changes only what the views show by default. `list`, `ready`, `blocked` and prime's Ready section leave deferred tickets out unless `--status` names the deferred status, and prime reports a separate `deferred: N` count so parked work never disappears entirely. **Ready** stays structural (every dep terminal), so a deferred ticket can be ready and deferred at once, and `ready ⇔ level 0` still holds.

Amended 2026-12-08: when `:deferred-status` is not set and `:statuses` doesn't list `"deferred"`, deferral is off. The config loads, `defer` and `undefer` refuse with an error that says how to turn it on, the views don't change, and `knot info` reports deferral as off. A `:deferred-status` the user sets explicitly must appear in `:statuses`.

Amended 2026-12-08: an explicit `:deferred-status nil` also turns deferral off, whatever `:statuses` lists.

Deferring an umbrella cascades **at write time** down `:parent` (never `:deps` or `:links`). Every live descendant is written as deferred, undeferring cascades back to the intake status, and the move is refused when a descendant is in progress. The cascade belongs to the transition, like the transition gates: `defer`, `status <id> deferred` and `update --status deferred` all trigger it. A ticket may also go straight from deferred to closed (treated as intake → terminal by the gates) or to in progress, neither of which cascades. `knot check` warns about two states this allows without forbidding: a non-deferred child under a deferred umbrella, and a non-deferred ticket that depends on a deferred one.

## Considered options

- **A tag plus a negative filter (`--exclude-tag future`)**: rejected. A tag can't change what the default views show, and the default view is what cold agents read. Every caller would have to remember the exclusion.
- **A terminal status**: rejected. The ticket would move to the archive and count as resolved, so its dependents would look ready and umbrella progress would count it as done. A deferred ticket is unfinished.
- **An orthogonal `deferred: true` field**: rejected. It allows meaningless combinations such as in progress and deferred, and it adds a filter axis to every view. "Not now" is a position in the lifecycle, and the status already records that.
- **Read-time inheritance from a deferred parent**: rejected. Whether a ticket is deferred would depend on walking up its parent chain, the kind of hidden computed state ADR 0003 kept out of readiness. The write-time cascade keeps it one fact per file. The cost is that undeferring an umbrella also brings back a child that had been deferred separately beforehand.
- **Removing deferred tickets from the live graph metrics**: rejected. A ticket that still blocks would vanish from the chain that measures blocking, and a ticket with a deferred blocker would read as level 0 without being ready.
- **A wake-up date (`until:`)**: deferred. Clock-driven state needs a policy for expiry (silent resurfacing? a `check` rule?), and knot has no daemon. A date can be added later without breaking anything.
