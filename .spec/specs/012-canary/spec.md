# 012 Canary

Status: draft, a conversation starter; not reviewed.

## Goal

Before the switch, an operator or an application team tries the new version with chosen users and applications in production, through the proxy, and returns them to the serving cluster without a new login.
This is the future milestone of canary routing (`D-129`), not scheduled.

Personas: the application owner, who wants to verify the application against the new version before the switch, and the administrator new to Switchyard, who wants confidence in `GREEN` before all users move.

## Scope

In scope: the proxy's routing of chosen traffic to the cluster that does not serve the rest, how an operator sets and clears the canary rules, and the documentation for application owners.

Out of scope:

- A canary by percentage of traffic, which spreads one user across both versions (`D-129`).
- Calling `GREEN` directly, past the proxy, which `C-14` (`CA-2`) forbids; the application owners' page of [008](../008-adoption/spec.md) says so until this milestone.
- Differential token and HTTP analysis (Phase 2).

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHILE the mode is `BLUE` or `GREEN`, THE proxy SHALL route a request to the other cluster when it matches a canary rule: by client IP address, a canary cookie, a user ID, or a chosen session ID (`D-129`).
- THE proxy SHALL take the canary rules on its management interface, authenticated with the shared secret, keep them in its state file, and show them on the status page and in the status JSON.
- THE proxy SHALL refuse canary rules while the other cluster is not ready or does not record, so a canary's changes reach the serving cluster.
- THE proxy SHALL refuse canary rules while the queue for the other cluster has spilled batches, and SHALL route a canary's traffic to the serving cluster while it spills, so a canary user meets no state hours old and the parking of a spilling cluster's state snapshots (`D-221`, [018](../018-queue-spill/spec.md)) never delays a canary's changes for hours.
- THE operations guide SHALL say how an application team tries the new version through a canary, and how a canary user returns to the serving cluster.

## Open questions

- Is it safe when the same user is active on both clusters at once, for example a canary session and a session on the serving cluster, given the race guard and that changes replicate in both directions?
  Notes from a discussion on 2026-12-27, no decision taken:
  - A canary is the one case in which both clusters write the same user at the same time, without the hold of a switch.
    Two full user snapshots written at once cross each other, and each cluster keeps the other's state without its own change; as applying captures nothing, they stay apart until the user's next write.
  - Rules by user ID keep each user on one cluster, so full snapshots suffice; rules by cookie, session or client IP address can put one user on both clusters.
    Some writes reach a canary user on both clusters under any rule: brute-force counters (016), credential counters, and an administrator's edits on the serving cluster.
  - Conflict detection: a cluster that receives a snapshot of a user for whom its outbox holds an unconfirmed change of its own sees a concurrent write, without new metadata, as the refusal of crossing changes does for ends.
    A rule that the serving cluster wins would refuse the canary cluster's snapshot, send a fresh full snapshot back, and count and log the canary's lost change, so both clusters converge.
  - Facet snapshots: a user change carries only the facets it touched, each as its full state (credentials, attributes, role mappings, and so on), with a full snapshot for an unmapped write, a user the target lacks, a resync, and the change after a dead letter.
    Concurrent changes to different facets then both survive, and with the rule above the serving cluster wins per facet, a simple state-based CRDT without timestamps or tombstones in Keycloak's database.
  - Replicating single edits, or CRDTs with tombstones, were set aside: a dead-lettered edit would hold back every later change of its user, and Keycloak's rules, such as credential priority and unique usernames, do not merge.
  - A canary also sends state that the new version wrote, such as credentials in a newer format, back to the old version while it serves, as a rollback does, but for the whole canary.
- How does the proxy know the user ID of a request before the login, and of a request that carries only a token?
- Who sets the canary cookie: the operator by hand, a proxy endpoint that a test user opens, or the application?
- What happens to the canary rules when the operator starts draining: are they cleared, or is draining refused until they are?
- Does a login that starts on one cluster always finish there, through the same marker on the `AUTH_SESSION_ID` cookie as while draining?
- Does a canary need its own readiness and pending-batch checks, since a cluster that receives only canary traffic still has to catch up first?
  For a spill, yes (`D-221`); for a backlog in memory, still open.
