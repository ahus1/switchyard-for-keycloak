# 009 Hardening: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [008 plan](../008-adoption/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-171` and go into [decisions.md](../../decisions.md) once accepted, with `CA-22` and `DV-2`.
Facts marked "to verify" are checked in the investigations of the first tasks, in the Keycloak source of 26.6.4, 26.7 and 26.8.2 and in Quarkus 3.40.

## Spec changes

None yet; the investigations below can change `R-CFG-10`, `R-APL-29` and `R-SML-2`, and their tasks then propose the change for review before any code.

- `R-SML-3` added after T-154, approved: the extension replicates the user session's logout state, which narrows `L-34` to user sessions that Keycloak keeps only in memory (`D-184`).
- The section "Restated and withdrawn from earlier specs" added in T-155, approved: it restates or withdraws the requirements of earlier specs that later decisions changed, and makes the user provider's wrapper unconditional (`R-SPI-50`).
- `R-SBX-10` restated after T-155, on request: the sandbox and the Compose example get `preflight.sh`, which runs the preflight check.

## Versions

Unchanged: `BLUE` 26.6.4, `GREEN` 26.8.2, the extension compiled against 26.6.4, Quarkus 3.40.
The private SPIs this spec reads, the workflows (`A-64`), the transport's view (`A-65`) and `JGROUPS_PING` (`A-66`), get a test per supported version, as the user provider's wrappers did in 006.

## Investigations first

Each is a task of its own that ends with a short note in this plan and, where a result differs from the spec, a proposed spec change:

1. `A-63`: in which order Keycloak's Quarkus request handling commits the transaction, runs the after-completion callbacks and writes the response, also for the admin REST API, the token endpoint, a redirect and a form post; and whether any endpoint answers asynchronously.
   A test that holds the extension's dispatch on the proxy and measures when the client sees the answer confirms it on each version.
   If an endpoint answers first, the closing step also waits for the batches that the proxy accepts from the drained-from cluster for one dispatch timeout after the last request has finished (`D-176`).
2. Quarkus' shutdown: whether `quarkus.shutdown.delay` turns the SmallRye Health readiness down and keeps the routes of the public port and the management interface serving, and whether `quarkus.shutdown.timeout` lets the requests in flight on Vert.x routes finish.
3. The Vert.x version in Quarkus 3.40: whether its HTTP client offers a maximum lifetime of pooled connections, or the proxy closes them itself.
4. SmallRye Config: whether a `@ConfigMapping` with the prefix `switchyard` rejects unknown properties under Quarkus, and how environment variables map to it.
5. Keycloak's `Config.Scope.getPropertyNames()` for a provider: whether it lists the options that Keycloak has no metadata for, from the command line, the environment and `keycloak.conf`, on each version (`R-CFG-10`).
6. `L-29`: the validators' prefixes in 26.7 and 26.8, and whether the extension can tell a bare token ID of 26.6 from the other single-use keys by its value or its record's notes.
7. SAML: the front-channel and back-channel logout chains and which state Keycloak keeps for them, and the least test code that drives a SAML login and logout, IdP-initiated SSO first.

## Investigation notes

- Investigation 1, `A-63`, verified in 26.6.4, 26.7.5 and 26.8.2: Keycloak's `CloseSessionFilter`, a JAX-RS response filter, closes the `KeycloakSession` before RESTEasy Reactive writes the response, and closing it commits the transaction and runs the after-completion callbacks, so the extension's dispatch ends before the client sees the answer.
  A response with a `Stream` or `StreamingOutput` entity closes the session after writing it, which only reads use; a resource with an `AsyncResponse` or an asynchronous return type closes it when the resource method returns, in 26.8 explicitly in `TransactionalSessionHandler`, before the response handlers run.
  If the filter does not run, as for a closed connection, the request scope's disposer closes the session, and the client has gone.
  With the proxy paused and a dispatch timeout of 2 seconds, a login form post, the code and refresh grants, and an admin `PUT` and `DELETE` on a user each answered after 2.0 to 2.1 seconds on both clusters and each version, while a `GET` without a batch answered in 20 to 400 milliseconds.
  The exception is SAML's artifact binding: it resumes its `AsyncResponse` from an after-completion callback of its own (`AsyncResponseTransaction`), so the answer can precede the dispatch if Keycloak enlists that callback before the extension's; T-126 checks the order, and otherwise names it as a limitation of the closing step.
  `D-176` stays as planned, without the grace period.
