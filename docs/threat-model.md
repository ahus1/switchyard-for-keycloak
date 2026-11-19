# Threat model

This document lists the threats that Switchyard adds to a Keycloak deployment during a migration window, and how each is mitigated or which limitation leaves it open.
It covers Milestones 2a to 2c; later milestones update it when they add trust paths.
The [known limitations](../.spec/known-limitations.md) and the [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) hold the details of the limitations named here.

## Scope

In scope:

- the proxy's public listener, which carries all Keycloak traffic;
- the proxy's management interface, with the ingestion, status, cutover, capture and purge endpoints and the status page;
- the proxy's state file;
- the Switchyard extension inside each Keycloak node (the provider JAR from `switchyard-spi`): its capture, its apply, capture and resync endpoints, and its capture record;
- the trace data that the extension and the proxy export;
- the data that the extension replicates, and how the two clusters can disagree during the migration window.

Out of scope:

- Keycloak's own threats, for which Keycloak's security policy and documentation apply;
- changes made directly in the database, which neither Keycloak nor Switchyard supports;
- the infrastructure: the network, the container platform, the database and the operators' workstations.

## Assets

- **The shared secret.**
  Whoever holds it can write any user, credential and session into either cluster, read the status, and switch the traffic.
- **The replicated data.**
  Batches carry password hashes, OTP and WebAuthn credential data, stored identity provider tokens, user attributes and session data, including the session IDs that tokens and cookies refer to.
  They also carry single-use records, whose keys can be bearer secrets, such as device codes, and whose notes can hold pending device, CIBA and pushed authorization requests, and the IDs of revoked tokens.
  With event storage enabled in a realm, they carry its stored user and admin events, with IP addresses, event details and, where the realm includes them, the representations of admin changes.
- **The routing decision.**
  The mode decides which cluster, and so which Keycloak version, serves every request.
- **The capture state.**
  While Switchyard sleeps, no change reaches the other cluster.
- **The consistency of the clusters.**
  Security decisions on the inactive cluster, such as a disabled user, a changed password or a revoked session, must hold after a switch or a rollback.

## Trust boundaries

| Boundary | Callers | Authentication |
|---|---|---|
| Public listener | Browsers, applications, administrators | Keycloak's own; the proxy adds none |
| Management interface (`:9000/q/switchyard/*`) | The extension (ingestion), operators (status, cutover, capture, purge) | Shared secret as a bearer token |
| Status page (`:9000/`) | Operators with a browser | None; read-only |
| Extension apply endpoint (`/realms/{realm}/switchyard/apply`) | The proxy | Shared secret as a bearer token |
| Extension capture endpoint (`/realms/master/switchyard/capture`) | The proxy | Shared secret as a bearer token |
| Extension resync endpoint (`/admin/realms/{realm}/switchyard/resync`) | Administrators, on the internal network only; the public listener answers `404` | Keycloak admin token with `manage-users` of the realm |
| Clone of `BLUE`'s database | Operators | Database access |
| The proxy's state directory | The proxy, operators | File system permissions |
| Trace collector | The extension and the proxy export to it | As the collector is configured |

## Threats

Each threat names its mitigation, and the limitation or decision that leaves a residual risk.

### TM-1 Forged batches with a leaked secret

An attacker with the shared secret posts batches to the ingestion endpoint or to an apply endpoint, and creates users, sets passwords or creates sessions on either cluster, which amounts to taking over any account.

- Mitigation: no default secret, and neither component runs without one (`C-11`); constant-time comparison and no secret in logs, status or errors (`R-CFG-4`); the management interface and the Keycloak instances are reachable only on the internal network (`C-14`); the public listener answers `404` for the extension's paths `/realms/{realm}/switchyard` and `/admin/realms/{realm}/switchyard` in every form Keycloak resolves to them (`R-PRX-8`, `R-PRX-39`, `R-PRX-40`).
- Residual: one secret guards all paths and both directions, and changing it needs a restart of the proxy and of every node.
  The batches are not signed, so the target cannot tell a batch of the proxy from one of another holder of the secret.
  Accepted as `L-15`.
  Planned for Milestone 2e: the end-to-end encryption of `TM-2` authenticates each item's body, so a holder of the secret alone can no longer forge one (`D-97`).

### TM-2 Eavesdropping between the components

An attacker on the internal network reads the secret or the replicated credential data on the ingestion or apply calls.

