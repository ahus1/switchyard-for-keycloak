# 001 Walking skeleton: technical plan

Status: implemented; awaiting milestone review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions are numbered `D-*` here and collected in [decisions.md](../../decisions.md).
Facts marked "verified" were checked in the Keycloak source of the named versions; facts marked "spike" are proven by the first task before anything depends on them.

## Versions

| Item | Version | Reason |
|---|---|---|
| `BLUE` in tests and sandbox | Keycloak 26.6.4 | Newest 26.6 release with a community image on `quay.io` (26.6.5 and later have git tags but no community image). |
| `GREEN` in tests and sandbox | Keycloak 26.8.2 | Newest release; two minor versions apart from `BLUE` (`C-2`, `A-1`). |
| SPI compile baseline | Keycloak 26.6.4 | `C-2`: the oldest supported version. |
| Proxy | Quarkus platform 3.40.1.2 | Quarkus 3.40 LTS; ships Vert.x 4.5.35. |
| Reverse proxy library | `io.vertx:vertx-http-proxy` 4.5.35 | Same Vert.x version as Quarkus. |
| Tests | Testcontainers 2.0.5, JUnit 5 from the Quarkus BOM, jsoup 1.24.1 | jsoup reads the Keycloak login form. |
| Databases | PostgreSQL 17 image | Same image for both clusters, so `pg_dump` and `pg_restore` match. |
| Build | Maven, JDK 25, `--release 21` | `C-2`. |

- **D-1** The supported range of Milestone 1 is Keycloak 26.6.x to 26.8.x, tested as 26.6.4 → 26.8.2 and back.
  Verified differences across this range that touch switchyard:
  - `KC_AUTH_SESSION_HASH` changed from SHA-256 to SHA-384 in 26.7; it is computed on the server from the decoded ID, so the cookie marker is unaffected.
  - 26.8 additionally checks that an authorization code belongs to the session's user; codes are redeemed on the issuing cluster (`R-PRX-7`), so this is unaffected.
  - `TokenManager` was refactored, but the refresh token checks against the user and client session start times are the same in all three versions.
  - `UserSessionPersisterProvider.createUserSession(model, offline)` and `createClientSession(model, offline)` exist in all three versions.
  A second pair (26.7.5 → 26.8.2) can be added to the test matrix later without code changes.
  Why: 26.6 is a long-term support line, so many deployments upgrade from it, and 26.8 is the current release; the range covers the upgrades users run now.
  The SPI compiles against the lowest version, so it cannot use an API that the cluster on the older version lacks.
  Revisit with each new Keycloak minor release.

## Coordinates and layout

- **D-2** Group ID and base package `org.keycloak.switchyard` (`A-7`), version `0.1.0-SNAPSHOT`, license Apache-2.0 with SPDX headers (`// SPDX-License-Identifier: Apache-2.0`) instead of full license headers.
  Why: the project may become an official Keycloak project, so it uses Keycloak's namespace and license from the start and avoids a later rename; SPDX headers are short and machine-readable.

```
pom.xml                          parent: versions, plugins, enforcer, modules
switchyard-common/               org.keycloak.switchyard.common
switchyard-spi/                  org.keycloak.switchyard.spi
switchyard-proxy/                org.keycloak.switchyard.proxy
switchyard-e2e/                  org.keycloak.switchyard.e2e   (not a production module)
dev/                             sandbox scripts; dev/.generated/ is git-ignored
docs/sandbox.md
```

- **D-3** A fourth module, `switchyard-e2e`, holds the shared test environment in `src/main` and the end-to-end and SPI container tests in `src/test`.
  It is never deployed, so `C-1`'s three production modules stay unchanged.
  The sandbox launcher lives in its `src/main` too, so tests and sandbox share one environment definition (`R-SBX-1`).

## switchyard-common