- Investigation 2, Quarkus 3.40.1.2: the build-time option `quarkus.shutdown.delay-enabled=true` and the runtime option `quarkus.shutdown.delay` make Quarkus first run the pre-shutdown listeners, where SmallRye Health's `ShutdownReadinessCheck` turns readiness down, then sleep for the delay while both ports serve as usual.
  `quarkus.shutdown.timeout` then wraps only the public port's router in `GracefulShutdownFilter`, which answers new requests with `Connection: close` and waits until the requests in flight on its Vert.x routes have ended, at most for the timeout; the management interface has no such filter and stops with the server.
  Quarkus fires `ShutdownEvent`, which `ShutdownReport` observes, only after both phases, so the report sees the queue after the last public request.
  Both options do nothing in dev mode.
  The tests and the end-to-end environment set the delay to 0, so stopping a proxy does not wait 5 seconds; a test of the delay sets its own.
- Investigation 3, Vert.x 4.5.35: the HTTP client has only an idle timeout (`keepAliveTimeout`), no maximum lifetime.
  The proxy builds each client with `vertx.httpClientBuilder().withConnectHandler(...)`, which sets a timer for the maximum lifetime on each new connection and then calls `HttpConnection.shutdown(timeout)`: the connection leaves the pool, closes at once when idle, or after its request in flight has ended, at most after the timeout.
  `PublicRoutes` passes the client to `HttpProxy.reverseProxy`, and `Deliverer` and `CaptureMonitor` wrap theirs with `WebClient.wrap`.
- Investigation 4, SmallRye Config 3.17.2: an unknown `switchyard.*` property from a system property or a file refuses the start with `SRCFG00050 ... does not map to any root`, without a closest name, while an unknown `SWITCHYARD_*` variable passes, since SmallRye skips the environment for that check.
  The proxy therefore sets `quarkus.config.mapping.validate-unknown=false`, which leaves Quarkus' own warning for unknown `quarkus.*` properties in place, and checks at startup the names of `Config.getPropertyNames()` under `switchyard.` that do not come from the environment, and the variables of `System.getenv()` under `SWITCHYARD_`, against the names of its options, refusing the start with the closest one or the replacement of a removed one.
- Investigation 5, verified in 26.6.4, 26.7.5 and 26.8.2 with a temporary log line in the extension: `Config.Scope.getPropertyNames()` of the extension's scope lists every option under `kc.spi-events-listener--switchyard--`, also those Keycloak has no metadata for, from the command line, `KC_SPI_EVENTS_LISTENER__SWITCHYARD__*` variables and `keycloak.conf` alike.
  It omits the legacy form with single dashes, `spi-events-listener-switchyard-*`, which `Config.Scope.get` still reads; the extension finds those in `scope.root().getPropertyNames()` under `kc.spi-events-listener-switchyard-`.
  `R-CFG-10` stays as specified.
- Investigation 6, from the sources of 26.6.4 and 26.8.2 and of 26.7.5 on GitHub: 26.7 and 26.8 store a used client assertion or JWT authorization grant as `<prefix>:<jti>`, where the prefix is the validator's class name in lower case: `jwtclientvalidator`, `jwtclientsecretvalidator`, `federatedjwtclientvalidator`, `defaultjwtauthorizationgrantvalidator` and `idjwtauthorizationgrantvalidator`, the same in both versions; a validator of another provider has a prefix of its own, which Switchyard does not translate.
  26.6 stores the bare `jti` through `putIfAbsent` without notes, as it stores the refresh lock, OTP reuse, device polling and pre-authorized code records, and a client chooses the `jti` freely, so neither the value nor the notes tell a token ID from the others.
  The translation therefore needs no such test: a cluster on 26.7 or later stores each record without notes from a source before 26.7, by the batch's source version, also under the five prefixed keys, and a cluster on 26.6 stores a key with one of the five prefixes also without it.
  An extra key blocks only an assertion whose `jti` equals another record's key, until that record expires.
  The extension tells its own format by the class `DefaultJWTAuthorizationGrantValidator`, which 26.7 adds, as `ParKeys` detects the method it depends on.
  `R-APL-29` stays as specified, and `L-29` is removed.