- Mitigation: the components are on the internal network, and the calls between them use TLS (`C-14`, `CA-7`); `docs/operations.md` lists the replicated credential material and describes the TLS configuration of each call.
- Residual: TLS between the components is not tested yet; a test is deferred as low risk, user decision.
  The proxy reads the credential material of every batch and keeps it in memory, and Milestone 3's JDBC queue would keep it at rest; whoever controls the proxy or its storage can read it.
  Planned for Milestone 2e (`D-97`): the extension encrypts each item's body end to end with AES-256-GCM and a key that is a configured secret of the extension on both clusters, never in the database and never given to the proxy.
  The batch header and each item's envelope stay in the clear as associated data, so the proxy routes, orders, holds and reports without being able to read, alter or move a body.
  The envelope holds only identifiers that the log lines already show, such as user, session and client IDs, key hashes and expiry times, so the proxy can still log each batch it discards with the resync request that heals it.

### TM-3 Bypassing the proxy

A client reaches a Keycloak node directly and skips the proxy's routing, its marker handling and its block of the extension's paths, which include the apply, capture and resync endpoints.

- Mitigation: the precondition that all traffic goes through the proxy and that the Keycloak instances are reachable only on the internal network (`C-14`); the apply and capture endpoints still need the secret (`R-APL-2`) and the resync endpoint an admin token with `manage-users`.
  Where the extension runs without the proxy in the traffic path, for example between upgrades, after the proxy's removal or while it is installed asleep, the operator blocks `/realms/*/switchyard` and `/admin/realms/*/switchyard` in the load balancer or reverse proxy in front of Keycloak, matching decoded and normalized paths (`R-DOC-4`).
- Residual: none beyond the precondition and the operator's rule.

### TM-4 Spoofed client address

A client sends `Forwarded` or `X-Forwarded-*` headers to make Keycloak log, or rate-limit by, another address.

- Mitigation: the proxy takes the client from these headers only when the peer is a configured trusted proxy, matched by IP literal or CIDR range, and otherwise uses the peer; it removes the received headers and sends its own `Forwarded` header (`R-PRX-1`, `R-PRX-17`, `R-PRX-18`).
- Residual: none.

### TM-5 Forced routing to the drained-from cluster

During a draining mode, a client puts the drained-from cluster's marker on its `AUTH_SESSION_ID` cookie or on an authorization code, and the proxy routes the request to that cluster (`R-PRX-7`).
The client can choose the old version, for example to use a vulnerability that the new version fixes.

- Mitigation: the markers route only flow continuations and token requests, and only in a draining mode; in `BLUE` and `GREEN` the proxy strips them and routes by mode (`R-PRX-2`, `R-PRX-4`, `R-PRX-6`); the operator ends the draining mode once the started logins have finished.
- Residual: the window is as long as the operator stays in a draining mode; accepted, user decision.

### TM-6 Memory exhaustion of the proxy

Public traffic creates batches with every login, refresh and logout; while the target is not ready, the proxy queues them in memory without a bound.
An attacker, or simply a long outage of the target, can fill the proxy's memory; a restart then loses the queue (`L-4`).

- Mitigation: the ingestion body is limited to 16 MiB and the buffered token request body to 64 KiB (`R-PRX-16`); the queue per target is limited by `switchyard.queue.max-size`, and a full queue rejects further batches, which the extension logs with their resync requests (`R-DLV-10`, `D-30`); the status shows the pending and rejected batches.
- Residual: an attacker who fills the queue makes the proxy reject changes until it drains, and the operator resyncs them; there is no alert threshold beyond the status.

### TM-7 Abuse of the cutover, the capture state and the purge

An attacker with the secret switches the traffic, for example back to the old version; puts Switchyard to sleep, so changes silently stop reaching the other cluster; or purges a cluster's queue, so the changes in it never arrive.

- Mitigation: the secret (`R-PRX-13`, `R-CAP-6`); only the transitions of `R-PRX-11`, and none to a cluster that is not ready or has pending batches (`R-PRX-12`).
- Mitigation: no capture change and no purge while draining, and no purge of the cluster the mode routes to or of a cluster that is ready (`R-CAP-10`, `R-PRX-38`); no switch to a draining mode unless both clusters record (`R-CAP-11`); the proxy and each node log every capture change, the proxy logs every purge with the number of batches and their `seqId` range, and the status shows the desired and each cluster's capture state.
- Residual: as for `TM-1`.
  A sleep while both clusters are in sync and the mode is steady leaves the other cluster behind without blocking anything until the next switch, which is then refused until Switchyard records again; the changes made while it slept are not replicated, and the operator clones the database again or resyncs the affected users.