- Java records, Jackson annotations only, as a `provided` dependency.
- `SwitchyardBatch` (envelope, `R-WIRE-1`), `ClusterName` (`BLUE`, `GREEN`), sealed interface `SwitchyardPayload` with `UserUpsert`, `SessionSync`, `SessionLogout`, and `WireHeaders` with the version header (`R-WIRE-6`).
- Snapshots: `PasswordCredential`, `ClientSessionSnapshot`.
- Polymorphism through `@JsonTypeInfo(use = NAME, property = "type")` and `@JsonSubTypes`; every record has `@JsonIgnoreProperties(ignoreUnknown = true)` (`R-WIRE-3`).
- An unknown `type` makes Jackson throw `InvalidTypeIdException`, which the apply endpoint maps to a not-applicable rejection (`R-WIRE-4`).
- Ingestion and status responses (`IngestResponse`, `DeliveryOutcome`) live here too, because both the SPI and the proxy use them.
- **D-4** `R-WIRE-5` is enforced by the Maven Enforcer `bannedDependencies` rule in `switchyard-common`: everything is banned except `com.fasterxml.jackson.core:jackson-annotations` in `provided` scope and test-scoped dependencies.
  Why: a build failure catches a forbidden dependency at once, including transitive ones, while a review rule would rely on people noticing; the Enforcer needs no extra tool or test code.

## switchyard-spi

Packaged as one JAR with `switchyard-common` shaded in, without relocation (`C-1`).
Keycloak artifacts (`keycloak-server-spi`, `keycloak-server-spi-private`, `keycloak-services`, `keycloak-model-storage-private`) are `provided` at 26.6.4.

### Configuration

- `SwitchyardConfig` reads the SPI options `--spi-events-listener--switchyard--cluster`, `--…--ingestion-url`, `--…--secret` and `--…--dispatch-timeout` (`R-CFG-3`).
  The apply endpoint reads the same values from the event listener factory, so they are configured once.
- Missing values disable capture with one `WARN` at startup (`R-SPI-16`) and make the apply endpoint answer `401` (`R-APL-2`).

### Capture

- `SwitchyardEventListenerProviderFactory`, provider ID `switchyard` (`R-CFG-6`).
- `onEvent(Event)` returns immediately when the session has `MIRROR_INBOUND_APPLY` (`R-SPI-4`), and otherwise records a capture target (event type, realm ID, user ID, session ID) in a per-`KeycloakSession` `CaptureContext` (`R-SPI-8`).
- On the first capture in a `KeycloakSession`, the `CaptureContext` registers itself with `enlistPrepare` and `enlistAfterCompletion` (`C-3`).
- Prepare: take the user locks, read the user, credentials, role mappings and sessions through the normal model APIs, build the items with the de-duplication rules of `R-SPI-9`, and serialize the envelope to bytes.
- After completion: on commit, `POST` the bytes with the JDK `HttpClient` and `Authorization: Bearer <secret>` (RFC 6750), wait at most the dispatch timeout, then release the locks (`R-SPI-10`, `R-SPI-13`).
  On rollback, release the locks and drop the bytes (`R-SPI-11`).
- Every failure path logs one `WARN` with batch ID, realm and item identifiers and increments a counter (`R-SPI-12`).
  Counters are plain `AtomicLong`s logged at `DEBUG`; exposing them as metrics is left for a later milestone.
- **D-5** Keycloak commits the request's transaction before it writes the HTTP response, so the post-commit dispatch happens before the client sees the response (`R-SPI-10`, end-to-end step 9).
  Verified in 26.6.9 and 26.8.2: the response filter `CloseSessionFilter` closes the `KeycloakSession`, which commits and runs the after-completion work, before a regular response entity is written.
  Only `Stream` and `StreamingOutput` entities close the session after writing; login, token and logout responses are regular entities.
  This makes requests slower during the migration window, which is acceptable for a switchover.

### User locks

- **D-6** `UserLocks` holds 1024 `java.util.concurrent.Semaphore`s with one permit each, selected by `userId.hashCode()` spread with a mask (`A-9`).
  A batch acquires the distinct stripe indices of its user IDs in increasing order with `tryAcquire(remaining timeout)` (`R-SPI-13`, `R-SPI-15`).
  Semaphores are not thread-owned, so the after-completion step may release them on another thread.
  On timeout, the batch proceeds with the stripes it already has, logs one `WARN` and counts it.
  Why: a fixed number of stripes keeps memory bounded without cleaning up per-user locks, and acquiring in index order rules out deadlocks.
  1024 stripes make collisions rare for the number of logins a node handles at the same time; a collision only makes one capture wait for another.
  Revisit if the lock-timeout counter shows contention.

### Apply

