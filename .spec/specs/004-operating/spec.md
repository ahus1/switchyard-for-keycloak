# 004 Operating between upgrades (Milestone 2c)

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [observability](../../capabilities/observability.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md), [state and status](../../capabilities/state-and-status.md) and [wire format](../../capabilities/wire-format.md) capabilities; this spec is history, with the review's decisions.

## Goal

Let an operator install Switchyard once and leave it in place between upgrades, without overhead while no upgrade runs, and make its cost visible while one runs.
Switchyard sleeps or records, as the operator tells the proxy (`D-14`, `D-53`); the proxy keeps its mode and the capture state in a local file, so a restarted proxy routes to the right cluster (`D-64`); every batch names the Keycloak version that captured it (`D-65`); and one trace shows a change from its capture through the queue to its apply on the other cluster (`D-53`).
The ordering and the cutover state machine stay as they are (`D-69`).

## Scope

In scope, in the order of delivery (see [Delivery order](#delivery-order)):

1. The source Keycloak version in every batch (`D-65`).
2. The proxy's state file (`D-64`).
3. The capture state, sleeping or recording, set through the proxy for both clusters at once (`D-14`, `D-53`, `D-72`).
4. OpenTelemetry tracing from the capture in the SPI through ingestion, queueing and delivery to the apply on the other cluster (`D-53`).
5. An operations guide for installing Switchyard asleep, waking it for an upgrade, putting it back to sleep and replacing the proxy while it sleeps (`D-60`).

Out of scope (Milestone 2d, `D-68`, `D-69`):

- Service-account sessions with refresh tokens, capture of credential writes through a wrapped `UserProvider`, mirroring of stored events.

Out of scope (Milestone 2e, `D-18`, `D-53`, `D-69`):

- Diff-based apply, transient sessions.

Out of scope (Milestone 3):

- The JDBC queue (`C-12`), and answering the SPI before the peer applies a batch (`D-67`).

Out of scope (not scheduled):

- Conversions between Keycloak versions beyond those that exist today; this milestone only carries the version they need.
- Tracing of the public requests beyond what Quarkus records for its HTTP server.
- Metrics; the status endpoint stays the place for counters.
- Compatibility with the wire contract of earlier milestones: while Milestone 2 runs, the SPI and the proxy are always deployed from the same build.

## Terms

The terms of the constitution and of the [001](../001-walking-skeleton/spec.md#terms), [002](../002-single-upgrade/spec.md#terms) and [003](../003-multi-node/spec.md#terms) specs apply.
In addition:

- **SPI**: the Switchyard extension, the Keycloak provider JAR built from `switchyard-spi`; the user-facing docs call it the Switchyard extension.
- **Capture state**: whether a cluster's SPI captures changes (`RECORDING`) or not (`SLEEPING`).
- **Desired capture state**: the capture state the operator last set through the proxy; it is the same for both clusters.
- **Capture record**: a cluster's capture state and the time it was stored, as the SPI stores it in Keycloak's `SERVER_CONFIG` table under one key that does not name the cluster, so a cluster started on a cloned database inherits the capture state of the cluster it was cloned from.
- **State file**: the proxy's local JSON file with its mode and the desired capture state, `switchyard-state.json` in the state directory.
- **State directory**: a directory that holds only the state file and its temporary file, so an operator can mount it from a persistent volume.

## Requirements

Requirements use EARS and continue the numbering of the 001, 002 and 003 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `sourceVersion` (the full Keycloak version of the source node, as Keycloak reports it, including the patch version), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds`, `sessionIds`, `singleUseKeys`, where an absent list means none, and an ordered list `items` (`C-6`, `C-8`, `CA-9`, `D-65`, `D-70`).
  An envelope without `sourceVersion` is malformed (`R-ING-4`).
- **R-WIRE-12** THE SYSTEM SHALL represent a capture record as the capture state (`SLEEPING` or `RECORDING`) and the time it was stored, and a capture report as the reporting cluster's name, its capture record, how long ago the record was stored, and the cluster's capture refresh interval.

### Source version (SPI)

- **R-SPI-45** WHEN the SPI builds a batch, including a resync batch, THE SPI SHALL set `sourceVersion` to the Keycloak version of its node (`D-65`).
- **R-APL-18** WHEN the SPI applies a batch, THE SPI SHALL pass its `sourceVersion` to every conversion between Keycloak versions, and IF the batch has no `sourceVersion`, THEN THE SPI SHALL reject it as malformed and change nothing.

### State file (proxy)

- **R-PRX-28** WHEN the proxy starts and its state file exists, THE PROXY SHALL take its mode and the desired capture state from the file (`D-64`).
- **R-PRX-29** WHEN the proxy starts and its state file does not exist, THE PROXY SHALL start in its configured initial mode, and take the desired capture state from the capture records the clusters report (`R-CAP-5`), `RECORDING` if any cluster records, without sending a capture state to a cluster.
- **R-PRX-30** IF the state file exists but cannot be read or parsed, or has an unknown format version, THEN THE PROXY SHALL log an `ERROR` that names the file and the cause, and refuse to start.
- **R-PRX-31** WHEN the proxy changes its mode or the desired capture state, THE PROXY SHALL first write the state file, as a temporary file in the same directory that it syncs to disk and renames over the old file, and only then act in the new state.
- **R-PRX-32** IF the proxy cannot write the state file, THEN THE PROXY SHALL log a `WARN` that names the file and the cause, keep its previous state, and answer the request that asked for the change with `503` and the cause.
- **R-PRX-33** THE PROXY SHALL write the state file with a format version, the mode, the desired capture state, and for the last change its time and its source (for example `cutover` or `capture`), and no queue data, no `seqId` and no secret.
- **R-PRX-34** WHEN the proxy starts with the state file enabled, THE PROXY SHALL create the state directory if it does not exist, and IF it cannot create it or cannot write to it, THEN THE PROXY SHALL log an `ERROR` that names the directory and the cause, and refuse to start.
- **R-PRX-35** WHERE the proxy runs in the Quarkus `dev` or `test` profile, THE PROXY SHALL keep its state only in memory and use no state file, unless the state file is enabled explicitly.

### Queue purge (proxy)

- **R-PRX-36** THE PROXY SHALL not discard queued batches when the capture state or the mode changes, or while their target cluster is unreachable or gone; it removes a batch only when the target acknowledges it, when `R-PRX-24` drops it, or on an explicit purge (`R-PRX-37`).
- **R-PRX-37** WHEN the proxy receives an authenticated `POST /q/switchyard/queue/purge` that names a target cluster, THE PROXY SHALL remove every batch queued for that cluster that is not in delivery, log a `WARN` with the number of batches and their `seqId` range, and respond with the same.
- **R-PRX-38** IF a purge is requested while the mode is draining, for the cluster that the mode routes to, or for a cluster that is ready (`R-DLV-1`), THEN THE PROXY SHALL reject it with `409` and the reason.

### Public listener (proxy)

- **R-PRX-39** WHEN a public request targets a path under `/admin/realms/{realm}/switchyard/`, THE PROXY SHALL respond `404` without contacting any upstream, as it does for the extension's endpoints under `/realms/{realm}/switchyard/` (`R-PRX-8`).
- **R-PRX-40** THE PROXY SHALL apply `R-PRX-8` and `R-PRX-39` to every form of a path that Keycloak resolves to an endpoint of the extension, including percent-encoded characters, dot segments, repeated slashes and path parameters.

### Capture state (SPI)

- **R-CAP-1** WHEN the SPI receives an authenticated request on its capture endpoint with a capture state that differs from the stored one, THE SPI SHALL store it with the current time as the capture record in `SERVER_CONFIG`, notify the other nodes of its cluster, and respond with its capture report.
- **R-CAP-2** WHEN a node starts, THE SPI SHALL read the capture record before Keycloak serves requests; WHEN it receives the notification of `R-CAP-1`, it SHALL read the record again; and it SHALL read it again at least every capture refresh interval.
- **R-CAP-3** WHILE a node's capture state is `SLEEPING`, THE SPI SHALL capture nothing, send no batches and take no guard, and still apply the batches it receives.
- **R-CAP-4** WHEN the database has no capture record, THE SPI SHALL use its configured default capture state, which defaults to `SLEEPING`, so a new installation sleeps until an operator wakes it.
- **R-CAP-5** WHEN the SPI receives an authenticated `GET` on its capture endpoint, THE SPI SHALL respond with its capture report, where the age of the record is measured by the node's own clock, or with the default of `R-CAP-4` and a marker that no record is stored.
- **R-CAP-6** IF a capture request has a missing or wrong secret, THEN THE SPI SHALL respond `401` (`C-11`).

### Capture state (proxy)

- **R-CAP-7** WHEN the proxy receives an authenticated `POST /q/switchyard/capture` with a capture state, THE PROXY SHALL write it as the desired capture state to the state file (`R-PRX-31`), send it to the capture endpoints of both clusters, and respond with the capture status of both clusters.
- **R-CAP-8** WHILE a cluster reports a capture state that differs from the desired one, or cannot be reached, THE PROXY SHALL send the desired capture state to the cluster again with backoff until the cluster stores it, so a cluster that starts later receives it.
- **R-CAP-9** THE PROXY SHALL read each cluster's capture report when it starts, after each capture change, and at least every capture refresh interval.
- **R-CAP-10** IF a capture change is requested while the mode is draining, THEN THE PROXY SHALL reject it with `409` and the reason.
- **R-CAP-11** IF a cutover to a draining mode is requested while either cluster does not report `RECORDING`, THEN THE PROXY SHALL reject it with `409` and the reason (`C-9`).

### Tracing

- **R-TRC-1** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the capture and dispatch of each batch, as a child of the span of the Keycloak request that committed the change, and send its context in the W3C `traceparent` header with the ingestion request.
- **R-TRC-2** WHILE the proxy's tracing is enabled, THE PROXY SHALL record a span for the ingestion of each batch as a child of the received context, keep the context with the queued batch, record a span for each delivery attempt as a child of it, and send the delivery's context in `traceparent` to the apply endpoint.
- **R-TRC-3** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the apply of each batch as a child of the received context.
- **R-TRC-4** THE SYSTEM SHALL give these spans the batch ID, the `seqId` where known, the realm, the source and target cluster, the source version, the item types with their counts, whether the batch was guarded, and the outcome, and no user ID, session ID, single-use key or credential material.
- **R-TRC-5** WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request (`R-PRX-19`), THE PROXY SHALL record the hold in the request's span with its duration and outcome.
- **R-TRC-6** WHILE tracing is disabled, THE SYSTEM SHALL record no spans and send no `traceparent` it did not receive.

### Status

- **R-STA-1** WHEN the proxy receives `GET /q/switchyard/status` with a valid secret, THE PROXY SHALL respond with the current mode, the desired capture state and, for each cluster, its readiness, its Keycloak version, its reported capture state with the age of its record and its capture refresh interval, and its queue statistics as before.
- **R-STA-2** WHEN the proxy receives `GET /` on its management port, THE PROXY SHALL respond without requiring the secret with a minimal HTML page titled "Switchyard" that shows the current mode, the desired capture state and, for each cluster, its URL, its management URL, its readiness, its reported capture state and its number of pending batches.
- **R-STA-3** THE PROXY SHALL show on the page of `R-STA-2` no Keycloak version, no error message, no batch detail and no control, escape every value it shows, and send headers that forbid scripts and framing.

### Configuration

- **R-CFG-7** THE PROXY SHALL take as configuration the state directory, which defaults to `data` relative to the proxy's working directory, and whether the state file is enabled, which it is by default, in addition to `R-CFG-1`; THE SPI SHALL take the default capture state and the capture refresh interval.

### Sandbox

- **R-SBX-10** THE SYSTEM SHALL provide scripts under `dev/` that, like those of `R-SBX-5`, put Switchyard to sleep, wake it, and purge the queue of a named cluster through the proxy, and print the proxy's answer.

### Documentation

- **R-DOC-3** THE operations guide SHALL describe installing Switchyard asleep, waking it before an upgrade while only the running cluster exists, waiting one capture refresh interval before cloning that cluster's database, so the new cluster records from its first request and the batches queued since waking bring it up to date, putting Switchyard to sleep after an upgrade, purging the batches queued for a cluster that will not return, keeping the state file on a persistent volume, replacing the proxy while Switchyard sleeps, and enabling tracing in Keycloak and the proxy.
- **R-DOC-4** THE operations guide SHALL state that the proxy blocks the extension's paths on its public port, tell operators who run the extension without the proxy in the traffic path to block the same paths in their own load balancer or reverse proxy, and describe sending a resync to the URL of the cluster that sent the batch on the internal network.

## Delivery order

1. The source version (`R-WIRE-1`, `R-SPI-45`, `R-APL-18`): small and independent.
2. The state file (`R-PRX-28` … `R-PRX-35`) and the queue purge (`R-PRX-36` … `R-PRX-38`): replaces the in-memory mode store behind the mode store seam (`C-12`).
3. The capture state (`R-WIRE-12`, `R-CAP-*`, `R-STA-1`, `R-CFG-7`): the SPI side first, then the proxy, which builds on the state file.
4. Tracing (`R-TRC-*`): last, because it touches every hop and is easiest to verify once the hops are final.
5. Documentation (`R-DOC-3`).
6. The status page (`R-STA-2`, `R-STA-3`) and the sandbox scripts (`R-SBX-10`), added in the review of the documentation.
7. The block of all the extension's paths on the public port (`R-PRX-39`, `R-PRX-40`, `R-DOC-4`), added in the same review.

## End-to-end scenario

1. Start `BLUE` with the SPI and no capture record, and the proxy without a state file: `BLUE` sleeps, and a login through the proxy creates no batch.
2. Wake Switchyard: a login is queued for `GREEN`.
3. Clone `BLUE`'s database and start `GREEN` on it: `GREEN` inherits the capture record and records from its first request.
4. Request `DRAINING_TO_GREEN` and `GREEN`; the session from step 2 works on `GREEN`, as in the earlier scenarios.
5. Restart the proxy: it keeps mode `GREEN` from its state file.
6. Put Switchyard to sleep; a login creates no batch.
7. With tracing enabled in one test, a login while recording yields one trace with the spans of `R-TRC-1` … `R-TRC-3`.

The shared container environment (`D-12`) records in both clusters by default, so the existing tests keep working; the tests for this milestone change the capture state and restore it.

## Assumptions

- **A-36** Keycloak's `ServerConfigStorageProvider` stores a value in the database that survives a restart of the cluster, and a clone of the database carries it (available since 26.2, `D-14`).
- **A-37** Keycloak's `TracingProvider` (`server-spi-private`) gives the SPI the span of the current request when tracing is enabled, and a no-op span otherwise, in 26.6.4 and 26.8.2.
- **A-38** A provider factory's `postInit` runs before Keycloak serves requests, so a node reads its capture record before it captures anything (`R-CAP-2`).
- **A-39** While Milestone 2 runs, the SPI and the proxy come from the same build, so the wire contract changes without backward compatibility (`D-70`).

## Open questions

None.

## Decisions from the review

- The proxy writes the state file by default and keeps its state only in memory in the `dev` and `test` profiles (`R-PRX-35`), so production survives a restart while tests and the sandbox need no writable directory and pick up no stale file; a state directory that is not writable stops the proxy at startup (`R-PRX-34`), not at the first cutover.
- The state file lives in a state directory of its own, `data` relative to the working directory by default, so an operator can mount the directory from a persistent volume, and the temporary file of `R-PRX-31` is on the same file system as the state file.
- The proxy never discards queued batches implicitly, for example when a cluster goes to sleep or is gone after an upgrade; an operator who needs to drop the batches for a cluster that will not return uses the explicit purge (`R-PRX-37`).
- The capture state reaches the nodes as `D-14` describes: the proxy sends it to one node, which stores it in `SERVER_CONFIG` and notifies the other nodes with a cluster event, not a static SPI option, because a rolling restart to wake or sleep is slow and cannot be triggered through the proxy's API.
- `D-71`: the capture record has no epoch; the single proxy (`D-60`) is the only writer.
- `D-72`: one capture state for both clusters, stored under a key that does not name the cluster, so a cluster started on a cloned database records from its first request if the cluster it was cloned from records.
- Nodes re-read the capture record every refresh interval in addition to the cluster notification, because a node that starts during a change can read the old record and join after the notification, and cluster events are lost in a network split; the interval bounds when every node records, at the cost of one small database read per node and interval.
- There is no grace period in the proxy: the cutover gate needs only both clusters to report `RECORDING`, because a clone inherits the record and each node reads it at startup; when to clone after waking is guidance in the operations guide, and the status shows the record's age and the refresh interval for it.
  The proxy queues every batch it receives from the moment a node records: the batches queued before the clone bring the clone up to date with the changes the database clone does not hold, so none may be discarded.

## Known limitations

- A node that misses the notification and every refresh, for example because its database is unreachable, captures in its previous state until it reads the record again; waiting one refresh interval covers a missed notification, not a longer outage, so the operator clones a cluster's database only while all its nodes are healthy.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-6` | `R-WIRE-1`, `R-WIRE-12`, `R-SPI-45`, `R-APL-18` |
| `C-9` | `R-CAP-11` |
| `C-10` | `R-PRX-28` … `R-PRX-32` |
| `C-11` | `R-CAP-6`, `R-PRX-33`, `R-PRX-39`, `R-PRX-40`, `R-TRC-4` |
| `C-12` | `R-PRX-28` … `R-PRX-35` |