### TM-8 Abuse of the resync

An administrator overwrites a newer change on the target with the source's state, or removes sessions on the target (`L-6`).

- Mitigation: the endpoint needs `manage-users` of the realm, which already allows changing these users directly (`R-RSY-1`); a resync reads its snapshots under the guard and fails rather than sending them without it (`R-RSY-2`); resyncs are restricted to the cases where the target cannot have a newer change (`R-RSY-3`); a resync of revoked tokens sends only IDs that the source still contains, so it only adds denials on the target, and a short expiry time from the administrator leaves the target no weaker than without the resync (`R-RSY-5`).
- Residual: accepted in `L-6`.

### TM-9 Security decisions that do not reach the other cluster

During the window, a change that should restrict access happens on one cluster but not on the other, and holds no longer after a switch or a rollback: a revoked session or client session that lives on, a single-use record that can be used again, a user that a federation sync disabled, or an older snapshot that overwrites a password change or a disabled user.

- Mitigation: the extension replicates users, credentials, sessions and logouts, and captures credential writes without events through the wrapped user provider, also without the user cache (`R-SPI-46`); the proxy delivers each user's and session's batches in `seqId` order (`C-8`).
- Mitigation: the extension reads each batch's snapshots under a lock on the rows of its users and sessions, so concurrent changes on several nodes arrive in commit order (`C-3`, `R-SPI-28`); it replicates client sessions that Keycloak detaches after a reused refresh token, and removes client sessions that a session's update no longer lists (`R-SPI-33`, `R-APL-16`); it replicates single-use records and revoked tokens (`R-SPI-34`, `R-SPI-41`); and it sends the users whose cached copies Keycloak invalidates without an event (`R-SPI-37`).
- Residual: `L-17` (single-use records of a lost batch are not resynced), `L-18` (batches sent without the lock), `L-21` (no tracking of user changes without events other than credential writes without Keycloak's user cache), and `L-24` (users of a user federation without import are replicated only with their sessions, so a removed credential, role or group membership, or a sign-out of all their sessions, holds only on one cluster).
  Milestone 2e removes `L-24`; each of the others needs a decision before Milestone 2 ends, as the [known limitations](../.spec/known-limitations.md) state for this group.

### TM-10 Stale or missing changes at a switch

A request reaches the new cluster before a batch it depends on, for example a refresh before the session's last update.

- Mitigation: the proxy refuses a switch to a cluster with pending batches (`R-PRX-12`), and delivers synchronously when the target is ready (`R-DLV-8`).
- Mitigation: while draining, the proxy holds a request whose cookie or token names a user or session of a batch still queued for the request's target, until the batch is delivered or the hold timeout expires (`R-PRX-19`).
- Mitigation: a logout batch is ordered after every earlier snapshot of its sessions, and the proxy drops session snapshots that a logout supersedes (`R-SPI-43`, `R-PRX-24`, `R-PRX-25`).
- Residual: `L-19`, and requests whose hold timed out or that the limit of held requests let through (`R-PRX-21`); the request fails as if the session did not exist, so the effect is a new login, not wider access.
- Residual: a sign-out of all of a user's sessions or a revoked grant while draining also removes a session the user started at the same moment, as a sign-out a moment later would (`D-56`); the effect is a new login, not wider access.

### TM-11 The clone joins `BLUE`'s cluster

`GREEN`, started on a clone, finds `BLUE`'s nodes through the cloned JGroups discovery rows, holds the certificate they trust, and joins their Infinispan cluster, where it reads and writes `BLUE`'s caches.

- Mitigation: the precondition that `BLUE` and `GREEN` never form one cluster: network policies block the cluster traffic, and the clone drops the discovery rows and the certificate before `GREEN` starts (`C-14`, [operations](operations.md)).
- Residual: none beyond the precondition.

### TM-12 Replication loops

An applied batch is captured again and sent back, and the clusters overwrite each other without end.

- Mitigation: the apply flags its Keycloak session, and the extension captures nothing in a flagged session (`C-7`).
- Residual: none.

### TM-13 Credential material in logs and status

Logs, status output or error responses reveal credential data.

- Mitigation: no secret, `secretData`, `credentialData`, identity provider token, single-use key, note, or detail, IP address or representation of a stored event in logs, status or errors (`R-CFG-4`, `A-16`); failed batches in the status list no item contents (`R-STA-2`); the hold logs nothing of the cookies and tokens it reads (`R-PRX-20`).
- Mitigation: Switchyard's spans carry the batch ID, the `seqId`, the realm, the clusters, the source version, the item types with their counts and the outcome, and no user ID, session ID, single-use key or credential material (`R-TRC-4`); the end-to-end tests check it.
- Residual: the failed-dispatch, unguarded-batch and lost-batch log lines name user, session, revoked token and stored event IDs, which the operator needs for a resync; single-use keys appear only as hashes, so their records are not resynced (`L-17`).
- Residual: Keycloak's own spans, which tracing enables, carry what Keycloak puts in them; and the proxy continues a `traceparent` that a public client sends, so a client can choose the trace of its request's spans and, with a sampler that follows the parent, have them sampled.

### TM-14 Code inside Keycloak

The extension runs inside every Keycloak node with Keycloak's privileges, so a flaw in it, or in a library it bundles, affects Keycloak itself.

- Mitigation: the extension bundles only `switchyard-common` and uses the libraries Keycloak provides otherwise (`C-1`); it fails open on the request path, so an error in it does not block a login (`C-5`).
- Residual: the extension relies on Keycloak's internal classes, which can change between versions (`C-2`).

### TM-15 Delaying requests with forged names

A client sends a `KEYCLOAK_IDENTITY` cookie or a token whose unverified payload names a user or session with queued batches, so the per-request hold delays its request, or many such requests fill the proxy's held requests.

- Mitigation: the hold is active only while draining, and only delays: it never changes where a request goes or what it carries, and it waits only for the delivery of batches that are already queued (`R-PRX-19`, `R-PRX-20`); it reads only bodies within the token body limit (`R-PRX-16`); each hold ends after the hold timeout; the number of held requests is bounded, and beyond it requests are forwarded at once (`R-PRX-21`); the status counts holds and timeouts (`R-PRX-22`).
- Residual: during a backlog, an attacker can make other users' requests skip their hold by filling the held requests, which fail as in `L-2`; accepted, user decision.

### TM-16 A tampered or stale state file

Someone with write access to the proxy's state directory, or a volume left from an earlier deployment, makes a started proxy take a mode or a capture state the operator did not choose, so it routes the traffic to the other cluster, or sleeps.

- Mitigation: the proxy reads the file only at startup, refuses to start on a file it cannot parse or with an unknown format version, and logs its mode at startup (`R-PRX-30`); the file holds no queue data, no `seqId` and no secret (`R-PRX-33`), so its directory needs only the proxy's permissions; the status shows the mode and the capture state; a wrong mode routes to a cluster of the same deployment, and a switch from it follows the usual checks (`R-PRX-12`).
- Residual: the proxy cannot tell a stale file from a current one; the operator mounts the state directory of this deployment only, writable by the proxy's user only.

### TM-17 The status page without credentials

The status page on the management port needs no secret, so anyone who reaches the port learns the mode, the capture state, each cluster's readiness and pending batches, and the internal URLs of both clusters, including that an upgrade is underway.

- Mitigation: the page shows no secret, Keycloak version, error message, batch detail or control, escapes every value, and sends headers that forbid scripts and framing (`R-STA-3`); it is read-only, and the endpoints that change anything still need the secret (`R-STA-2`).
- Residual: the management port is exposed only on the internal network, as the operations guide says; whoever reaches it sees the page, and there is no option to turn it off.

### TM-18 Stored events in batches

With event storage enabled in a realm, each batch carries the user and admin events that its transaction stored, so the proxy's queue and the other cluster's event store hold users' IP addresses, event details and, where the realm includes them, the representations of admin changes, which can include personal data.
A reader of the traffic between the components or of the proxy's memory sees them, and a forged batch can add events to the other cluster's audit history.

- Mitigation: the same transport, secret and internal network as the other replicated data (`TM-1`, `TM-2`); the queue is in memory only; no detail, IP address or representation of a stored event in logs, status, spans or errors, and the log lines name an event only by its ID and time (`R-CFG-4`, `R-SPI-25`); the apply writes an event only once per ID, so a repeated batch or resync adds no duplicate (`R-APL-20`); events that the realm does not store are not replicated.
- Residual: the other cluster keeps the events for as long as its realm's expiry settings say, which the freeze keeps the same as on the source; a holder of the secret can add forged events to the audit history, as in `TM-1`.