- `SwitchyardRealmResourceProviderFactory`, provider ID `switchyard`, serves `POST /realms/{realm}/switchyard/apply` (`R-APL-1`).
- It checks the bearer secret in constant time with `MessageDigest.isEqual` (`R-CFG-4`), sets `MIRROR_INBOUND_APPLY`, applies the items in order and returns `204`.
- A not-applicable condition calls `setRollbackOnly()` and returns `422` with `{"error":"not_applicable","item":n,"reason":"…"}` (`R-APL-7`).
- Apply uses the model APIs directly and never an `EventBuilder`, so no events reach the target's event store (`R-APL-10`).
- `USER_UPSERT` (`R-APL-3`):
  - `addUser(realm, id, username, false, false)` if absent; a username owned by another ID is not applicable.
  - Set the present fields and `setCreatedTimestamp`.
  - Password: find the stored credential by ID; update it if present, otherwise `createStoredCredential` with the given ID, then remove other `password` credentials.
  - Realm roles: grant the listed roles and revoke all other direct realm role mappings; a missing role is not applicable.
- `SESSION_SYNC` for a new session (`R-APL-4`):
  - **D-7** Verified by `SessionStartSpikeIT` on 26.6.4 → 26.8.2 and 26.8.2 → 26.6.4: write the user session through `UserSessionPersisterProvider.createUserSession(model, false)` with a detached `UserSessionModel` that reports the item's ID, start time, last refresh time and notes, then load it with `session.sessions().getUserSession(realm, id)`.
    The JPA persister stores `createdOn = model.getStarted()` (verified in 26.8.2), and the session provider loads sessions that are not cached from the database.
    This matters for every replicated session, not only for old ones: times have second precision, so a session replicated within milliseconds can still start one second later on the peer, and its tokens would then fail `isIssuedBeforeSessionStart` at random.
    Keeping the origin's start time also compares the token's `iat` with a time from the same clock, so clock skew between the clusters does not matter.
    The SPI uses no deprecated Keycloak APIs except the one of `DV-1`, so the deprecated `importUserSessions` is not a fallback.
  - Create each client session with `createClientSession` on the loaded session, then set its timestamp, redirect URI, action and notes from the item, including `startedAt` and `userSessionStartedAt`.
    `AuthenticatedClientSessionModel.getStarted()` reads the `startedAt` note (verified), so no persister call is needed for client sessions.
    The timestamp uses the deprecated `getTimestamp`/`setTimestamp` (`DV-1`).
- `SESSION_SYNC` for an existing session (`R-APL-5`): raise the last refresh time if the item's is later, create missing client sessions as above, update existing ones.
- `SESSION_LOGOUT`: `removeUserSession` if present (`R-APL-6`).
- Idempotency (`R-APL-8`) follows from upserts by ID and from "raise only if later".

## switchyard-proxy

A Quarkus application with `quarkus-vertx-http`, `quarkus-jackson`, `quarkus-scheduler` and `vertx-http-proxy`.
It has no REST framework; all endpoints are Vert.x routes.

### Listeners

- Public listener: the main Quarkus HTTP server, port 8080; one catch-all route with the routing handler.
- Management interface: `quarkus.management.enabled=true`, port 9000; the switchyard routes are added to `ManagementInterface.router()` under `/q/switchyard/` (`C-11`).
- `R-PRX-9` follows from registering no switchyard route on the main router; `R-PRX-8` is a public route for `/realms/*/switchyard/*` that answers `404`.

### State seams (`C-12`, `R-CFG-5`)

- `SwitchyardEventStore`: `store(batch)` → `seqId`, `claimNext(target, limit)`, `claim(target, seqId)`, `complete(seqId, outcome)`, `release(seqId)`, `stats(target)`, `failed(target)`.
- `Sequencer`: `next()`.
- `ModeStore`: `current()`, `compareAndSet(expected, next)`.
- In-memory implementations: `AtomicLong` sequencer, `AtomicReference` mode store, and an event store with one `ConcurrentSkipListMap<Long, Entry>` per target.
- **D-8** Per-user scheduling in the in-memory store: `claimNext` walks pending entries in `seqId` order, keeps a set of blocked user IDs (users of in-flight entries and of every pending entry it skipped), and claims an entry only if none of its users is blocked (`R-DLV-2`, `R-DLV-5`).
  This is linear in the queue length, which is fine for the skeleton.
  Why: one ordered queue with a blocked-user set is simple to get right, keeps the store interface independent of the scheduling, and maps directly to a database query later.
  Revisit with the JDBC store of Milestone 3, or if long queues make the drain slow.