- Investigation 7, from the sources of 26.6.4 and 26.8.2: a front-channel single logout keeps its progress only on the cluster that runs it.
  `AuthenticationManager.browserLogout` marks the user session `LOGGING_OUT`, keeps each application's progress in an authentication session with the action `LOGGING_OUT` and points the `AUTH_SESSION_ID` cookie to it, and SAML keeps the binding, request ID and relay state of an application-initiated logout as notes of the user session; none of these steps fires an event, so the extension sends nothing until the `LOGOUT` event at the end removes the session.
  Each application answers with a `LogoutResponse` to `/realms/{realm}/protocol/saml`, which `SamlService.handleSamlResponse` refuses with an error page unless the user session of the SSO cookie is in the state `LOGGING_OUT`; `SessionSync` carries no state, and authentication sessions are not replicated (`D-133`).
  The proxy pins only `login-actions` and `broker` requests by the cookie's marker, so while draining the response goes to the drained-to cluster: a chain that a mode change interrupts fails at the next application, the user stays signed in to Keycloak on the new cluster, and the applications not yet reached keep their sessions until the user signs out again.
  The proxy therefore also treats a request to `/realms/{realm}/protocol/saml` with a `SAMLResponse` parameter, in the query or the form, as a flow continuation, since Keycloak receives a `SAMLResponse` there only for logout; the cookie's marker names the cluster that started the chain in both versions, as Keycloak sets the cookie when it creates the logout's authentication session.
  A chain then fails only when it is still open as draining ends, as an open login does, which the operations guide names as a limitation (`L-34`, `D-182`).
  T-156 narrows that limitation to user sessions that Keycloak keeps only in memory (`R-SML-3`, `D-184`): `handleSamlResponse` needs only the user session in the state `LOGGING_OUT`, `browserLogout` then joins or creates a logout session on the cluster that receives the response, skips the applications whose client session's action is `LOGGED_OUT`, and answers the application that started the chain from the user session's notes.
  The same state blocks a broker's logout callback (`OIDCIdentityProvider`, `SAMLEndpoint`) and leaves a stuck logout signed in on the other cluster, and the artifact binding leaves a session in `LOGGED_OUT_UNCONFIRMED` after the chain, so the extension replicates every change of the state rather than `LOGGING_OUT` alone.
  A back-channel logout over SOAP is one request that removes the session and fires `LOGOUT`, so it works on either cluster; while draining it reaches the drained-to cluster unheld, which misses only a session whose first batch is still queued, and step 3 of the switch waits for an empty queue.
  The artifact binding enlists its `AsyncResponseTransaction` only after `handleSamlRequest` or `handleSamlResponse` has returned, and these send the login or logout event and store the artifact, which enlists the extension's callback first, so the dispatch precedes the answer as for the other endpoints.
  The test for T-154 needs no SAML library and no application: two SAML clients without client signatures, each with an IdP-initiated SSO URL name and a redirect-binding logout URL, and a browser login through the OIDC test client; a `GET` of `/protocol/saml/clients/{name}` for each answers with an auto-post form whose `SAMLResponse` holds the assertion and its `SessionIndex`.
  Single logout posts an unsigned `LogoutRequest` of the first client to `/protocol/saml`, follows the redirect to the second client's logout URL, and posts an unsigned `LogoutResponse` of the second client with the cookies; the switch between these two steps covers `R-SML-2`, and a `LogoutRequest` over SOAP covers the back-channel logout.

## switchyard-common

- `NodeReport`: the per-node report of `R-CAP-12`, a record with the cluster, the node name, the capture state, the cache cluster's name, the view's ID and members, the cache clusters that share the database with their members, the Switchyard and Keycloak versions, the encryption key ID, the dispatch timeout, the loaded providers of the wrapped SPIs with the wrappers that options bypass, and the node's clock.
- `PreflightFacts`: the answer of the preflight endpoint, the workflows per realm with the reason each may run twice or not at all, the realms that use user-managed access, and the database vendor.
- Both carry a schema version and ignore unknown fields, so the proxy reads the report of an extension of another Switchyard version far enough to name the version (`R-STA-10`).
- The wire contract tests cover their round trip.

## switchyard-spi

### Configuration

- `proxy-url` replaces `ingestion-url`; the extension adds `/q/switchyard/events` and `/q/switchyard/nodes` (`R-CFG-3`).
- `default-capture-state` is removed; without a record, the extension sleeps (`R-CAP-4`, `R-CFG-7`).
- At startup the extension compares `Config.Scope.getPropertyNames()` with its options and logs a `WARN` line per unknown option with the closest one and, for `ingestion-url` and `default-capture-state`, what replaces them (`R-CFG-10`), including the legacy form with single dashes, as investigation 5 found.
  A warning and not a refusal, because a provider that fails in `init` stops Keycloak with a message that names the provider, not the option.
