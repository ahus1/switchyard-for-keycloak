# 004 Operating between upgrades: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [003 plan](../003-multi-node/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-73` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked in the Keycloak source of 26.6.4 and 26.8.2.

## Spec changes

None.

## Versions

Unchanged from the 001 plan (`D-1`): `BLUE` 26.6.4, `GREEN` 26.8.2, SPI compiled against 26.6.4, Quarkus 3.40.1.2.
Verified across the range for this milestone:

- `ServerConfigStorageProvider` (`keycloak-model-storage`, already a `provided` dependency through `keycloak-model-storage-private`) offers `find`, `store`, `remove`, `loadOrCreate` and `replace` in both versions.
- The JPA connection factory creates or updates the schema in its `postInit`, and Keycloak runs the `postInit` of the providers a factory names in `dependsOn` first; `DefaultJGroupsCertificateProviderFactory` reads `SERVER_CONFIG` in its `postInit` this way (`A-38`).
- `TracingProvider` has the same methods in both versions: `getCurrentSpan`, `startSpan`, `trace`, `getTracer`; it returns no-op spans while tracing is disabled (`A-37`).
- Keycloak's HTTP server continues an incoming W3C `traceparent` while tracing is enabled, so the apply request's span is already a child of the proxy's delivery span.
- `tracing-enabled` is a build-time option; the endpoint, the protocol (`grpc` by default) and the sampler ratio are runtime options.
- Keycloak marshals cluster events with ProtoStream, also with `infinispan-db`; `ClearCacheEvent` is registered, and Keycloak sends it under several task keys of its own (`InfinispanCacheCrlProvider`, `InfinispanCachePublicKeyProvider`).
- No conversion between Keycloak versions exists in the SPI today, so `R-APL-18` adds the place where the first one will receive the source version.

## switchyard-common

- `SwitchyardBatch` gains `sourceVersion` after `sourceCluster` (`R-WIRE-1`), and `SCHEMA_VERSION` becomes `2`, so a proxy and an SPI from different builds fail loudly at ingestion instead of passing a batch without a version (`D-70`, `A-39`).
  The convenience constructor goes away, so every caller names the version.
- New records `CaptureState` (`SLEEPING`, `RECORDING`), `CaptureRecord(state, storedAt)` and `CaptureReport(cluster, record, stored, ageMillis, refreshIntervalMillis)`, where `stored` is `false` for the default of `R-CAP-4` (`R-WIRE-12`).

## switchyard-spi

### Source version

- `CaptureContext.batch(...)` and the resync set `sourceVersion` to `Version.VERSION`, as the `Switchyard-Keycloak-Version` header already does (`R-SPI-45`).
- The apply rejects a batch without `sourceVersion` with `400` before it changes anything, and passes the version in its apply context, where the first conversion will read it (`R-APL-18`).

### Capture state

- **D-73** The capture endpoint is `GET` and `POST /realms/master/switchyard/capture` on the existing realm resource, with the bearer secret of the apply endpoint (`R-CAP-1`, `R-CAP-5`, `R-CAP-6`).
  Requests for any other realm get `404`.
  Why: the state is installation-wide (`D-72`) and the `master` realm always exists; the existing resource brings the authentication, and the proxy already blocks `/realms/*/switchyard*` on the public listener (`TM-3`).
  Alternatives: a path under every realm (the same state under many names); a management-interface endpoint (Keycloak offers no SPI for it).
- **D-74** The node that stores a record notifies the other nodes of its cluster with Keycloak's `ClearCacheEvent` under the task key `switchyard-capture`, and each node's listener re-reads the record in a transaction of its own.
  The event carries nothing; the record in `SERVER_CONFIG` stays the only source.
  Why: Keycloak 26 marshals every cluster event with ProtoStream, and a provider has no supported way to register a schema of its own; `ClearCacheEvent` is registered in both versions and with every cluster provider, and Keycloak reuses it the same way.
  Alternatives: an event type of our own with a ProtoStream schema (no supported registration for providers); only the refresh interval (rejected in the review: too slow to wake).
  The wrapped `ClusterProvider` (`D-39`) passes the task key through, because it captures only the user cache's task keys.