- Ingestion stores the batch and assigns its `seqId` in one synchronized step, so `seqId` order equals acceptance order (`R-ING-2`, `A-8`).

### Delivery

- `ReadinessMonitor` polls each cluster's `/health/ready` every second with the Vert.x web client and keeps a ready flag (`R-DLV-1`, `R-DLV-7`).
- `DeliveryWorker` runs per target on a periodic Vert.x timer and on wake-ups after ingestion, completion and readiness changes; it claims up to the concurrency limit and sends each batch with the Vert.x web client (`R-DLV-2` … `R-DLV-6`).
- Retries use exponential backoff from 100 ms to 10 s; a backed-off entry stays claimed-blocked for its users, so later batches of those users wait (`R-DLV-5`).
- Synchronous delivery (`R-DLV-8`): after storing, ingestion tries `claim(target, seqId)`; when it succeeds and the target is ready, it sends the batch and answers when the outcome is known or the forward timeout (200 ms) fires.
  On timeout it answers `queued`, and the in-flight send completes on its own.
- All of this is asynchronous on the Vert.x event loop; nothing blocks a thread (`R-PRX-16`).
  This includes host name resolution: the proxy enables Vert.x's asynchronous DNS resolver, because Quarkus otherwise resolves with the JDK's blocking resolver, which blocks the event loop for seconds while a cluster's host name does not resolve.

### Routing

- `HttpProxy.reverseProxy(client)` with an `originRequestProvider` that picks the upstream per request, and a `ProxyInterceptor` for header rewriting.
- **D-9** Marker formats: cookie suffix `~sy-blue` or `~sy-green` on the `AUTH_SESSION_ID` value, code prefix `sy-blue~` or `sy-green~` on the authorization code.
  `~` is a valid cookie octet (RFC 6265), unreserved in URIs (RFC 3986), outside base64url and different from Keycloak's `.` route separator.
  Only exact known markers are recognized and stripped; any other value passes unchanged.
- Request path:
  1. Block `/realms/*/switchyard/*` (`R-PRX-8`).
  2. Read the `AUTH_SESSION_ID` marker from the `Cookie` header and strip it (`R-PRX-4`).
  3. For `POST /realms/*/protocol/openid-connect/token` with `application/x-www-form-urlencoded` and a `Content-Length` up to the body limit (64 KiB), buffer the body, read `grant_type` and `code`, strip a code marker and fix `Content-Length` (`R-PRX-6`); otherwise stream the body.
  4. Pick the upstream from the mode store and the markers (`R-PRX-2`, `R-PRX-7`).
     **D-16** While draining, the cookie marker counts only on flow continuation paths, matched on the raw path with `^/realms/[^/]+/(login-actions|broker)/`; an unusual spelling of such a path falls back to the drained-to cluster, which at worst restarts that login.
  5. Replace `Forwarded` and remove `X-Forwarded-*` (`R-PRX-1`).
- Response path: append the cookie marker to `Set-Cookie: AUTH_SESSION_ID=…` (`R-PRX-3`) and prefix the code in a `Location` header whose query or fragment has `code` and neither `id_token` nor `response` (`R-PRX-5`).
- The mode is read once when a request arrives, so a mode change only affects later requests (`R-PRX-14`).

### Management endpoints

- `POST /q/switchyard/events`, `GET /q/switchyard/status`, `POST /q/switchyard/cutover?mode=…`, all with `Authorization: Bearer <secret>` compared in constant time.
- Cutover checks the transition table (`R-PRX-11`), the target's readiness and backlog (`R-PRX-12`), then `compareAndSet`.
- Cutover responses: `200` with `{"mode":"<new mode>"}`; `409` with a plain-text reason for a transition outside the table (including the current mode), a target that is not ready, a backlog, or a lost compare-and-set; `400` with a plain-text reason for a missing or unknown mode.
- The backlog counts the target's pending batches and its in-flight batches that are not in synchronous delivery (`R-DLV-8`), from their `seqId`s under the claim lock, so it is never too low.

### Configuration (`R-CFG-1`, `R-CFG-2`)

`@ConfigMapping(prefix = "switchyard")` with `switchyard.secret` (required, no default), `switchyard.initial-mode`, `switchyard.forward-timeout`, `switchyard.delivery.concurrency`, `switchyard.token-body-limit`, and per cluster `switchyard.clusters.blue.url`, `…blue.management-url` and the same for `green`.
A missing secret fails startup through config validation.