- A secret shorter than 32 bytes in UTF-8 fails `init` with a message that names the option and the minimum (`R-CFG-11`); the constant stays in the extension, and the proxy has its own.
- A `proxy-url` with `http` logs a `WARN` line at startup (`R-LOG-3`).

### Capture record

- `CaptureSwitch` removes the record on `SLEEPING` instead of storing it, and a stored `SLEEPING` record of an earlier release counts as sleeping until the next wake replaces it (`R-CAP-1`).
- The capture report of a sleeping cluster has no record and no age (`R-CAP-5`).

### Per-node reports

- A `NodeReporter` sends the node's `NodeReport` to `/q/switchyard/nodes` at start, after the cluster event of a capture change and at each capture refresh interval, from the timer that refreshes the capture state, bounded by the dispatch timeout and failing open with a `DEBUG` line (`R-CAP-12`, `D-171`).
- The node name comes from Keycloak's node info, and the view from the transport of the embedded cache manager of `InfinispanConnectionProvider`; without a transport, the node reports itself alone (`R-CAP-13`, `A-65`).
- The cache clusters that share the database come from a native read-only query on `JGROUPS_PING` in a transaction of its own, rows with a `last_update` older than 60 seconds ignored, and the column's presence read once from the JDBC metadata (`R-CAP-14`, `A-66`).
- The loaded providers come from `KeycloakSessionFactory.getProviderFactory` per wrapped SPI, compared with the extension's own factory IDs.

### Preflight endpoint

- `GET /realms/master/switchyard/preflight` on the realm resource that already serves `apply` and `capture`, authenticated with the shared secret like them, answers `PreflightFacts` (`R-PRE-8`).
- The workflows come from `WorkflowProvider.getWorkflows()` per realm, with the steps' `after`, the `schedule.after` of the configuration and `WorkflowStateProvider.hasScheduledSteps()`; on a version without the workflow SPI, or with the feature off, the list is empty (`R-PRE-5`, `A-64`).
- User-managed access is a realm attribute; the database vendor comes from the JDBC metadata.

### Logging

- A failed authentication on `apply`, `capture`, `preflight` or the resync endpoint logs a `WARN` line with the caller's address, at most once per address per minute (`R-LOG-2`, `D-178`).

### Apply of single-use keys

- The single-use writer stores a used client assertion or JWT authorization grant of the other key format under each key its own version looks up, as investigation 6 found (`R-APL-29`).

## switchyard-proxy

### Options

- New options: `switchyard.drain.time` (60 s), `switchyard.delivery.max-retry-time` (5 min), `switchyard.connection.max-lifetime` (2 min), `switchyard.status.require-secret` (false); the reference page and its unit test list them (`R-CFG-7`).
- Unknown `switchyard.*` properties and `SWITCHYARD_*` variables refuse the start with the closest valid option by edit distance, and for a removed one its replacement (`R-CFG-9`); by a startup check over the config sources and the environment, as investigation 4 found.
- A secret shorter than 32 bytes in UTF-8 refuses the start (`R-CFG-11`); a cluster URL with `http` logs a `WARN` line (`R-LOG-3`).

### Lifecycle

- `quarkus-smallrye-health` adds `/q/health/live`, `/q/health/ready` and `/q/health/started` on the management interface, outside the authenticated `/q/switchyard/*`; readiness is up once `FileStateStore.open` has read the state file and the public routes are registered (`R-PRX-49`).
- Shutdown delay 5 s and shutdown timeout 20 s, within Kubernetes' 30 s grace period, by Quarkus' own settings, as investigation 2 found; the tests and the end-to-end environment set the delay to 0 (`R-PRX-50`, `D-177`).
- `ShutdownReport` logs the lost batches while a cluster records; at start, `FileStateStore` logs that a recording state file is expected only after a restart of the single instance; `CaptureMonitor` logs a node report or capture report whose state differs from the state file until it has pushed its own (`R-PRX-52`).
- `FileStateStore` writes through `switchyard-state.json.<instance UUID>.tmp` and probes with the same name; a leftover temporary file of another instance stays, since it may be in use (`R-PRX-51`).
- Both HTTP clients, of `PublicRoutes` and `Deliverer`, close a pooled connection once it has been open for the maximum lifetime and is idle, by a timer per connection as investigation 3 found (`R-PRX-48`); the deliverer's pool size is the delivery concurrency (`R-DLV-14`).