- The record is stored as JSON `{"state":"RECORDING","storedAt":<epoch ms>}` under the key `switchyard.capture`; `R-CAP-1` compares the state with the stored one and stores only if it differs.
- **D-75** The node keeps the capture state in one volatile field, and the `Dispatcher` exposes it as `recording()`; every capture entry point (`CaptureContext.record`, `invalidated`, the single-use and revoked-token captures, the wrapped cluster provider) returns at once while it is `false`, so a sleeping node creates no capture context, takes no guard and sends nothing (`R-CAP-3`).
  The state is read when a transaction first captures; a transaction that started capturing before the node went to sleep still sends its batch.
  Why: one check covers all paths, since every path already takes the dispatcher; a batch in flight is harmless because the proxy queues it like any other.
  Alternatives: a check per listener and wrapper (easy to miss one).
- The listener factory names `ServerConfigStorageProvider` and `ClusterProvider` in `dependsOn` and reads the record in its `postInit`, where it also registers the cluster listener of `D-74`; the wrapped cluster provider's factory names no dependencies, so this adds no cycle.
  The node reads the record again on the notification of `D-74`, and every capture refresh interval with Keycloak's local `TimerProvider` in a transaction of its own (`R-CAP-2`); a failed read logs a `WARN` and keeps the previous state.
- The resync endpoint answers `409` while the node sleeps, because a sleeping node sends no batches.
- Options (`R-CFG-7`): `--spi-events-listener--switchyard--default-capture-state` (`SLEEPING`) and `--spi-events-listener--switchyard--capture-refresh-interval` (`60s`), read into `SwitchyardConfig`.

### Tracing

- **D-76** The SPI uses Keycloak's `TracingProvider` and the OpenTelemetry API that Keycloak ships (`provided`): the dispatch runs in a span `switchyard dispatch` under the current request's span, and injects its context into the ingestion request with the W3C propagator; the apply runs in a span `switchyard apply` under the span that Keycloak's HTTP server continued from the delivery (`R-TRC-1`, `R-TRC-3`).
  The propagator writes nothing for an invalid span context, so a node with tracing disabled sends no `traceparent` (`R-TRC-6`).
  The guard's retries and the unguarded fallback are events on the dispatch span.
  Why: Keycloak's provider already honours `tracing-enabled` and the sampler, so the SPI needs no tracing option.
  Alternatives: the OpenTelemetry SDK in the SPI (a second exporter configuration).
- Span attributes follow `R-TRC-4`: `switchyard.batch.id`, `switchyard.seq_id`, `switchyard.realm`, `switchyard.source`, `switchyard.target`, `switchyard.source_version`, `switchyard.items` (for example `USER_UPSERT=1,SESSION_SYNC=1`), `switchyard.guarded`, `switchyard.outcome`.

## switchyard-proxy

### State file

- **D-77** A `StateStore` replaces `ModeStore` behind the `C-12` seam: it holds the mode, the desired capture state and the last change, and offers `current()` and `compareAndSet(expected, next, source)`.
  `FileStateStore` writes `switchyard-state.json` with Jackson to `switchyard-state.json.tmp`, forces it to disk, and moves it over the file with `ATOMIC_MOVE`; only then does it publish the new state in memory (`R-PRX-31`).
  `InMemoryStateStore` serves the `dev` and `test` profiles (`R-PRX-35`).
  The file's content: `{"formatVersion":1,"mode":"BLUE","capture":"RECORDING","changedAt":"<ISO-8601>","changedBy":"cutover"}` (`R-PRX-33`).
  Why: the file and the mode change together, so the mode in memory never runs ahead of the file; the seam stays where the JDBC store of Milestone 3 plugs in.
  Alternatives: keeping `ModeStore` and a second store for the capture state (two files or two writes per change).
- The cutover, capture and purge routes run as blocking handlers, serialized by one lock, so a disk write never blocks the event loop and two changes cannot interleave.
- `StateBeans` creates the directory at startup and probes it by writing and deleting the temporary file, and stops startup with an `ERROR` if that fails (`R-PRX-34`); it reads an existing file or fails as `R-PRX-30` says.
- Without a file, the proxy starts in its initial mode with the capture state unknown, and adopts the state from the first reports it reads: `RECORDING` if any cluster reports a stored `RECORDING` record, otherwise `SLEEPING`, and writes the file then (`R-PRX-29`).
  While unknown, it pushes nothing, and a cutover to draining is rejected (`R-CAP-11`).
- Configuration (`R-CFG-7`): `switchyard.state.directory` (`data`), `switchyard.state.enabled` (`true`, and `false` for `%dev` and `%test` in `application.properties`).

### Queue purge