## switchyard-e2e

- `SwitchyardEnvironment` builds the private network, two PostgreSQL containers, `BLUE`, `GREEN` and the proxy, with generated secrets and admin passwords, and exposes typed handles (URLs, admin clients, `cloneBlueDatabase()`, `startGreen()`).
- Keycloak runs from `quay.io/keycloak/keycloak:<version>` with the SPI JAR copied into `/opt/keycloak/providers/` and `start --db=postgres --hostname=<public URL> --proxy-headers=forwarded --http-enabled=true --health-enabled=true --spi-events-listener--switchyard--…`.
- The realm is imported from `src/main/resources/realm-test.json`: event listener `switchyard` enabled, refresh token rotation off, one user with password and realm role, one confidential client.
- **D-10** The proxy runs as a container built with `ImageFromDockerfile` from `switchyard-proxy/target/quarkus-app` on `registry.access.redhat.com/ubi9/openjdk-21-runtime`, so all components share the private network (`C-15`).
  The proxy starts first, so the Keycloak `--hostname` can use its mapped port; the sandbox binds port 8080 instead (`R-SBX-7`).
  Why: on the private network, Keycloak reaches the proxy and the proxy reaches Keycloak by container name, as in a real deployment; a proxy in the test JVM would need host ports exposed in both directions and would not test the packaged application.
  Revisit if container image builds make the test cycle too slow.
- The database clone runs `pg_dump -Fc` in the `BLUE` database container and `pg_restore` in the `GREEN` one, with the dump file copied between them.
- The browser is simulated with the JDK `HttpClient`, a cookie jar by name and jsoup, without following redirects, so tests see every `Location` and `Set-Cookie`.
  The jar ignores domain, path and the secure flag, because the public host name never resolves on the host.
