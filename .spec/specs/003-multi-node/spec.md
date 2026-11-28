# 003 Correct with many nodes and every flow (Milestone 2b)

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [ingestion and nodes](../../capabilities/ingestion-and-nodes.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md) and [wire format](../../capabilities/wire-format.md) capabilities; this spec is history, with the review's decisions.

## Goal

Make the replication correct when a cluster has several Keycloak nodes, and close the gaps of Milestone 2a that let state differ between the clusters: detached client sessions, single-use records, user changes without events, and requests that reach a cluster before the batch they depend on.
The wire contract, the proxy's single sequencer and the cutover state machine stay as they are; this milestone adds a lock to the capture, two item types, one ordering key, a user-change tracker and a hold in the proxy (`D-18`, `D-29`).

## Scope

In scope, in the order of delivery (see [Delivery order](#delivery-order)):

1. The multi-node race guard of `D-29` (`L-7`).
2. Replication of detached client sessions (`L-9`, `L-10`, `L-11`).
3. Replication of single-use records (`L-12`), and with it the continuation of the device flow, CIBA and pushed authorization requests on the other cluster.
4. The per-request hold (`L-2`).
5. Tracking of user changes without events through Keycloak's user cache invalidations (`L-13`, `L-14`).
6. A table of the protocol steps the proxy attributes to a cluster and the steps that fall back (`C-10`).
7. An operations guide for the new options.

Out of scope (Milestone 2c, `D-53`, `D-69`):

- A recording and sleeping mode per cluster, and OpenTelemetry tracing.

Out of scope (Milestone 2d, `D-68`, `D-69`):

- Service-account sessions with refresh tokens, capture of credential writes through a wrapped `UserProvider`, mirroring of stored events.

Out of scope (Milestone 2e, `D-18`, `D-53`, `D-69`):

- Diff-based apply, transient sessions.

Out of scope (not scheduled):

- Authentication sessions: a flow in progress stays on the cluster that started it (`C-10`).
- Tracking of user changes without events between two logins or refreshes when Keycloak's user cache is disabled, which is always the case with the `stateless` feature (`L-21`).
- Brute-force detection state, impersonation sessions and the realm-wide "sign out all sessions", as in the [002 spec](../002-single-upgrade/spec.md#scope).
- End-to-end encryption of credential material between the Keycloak nodes ([threat model](../../../docs/threat-model.md) `TM-2`).

## Terms

The terms of the constitution, the [001 spec](../001-walking-skeleton/spec.md#terms) and the [002 spec](../002-single-upgrade/spec.md#terms) apply.
In addition:

- **Guard**: the lock on the stored rows of a batch's users, or of its sessions, that the SPI holds while it reads the snapshots and sends the batch.
- **Guarded batch**: a batch whose snapshots the SPI read under the guard.
- **Single-use record**: an entry in Keycloak's `SingleUseObjectProvider`, with a key, a lifespan and optional notes.
- **Single-use key hash**: the SHA-256 of a single-use record's key, in base64url; the proxy orders by it without learning the key.
- **Hold**: the proxy's delay of a public request until the batches it depends on are delivered to the request's target cluster.

## Requirements

Requirements use EARS and continue the numbering of the 001 and 002 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds` (the IDs of all users its items name), `sessionIds` (the IDs of all sessions its items touch), `singleUseKeys` (the single-use key hashes of all single-use records and revoked token IDs its items touch), where an absent list means none, and an ordered list `items` (`C-8`, `CA-9`).
- **R-WIRE-2** THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `USER_DELETE`, `USER_LOGOUT`, `USER_SESSIONS`, `SESSION_SYNC`, `SESSION_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_PUT`, `SINGLE_USE_REMOVE` or `TOKEN_REVOKE` and a type-specific body.
- **R-WIRE-10** THE SYSTEM SHALL carry in a `SINGLE_USE_PUT` the record's key, its expiry time in epoch milliseconds, which is absent for a write with `replace` because Keycloak keeps the record's lifespan without exposing it, and its notes, in a `SINGLE_USE_REMOVE` the record's key, and in a `TOKEN_REVOKE` the revoked token's ID and its expiry time in epoch milliseconds.
- **R-WIRE-11** THE SYSTEM SHALL carry an `unguarded` flag in the envelope, where an absent flag means a guarded batch or a batch of Milestone 1 or 2a.

### Race guard (SPI on the source cluster)

- **R-SPI-28** WHEN the transaction that captured a batch has committed, THE SPI SHALL start a new transaction, lock the stored rows of the batch's users in ID order and then those of its online and offline sessions in ID order, read the users' and sessions' snapshots in that transaction, send the batch, and end the transaction only after the dispatch has completed, failed or timed out (`CA-8`, `D-29`).
- **R-SPI-29** WHEN none of a batch's users and sessions has a stored row, THE SPI SHALL send it unguarded with the `unguarded` flag and count it.
  This happens for users of a user federation without import, which have no stored row (`A-33`), when the batch names none of their live sessions.
- **R-SPI-43** WHEN all items of a batch are single-use records or revoked tokens, THE SPI SHALL send it without a lock and without the `unguarded` flag, because it carries only the state that its transaction captured and names no user or session; a batch with a removal or a logout takes the lock, so it is sent after every snapshot read before its commit (`A-34`, `D-37`).
- **R-SPI-30** THE SPI SHALL take the lock through JPA with a pessimistic write lock that does not wait, and retry it with backoff and jitter until the dispatch timeout has passed since the commit.
- **R-SPI-31** IF the SPI cannot take the lock before the dispatch timeout, THEN THE SPI SHALL read the snapshots and send the batch without the lock, set the `unguarded` flag, log one `WARN` line with the identifiers and the resync request body of `R-SPI-25`, and count it (`C-5`).
- **R-SPI-32** WHEN the SPI reads a snapshot under the guard and the user or session no longer exists, THE SPI SHALL drop that item, unless the item records a removal that the capturing transaction made, which it sends as captured.
- **R-SPI-13** Removed: the guard replaces the JVM-local user locks (`D-31`).
- **R-RSY-2** (restated) WHEN the SPI builds a resync batch, THE SPI SHALL read and send it under the guard of `R-SPI-28` … `R-SPI-30`, and respond to the administrator with the proxy's outcome; IF it cannot take the lock before the dispatch timeout or the dispatch fails, THEN THE SPI SHALL fail the administrator's request, unlike for a captured batch.

### Detached client sessions

- **R-SPI-33** WHEN a `REFRESH_TOKEN` error event reports a refresh token that exceeded its allowed reuse, THE SPI SHALL add a `SESSION_SYNC` for the event's session, in the form of the refresh token, to a batch of its own, and send it as for a successful event (`L-9`, `KF-12`).
- **R-APL-16** WHEN applying a `SESSION_SYNC`, THE SPI SHALL also remove the session's client sessions whose clients the item does not list, for captured batches as for resync batches (`L-9`, `L-10`, `L-11`).

### Single-use records

- **R-SPI-34** WHEN a Keycloak transaction writes a single-use record with `put`, `putIfAbsent` or `replace` and the write takes effect, THE SPI SHALL add a `SINGLE_USE_PUT` with the record's state after the write to that transaction's batch, and WHEN it removes a record, a `SINGLE_USE_REMOVE`, except for records whose key starts with `code:` or `refreshLock:` (`A-30`, `D-32`); a record whose key ends with `.revoked` becomes a `TOKEN_REVOKE` of the ID before the suffix instead (`A-31`, `D-40`); the item names a pushed authorization request by `par:<key>`, without the realm ID that 26.8 adds to the key (`D-51`).
- **R-SPI-44** WHEN a Keycloak transaction rolls back after it wrote single-use records with `putIfAbsent`, `replace` or `remove`, which Keycloak applies at once and the rollback leaves in place, THE SPI SHALL send a batch with the last of these writes per key, as `R-SPI-34` maps them, and nothing else (`CA-11`, `D-52`).
- **R-SPI-35** THE SPI SHALL capture single-use records by wrapping the provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the record, including sessions that Keycloak opens with `runJobInTransaction`.
- **R-SPI-41** WHEN a Keycloak transaction adds an entry to `RevokedTokenProvider` and the entry is new, THE SPI SHALL add a `TOKEN_REVOKE` with the entry's ID and expiry time to that transaction's batch, by wrapping the provider that Keycloak would otherwise select, where Keycloak has `RevokedTokenProvider`; a batch holds one `TOKEN_REVOKE` per token ID, also when both this wrapper and `R-SPI-34` see the revocation (`A-31`, `D-33`, `D-40`).
- **R-APL-17** WHEN applying a `SINGLE_USE_PUT` with an expiry time, THE SPI SHALL store the record with the item's key and notes and the lifespan left until the item's expiry time, and skip it if the expiry time has passed; WHEN applying one without an expiry time, THE SPI SHALL replace the notes of the existing record, keeping its lifespan, and skip it if the record is absent (`D-42`); WHEN applying a `SINGLE_USE_REMOVE`, THE SPI SHALL remove the record and treat an absent record as success; WHEN applying a `TOKEN_REVOKE`, THE SPI SHALL add the entry to `RevokedTokenProvider`, or where the target has no such provider the single-use record `<id>.revoked`, with the lifespan left until its expiry time, skip it if the expiry time has passed, and treat an existing entry as success; a single-use key `par:<key>` is stored as the target's Keycloak names a pushed authorization request (`D-51`).
- **R-SPI-25** WHEN a dispatch fails (`R-SPI-12`), THE SPI SHALL include in its `WARN` line the request body of a resync (`R-RSY-1`, `R-RSY-5`) that covers every user, session and revoked token of the batch, and the single-use key hashes and expiry times of its single-use records, without credential material, single-use keys or notes.

### Resync of revoked tokens

- **R-RSY-5** WHEN a resync request (`R-RSY-1`) also lists revoked token IDs with their expiry times, THE SPI SHALL add to the resync batch a `TOKEN_REVOKE` for each ID that `RevokedTokenProvider` on the source cluster contains and whose expiry time has not passed, and skip the other IDs; the IDs count towards the maximum of `R-RSY-4` (`D-36`).
- **R-RSY-4** (restated) IF a resync request is not authorized, names no users, sessions or revoked tokens, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without building a batch.
- **R-DLV-9** (restated) WHEN the proxy shuts down gracefully, THE PROXY SHALL log, for each batch still queued or being delivered, a `WARN` line with its `seqId`, its source and target cluster, the identifiers of `R-SPI-25` and the request body of a resync that covers every user, session and revoked token of the batch, without credential material, single-use keys or notes.

### Tracking of user changes without events

- **R-SPI-37** WHEN Keycloak's user cache on a node of the source cluster sends an invalidation for a user to the other nodes of its cluster, and the same Keycloak transaction's batch has no `USER_UPSERT` or `USER_DELETE` for that user, THE SPI SHALL send a batch with a `USER_UPSERT` for that user, or a `USER_DELETE` if it no longer exists, read and sent under `R-SPI-28` (`L-13`).
- **R-SPI-38** THE SPI SHALL see these invalidations by wrapping the `ClusterProvider` that Keycloak would otherwise select, so it sees only the invalidations that the node itself sends, once per change and cluster, with an embedded or an external Infinispan; it SHALL not track invalidations sent while applying a batch (`C-7`, `D-34`).
- **R-SPI-39** Removed by `D-57`: the SPI ignores an invalidation of all cached users of a realm or of all realms, which follows only a cache clear or a frozen structural change.
- **R-SPI-40** WHERE Keycloak's user cache is disabled, THE SPI SHALL log one `INFO` line at startup that user changes without events reach the other cluster only with the user's next login or refresh (`L-21`).
- **R-SPI-42** WHERE Keycloak's user cache is disabled, which is always the case with the `stateless` feature (`A-32`), WHEN a `REFRESH_TOKEN` event occurs, THE SPI SHALL add a `USER_UPSERT` for the user before the `SESSION_SYNC`, as a stop-gap where invalidations are missing (`D-35`).

### Ordering (proxy)

- **R-DLV-2** WHILE a target cluster is ready, THE PROXY SHALL send its queued batches to the SPI apply endpoint of the batch's realm such that batches sharing a user ID, a session ID or a single-use key hash are delivered one at a time in increasing `seqId` order, while batches that share none are delivered concurrently up to the configured concurrency limit (`C-8`, `CA-9`).
- **R-DLV-5** IF the delivery fails in any other way, THEN THE PROXY SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID, a session ID or a single-use key hash with it.

### Per-request hold (proxy public listener)

- **R-PRX-19** WHILE the mode is draining, WHEN a public request names a user or a session that a batch still queued for the request's target cluster also names, THE PROXY SHALL hold the request until no such batch is queued or the hold timeout expires, and then forward it (`L-2`, `C-5`).
- **R-PRX-20** THE PROXY SHALL take the names from the payload of the `KEYCLOAK_IDENTITY` cookie (`sub`, `sid`), and for token, revocation, introspection and logout requests from the payload of the `refresh_token`, `token` or `id_token_hint` parameter (`sub`, `sid`), without verifying signatures, because they serve only to delay a request.
- **R-PRX-21** IF the number of held requests reaches the configured maximum, THEN THE PROXY SHALL forward further requests without holding them and count them.
- **R-PRX-22** THE PROXY SHALL count held requests, and requests whose hold timed out, per target cluster in the status.

### Logout ordering (proxy)

- **R-PRX-24** WHEN the proxy ingests a batch from one cluster with a `SESSION_LOGOUT`, a `USER_LOGOUT` or a `GRANT_REVOKE`, THE PROXY SHALL drop from the batches of the other cluster that are queued for this cluster, and not yet in delivery, every `SESSION_SYNC` that the logout removes: the same session in the same form, the user's online sessions, or the user's offline sessions that list the client (`D-37`).
- **R-PRX-25** WHEN the proxy ingests a batch from one cluster with a `SESSION_SYNC` while a batch from the other cluster with a logout of `R-PRX-24` that removes that session is queued or in delivery for this cluster, THE PROXY SHALL drop that `SESSION_SYNC`, because the session was read before the logout reached this cluster (`A-34`, `D-37`).
- **R-PRX-26** THE PROXY SHALL keep a batch from which it dropped all items in the queue with its `seqId`, deliver it as an empty batch, and count the dropped items per target cluster in the status.
- **R-PRX-27** WHILE the mode is draining, WHEN the proxy ingests a batch from one cluster with a `SESSION_LOGOUT`, a `USER_LOGOUT` or a `GRANT_REVOKE`, THE PROXY SHALL also queue these items for the cluster they came from, ordered after every batch for that cluster that names the session or the user, so a `SESSION_SYNC` that this cluster applied while the logout ran cannot keep a session alive; a `SESSION_LOGOUT` removes nothing else, because Keycloak never reuses a session ID, while a `USER_LOGOUT` or `GRANT_REVOKE` also removes sessions that started on that cluster before the echo was applied (`A-34`, `D-37`, `D-55`, `L-22`).

### Stickiness for other flows

- **R-PRX-23** WHILE the mode is draining, THE PROXY SHALL route the protocol steps of the [routing table](#routing-of-protocol-steps-while-draining) as it states, and every other request under `R-PRX-7`.

### Configuration

- **R-CFG-1** THE PROXY SHALL take as configuration the settings of the [002 spec](../002-single-upgrade/spec.md#configuration), the hold timeout (`2s` by default) and the maximum number of held requests per target (`1000` by default).
- **R-CFG-3** THE SPI SHALL take the settings of the [002 spec](../002-single-upgrade/spec.md#configuration) as Keycloak SPI options; the guard is always on and has no switch (`D-31`).
- **R-CFG-4** THE SYSTEM SHALL compare shared secrets in constant time, and never write them, `secretData`, `credentialData`, single-use keys or notes to logs, status output or error responses (`C-11`).

### Documentation

- **R-DOC-2** THE SYSTEM SHALL extend `docs/operations.md` with the guard, the replicated single-use records and their credential material, the batches that are sent unguarded and how to heal them (`R-SPI-29`, `R-SPI-31`, `L-18`), the hold and its options, the tracking of user changes without events and its limits (`L-21`), the larger refreshes of `R-SPI-42` in the queue sizing, and the [routing table](#routing-of-protocol-steps-while-draining).

## Routing of protocol steps while draining

`C-10` asks every specification to list which steps the proxy attributes to a cluster and which fall back to the mode's default routing, the drained-to cluster.
A step that falls back works on the drained-to cluster when the state it needs has been replicated, which this milestone adds for single-use records.

| Step | Attributed by | Works on the drained-to cluster because |
|---|---|---|
| Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker (`R-PRX-7`) | attributed |
| Authorization code redemption | code marker (`R-PRX-5`, `R-PRX-6`) | attributed |
| Refresh, revocation, introspection, user info, logout | falls back | sessions are replicated |
| Device authorization: verification and polling | falls back | the device and user code records are replicated (`R-SPI-34`) |
| CIBA: callback and polling | falls back | the request and result records are replicated (`R-SPI-34`) |
| Pushed authorization request, then authorization | falls back | the request record is replicated, with its key translated between the versions (`D-51`); the authorization request starts a browser flow on the drained-to cluster |
| SAML artifact resolution | falls back | the artifact record and the client session note that holds the response are replicated |
| Action token link from an email | `AUTH_SESSION_ID` marker (`R-PRX-7`) if the browser has one, otherwise falls back | attributed, or the token is signed with the shared keys (`C-14`) and its single-use record is replicated; a token bound to an authentication session (`asid`) that only the other cluster has starts a new flow there, or fails for an account link (`L-16`) |

## Delivery order

The areas are independent enough to ship one after another, each with its tests green, in decreasing order of risk:

1. The race guard, always on.
2. Detached client sessions, which rely on the guard: without it, an older snapshot could remove a client session that a later commit added.
3. Single-use records, with the ordering key of `CA-9`.
4. The per-request hold.
5. Tracking of user changes without events.

## End-to-end scenario

A Testcontainers test (`R-E2E-5`) runs the scenarios of the race spike (`R-SPK-2`) with two `BLUE` nodes that share one database and with at least 20 runs per scenario.
After each run, once the queue has drained, it checks that `GREEN` shows the same users and sessions as `BLUE`.

A second test (`R-E2E-6`) runs in the shared environment of Milestone 1 (`D-12`), with `GREEN` ready and the mode `BLUE`:

1. Log a user in with two clients, and reuse a refresh token of one client beyond its allowed reuse on `BLUE`.
   `GREEN` no longer shows that client's client session, and still shows the other.
2. Start a device authorization on `BLUE`, switch to `DRAINING_TO_GREEN`, approve it in the browser and poll the token endpoint.
   Both reach `GREEN`, and the poll returns tokens.
3. Revoke an access token through the proxy.
   Introspecting it on `GREEN` reports it inactive.
   A third test (`R-E2E-7`) starts `GREEN` with the `stateless` feature, switches to `GREEN`, repeats this step there, and checks that a recovery code used in a login on `GREEN`, as in step 4, is gone on `BLUE` after the user's next refresh (`R-SPI-42`); `BLUE` keeps 26.6.4, which has no `stateless` feature, so applying into a stateless cluster stays untested (`D-48`).
4. Log a user in on `BLUE` with one of the user's recovery codes, which removes the code without a user event (`D-49`).
   `GREEN` no longer accepts that recovery code.
5. In `DRAINING_TO_GREEN`, slow down `GREEN`'s apply beyond the forward timeout, for example with a test-only delay, so a batch for the user's session stays queued, and refresh the session's token through the proxy.
   The proxy holds the refresh until the batch is delivered, and the refresh succeeds on `GREEN`.
6. In `DRAINING_TO_GREEN`, refresh a session's token on `GREEN` and log the same session out on `BLUE` at the same time, at least 20 times with new sessions.
   After the queues have drained, neither cluster shows any of these sessions.

## Assumptions

- **A-24** Each write to `SingleUseObjectProvider` that matters across clusters runs in a Keycloak transaction, and the provider's own write takes effect only at the commit (`InfinispanSingleUseObjectProviderFactory`, `RemoteInfinispanSingleUseObjectProviderFactory`, `JpaSingleUseObjectProvider` in 26.8.2).
- **A-25** Keycloak resolves the single-use store through `session.getProvider(SingleUseObjectProvider.class)` (`DefaultDatastoreProvider` in 26.8.2), so a provider of higher order can wrap the provider that would otherwise be selected.
- **A-26** `UserCacheSession` sends its invalidations from its `commit()`, after the database commit, with one call to `session.getProvider(ClusterProvider.class).notify(…)` on the node that made the change (`UserCacheSession` and `CacheManager` in 26.8.2); this holds for the embedded and the external Infinispan, so a provider of higher order can wrap it as in `A-25`.
  It also sends them after a rollback, which is harmless, because the SPI reads the current state.
- **A-27** A periodic user federation sync invalidates each user it changes by ID, not the whole realm; verified for LDAP in 26.6.4 (`LDAPStorageProviderFactory` evicts each updated or removed user from the user cache), and `R-SPI-39` covers the other case.
  The end-to-end tests do not run an LDAP server (`D-49`).
- **A-28** The payloads of the `KEYCLOAK_IDENTITY` cookie and of refresh, access and ID tokens are JWTs whose `sub` and `sid` the proxy can read without a key (`AuthenticationManager` in 26.8.2); lightweight access tokens and some grants omit `sid`, and requests without these names are not held.
- **A-29** The guard's lock waits behind Keycloak's own writes to the same user row, including its deletes, so a snapshot read under the guard includes every change that committed before it.
- **A-30** Two kinds of single-use records matter only on the cluster that wrote them (`OAuth2CodeParser` and `AbstractRefreshTokenProvider` in 26.8.2):
  - `code:` records hold an authorization code's data; the code marker routes its redemption to the issuing cluster while draining (`R-PRX-7`), and a cluster without the record rejects the code, so not replicating it allows no replay;
  - `refreshLock:` records serialize concurrent refreshes of one client session on one cluster for at most 15 seconds, and Keycloak removes them in a transaction of their own.
- **A-31** From 26.7, Keycloak records revoked tokens and used action tokens through `RevokedTokenProvider` (`TokenRevocationEndpoint`, `AuthenticationManager.finishedRequiredActions` and `Organizations` in 26.8.2), which `session.getProvider(RevokedTokenProvider.class)` resolves (`DefaultDatastoreProvider`), so a provider of higher order can wrap it as in `A-25`.
  Without the `stateless` feature, its provider stores them in the single-use store as `putIfAbsent(<id>.revoked, …)` (`InfinispanRevokedTokenProvider`); 26.6.4 has no `RevokedTokenProvider` and writes the same keys to the single-use store directly (verified).
  Without the `stateless` feature, its provider stores each entry in the single-use store with the key suffix `.revoked` (`InfinispanRevokedTokenProvider`); with it, a JPA provider writes the entry to the table `REVOKED_TOKEN` and bypasses the single-use store (`JpaRevokedTokenProvider`).
  No other Keycloak code writes keys with the suffix `.revoked`, so capturing at `RevokedTokenProvider` covers both modes once.
- **A-32** The `stateless` feature disables Keycloak's user cache, and enabling the user cache with it is an invalid configuration, so with `stateless` there are never user invalidations (user statement).
- **A-33** A user of a user federation without import, for example LDAP with import off, has no row in Keycloak's user table, while a live user session has a row in the session table, because persistent user sessions are enabled (`A-2`).
- **A-34** Keycloak never reuses the ID of an online session, and Keycloak's delete of a session row, by a local logout or by an applied one, waits for a pessimistic lock that another transaction holds on that row; so a snapshot read under the guard is either sent before the logout's batch or finds the session gone.
  An offline session takes the ID of the online session it comes from (`UserSessionManager.createOrUpdateOfflineSession`), so a new offline grant from the same online session after a revoke reuses the ID; a logout of it then errs on the safe side, removing or dropping the new offline session, whose user grants it again (added in the review of [018](../018-queue-spill/spec.md)).
- **A-35** Keycloak commits the after-completion steps of a transaction in the order they were enlisted, and its user session provider enlists the step that writes persistent sessions when it is created; verified in 26.6.4 and 26.8.2 (`DefaultKeycloakTransactionManager`, `DefaultInfinispanTransactionProviderFactory`, `D-62`).

## Known limitations

- **L-16** An action token that is bound to an authentication session (`asid`) reaches the cluster that holds that session only if the browser carries that cluster's `AUTH_SESSION_ID` marker while draining.
  Otherwise, for example in another browser, after a newer flow in the same browser, or after the draining ended, it reaches a cluster without that session.
  There, a password reset, an email verification or required actions start a fresh flow and complete, and the user logs in again (`LoginActionsService.handleActionToken` in 26.8.2).
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made, because the handler needs the original session (`IdpVerifyAccountLinkActionTokenHandler`); the user starts the login with the identity provider again.
- **L-17** A single-use record of a batch that the SPI or the proxy could not deliver is not resynced: its key can be a bearer secret, for example a device code, so the logs carry only its hash, and the store cannot find a record by its hash (`D-36`); until the record's short lifespan ends, the other cluster accepts the record's token, code or proof once more, or lacks a device authorization or pushed request that the record held (`R-SPI-25`).
- **L-18** The row lock orders guarded batches, also those of one node, but an unguarded batch (`R-SPI-29`, `R-SPI-31`), mainly one for a user of a user federation without import, has no lock, so it can deliver an older snapshot after a newer one, including a session snapshot after the session's logout, as in `L-7`, whether the other batch comes from the same node or another; the `WARN` line of `R-SPI-31` carries the resync request body that heals a batch whose lock wait timed out, while a batch without stored rows (`R-SPI-29`) logs only at `DEBUG`, so the operator resyncs a user that two nodes changed at the same moment.
- **L-19** A request that names neither a user nor a session (for example a device poll or a CIBA poll) is not held, so during a backlog it can still fail as in `L-2`.
- **L-21** Without Keycloak's user cache, which the `stateless` feature always disables (`A-32`), Keycloak sends no invalidations, so user changes without events reach the other cluster only with the user's next login (`R-SPI-1`) or refresh (`R-SPI-42`), a later event for the user, or a resync (`R-RSY-1`); for a user without an active session, this can be much later; for example, a HOTP or recovery code that Keycloak marks as used in a login that the user then abandons or fails at a later step, such as a required action or the consent screen, works once more on the other cluster.
- **L-22** Removed: the echo of a `USER_LOGOUT` or `GRANT_REVOKE` (`R-PRX-27`) that also removes a session started at the same moment on the cluster the logout came from is not a limitation (`D-56`).

This spec removes `L-2` (except `L-19`), `L-7` (except `L-18`), `L-9`, `L-10`, `L-11`, `L-12` (except `L-17`), `L-13` (except `L-21`) and `L-14`, and declares `L-5` and `L-22` not limitations (`D-56`).

## Constitution amendments

- **CA-8** `C-3` lets the SPI read the snapshots after the commit, in a new transaction that holds the lock on the users' rows while it sends the batch, instead of in the prepare hook of the triggering transaction, and drops the JVM-local user locks (`D-31`); that transaction writes nothing, so no uncommitted data is shipped, and the wait for the lock is bounded by the dispatch timeout and fails open (`C-5`, `D-29`).
- **CA-9** `C-8` orders batches by single-use key hash as well as by user ID and session ID, so the writes of one single-use record, for example a device code and its approval, are delivered in order.
- **CA-12** `C-5` bounds the delay of a request by the wait for the guard's lock plus the dispatch, each bounded by the dispatch timeout, as the lock wait must be longer than the proxy's timeout for queueing (user decision during the T-52 review).
- **CA-13** `C-14` drops the recommendation to turn refresh token rotation off, as rotation behaves as on a single cluster (user decision during the T-52 review).
- **CA-14** `C-14` freezes removing the imported users of a user federation and unlinking them, as these change users without an event and name no user (`D-57`).

## Decisions from the review

- The guard is always on, because production clusters with one node are rare, and the SPI drops the JVM-local user locks (`D-31`).
- The cost of the guard is not measured, so the guard needs no switch (`D-31`).
- The SPI does not replicate authorization code records and refresh locks (`D-32`, `A-30`).
- Without the user cache, a refresh also sends the user, as a stop-gap (`R-SPI-42`, `D-35`).
- User changes without events are tracked by wrapping `ClusterProvider` instead of listening on the embedded `work` cache, which also covers an external Infinispan (`D-34`).
- A logout is permanent without separate tombstones; a logout still in the proxy's queue acts as one until it is delivered: the guard also locks session rows and orders logout batches after earlier snapshots, and the proxy drops session snapshots that a logout supersedes while it is still in the queue and sends logouts back to their origin while draining (`R-SPI-28`, `R-SPI-43`, `R-PRX-24` … `R-PRX-27`, `D-37`); Keycloak keeps no tombstones.
- Revoked tokens can be resynced like users and sessions, while they exist on the source; single-use records cannot, because their keys can be bearer secrets (`R-RSY-5`, `L-17`, `D-36`).
- Revoked tokens are captured at `RevokedTokenProvider`, so they replicate with and without Keycloak's `stateless` feature (`D-33`).
- The hold reads unverified token payloads and is active only while draining; a forged name delays only the request that carries it (`TM-15`).

## Traceability

| Constitution | Requirements |
|---|---|
| `C-3` (`CA-8`, `CA-11`) | `R-SPI-28` … `R-SPI-32`, `R-SPI-43`, `R-SPI-44`, `R-RSY-2`, `R-SPI-37`, `R-SPI-42` |
| `C-5` (`CA-12`) | `R-SPI-28`, `R-SPI-25`, `R-DLV-9`, `R-SPI-31`, `R-PRX-19`, `R-PRX-21` |
| `C-6` | `R-WIRE-1`, `R-WIRE-2`, `R-WIRE-10`, `R-WIRE-11`, `R-APL-16`, `R-APL-17`, `R-SPI-41` |
| `C-7` | `R-SPI-38`, and `R-APL-16`, `R-APL-17`, which apply under `R-APL-1` with `MIRROR_INBOUND_APPLY` set |
| `C-8` (`CA-9`) | `R-WIRE-1`, `R-DLV-2`, `R-DLV-5`, `R-PRX-19`, `R-PRX-24` … `R-PRX-27` |
| `C-10` | `R-PRX-23`, [routing table](#routing-of-protocol-steps-while-draining) |
| `C-11` | `R-CFG-4`, `R-RSY-4`, `R-RSY-5`, `R-PRX-20`, `R-PRX-21` |
| `C-14` | `R-DOC-2` |
| `C-15` | `R-E2E-5`, `R-E2E-6`, `R-E2E-7` |