- `SwitchyardEventStore.purge(target)` removes the open batches that are not in delivery and returns their count and `seqId` range; `POST /q/switchyard/queue/purge` with `{"target":"GREEN"}` checks `R-PRX-38` first (`R-PRX-36`, `R-PRX-37`).
- **D-83** The purge takes the target's readiness from the `ReadinessMonitor`'s last tick and refuses a cluster that is ready, so an operator stops a cluster before purging its queue.
  Why: the purge is an escape hatch for a cluster that will not return, for example when the queue of a stopped `BLUE` fills up before its clone starts; a cluster that answers ready still serves or may serve users, and the purged batches would be missing there for good.
  Alternatives: no check (an operator could purge a running rollback target by mistake); a check that the cluster is unreachable (a cluster that is up but fails its readiness check, for example because its database is down, could not be purged); a confirmation parameter (an operator sends it by habit).
  Accepted risk: a cluster that is starting, such as a fresh clone before it is ready, can be purged, which drops the batches it needs since waking; the operations guide warns against it.
  Revisit: when operators report a purge they needed while the cluster was ready, or a purge that dropped a starting clone's batches.

### Capture state

- **D-78** `CaptureMonitor` reads each cluster's capture report on the readiness monitor's tick (`switchyard.readiness.interval`, `1s`) from the cluster's public URL, and the status shows the last report (`R-CAP-9`, `R-STA-1`).
  While a cluster reports a state that differs from the desired one, or no report, the monitor posts the desired state, with the delivery's backoff (`switchyard.delivery.initial-backoff`, `max-backoff`) between attempts (`R-CAP-8`).
  `POST /q/switchyard/capture` writes the state file, posts to both clusters at once, waits for their answers up to the readiness timeout, and responds with both reports; a cluster that does not answer is shown as unreachable and retried by the monitor (`R-CAP-7`).
  Why: the endpoint answers from memory, so one request per cluster and tick is cheap, the readiness and the capture state that the cutover checks are equally fresh, and no new option is needed.
  Alternatives: polling at the reported refresh interval (a status that is a minute old right after a node restarts).
- The cutover checks `R-CAP-11` after the transition and before readiness; a capture change checks `R-CAP-10`.
- The echo batches of `R-PRX-27` keep the original batch's `sourceVersion`, because their items come from it.

### Tracing

- **D-79** The proxy adds `quarkus-opentelemetry` with `quarkus.otel.sdk.disabled=true` in `application.properties`, so tracing is off until an operator sets `QUARKUS_OTEL_SDK_DISABLED=false` and an exporter endpoint (`R-TRC-6`).
  The ingestion extracts the context from `traceparent` with the W3C propagator and starts `switchyard ingest` under it; the queue keeps the span context with the batch; each delivery attempt starts `switchyard deliver` under it and injects its own context into the apply request (`R-TRC-2`).
  The hold adds its duration and outcome as attributes `switchyard.hold.millis` and `switchyard.hold.outcome` on the public request's server span that Quarkus records (`R-TRC-5`).
  Why: the extension brings the exporter, the sampler and the HTTP server spans with standard configuration.
  The operator configures tracing with Quarkus's own `quarkus.otel.*` properties, as the ports with `quarkus.http.port` and `quarkus.management.port`; `switchyard.*` holds only what Quarkus does not know, and the operations guide names the few Quarkus properties an operator needs.
  Alternatives: the OpenTelemetry SDK by hand (its own configuration and lifecycle); `switchyard.tracing.*` options that map to Quarkus's (two names for one setting, documentation to keep in step, and options that lag behind Quarkus).
  Revisit for a polished product version: a future enhancement, not scheduled, wraps every Quarkus property an operator needs in `switchyard.*` options with opinionated defaults and validation (see AGENTS.md); also revisit when a Quarkus upgrade renames the properties operators use.

### Public listener