### State file

- Format version 2 adds the timeline, the time of the last capture change and the drain's deadline; version 1 is read with an empty timeline, which needs no migration (`R-STA-16`, `R-CAP-18`, `R-PRX-42`).
- The timeline holds at most 100 entries and a count of dropped ones; `POST /q/switchyard/timeline/clear` starts a new one whose first entry records the clearing and the caller (`R-STA-17`).

### Node reports and the preflight check

- `NodeReports` keeps the latest report per cluster and node name in memory, receives `POST /q/switchyard/nodes` with the shared secret, and counts a node silent after two capture refresh intervals (`R-CAP-15`).
- From the reports it derives per cluster and cache cluster the members, the recording count, the silent members, a split view and a cache cluster seen in `JGROUPS_PING` that never reported (`R-CAP-16`, `R-CAP-17`).
- `Preflight` runs the checks on `POST /q/switchyard/preflight`, before every wake and before every cutover: the reports for the per-node facts, one `GET` on each cluster's preflight endpoint for the database's facts (`R-PRE-7`, `D-172`).
- Each check is a `Check` with a stable code, a status, the cluster, the nodes and the next step; only `VERSION_MISMATCH` and `NODE_NOT_RECORDING` are `ERROR` (`R-PRE-2`).
- The clock check allows 5 seconds between a node's clock at sending, plus half the time the report took, and the proxy's clock (`R-PRE-3`, `D-178`).
- The tested minor releases come from `supported-versions.json`, built into the proxy as a resource (`R-PRE-4`).
- The version check also refuses batches whose `Switchyard-Version` differs from the proxy's with `409`, naming both versions (`R-STA-10`).

### Cutover and drain

- A cutover is a state machine on the proxy, `CutoverRun`, with the steps entry, drain and closing (`D-173`):
  - Entry: `Ingestion` delivers before it answers for the target, and the request waits until the batches queued toward the target at the request are applied or failed, refusing after 10 seconds or for a batch older than 10 seconds (`R-DLV-12`, `R-DLV-13`).
    The request answers once the drain begins, or with the refusal.
  - Drain: the mode is the draining mode, persisted with its deadline; a new request for the same target moves the deadline, one for the origin returns at once (`R-PRX-11`, `R-PRX-42`).
  - While draining, `Routing` also pins a request to `/realms/{realm}/protocol/saml` with a `SAMLResponse` in the query or the form by its `AUTH_SESSION_ID` marker, as a flow continuation, so a SAML single logout finishes where it started (`R-SML-2`, `D-182`), and a request to `/realms/{realm}/protocol/openid-connect/logout/logout-confirm`, so a logout confirmed after the drain started finishes where its page was shown (`D-183`).
  - Closing: `Routing` sends nothing to the drained-from cluster, also for a login marker, and `PublicRoutes` counts the requests in flight per cluster; once that count is 0 and the target's queue is empty, the mode becomes the target's mode (`R-PRX-44`, `R-PRX-45`).
- Requests for a draining mode answer `400` (`R-PRX-43`); the transitions table of `ManagementRoutes` shrinks to `BLUE` and `GREEN`.
- `force=true` skips the entry step's wait and the closing step's wait for the queue, logs the resync body of the pending batches, and records the pending count in the timeline (`R-PRX-46`).
- While both clusters sleep, `Markers` adds no markers but still strips them (`R-PRX-47`).
- A restarted proxy in a draining mode resumes the drain with the stored deadline, or the closing step if it passed.

### Delivery

- `Ingestion` answers after queueing in modes `BLUE` and `GREEN`, and delivers before answering during a cutover's steps (`R-DLV-8`, `CA-22`).
- `InMemoryEventStore` notes per batch the first failure and the time the target was ready since, and drops it as failed after the maximum retry time, with the resync body in the `WARN` line and in the status JSON (`R-DLV-5`).
- The resync body of a rejected or dropped batch comes from the items' clear fields (`R-DLV-16`); a failed delivery logs at most one `WARN` line per cluster and status per minute (`R-DLV-15`, `D-178`).

### Status

