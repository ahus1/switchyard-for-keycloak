# 001 Walking skeleton (Milestone 1)

Status: accepted.

## Goal

Prove end to end, with the thinnest implementation across all three modules, that a user who logged in on `BLUE` keeps the session when traffic switches to `GREEN`, and keeps it again after a rollback to `BLUE`.
Every later milestone extends this slice without structural rework (constitution `C-1` … `C-15`).

## Scope

In scope:

- `switchyard-common`: batch envelope and the item types `USER_UPSERT`, `SESSION_SYNC` and `SESSION_LOGOUT`.
- `switchyard-spi`: an event listener that captures and dispatches batches, and an inbound apply endpoint.
- `switchyard-proxy`: public reverse proxy with cutover modes, management endpoints, an in-memory event store and a readiness-gated delivery worker.
- One Testcontainers end-to-end test that runs the scenario in [End-to-end scenario](#end-to-end-scenario).
- A developer sandbox that starts the same environment for manual exploration, with a README and helper scripts (see [Developer sandbox](#developer-sandbox)).

Out of scope (Milestone 2), split by value and risk (`D-18`):

Milestone 2a, correct for one real upgrade:

- An option to trust the `Forwarded` header from an upstream proxy or load balancer (see `R-PRX-1`).
- `USER_DELETE`, and capture of user changes from admin events and user self-service events (profile, password or credential updates).
- User fields beyond those in `R-SPI-6`: OTP and WebAuthn credentials, federation links, identity provider links, client roles, groups, required actions, custom attributes.
  With several credentials, the item lists them in the user's order, and apply restores that order with `moveStoredCredentialTo`.
  Keycloak's model has no numeric credential priority, only this order, which users change in the admin console or through the admin API.
- Offline sessions.
- Manual resync after a batch that Keycloak could not send to the proxy (`D-13`).
  The SPI's error log names the realm, user ID and session ID of every item in the lost batch, without secrets.
  An admin who finds such an entry triggers a resync per user or per session on the cluster that logged it.
  The resync sends the current state: the user snapshot, the session, or a logout if the session no longer exists.
  The proxy accepts a resync batch only while the sending cluster is the active one in a steady mode (`BLUE` or `GREEN`), and rejects it in the draining modes and after a switch, because the other cluster may have newer writes by then.
- A spike that measures how often same-user writes on different nodes of one cluster reach the proxy out of order, to size the race guards of Milestone 2b.

Milestone 2b, high risk:

- Multi-node race guards: cluster sequence or hybrid logical clock stamps, stale-write rejection, logout tombstones.
- Invalidation-based dirty tracking.
- Cluster stickiness for protocol steps other than browser authentication flows and authorization code redemption, for example the device flow, CIBA, SAML artifact resolution and action tokens.
  These follow the mode's default routing in Milestone 1.
- A per-request check that holds a request while batches it depends on are still queued.
- Replication of single-use records: revoked access tokens, used action tokens, used OTP codes, and the used IDs of client assertions and DPoP proofs.
  The SPI wraps Keycloak's `SingleUseObjectProvider`, captures the security-relevant writes after the commit, and the target stores them with their remaining lifespan.
  Records of flows that the proxy keeps on one cluster, such as authorization codes, are not replicated.

Milestone 2c, can wait:

- Apply compares the item with the target's current state and writes only what differs, so unchanged items cause no cache invalidations or session updates.
  In Keycloak 26.8 the cached user adapter already skips unchanged user fields and role mappings, but the credential manager always invalidates the user, and the client session setters (redirect URI, action, notes) always queue an update.
- Transient (non-persistent) sessions and service-account (`CLIENT_LOGIN`) sessions.
- Mirroring of stored Keycloak events (the login and admin event history kept when event persistence is enabled).
- OpenTelemetry tracing of every step, from capture in the SPI through ingestion, queueing and delivery in the proxy to the user and session upserts on the target, so the full replication latency shows in one trace.
  Trace context propagates with W3C Trace Context and is stored with queued batches; the wire contract leaves room for it (`C-6`).

Out of scope (not scheduled):

- A Docker Compose (or Podman Compose) definition of the sandbox.
  A second environment definition would drift from the one the tests use.
- Switchover per realm, and possibly per user, instead of for the whole deployment, so the target can be tried with a subset of the traffic first.
  Switchover per client is not planned, because one user session spans several clients and would be split between the clusters.
- A configuration freeze that the proxy enforces: during the migration window it rejects public admin REST requests that change realms, clients, roles, groups, identity providers or flows with `409`, while reads and an allowlist of replicated changes pass.
  It relies on admin traffic going through the proxy (`C-14`) and complements, not replaces, the operational precondition; operators need a deliberate override for emergency fixes.
- A phase-out mode that takes the proxy out of the loop gracefully after the final cutover: it stops adding cookie and code markers (`D-9`) but keeps stripping them, until no marked cookies remain and a regular load balancer can replace the proxy.

Out of scope (Milestone 3):

- Proxy high availability: rolling updates of the proxy and several proxy instances, with shared implementations of the `C-12` seams (see `L-4`).
  It builds on the JDBC event store below.
- JDBC event store (`switchyard.queue.mode=jdbc`, H2 and PostgreSQL); queued batches are lost on a proxy restart until then.
  It assigns `seqId` values from a database sequence without per-session caching, so the numbering survives restarts and is ready for several instances (`C-12`).
  Milestone 2 doesn't need it, because only a proxy restart loses the queue, and its race guards stamp batches on the source cluster rather than with the proxy's `seqId`.
- A recording and a sleeping mode per cluster, so the proxy can stay in the path permanently, for example for patch releases or releases of internal extensions, with no SPI overhead while no upgrade is running (`D-14`).
  The proxy keeps the desired mode and an epoch per cluster, not per node, and pushes it to the cluster; the receiving node stores it in Keycloak's server configuration table with a compare-and-set and broadcasts a cluster event.
  Nodes cache the mode, read it before they report ready and re-read it periodically.
  The proxy counts a cluster as recording only after a grace period that covers event propagation, the re-read interval and open transactions, and the A-11 copy must carry that recording epoch.
  Cookie and code markers stay on in both modes, so recording can start at any time.

Out of scope (Phase 2):

- Token claim diffing and HTTP shadow response diffing (`C-13`).

## Terms

In addition to the constitution terms:

- **Peer**: for a cluster, the other cluster.
- **Flow request**: a public request that belongs to an authentication flow started on a specific cluster, as defined in `R-PRX-7`: a flow continuation request or a token request.
- **Drained-from cluster** and **drained-to cluster**: in `DRAINING_TO_GREEN`, `BLUE` and `GREEN`; in `DRAINING_TO_BLUE`, `GREEN` and `BLUE`.
- **Not-applicable rejection**: an apply response with HTTP status `422` and a JSON body whose `error` is `not_applicable`.
  Any other non-success response, including `404`, is a transient failure.
  A missing SPI on the target must not look like a rejected batch.

## Requirements

Requirements use EARS.
"The SPI" is `switchyard-spi` running inside a Keycloak node; "the proxy" is `switchyard-proxy`.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds` (the IDs of all users its items touch) and an ordered list `items`.
- **R-WIRE-2** THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `SESSION_SYNC` or `SESSION_LOGOUT` and a type-specific body.
- **R-WIRE-3** WHEN a reader deserializes an envelope or item that contains unknown fields, THE SYSTEM SHALL ignore those fields.
- **R-WIRE-4** WHEN a reader deserializes an item whose `type` is unknown, THE SYSTEM SHALL reject the whole batch as not applicable.
- **R-WIRE-5** THE SYSTEM SHALL keep `switchyard-common` free of runtime dependencies other than the JDK (`C-1`), verified by the build.
- **R-WIRE-6** THE SPI SHALL send its Keycloak version in the header `Switchyard-Keycloak-Version` on every ingestion request and on every authenticated apply response.

### Capture and dispatch (SPI on the source cluster)

- **R-SPI-1** WHEN a `LOGIN` or `CODE_TO_TOKEN` event succeeds in a realm that has the switchyard event listener enabled, THE SPI SHALL add a `USER_UPSERT` for the event's user and a `SESSION_SYNC` for the event's user session to the current transaction's batch.
- **R-SPI-2** WHEN a `REFRESH_TOKEN` event succeeds in such a realm, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch.
- **R-SPI-3** WHEN a `LOGOUT` event succeeds in such a realm, THE SPI SHALL add a `SESSION_LOGOUT` for the event's session ID and user ID to the current transaction's batch.
- **R-SPI-4** WHILE the `KeycloakSession` carries the attribute `MIRROR_INBOUND_APPLY`, THE SPI SHALL capture nothing (`C-7`).
- **R-SPI-5** WHEN a user session that an inbound apply created produces an event covered by `R-SPI-1` … `R-SPI-3` outside an inbound apply, THE SPI SHALL capture it like any other event (`C-7`).
- **R-SPI-6** WHEN the SPI builds a `USER_UPSERT`, THE SPI SHALL include the user ID, username, email, email-verified flag, first name, last name, enabled flag, creation timestamp, the password credential (ID, type, created date, `secretData`, `credentialData`) if one exists, and the names of the directly assigned realm roles.
- **R-SPI-7** WHEN the SPI builds a `SESSION_SYNC`, THE SPI SHALL include the session ID, user ID, login username, IP address, auth method, remember-me flag, user session start time, last refresh time, user session notes, and for each client session the client ID (not UUID), redirect URI, action, start time, timestamp and notes.
- **R-SPI-8** THE SPI SHALL only record capture targets during `onEvent`, and read all model data and serialize the batch in an `enlistPrepare` hook while the triggering transaction is active (`C-3`).
- **R-SPI-9** WHEN the same entity is captured more than once within one transaction, THE SPI SHALL keep one item with the latest state at the position of its first capture, and keep each `USER_UPSERT` ahead of any `SESSION_SYNC` for the same user (`C-4`).
- **R-SPI-10** WHEN the triggering transaction commits and the batch is not empty, THE SPI SHALL send the batch as one HTTP `POST` to the proxy's ingestion endpoint synchronously, before the client receives the response, with the configured dispatch timeout (default `300ms`).
- **R-SPI-11** WHEN the triggering transaction rolls back, THE SPI SHALL discard the batch without sending it.
- **R-SPI-12** IF the dispatch fails, times out or is rejected, THEN THE SPI SHALL let the end-user request complete normally, log one `WARN` line with batch ID, realm and item identifiers (no credential material), and increment a failure counter (`C-5`).
- **R-SPI-13** WHEN the SPI prepares a batch, THE SPI SHALL take a JVM-local lock for each of the batch's user IDs, in a fixed order, before reading any snapshot, and release them only after the proxy has acknowledged the batch, the dispatch has failed or timed out, or the transaction has rolled back (`C-3`).
- **R-SPI-14** WHEN two transactions on the same node capture the same user, THE SPI SHALL send their batches in the order in which they read their snapshots, so that the later snapshot receives the higher `seqId` (`C-3`, `C-4`).
- **R-SPI-15** IF a capture waits longer than the dispatch timeout for a user lock, THEN THE SPI SHALL proceed without the lock, log one `WARN` and increment a lock-timeout counter (`C-5`).
- **R-SPI-16** IF the SPI has no shared secret, no cluster name or no ingestion URL configured, THEN THE SPI SHALL capture nothing and log one `WARN` at startup (`C-11`).

### Ingestion (proxy management interface)

- **R-ING-1** WHEN the proxy receives `POST /q/switchyard/events` on the management interface with a valid secret and a well-formed envelope, THE PROXY SHALL assign the next `seqId`, store the batch for the peer of `sourceCluster`, and respond `202` with the assigned `seqId` and the delivery outcome (`applied`, `queued` or `failed`) known at that time.
- **R-ING-2** THE PROXY SHALL assign `seqId` values that strictly increase across all accepted batches, in the order the proxy accepts them (`C-4`).
- **R-ING-3** IF the request has a missing or wrong secret, THEN THE PROXY SHALL respond `401` and store nothing.
- **R-ING-4** IF the envelope is malformed or names an unknown source cluster, THEN THE PROXY SHALL respond `400` and store nothing.
- **R-ING-5** THE PROXY SHALL accept batches from both clusters in every cutover mode.

### Delivery (proxy drain worker)

- **R-DLV-1** WHILE a target cluster's `/health/ready` does not return `200`, THE PROXY SHALL not send batches to that cluster and SHALL keep them queued.
- **R-DLV-2** WHILE a target cluster is ready, THE PROXY SHALL send its queued batches to the SPI apply endpoint of the batch's realm such that batches sharing a user ID are delivered one at a time in increasing `seqId` order, while batches with disjoint user IDs are delivered concurrently up to the configured concurrency limit (`C-8`).
- **R-DLV-3** WHEN the target responds with success, THE PROXY SHALL mark the batch delivered and continue with the next one.
- **R-DLV-4** WHEN the target responds with a not-applicable rejection, THE PROXY SHALL mark the batch failed with the rejection reason, keep it visible in the status, and continue with the next one.
- **R-DLV-5** IF the delivery fails in any other way, THEN THE PROXY SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID with it.
- **R-DLV-6** WHILE delivery to one target is blocked, THE PROXY SHALL continue delivery to the other target.
- **R-DLV-7** WHEN a cluster that was not ready at startup becomes ready, THE PROXY SHALL deliver every batch queued for it while it was not ready, without operator action.
- **R-DLV-8** WHEN the proxy accepts a batch whose target is ready, THE PROXY SHALL deliver it under `R-DLV-2` … `R-DLV-5` before responding to the ingestion request, and respond with outcome `queued` once the forward timeout (default `200ms`) expires (`C-8`).

### Apply (SPI on the target cluster)

- **R-APL-1** WHEN the SPI receives `POST /realms/{realm}/switchyard/apply` with a valid secret, THE SPI SHALL apply all items of the batch in order within one transaction, with `MIRROR_INBOUND_APPLY` set on the `KeycloakSession`, and respond `204`.
- **R-APL-2** IF the secret is missing or wrong, or the SPI has no secret configured, THEN THE SPI SHALL respond `401` and change nothing.
- **R-APL-3** WHEN applying a `USER_UPSERT`, THE SPI SHALL create the user with the given ID if absent, otherwise update it, set every field present in the item, create or replace the password credential with the given credential ID and stored hash, and set the direct realm role mappings to exactly the listed roles.
- **R-APL-4** WHEN applying a `SESSION_SYNC` for a session ID that does not exist on the target, THE SPI SHALL create a persistent user session with that ID, and client sessions for the listed clients, preserving the start times, last refresh time and notes of the item (`C-6`).
- **R-APL-5** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL advance the last refresh time if the item's is later, create missing client sessions, update existing client sessions' timestamp and notes, and leave the user session's start time unchanged.
- **R-APL-6** WHEN applying a `SESSION_LOGOUT`, THE SPI SHALL remove the user session with that ID if it exists, and treat an absent session as success.
- **R-APL-7** IF an item references a user, realm role, client or realm that does not exist on the target, or a `USER_UPSERT` username belongs to a different user ID, THEN THE SPI SHALL roll back the whole batch and respond with a not-applicable rejection that names the item and the missing reference.
- **R-APL-8** WHEN the same batch is applied twice, THE SPI SHALL end in the same state as after one application (`C-6`).
- **R-APL-9** WHILE applying a batch, THE SPI SHALL emit no batch of its own (`C-7`).
- **R-APL-10** WHILE applying a batch, THE SPI SHALL write no entries to the target's event store; each cluster's stored event history contains only events that happened on that cluster.
  This requirement is specific to Milestone 1 and may change when a later milestone mirrors the stored event history.

### Routing and cutover (proxy public listener)

- **R-PRX-1** THE PROXY SHALL reverse-proxy every public request to exactly one cluster chosen by the current mode, and preserve the request's method, path, query, body, `Host` header and cookies, and send a `Forwarded` header (RFC 7239) with the `for`, `proto` and `host` parameters of the client connection.
  The proxy replaces any `Forwarded` and `X-Forwarded-*` headers it receives, because in Milestone 1 it is the trust boundary.
  Running behind an upstream proxy or load balancer is a valid deployment; a later milestone adds an option to trust its `Forwarded` header.
- **R-PRX-2** WHILE the mode is `BLUE`, THE PROXY SHALL route all public requests to `BLUE`; WHILE the mode is `GREEN`, to `GREEN`.
- **R-PRX-3** WHEN an upstream response sets the `AUTH_SESSION_ID` cookie, THE PROXY SHALL append a marker that names that upstream to the cookie value and leave all cookie attributes unchanged, so the marker shares the cookie's lifecycle.
  The marker follows a separator that is neither part of the base64url alphabet nor `.`, which Keycloak uses for its own route suffix.
  Browser authentication flow steps always run in the browser, so this works for every client type.
- **R-PRX-4** WHEN a public request carries an `AUTH_SESSION_ID` cookie with a known marker, THE PROXY SHALL remove the marker before forwarding, in every mode.
- **R-PRX-5** WHEN an upstream redirect response carries an authorization `code` in the `Location` query or fragment, and carries neither an `id_token` nor a `response` (JARM) parameter, THE PROXY SHALL append a marker that names the upstream to the code.
  Hybrid flows bind the original code through `c_hash`, and JARM responses are signed, so these and `form_post` responses stay unchanged and fall back to the mode's default routing.
- **R-PRX-6** WHEN a token request with `grant_type=authorization_code` carries a code that starts with a known marker, THE PROXY SHALL remove the marker before forwarding, in every mode.
- **R-PRX-7** WHILE the mode is draining, THE PROXY SHALL route a request to the drained-from cluster when it is a flow continuation request whose `AUTH_SESSION_ID` cookie marker names that cluster, or when it is a token request whose code marker names that cluster, and route every other request to the drained-to cluster.
  A flow continuation request is a request whose path starts with `/realms/{realm}/login-actions/` or `/realms/{realm}/broker/`.
  The cookie outlives the flow, so it does not pin a request that starts a new flow, such as one to the authorization endpoint.
- **R-PRX-8** WHEN a public request targets a path under `/realms/{realm}/switchyard/`, THE PROXY SHALL respond `404` without contacting any upstream (`C-11`).
- **R-PRX-9** THE PROXY SHALL expose no switchyard endpoint on the public listener.
- **R-PRX-10** WHEN the proxy receives `POST /q/switchyard/cutover?mode=<mode>` on the management interface with a valid secret and an allowed transition, THE PROXY SHALL switch to that mode for requests arriving afterwards and respond `200` with the new mode.
- **R-PRX-11** THE PROXY SHALL allow only these transitions: `BLUE`→`DRAINING_TO_GREEN`, `DRAINING_TO_GREEN`→`GREEN`, `DRAINING_TO_GREEN`→`BLUE`, `GREEN`→`DRAINING_TO_BLUE`, `DRAINING_TO_BLUE`→`BLUE`, `DRAINING_TO_BLUE`→`GREEN`.
- **R-PRX-12** IF a cutover request names a disallowed transition, or would route regular traffic to a cluster that is not ready or has a backlog, THEN THE PROXY SHALL respond `409` with the reason and keep the current mode.
  A backlog is any queued batch for that cluster other than one that is being delivered under `R-DLV-8`.
  Such a batch's source request has not answered its client yet, so no request can depend on it.
- **R-PRX-13** IF a cutover request has a missing or wrong secret, THEN THE PROXY SHALL respond `401` and keep the current mode.
- **R-PRX-14** WHEN the mode changes, THE PROXY SHALL let requests already in progress finish on their original upstream (`C-10`).
- **R-PRX-15** WHEN the proxy starts, THE PROXY SHALL start in the configured initial mode, `BLUE` by default.
- **R-PRX-16** THE PROXY SHALL, on a best-effort basis, handle requests without blocking the Vert.x event loop or holding a worker thread while it waits for an upstream, a synchronous forward (`R-DLV-8`) or a retry backoff, and SHALL stream public request and response bodies without buffering them.
  The exception is the form body of a token request with `grant_type=authorization_code`, which the proxy buffers up to a bounded size (default 64 KiB) to read and remove the code marker (`R-PRX-6`, `R-PRX-7`).
  A larger body is streamed unchanged and routed by the mode.
  Rewriting `AUTH_SESSION_ID` cookies and `Location` headers (`R-PRX-3` … `R-PRX-5`) touches headers only.

### Status (proxy management interface)

- **R-STA-1** WHEN the proxy receives `GET /q/switchyard/status` with a valid secret, THE PROXY SHALL respond with the current mode and, for each target cluster, the Keycloak version it last reported (`R-WIRE-6`), or null if none, its readiness, pending, delivered and failed counts, the oldest pending `seqId`, the number of batches in flight, and the last delivery error.
- **R-STA-2** THE PROXY SHALL list failed batches in the status with `seqId`, `batchId`, realm, source cluster and rejection reason, without item contents.
- **R-STA-3** IF a status request has a missing or wrong secret, THEN THE PROXY SHALL respond `401`.

### Configuration and security

- **R-CFG-1** THE PROXY SHALL take as configuration the public and management ports, for each cluster the base URL and the management base URL, the shared secret, the forward timeout, the delivery concurrency limit per target, the token request body limit, and the initial mode.
- **R-CFG-2** IF the proxy has no shared secret configured, THEN THE PROXY SHALL refuse to start.
- **R-CFG-3** THE SPI SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the proxy ingestion URL, the shared secret and the dispatch timeout.
- **R-CFG-6** THE SPI SHALL register both its event listener, which administrators enable per realm, and its apply endpoint under the provider ID `switchyard`.
- **R-CFG-4** THE SYSTEM SHALL compare shared secrets in constant time, and never write them, `secretData` or `credentialData` to logs, status output or error responses (`C-11`).
- **R-CFG-5** THE PROXY SHALL keep queued batches behind a `SwitchyardEventStore` interface, `seqId` assignment behind a sequencer interface, and the cutover mode behind a mode store interface that changes the mode only by compare-and-set, each with an in-memory implementation (`C-12`).

## End-to-end scenario

One Testcontainers test (`R-E2E-1`) runs on a private network with generated secrets and no fixed sleeps (`C-15`).
Every step waits for an observable condition with a bounded timeout.

1. Start a PostgreSQL database and `BLUE` (the older Keycloak version) with the SPI, `--hostname` set to the proxy's public URL, and a realm that has the switchyard event listener enabled, one user with a password and a realm role, and one confidential client using the authorization code flow, with refresh token rotation off.
2. Start the proxy in mode `BLUE`, with `GREEN` not running.
3. Clone the `BLUE` database into a second PostgreSQL container with `pg_dump` and `pg_restore`.
4. Through the proxy, log the user in on `BLUE` with the authorization code flow, and keep the refresh token and the SSO cookies.
   The status shows a pending batch for `GREEN` that is not delivered, because `GREEN` is not ready.
5. Start `GREEN` (the newer Keycloak version) with the SPI on the cloned database.
   It migrates the database, becomes ready, and the proxy delivers the pending batch without operator action.
   `GREEN`'s admin API shows the user session with the original session ID.
6. Switch to `DRAINING_TO_GREEN`, then to `GREEN`.
   Both transitions succeed.
7. Through the proxy, now served by `GREEN`, refresh the token from step 4.
   It succeeds, and the new tokens have the same `sid`.
   The client authenticates with its secret on this and every other token request.
8. Through the proxy, start a second authorization request for the same client with the SSO cookies from step 4.
   `GREEN` issues a code without showing a login form.
9. When the refresh response of step 7 arrives, `BLUE`'s admin API already shows the session's later last refresh time, because the proxy delivered the batch synchronously.
10. Switch to `DRAINING_TO_BLUE`, then to `BLUE`.
    Both transitions succeed.
11. Through the proxy, now served by `BLUE`, refresh the latest refresh token.
    It succeeds with the same `sid`.
12. Log out through the proxy on `BLUE`.
    After delivery, `GREEN`'s admin API no longer shows the session.
13. The status shows no failed batches and no pending batches, and each cluster's Keycloak version.

A second, smaller test (`R-E2E-2`) covers the draining split.
While in `DRAINING_TO_GREEN`, an authentication flow started on `BLUE` before the switch completes on `BLUE`, routed by its marked `AUTH_SESSION_ID` cookie.
A new flow started after the switch with the same stale cookie reaches `GREEN`, and the cookie it receives names `GREEN`.
The confidential client then redeems the marked code on the back channel, without cookies, and the request reaches `BLUE` with the marker removed.
A request without flow cookies reaches `GREEN`.

## Developer sandbox

The sandbox lets a developer explore the walking skeleton by hand: log in with a browser, switch modes, watch the queue and roll back.
It is built on the end-to-end test environment so that what a developer explores is what the tests verify.

- **R-SBX-1** THE SYSTEM SHALL start the sandbox from the same environment definition (containers, realm, configuration, secret generation, database clone) as the end-to-end tests, shared as code and not copied.
- **R-SBX-2** WHEN a developer runs the sandbox start script, THE SYSTEM SHALL build what is needed, start PostgreSQL for `BLUE`, `BLUE` and the proxy in mode `BLUE`, and keep them running in one foreground process until the developer stops it.
- **R-SBX-3** WHEN the sandbox is ready, THE SYSTEM SHALL write the public URL, the management URL, the `BLUE` and `GREEN` admin console URLs, the admin and test user credentials and the shared secret to a git-ignored file under `dev/.generated/`, and print the URLs and the file's path, but no secrets, to the console (`C-11`).
  The admin consoles are reached directly, not through the proxy, so each shows its own cluster; this is the observation exception of `C-14` and may change once the proxy blocks admin APIs (`CA-2`).
- **R-SBX-4** WHEN the developer requests it from the running sandbox, THE SYSTEM SHALL clone the `BLUE` database and start `GREEN` on the clone, so the buffered catch-up of the end-to-end scenario can be observed.
- **R-SBX-5** THE SYSTEM SHALL provide scripts under `dev/` that start the sandbox and, using `curl` and the generated file, show the proxy status and request a cutover mode.
- **R-SBX-6** WHEN the sandbox process stops, THE SYSTEM SHALL remove every container and network it started.
- **R-SBX-7** THE SYSTEM SHALL serve the sandbox's public URL at a configurable address, `http://localhost:8080` by default, which is also the `--hostname` of both clusters (`A-4`), so a browser on the developer's machine can use it.
- **R-SBX-8** THE SYSTEM SHALL provide `docs/sandbox.md` with prerequisites (a JDK and a Docker or Podman socket; the Maven wrapper provides Maven), how to start and stop the sandbox, and a walkthrough that follows the end-to-end scenario by hand.
- **R-SBX-9** THE SYSTEM SHALL let the build run the sandbox without interaction (start, wait until ready, check the generated file and the status endpoint, stop), so a test covers it (`C-15`).

## Assumptions

- **A-1** The test uses Keycloak 26.6.x as `BLUE` and 26.8.x as `GREEN`, so the versions differ in their minor version and cover the supported range (`C-2`).
  The exact patch versions are pinned in the plan.
- **A-2** Persistent user sessions (the default in Keycloak 26) are enabled on both clusters.
  The Keycloak 26.8.2 source shows that `UserSessionProvider.createUserSession` always sets the start time to the current time, and that `TokenManager` rejects a refresh token whose `iat + 1` is earlier than the user or client session's start time.
  `R-APL-4` therefore cannot use `createUserSession` alone.
  The plan must choose a mechanism that keeps the start time, for example writing the session through `UserSessionPersisterProvider` with a model that reports the original start time.
  Client session start times are stored in the notes `startedAt` and `userSessionStartedAt` and can be copied.
- **A-3** Success events reach event listeners inline, in the request's transaction; only error events run in a separate transaction by default (`EventBuilder` in 26.8.2).
  `R-SPI-1` … `R-SPI-3` capture only success events.
- **A-4** Both clusters are configured with the same full `--hostname` and with `--proxy-headers=forwarded`, so `iss` and cookie attributes do not depend on which upstream served a request.
- **A-5** One proxy instance serves all traffic, because the in-memory event store lives in that instance.
  Routing itself keeps no per-flow state (`R-PRX-3` … `R-PRX-7`).
- **A-6** Clients treat authorization codes as opaque strings, and browsers return cookie values unchanged, so markers that the proxy adds and removes are invisible to clients, browsers and Keycloak.
  In Keycloak 26.8.2 the `AUTH_SESSION_ID` value is `base64url(id.signature)` with an optional `.route` suffix, and the companion cookie `KC_AUTH_SESSION_HASH` is computed on the server from the decoded ID, so it does not see the marker.
- **A-7** The project may become an official Keycloak project, so it uses the Maven group ID `org.keycloak.switchyard` and the Java base package `org.keycloak.switchyard`.
  This also keeps it apart from the legacy JBoss SwitchYard project (`org.switchyard`).
  The project is licensed under the Apache License 2.0, like Keycloak.
- **A-8** The proxy assigns and stores a batch's `seqId` before it starts synchronous delivery (`R-ING-1`, `R-DLV-8`).
  A dispatch that times out on the SPI side during delivery therefore already has its `seqId`, and releasing the user locks on timeout does not reorder that user's batches.
- **A-9** The plan implements the user locks of `R-SPI-13` with a fixed number of lock stripes selected by user ID, so memory stays bounded; a stripe collision only adds contention.
  The locks are not owned by a thread, because the prepare hook and the post-commit step are not guaranteed to run on the same thread.
- **A-10** Developers who prefer not to use a Java launcher only need Docker or Podman and a JDK, which the build needs anyway; the scripts hide the Maven wrapper invocation.
- **A-11** Any consistent copy of the `BLUE` database can be the starting point of `GREEN`: `pg_dump` and `pg_restore` as in the tests, a storage or cloud snapshot, or a promoted streaming replica.
  The copy must be taken after the switchyard event listener was enabled (`C-14`) and while the proxy is accepting batches, which it queues for `GREEN` whether `GREEN` is running or not; then every change missing from the copy is in the queue.
  Batches whose changes the copy already contains are applied again, which is harmless: items are state snapshots applied in `seqId` order, so the last one wins, and `GREEN` serves no traffic before the queue has drained (`R-PRX-12`).
  The copy can therefore be taken well before the upgrade, so its cost is off the critical path; the queue holds the changes meanwhile, and a proxy restart in between loses them and requires a new copy (`L-4`).

## Known limitations

- **L-1** Synchronous delivery (`R-DLV-8`) applies one user's batches one at a time, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies.
- **L-2** A request routed to a cluster before a queued batch it depends on was delivered fails as if the session did not exist.
  This happens only after a batch exceeded the forward timeout or found its target unavailable.
  `R-PRX-12` keeps a mode switch from routing traffic into such a backlog; the per-request check that would cover the remaining cases is out of scope.
- **L-3** With event persistence enabled, each cluster's stored event history shows only the events that happened on it.
  After a cutover or rollback, the history of the migration window is split between both clusters.
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the mode, the `seqId` counter, the queue and in-flight deliveries in memory.
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  A restart loses queued batches and starts in the configured initial mode (`R-PRX-15`), which the operator must set to the current mode.
  The JDBC queue in Milestone 3 keeps the queue across restarts.
  Running several proxy instances, which a rolling update of the proxy also needs, requires shared implementations of the sequencer and mode store and per-user delivery claims; `C-12` keeps these behind interfaces, and Milestone 3 adds them.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-1` | `R-WIRE-5` |
| `C-3` | `R-SPI-8`, `R-SPI-10`, `R-SPI-11`, `R-SPI-13` … `R-SPI-15` |
| `C-4` | `R-SPI-9`, `R-SPI-10`, `R-ING-2` |
| `C-5` | `R-SPI-12`, `R-SPI-15` |
| `C-6` | `R-WIRE-1` … `R-WIRE-4`, `R-WIRE-6`, `R-APL-1`, `R-APL-3` … `R-APL-8` |
| `C-7` | `R-SPI-4`, `R-SPI-5`, `R-APL-4`, `R-APL-9`, `R-APL-10` |
| `C-8` | `R-DLV-1` … `R-DLV-8` |
| `C-9` | `R-ING-1`, `R-ING-5`, end-to-end steps 9–12 |
| `C-10` | `R-PRX-2` … `R-PRX-7`, `R-PRX-10` … `R-PRX-15` |
| `C-11` | `R-SPI-16`, `R-ING-3`, `R-APL-2`, `R-PRX-8`, `R-PRX-9`, `R-PRX-13`, `R-STA-3`, `R-CFG-2`, `R-CFG-4` |
| `C-12` | `R-CFG-5` |
| `C-15` | `R-E2E-1`, `R-E2E-2`, `R-SBX-1`, `R-SBX-9` |
