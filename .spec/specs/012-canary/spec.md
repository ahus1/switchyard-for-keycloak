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
- How does the proxy know the user ID of a request before the login, and of a request that carries only a token?
- Who sets the canary cookie: the operator by hand, a proxy endpoint that a test user opens, or the application?
- What happens to the canary rules when the operator starts draining: are they cleared, or is draining refused until they are?
- Does a login that starts on one cluster always finish there, through the same marker on the `AUTH_SESSION_ID` cookie as while draining?
- Does a canary need its own readiness and pending-batch checks, since a cluster that receives only canary traffic still has to catch up first?
  For a spill, yes (`D-221`); for a backlog in memory, still open.