- `StatusResponse` gets a schema version, codes for each state, advice and refusal, the last preflight result, the node counts, the timeline and the batches' counters (`R-STA-13`, `R-STA-15`, `R-STA-16`).
- `Advice` derives the next steps and what blocks them from the state, as a list of codes with the command to copy; the page renders the same list (`R-STA-11`, `R-CAP-18`, `D-174`).
- The page shows counts without names, IDs, reasons, errors or versions; with `require-secret`, a request without the bearer token gets the minimal page (`R-STA-12`, `R-STA-13`).
- Every `409` and `503` carries a code, the reason and the next step in a JSON body (`R-STA-14`).
- A cutover, sleep, wake, capture change, purge or clearing logs the caller, the old and the new state (`R-LOG-1`); a failed authentication logs as in the extension (`R-LOG-2`).

## switchyard-e2e

- First, before the answer changes: a helper `SharedEnvironment.awaitDelivered()` that waits until both queues are empty, used wherever a test reads the other cluster outside draining (`R-TST-1`); the suite stays green with it before `R-DLV-8` changes the answer.
- `PreflightIT`: steps 1 to 3 of the spec's scenario, with an extension of another version from a test image and a workflow created through the admin REST API.
- `DrainingIT` is rewritten for steps 4 to 8: the automatic drain with `drain=5s`, `400` for a draining mode, the entry step under a load of logins, a target failing with `500` through a test provider and a short maximum retry time, a forced cutover.
- `MultiNodeIT` gains step 2: the node counts and a stopped node that refuses the cutover.
- `ApplyIT` gains step 9, a used client assertion that cannot be used again after a switch.
- `SamlIT`: step 10, with the client and the test code that investigation 7 picks.
- The other tests that switch request `BLUE` or `GREEN` with `drain=0s` where they did draining modes before.

## Examples

- The Compose and Kubernetes examples set `proxy-url` and drop `default-capture-state`.
- The Kubernetes proxy runs as a `Deployment` with a rolling update, `maxSurge: 1` and `maxUnavailable: 0`, a `ReadWriteMany` claim for the state directory and probes on the health endpoints (`R-K8S-3`).

## Documentation

- Operations guide: the automatic drain and `drain=`, the forced cutover, the preflight check and its codes, the node counts and the advice, the timeline and its clearing, the maximum retry time, the dispatch and forward timeouts across regions, the bypass at the load balancer, the proxy's update while asleep, the health endpoints (`R-DOC-35` … `R-DOC-37`).
- Architecture guide: the per-node reports, the cluster views and `JGROUPS_PING`, the cutover's steps and why `A-63` makes the closing step safe, the answer after queueing.
- Reference page: the new and removed options of both components, the status codes and the status JSON's schema.
- Threat model: the preflight endpoint, the node reports' endpoint, the forced cutover, `require-secret`, the IDs in the log (`R-DOC-38`), each in the change that adds it.
- Known limitations: `L-32`, `L-33`, `L-34`; `L-29` removed, as investigation 6 found, and `L-34` narrowed by T-156 to user sessions kept only in memory.
- The PRFAQ: a switch is one request, and Switchyard checks the setup before it acts.

## Decisions

- `D-171` Each node pushes its own report to the proxy, because the proxy reaches only one node per request behind a cluster's load balancer; the proxy polling each node was rejected, since it would need each node's address, and one node collecting the others' reports through the cluster was rejected, since it needs Keycloak's cluster provider and fails in a split.
  Revisit if the reports' load on the proxy shows in its metrics.
- `D-172` The preflight check reads the facts of the database through one endpoint per cluster on request, because they are the same on every node and change rarely; carrying them in every report was rejected, since it reads the workflows of every realm on every node at each interval.
- `D-173` The cutover runs as one state machine with the steps entry, drain and closing, where only the drain is a mode that the state file keeps; persisting the entry and closing steps was rejected, since a restarted proxy repeats the entry step's checks on the next request, and the closing step follows from the deadline.
- `D-174` The advice is computed by the proxy from its state and returned as codes, which the page and the status JSON render the same way; advice written by the page's template was rejected, since scripts and the page would then disagree.
- `D-175` The status codes, advice and refusal reasons are an enum in the proxy, documented on the reference page and checked by a unit test like its options (`D-159`); free text was rejected, since a script cannot match it across releases.
- `D-176` The closing step relies on Keycloak answering after the dispatch (`A-63`); a grace of one dispatch timeout after the last request was rejected as a default, since it lengthens every switch, and stays the fallback if investigation 1 finds an endpoint that answers first.
- `D-177` The proxy's shutdown delay is 5 seconds and its timeout 20 seconds, so a Kubernetes Service has removed the endpoint before the proxy stops accepting, and the requests in flight finish within the default grace period of 30 seconds.
- `D-178` The rate-limited `WARN` lines log at most one line per key per minute, and the clock check allows 5 seconds, because the logs stay readable under a flood and a clock off by more than a few seconds already shows in tokens' times; per-option settings were rejected as more to explain.
- `D-182` While draining, the proxy pins a SAML `LogoutResponse` to the cluster that started the logout by the `AUTH_SESSION_ID` marker, because Keycloak keeps a front-channel logout's progress only on that cluster (investigation 7); replicating the user session's logout state was rejected, since the progress also lives in an authentication session, which Switchyard does not replicate (`D-133`).
  Revisit with the replication of authentication sessions.
