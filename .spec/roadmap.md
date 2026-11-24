# Roadmap

The milestones of Switchyard and the ideas for later ones, with the decisions behind them.
A feature's spec decides its scope; this page says what comes when, so work on one milestone does not implement anything from a later one.
Update it when a spec or decision adds, moves or completes a milestone (`R-DEV-11`).

## Done

- Milestone 1, the walking skeleton ([001](specs/001-walking-skeleton/spec.md)).
- Milestone 2a to 2e: correct for one real upgrade ([002](specs/002-single-upgrade/spec.md)), high risk ([003](specs/003-multi-node/spec.md)), operating ([004](specs/004-operating/spec.md)), completeness ([005](specs/005-completeness/spec.md)), and federated users and closing gaps ([006](specs/006-federated-users/spec.md)).

The [PRFAQ](../docs/prfaq.md) lists what each delivered.

## Milestone 2, hardening: remaining parts

- 2f, security gaps:
  - the proxy refuses changes to UMA permissions while a cluster records: the resources that users own, the permissions they share, the requests they receive and the user-managed policies, which Keycloak keeps in the authorization store and Switchyard does not replicate (`L-26`, `D-185`);
  - the proxy enforces the freeze on structural edits, refusing writes to the admin REST API outside user data and dynamic client registration while a cluster records (`L-27`, `D-126`).
- 2g, metrics: a counter of the items each node sends, per type and capture state, also while asleep, and the size of each batch sent, on Keycloak's metrics endpoint, so operators can size the queue before they wake Switchyard, and the proxy's queue, delivery and replication lag on its management interface (`D-122`, `D-125`, [011](specs/011-metrics/spec.md)).
- 2h, can wait: transient sessions; the diff-based apply is dropped (`D-101`).
- 2i, completeness: Switchyard fits into existing setups, starting with the proxy sending `Forwarded` or `X-Forwarded-*` headers to the clusters, symmetric to what it accepts, so an administrator can take the proxy out again without reconfiguring Keycloak ([013](specs/013-completeness/spec.md)).

## Milestone 3, queue on disk

A spill of each target's queue to local files as cheap storage, not persistence, and a graceful stop that delivers or saves the queue (`D-131`).

## Not scheduled

Milestones:

- Canary routing, where the proxy sends chosen traffic to the cluster that does not serve the rest, by client IP address, a cookie, a user ID or chosen session IDs, so a new version can be tried before the switch (`D-129`, [012](specs/012-canary/spec.md)).
- Capture of structural edits, starting with clients, through wrapped providers and model proxies as in 2e, to shorten the freeze on structural realm, client, role and group edits (`C-14`, `D-105`).
- Phase 2, differential token and HTTP analysis.
  Leave room for it, but do not implement it.

Enhancements:

- Markers signed with an HMAC under a key the proxy keeps in memory, so a client cannot forge a route to the drained-from cluster (`D-132`, `TM-5`).
- User capture at a finer grain, per changed field or relation, to send less data, once the proxies of 2e prove reliable (`D-101`).
- `switchyard.*` options for every Quarkus property an operator needs, such as ports, TLS and tracing, so Switchyard can set opinionated defaults and validate them (`D-79`).

Ideas:

- Replication of authentication sessions and authorization codes, so a switch needs no draining; a spike decides first (`D-133`).
- Routing fields encrypted deterministically under the item key, so single-use records can be resynced and the proxy's log holds no clear IDs (`D-179`).
- An endpoint that marks a proxy instance not ready, so an operator narrows several instances to one at the load balancer before waking Switchyard (`D-180`).
- Separate secrets for the extension and the proxy and for operators on the proxy's management interface, as they grant different capabilities (`D-181`).
- Replication of the state of Keycloak's workflows (`WORKFLOW_STATE`), with due steps run only on the cluster that serves, so a step neither runs twice nor goes missing after a switch (`L-28`).
- Replication of UMA permission tickets in steps, so sharing and approving need no freeze while Switchyard records: first the pending requests, created only and applied idempotently by resource, scope and requester, then approvals, then revocations; resources and user-managed policies stay frozen (`L-26`).
  Capture needs a wrapped permission ticket store, as the authorization store fires no events, and Keycloak creates a request in its own transaction after the grant's has rolled back; both are unverified.
- Handling of organization invitations, so an accepted invitation does not stay pending on the other cluster (`L-35`): either a wrapped organization provider that captures the invitation's removal, or a sweep at the end of recording that removes each invitation whose email belongs to a member of its organization, which Keycloak never invites, so such an invitation is stale.
  The revoked invitation token alone does not name the invitation, as its key holds the user, the expiry and a nonce, not the invitation's or the organization's ID.
- A proxy that merges an SSF poll from both clusters while the other one runs: it sends the poll's acknowledgments to both, which ignore the IDs they do not hold, and merges the two maps of security event tokens up to the receiver's maximum, since a token left out stays pending; each token keeps its own signature (`L-36`).
- The public repository's ideas ([010](specs/010-public/spec.md)).

## Not planned

Rolling updates of the proxy and several proxy instances while Switchyard records; the proxy runs as a single instance then, and is replaced, or runs as several instances, only while Switchyard sleeps (`D-60`, `D-130`).