- SPI tests (capture) count the batches the proxy accepted for the other cluster and check that cluster's state after delivery (`D-12`).
- SPI tests (apply) post batches straight to a Keycloak container's apply endpoint and check the result with the admin REST API.
- Waiting uses polling with bounded timeouts, never fixed sleeps (`C-15`).
- In the environment with the proxy, the SPI's dispatch timeout is `2s` instead of the default `300ms`.
  Why: the first dispatches to a freshly started proxy took longer than `300ms`, so the batch arrived after the login, and the test had to poll for it; with `2s`, the test checks that the batch arrives before the login completes (`R-SPI-10`).
  Alternatives: a warm-up dispatch before the test (only warms the proxy, not the SPI's HTTP client, and adds a test-only step).
  The sandbox keeps the default, to show production behaviour.
  The stall test runs on this environment (`D-12`), so its time bound allows two dispatches of `2s` each.
  Revisit if a test needs to measure the default timeout on the proxy environment.
- **D-12** The container tests share one environment per test JVM: one realm, with users and sessions unique to each test, so tests don't depend on each other.
  `GREEN` is cloned and started once; only a test that needs `GREEN` to boot late (the end-to-end scenario) gets a fresh clone and a fresh `GREEN`.
  Keycloak's ingestion URL is fixed at startup, so every class uses the proxy container; capture tests observe batches through the proxy's status and the target's state.
  A stalled proxy is simulated by pausing its container, so the proxy needs no test-only hooks.
  A rejecting proxy can't be produced on the shared environment, because the SPI's secret is fixed at startup; that case moves to a unit test of the SPI's `Dispatcher` against a stub.
  Keycloak runs from images prebuilt with `kc.sh build` and starts with `--optimized`; the `GREEN` database container starts while `BLUE` starts.
  Tests that shift the clock (`D-11`) reset it afterwards and don't run in parallel with others.
  The environment lives in the test-side `SharedEnvironment`; a test that stops or replaces `GREEN` or changes the mode leaves the proxy in mode `BLUE` with both clusters running.
  Result: the environment starts once in about 40 seconds, and the end-to-end scenario's fresh `GREEN` adds about 14 seconds.
  Why: about 50 seconds of each container test class went to starting the environment (BLUE 17 s, GREEN 15 s, databases 13 s) and only 3–5 seconds to the tests, so every new class added almost a minute.
  Alternatives: Testcontainers reuse across runs (doesn't help CI, and custom networks can't be reused); a realm per class (works, but needs the realm on both clusters and buys little over unique users).
  Revisit if tests start interfering through shared state, or if a test needs a configuration the shared environment can't provide.
- **D-11** Tests that need time to pass shift the Keycloak clock instead of waiting.
  The test containers, never the SPI JAR, also get `org.keycloak.testframework:keycloak-test-framework-remote-providers` of the container's version, whose `testing-timeoffset` realm resource sets Keycloak's `Time` offset.
  Why the offset helps:
  - Waiting a few seconds makes every run slower, and the gap is only as large as the wait; an offset makes the gap explicit and as large as needed at no cost.
  - Later tests of expiry (session idle and max lifetime, token and code lifetime, logout tombstones) would otherwise wait for minutes.
  - An offset on one cluster also simulates clock skew between the clusters, which `C-6` says must not matter.
  - Limits: the offset only shifts Keycloak's `Time`, not the database or other processes, it is JVM-wide, and a test must reset it.
    The resource has no authentication, so it is only added to test containers and never to the sandbox.
    The same JAR also contains the framework's "run on server" endpoint, which runs code sent by the test; this is another reason it stays out of the sandbox.
  Why the rest of the Keycloak test framework is not used:
  - It owns the server lifecycle and starts one server or one cluster per test.
    Its clustered server can mix versions (verified in 26.8.2, for rolling-upgrade tests), but all nodes share one database and one cluster.
    These tests need two independent clusters with their own databases, a database clone between their starts, and the proxy on one private network.
  - Its client libraries are released with each Keycloak version, while these tests drive two versions at once.
  - Revisit if the framework can run two independent servers with their own databases in one test, or if a test needs only one server.

## Developer sandbox

- `SandboxMain` in `switchyard-e2e` starts `SwitchyardEnvironment` in sandbox mode, writes `dev/.generated/sandbox.env` (shell `KEY=value` format, readable by the owner only, removed on stop), prints URLs and the file path, and waits for `Enter`, `stop` or a signal.
  A second command, `green`, in the same console clones the database and starts `GREEN`, or replaces a running `GREEN` while the mode is `BLUE` (`R-SBX-4`).
  `SANDBOX_PUBLIC_URL` (default `http://localhost:8080`) and `SANDBOX_ENV_FILE` configure it.
- Sandbox mode differs from the test environment only where `R-SBX-7` and `D-11` require it: the proxy's public port binds a fixed host port, the SPI keeps its default dispatch timeout, the images have no time offset provider, and container logs are not forwarded to the console.
  A loopback host binds to `127.0.0.1` only.
- The admin consoles of `BLUE` and `GREEN` bind the next two ports, and each cluster gets `--hostname-admin` with that URL.
  Each cluster's `master` realm also gets that URL as its frontend URL, so the admin console logs in at its own cluster and not through the proxy.
  Why: through the proxy, the login would reach the cluster of the current mode; that only works once the redirect URIs list both consoles and the `master` realm's admin sessions are mirrored, which Milestone 1 does not do.
  Logging in directly keeps the sandbox's observation consoles independent of the mode and of mirroring.
  Revisit for production: a per-cluster admin console can help operators watch both clusters, but its traffic bypasses the proxy, so it conflicts with `C-14` and with the admin API blocking planned in `CA-2`.
- The sandbox images of `BLUE` and `GREEN` each add an account theme `switchyard` whose logo names the cluster, and the sandbox sets it as the `switchyard` realm's account theme after `BLUE` starts; the clone carries the setting to `GREEN`.
  Why: a demo shows which cluster serves the account console, while the realm configuration stays identical on both clusters, as the configuration freeze requires; the difference lives in the image, like the Keycloak version.
  The images are named per cluster, so this also works when both clusters run the same version; the tests' images and realm don't have the theme.
  Why: through the proxy, the admin console would follow the mode, so a developer could not watch both clusters at once.
- A JVM shutdown hook stops all containers; Testcontainers' Ryuk removes them if the JVM dies (`R-SBX-6`).
- Scripts: `dev/sandbox.sh` (builds and runs `SandboxMain` with one `./mvnw -q package exec:java` over the reactor; `exec:java` is skipped in every module except `switchyard-e2e`), `dev/status.sh`, `dev/cutover.sh <mode>`; both use `curl` and `dev/.generated/sandbox.env`, and pass the secret through a file descriptor, so it doesn't show in the process list (`R-SBX-5`).
- `SandboxIT` runs `SandboxMain` in the test JVM on free ports with its own sandbox file: start, check the file, run `dev/status.sh`, check the issuer on the public URL, the admin console and that no secret was printed, stop, and check that the containers, the network and the file are gone (`R-SBX-9`).
  It doesn't run `green`, because `EndToEndIT` covers the clone and the late start of `GREEN`, and the walkthrough in `docs/sandbox.md` covers the command; this keeps it at about 36 seconds.
- `switchyard-e2e` declares `slf4j-api` 2.x itself, because Testcontainers brings 1.7, which can't bind `slf4j-simple` 2.x, so nothing was logged; failsafe writes test output to `target/failsafe-reports/*-output.txt`.

## Requirement → test mapping

Test classes; `@QuarkusTest` classes run in `switchyard-proxy` with Vert.x stub upstreams, `*IT` classes run against containers in `switchyard-e2e`.

| Requirements | Test |
|---|---|
| `R-WIRE-1` … `R-WIRE-4` | `WireContractTest` (common, unit) |
| `R-WIRE-5` | Enforcer rule, checked by `./mvnw verify` |
| `R-WIRE-6` | `EndToEndIT` checks both clusters' versions in the status: `BLUE` reports on ingestion, `GREEN` on its apply responses |
| `R-SPI-1` … `R-SPI-3`, `R-SPI-6`, `R-SPI-7`, `R-SPI-9` | `CaptureIT` (batches the proxy accepted, and the user and session on the other cluster after delivery) |
| `R-SPI-4`, `R-SPI-5` | `ApplyIT` (an applied session produces no batch) and `EndToEndIT` steps 7, 9, 11 |
| `R-SPI-8`, `R-SPI-10`, `R-SPI-11` | `CaptureIT` (a batch has arrived when the request returns), `CaptureContextTest` (spi, unit: a batch that prepare serialized is dropped when the transaction then rolls back; a failed login emits `LOGIN_ERROR` and rolls back nothing that was captured, and Keycloak offers no way to roll back a successful login from outside) and `EndToEndIT` step 9 |
| `R-SPI-12` | `CaptureIT` (paused proxy; container log assertions) and `DispatcherTest` (spi, unit: a rejecting proxy; log without batch contents) |
| `R-SPI-15` | `UserLocksTest` (spi, unit) |
| `R-SPI-16` | `SwitchyardConfigTest` (spi, unit) |
| `R-SPI-13`, `R-SPI-14` | `UserLocksTest` (spi, unit) and `CaptureIT` (after concurrent refreshes of one user, the other cluster has the latest state) |
| `R-ING-1` … `R-ING-5` | `IngestionTest` |
| `R-DLV-1` … `R-DLV-8` | `DeliveryTest`, `InMemoryEventStoreTest` |
| `R-APL-1` … `R-APL-10` | `ApplyIT`; for `R-APL-4` it moves the target's clock forward (`D-11`) so the session started several seconds earlier and checks that its start times and a refresh with its token survive, so a second boundary never makes the test flaky; `CaptureIT` checks that a password `BLUE` hashed with its default algorithm (argon2) and capture sent logs the user in on `GREEN` |
| `R-PRX-1` … `R-PRX-9`, `R-PRX-16` | `RoutingTest`, `MarkerTest` |
| `R-PRX-10` … `R-PRX-15` | `CutoverTest` |
| `R-STA-1` … `R-STA-3` | `StatusTest`; the Keycloak versions: `EndToEndIT` |
| `R-CFG-1`, `R-CFG-2`, `R-CFG-4`, `R-CFG-5` | `ConfigTest`, `SecretTest`, and the store tests |
| `R-CFG-3`, `R-CFG-6` | `CaptureIT`, `ApplyIT` |
| `R-E2E-1`, `R-E2E-2` | `EndToEndIT`, `DrainingIT` |
| `R-SBX-1` … `R-SBX-9` | `SandboxIT`; `R-SBX-4` through `EndToEndIT` (clone and late start) and the walkthrough; `R-SBX-8` by review of `docs/sandbox.md` |

## Risks

- **Session start time (D-7)**: the persister path is verified on 26.6.4 and 26.8.2 but uses no API documented for this purpose, so later Keycloak versions may change it; `ApplyIT` keeps checking it.
- **`vertx-http-proxy` API**: header and body interception is used as documented for 4.5; the routing task starts with a minimal proof.
- **Test duration**: two Keycloak versions with full start take minutes; Testcontainers reuse is not used for correctness-relevant containers.