- `D-183` While draining, the proxy pins the confirmation of an OIDC logout, `logout-confirm`, to the cluster named by the `AUTH_SESSION_ID` marker, because the confirmation needs the logout's authentication session, which only the cluster that showed the page has; without it, a logout confirmed after the drain started fails and the user stays signed in, for any drain time.
  Naming it as a limitation was rejected, since the fix is the same one-line routing rule as for a login; revisit with the replication of authentication sessions (`D-133`).
- `D-184` The extension adds a Hibernate listener to Keycloak's persistence unit at startup, as Keycloak adds its own (`AsyncCommitIntegrator` in 26.8.2), which sees each update of a user session's row and of its client sessions' rows; when the user session's state or notes, or a client session's action, differ from the row's previous data, it records the session on the thread, and Switchyard's event listener sends a `SESSION_SYNC` for it in a batch of its own when the request's Keycloak session closes, after the commit and before the response, as for a reuse error (`D-44`).
  The batch leaves out a session that the request's own batch already sent; the apply marks its thread, so its own writes are not sent back (`R-SPI-4`, `C-7`); `SessionSync` carries the state as a required field, and the apply sets the state and the notes.
  Why: Keycloak fires no event when a front-channel or brokered logout starts (`KF-17`), and it writes the session rows while the request commits, on the request's thread, where the extension can no longer enlist a step but can still send when the session closes; the notes hold where to answer the application that started the logout, and the client sessions' actions hold which applications are done.
  Alternatives: a wrapped `UserSessionProvider`, rejected since Keycloak casts the default session provider to its own class when it imports a session from the database (`KF-16`); proxies of the user session models, as for users (`D-98`), rejected since Keycloak's session provider casts the models to its own adapter and throws otherwise; comparing the timestamps too, rejected since they change with every refresh, and comparing them would send a session on every request; an optional state for mixed versions, rejected since the proxy and the extension always run the same version (`R-PRE-2`).
  Keycloak writes no rows for user sessions that it keeps only in memory, so those keep `L-34`; the operations guide already asks to keep the sessions in the database.
  `D-182` stays: its pin keeps a logout on the cluster that holds the authentication session while draining, which saves the other cluster sending a `LogoutRequest` again to the applications already done.
  Revisit with the replication of authentication sessions (`D-133`), or when Keycloak removes the cast (`KF-16`) or emits an event (`KF-17`).

## Deviations