- **D-85** The public router answers `404` for `/realms/{realm}/switchyard` and `/admin/realms/{realm}/switchyard` and every path below them, and matches the path in the form Keycloak resolves: percent-decoded, without dot segments, with repeated slashes collapsed and without path parameters (`;…` in a segment); a path that does not decode answers `400` (`R-PRX-39`, `R-PRX-40`).
  It forwards the request's original path otherwise, as before.
  Administrators send a resync to the URL of the cluster that sent the batch, on the internal network; the proxy still accepts it only while the mode is steady and names that cluster (`R-RSY-3`).
  Why: the extension's endpoints serve only the proxy and administrators on the internal network, so the public port has no reason to reach any of them; the resync also needs an admin token, but blocking it keeps a stolen token from sending batches from outside.
  A match on the raw path alone lets an encoded or dot-segment variant through to an endpoint that then relies on its secret or token alone.
  Alternatives: block only the apply and capture endpoints and keep the resync public (an admin token suffices, but nothing outside needs it); reject every request with an encoded slash or path parameters (Keycloak's own paths may use them).
  Revisit: when administrators need the resync from outside the internal network, or when the extension adds a path outside these two prefixes.
  This replaces the resync through the proxy of the 002 end-to-end scenario; `ResyncIT` sends it to `BLUE`'s URL.

## switchyard-e2e

- **D-80** The shared environment wakes Switchyard through the proxy as an operator would, right after `BLUE` starts and before it clones `BLUE`'s database, and keeps the report it read before, which shows `BLUE` sleeping without a record; the extended environments and the sandbox do the same.
  Why: existing tests keep their batches, the clone inherits the record (`D-72`), and the real path runs in every test run.
  Alternatives: the SPI's default set to `RECORDING` in the tests (the push and the inheritance stay untested in most runs).
- The proxy image sets `WORKDIR /deployments` and creates `/deployments/data` for its user, so the state file is enabled in the containers as in production.
- **D-81** `OperatingIT` runs the scenario in the shared environment:
  1. the report kept by `D-80` shows `BLUE` sleeping without a record;
  2. put Switchyard to sleep: a login creates no batch, and the status's counters stay; wake it: a login is queued for `GREEN`;
  3. replace `GREEN` with a fresh clone (existing helper): it reports `RECORDING` with the record stored before the clone;
  4. cut over to `GREEN`; the session from step 2 works there;
  5. restart the proxy: copy the state file out, stop the container, and start a new one with the file copied in and the same host ports, so the clusters' `--hostname` still matches; the status shows `GREEN`;
  6. a purge for `GREEN`, which the mode routes to, and one for `BLUE`, which is ready, both answer `409`;
  7. cut back to `BLUE`, so the test leaves the environment as it found it.
  Why: the scenario needs a clone and a cutover, which the shared environment already offers; a second environment would add a minute to every run.
  Alternatives: its own environment (slower), a Docker restart of the proxy container (Docker may assign new host ports).
- **D-82** The shared environment and the sandbox run a Jaeger all-in-one container; the Keycloak images are built with `--tracing-enabled=true` and export to it, with `quarkus.otel.bsp.max.queue.size=16384` in `conf/quarkus.properties`, as a burst of tests filled the default queue of 2,048 spans, and the proxy has tracing enabled.
  The sandbox does this by default, with no option to set, and prints the Jaeger UI's URL next to the proxy's and the clusters' URLs.
  `TracingIT` logs in while recording and reads the trace from Jaeger's query API: one trace with the request's span, `switchyard dispatch`, `switchyard ingest`, `switchyard deliver` and `switchyard apply`, the attributes of `R-TRC-4`, and no user or session ID in any attribute.
  Why: the sandbox shows the latency Switchyard adds, which is what an operator wants to see; Jaeger starts in parallel with the databases.
  Alternatives: `TracingIT` with its own environment in the `extended` profile (the default build would not check tracing).
- **D-84** `GET /` on the management router renders the status page on the server from the same sources as the status endpoint, as HTML with a fixed template and escaped values, no JavaScript, no stylesheet beyond inline styles, and the headers `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'` and `X-Content-Type-Options: nosniff`; it needs no secret and has no option to turn it off.
  Why: an operator opens the management URL in a browser and sees at a glance where Switchyard routes and whether both clusters are ready, without a tool that sends the bearer token; Keycloak's management interface serves health and metrics without credentials as well, and the port is internal.
  The page leaves out what helps an attacker or exposes data: the Keycloak versions (known vulnerabilities), the last errors and failed batches (realm names, host names and user details from apply errors), and every control, which would put the secret in the browser and need protection against cross-site requests.
  Alternatives: the page behind the secret (a browser cannot send a bearer token without a script or a login), behind HTTP basic authentication with the secret (the browser keeps it), an option to turn it off (one more option for a page that shows nothing the clusters' own health endpoints do not hint at).
  Revisit: when the page shows more than `R-STA-2` lists, or when operators expose the management port beyond the internal network.

## Documentation

- `docs/operations.md` (`R-DOC-3`): installing asleep, waking before an upgrade, waiting one refresh interval before cloning, sleeping after the upgrade, the purge, the state file on a persistent volume, replacing the proxy while asleep, and enabling tracing in Keycloak and the proxy.
- `docs/architecture.md`: the capture record, the cluster notification and the refresh, the gate in the dispatcher, the state file and the trace's spans.
- [known-limitations.md](../../known-limitations.md): add `L-23`, the node that misses the notification and every refresh.
- [threat-model.md](../../../docs/threat-model.md): extend `TM-7` with the capture and purge endpoints (silently stopping the capture or dropping batches with the secret); add `TM-16` for a tampered or stale state file on the volume (the proxy routes to a cluster the operator did not choose; the file holds no secret, and its directory needs the proxy's permissions only); note in `TM-13` that spans carry no user, session or key IDs, and that the proxy continues a `traceparent` a public client sends.
- `docs/prfaq.md`: check that it describes installing Switchyard once and leaving it asleep.
- The status page (`D-84`): `docs/operations.md` names the management URL as the page to open in a browser, and `docs/threat-model.md` adds `TM-17` for the page without credentials (it reveals the mode, the readiness and the internal URLs to anyone who reaches the management port, including that an upgrade is underway).
- The block of the extension's paths (`R-DOC-4`, `D-85`): `docs/operations.md` states the block on the public port, adds the rule for a load balancer or reverse proxy in front of Keycloak when the extension runs without the proxy in the traffic path, and sends the resync to the cluster's URL; `docs/threat-model.md` extends `TM-3` and the trust boundaries with the resync endpoint reachable only on the internal network.

## Requirement → test mapping

| Requirements | Test |
|---|---|
| `R-WIRE-1`, `R-WIRE-12` | `WireContractTest` (common, unit) |
| `R-SPI-45` | `CaptureContextTest`, `ResyncTest` |
| `R-APL-18` | `ApplyIT` (a batch without `sourceVersion` is rejected and changes nothing) |
| `R-PRX-28` … `R-PRX-35` | `FileStateStoreTest` (proxy, unit: atomic write, unreadable file, unknown format, unwritable directory), `StateFileTest` (Quarkus test with the file enabled), `OperatingIT` step 5 |
| `R-PRX-36` … `R-PRX-38` | `InMemoryEventStoreTest`, `PurgeTest`, `OperatingIT` step 6 |
| `R-CAP-1` … `R-CAP-6` | `CaptureStateTest` (SPI, unit: record format, gate, default), `OperatingIT` steps 1 to 3 |
| `R-CAP-7` … `R-CAP-11` | `CaptureMonitorTest` (proxy, with stub clusters: push, retry, late cluster, rejections), `CutoverTest` |
| `R-TRC-1` … `R-TRC-4`, `R-TRC-6` | `TracingIT`, `DispatcherTest` (no `traceparent` without a valid span), `IngestionTest` with an in-memory span exporter |
| `R-TRC-5` | `HoldTest` with an in-memory span exporter |
| `R-STA-1` | `StatusTest` |
| `R-STA-2`, `R-STA-3` | `StatusPageTest` (Quarkus test: no secret needed, the fields, escaped values, the headers, and no version, error or control) |
| `R-SBX-10` | `SandboxIT` (`dev/wake.sh` answers with the clusters' reports; `dev/purge.sh GREEN` empties `GREEN`'s queue) |
| `R-PRX-39`, `R-PRX-40` | `RoutingTest` (each variant answers `404` without reaching the upstream), `PublicBlockIT` (each variant reaches the extension on `BLUE`'s URL directly and answers `404` through the proxy) |
| `R-CFG-7` | `ConfigTest`, `CaptureStateTest` |
| `R-DOC-3`, `R-DOC-4` | review of `docs/operations.md` |

The `extended` profile runs once at the end of this milestone, because the capture gate touches every capture path that `MultiNodeIT` and `StatelessIT` cover.

## Risks

- **Clock skew in the record's age**: each node measures the age by its own clock against the stored time; a skewed node shows a wrong age, which only affects the operator's wait before cloning, not correctness.
- **Proxy restart in the test**: binding the previous host ports can fail if another process takes them in between; the test then fails with a clear message rather than flaking silently.
- **Jaeger in every run**: one more image to pull; it starts in parallel, but a slow registry slows the first run.
- **Span of the public request**: the hold's attributes need the server span that Quarkus makes current for the Vert.x route; if the proxy's routes run without it, the hold records its own span instead, and `HoldTest` shows which.
- **A cluster event lost in a network split**: the refresh interval bounds the delay (`L-23`).