- `DV-2` The preflight check blocks only a Switchyard version mismatch and a node that does not record, and warns about everything else, which deviates from `C-16`'s refusal while any check fails (`R-PRE-2`).
  Why: the other checks can misjudge a deployment, and an override for them needs its own authentication and audit.
  Revisit when operators ask to block on a warning, with an override per check (scope of the spec).

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-PRE-1` … `R-PRE-4`, `R-PRE-6`, `R-PRE-7`, `R-PRE-9`, `R-STA-10` | `PreflightTest` (proxy, unit: each check from reports and facts, statuses, codes, the tested minor releases), `PreflightIT` steps 1 and 3 |
| `R-PRE-5`, `R-PRE-8`, `A-64` | `PreflightIT` (a workflow with a delayed step, one with `schedule.after`, one that passes; `401` without the secret), on each supported version in the upgrade-path matrix |
| `R-CAP-1`, `R-CAP-4`, `R-CAP-5` | `OperatingIT` (no record while asleep, the record removed on sleep, a stored `SLEEPING` record counts as asleep) |
| `R-CAP-11` … `R-CAP-17`, `A-65`, `A-66` | `NodeReportsTest` (proxy, unit: counts, silence, split, a missing cache cluster, `401`), `MultiNodeIT` step 2, `StatelessIT` (several cache clusters on one database) |
| `R-CAP-18`, `R-STA-11` … `R-STA-17` | `StatusTest`, `StatusPageTest`, `StateFileTest` (timeline, its limit and clearing, format version 1 read), `AdviceTest` (proxy, unit: the advice per state) |
| `R-PRX-11`, `R-PRX-12`, `R-PRX-42` … `R-PRX-46` | `CutoverTest` (proxy, unit: the state machine, `400`, deadline moves, return to the origin, force, restart during a drain), `DrainingIT` steps 4 to 8 |
| `R-PRX-44`, `A-63` | `DrainingIT` (a held dispatch delays the client's answer, and the switch waits for the request in flight), on each supported version |
| `R-PRX-47` | `MarkerTest` |
| `R-PRX-48`, `R-DLV-14` | `DeliveryTest`, `RoutingTest` (a connection replaced after its lifetime; as many deliveries in flight as the concurrency) |
| `R-PRX-49`, `R-PRX-50`, `R-PRX-52` | `LifecycleTest` (proxy, Quarkus test: health endpoints without the secret, readiness down during the delay, the warnings), the Kubernetes CI job's rolling update |
| `R-PRX-51` | `FileStateStoreTest` (two instances on one directory) |
| `R-DLV-5`, `R-DLV-15`, `R-DLV-16` | `DeliveryTest` (the maximum retry time counted only while ready, the rate limit, the resync body), `DrainingIT` step 7 |
| `R-DLV-8`, `R-DLV-12`, `R-DLV-13`, `CA-22` | `IngestionTest` (the answer per mode), `CutoverTest` (entry step refusals), `DrainingIT` step 6, then the whole suite and the extended tests |
| `R-LOG-1` … `R-LOG-3` | `ManagementLogTest` (proxy), `ApplyIT` (the extension's line for a wrong secret) |
| `R-CFG-3`, `R-CFG-7`, `R-CFG-9` … `R-CFG-11` | `ConfigTest`, `SecretTest`, `ReferencePageTest` (proxy and extension), `SwitchyardConfigTest` (extension, unit) |
| `R-APL-29` | `ApplyIT` step 9 |
| `R-SML-1`, `R-SML-2` | `SamlIT` |
| `R-SML-3` | `SamlIT` (a front-channel logout started on `GREEN` and finished on `BLUE` after the rollback), `CaptureIT` (a state change without an event is sent) |
| `R-SPI-50` (restated) | `UserProviderProxyTest` (a provider without `UserCredentialStore`) |
| `R-SPI-8`, `R-SPI-16`, `R-PRX-10`, `R-PRX-23`, `R-PRX-36`, `R-CFG-1`, `R-STA-2` (restated) | the tests that cover them already: `CaptureContextTest`, `SwitchyardConfigTest`, `CutoverTest`, `RoutingTest`, `DeliveryTest`, `ConfigTest`, `StatusPageTest` |
| `R-SBX-10` (restated) | `SandboxIT` (`dev/preflight.sh` answers with the checks) |
| `R-TST-1` | the full suite green after the helper and again after `R-DLV-8` |
| `R-DOC-1` … `R-DOC-3` (restated), `R-DOC-35` … `R-DOC-38`, `R-K8S-3` | review, markdownlint, lychee, CheckIds, the Compose and Kubernetes CI jobs |

The extended tests run after the cutover changes, after the answer after queueing and at the end.

## Risks

- The answer after queueing changes what every end-to-end test relies on; the helper of `R-TST-1` lands and stays green first, so the change itself only flips the answer.
- If `A-63` fails for an endpoint, the closing step can switch while a batch is still on its way; investigation 1 decides before the closing step is built, and `D-176` names the fallback.
- `JGROUPS_PING`, the transport's view and the workflow SPI are Keycloak internals; each has a test per supported version, and a missing piece degrades to the fallback of `R-CAP-13` and `R-CAP-14` or an empty workflow list, never a failure of Keycloak.
- The per-node reports add a request per node and interval to the proxy; with 30 seconds and tens of nodes this stays at about one request per second.
- The cutover's state machine replaces the transitions table, which the multi-node, flow and tracing tests also use; `CutoverTest` covers it before the end-to-end tests change.
- The full verify takes longer with `PreflightIT` and `SamlIT`; both use the shared environment, and the plan's runtime check after each step reports it.
