# 004 Operating between upgrades (Milestone 2c)

Status: draft, for review.

## Goal

Let an operator install switchyard once and leave it in place between upgrades, without overhead while no upgrade runs, and make its cost visible while one runs.
Switchyard sleeps or records, as the operator tells the proxy (`D-14`, `D-53`); the proxy keeps its mode and the capture state in a local file, so a restarted proxy routes to the right cluster (`D-64`); every batch names the Keycloak version that captured it (`D-65`); and one trace shows a change from its capture through the queue to its apply on the other cluster (`D-53`).
The ordering and the cutover state machine stay as they are (`D-69`).

## Scope

In scope, in the order of delivery (see [Delivery order](#delivery-order)):

1. The source Keycloak version in every batch (`D-65`).
2. The proxy's state file (`D-64`).
3. The capture state, sleeping or recording, set through the proxy for both clusters at once (`D-14`, `D-53`, `D-72`).
4. OpenTelemetry tracing from the capture in the SPI through ingestion, queueing and delivery to the apply on the other cluster (`D-53`).
5. An operations guide for installing switchyard asleep, waking it for an upgrade, putting it back to sleep and replacing the proxy while it sleeps (`D-60`).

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

- **Capture state**: whether a cluster's SPI captures changes (`RECORDING`) or not (`SLEEPING`).
- **Desired capture state**: the capture state the operator last set through the proxy; it is the same for both clusters.
- **Capture record**: a cluster's capture state and the time it was stored, as the SPI stores it in Keycloak's `SERVER_CONFIG` table under one key that does not name the cluster, so a cluster started on a cloned database inherits the capture state of the cluster it was cloned from.
- **Grace period**: how long a cluster's capture record must have been `RECORDING` before the proxy counts the cluster as recording, so every node has read the record.
- **State file**: the proxy's local JSON file with its mode and the desired capture state.

## Requirements

Requirements use EARS and continue the numbering of the 001, 002 and 003 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `sourceVersion` (the full Keycloak version of the source node, as Keycloak reports it, including the patch version), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds`, `sessionIds`, `singleUseKeys`, where an absent list means none, and an ordered list `items` (`C-6`, `C-8`, `CA-9`, `D-65`, `D-70`).
  An envelope without `sourceVersion` is malformed (`R-ING-4`).
- **R-WIRE-12** THE SYSTEM SHALL represent a capture record as the capture state (`SLEEPING` or `RECORDING`) and the time it was stored, and a capture report as the reporting cluster's name, its capture record and how long ago the record was stored.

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
- **R-CAP-10** THE PROXY SHALL count a cluster as recording when the cluster last reported a `RECORDING` record that was stored at least the grace period before, derived from the cluster's report and not from the state file, so a restarted proxy, and a cluster started on a clone of a recording cluster, count as recording at once.
- **R-CAP-11** WHILE a cluster is not counted as recording, THE PROXY SHALL accept the batches it sends and discard them, count them in the status, and not queue them; WHILE the proxy has no report from a cluster since it started, THE PROXY SHALL queue the cluster's batches instead.
- **R-CAP-12** IF a capture change is requested while the mode is draining, THEN THE PROXY SHALL reject it with `409` and the reason.
- **R-CAP-13** IF a cutover to a draining mode is requested while either cluster is not counted as recording, THEN THE PROXY SHALL reject it with `409` and the reason (`C-9`).

### Tracing

- **R-TRC-1** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the capture and dispatch of each batch, as a child of the span of the Keycloak request that committed the change, and send its context in the W3C `traceparent` header with the ingestion request.
- **R-TRC-2** WHILE the proxy's tracing is enabled, THE PROXY SHALL record a span for the ingestion of each batch as a child of the received context, keep the context with the queued batch, record a span for each delivery attempt as a child of it, and send the delivery's context in `traceparent` to the apply endpoint.
- **R-TRC-3** WHILE Keycloak's tracing is enabled on a node, THE SPI SHALL record a span for the apply of each batch as a child of the received context.
- **R-TRC-4** THE SYSTEM SHALL give these spans the batch ID, the `seqId` where known, the realm, the source and target cluster, the source version, the item types with their counts, whether the batch was guarded, and the outcome, and no user ID, session ID, single-use key or credential material.
- **R-TRC-5** WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request (`R-PRX-24`), THE PROXY SHALL record the hold in the request's span with its duration and outcome.
- **R-TRC-6** WHILE tracing is disabled, THE SYSTEM SHALL record no spans and send no `traceparent` it did not receive.

### Status

- **R-STA-1** WHEN the proxy receives `GET /q/switchyard/status` with a valid secret, THE PROXY SHALL respond with the current mode, the desired capture state and, for each cluster, its readiness, its Keycloak version, its reported capture state, whether it is counted as recording and since when, the number of batches discarded while it was not recording, and its queue statistics as before.

### Configuration

- **R-CFG-7** THE PROXY SHALL take as configuration the path of the state file and the grace period, in addition to `R-CFG-1`; THE SPI SHALL take the default capture state and the capture refresh interval, which is shorter than the grace period.

### Documentation

- **R-DOC-3** THE operations guide SHALL describe installing switchyard asleep, waking it before an upgrade while only the running cluster exists, waiting for the grace period before cloning that cluster's database, so the new cluster records from its first request, putting switchyard to sleep after an upgrade, keeping the state file on a persistent volume, replacing the proxy while switchyard sleeps, and enabling tracing in Keycloak and the proxy.

## Delivery order

1. The source version (`R-WIRE-1`, `R-SPI-45`, `R-APL-18`): small and independent.
2. The state file (`R-PRX-28` … `R-PRX-33`): replaces the in-memory mode store behind the mode store seam (`C-12`).
3. The capture state (`R-WIRE-12`, `R-CAP-*`, `R-STA-1`, `R-CFG-7`): the SPI side first, then the proxy, which builds on the state file.
4. Tracing (`R-TRC-*`): last, because it touches every hop and is easiest to verify once the hops are final.
5. Documentation (`R-DOC-3`).

## End-to-end scenario

1. Start `BLUE` with the SPI and no capture record, and the proxy without a state file: `BLUE` sleeps, and a login through the proxy creates no batch.
2. Wake switchyard: the status shows `BLUE` recording only after the grace period; a login after that is queued for `GREEN`.
3. Clone `BLUE`'s database and start `GREEN` on it: `GREEN` inherits the capture record, records from its first request, and counts as recording at once.
4. Request `DRAINING_TO_GREEN` and `GREEN`; the session from step 2 works on `GREEN`, as in the earlier scenarios.
5. Restart the proxy: it keeps mode `GREEN` from its state file.
6. Put switchyard to sleep; a login creates no batch.
7. With tracing enabled in one test, a login while recording yields one trace with the spans of `R-TRC-1` … `R-TRC-3`.

The shared container environment (`D-12`) records in both clusters by default, so the existing tests keep working; the tests for this milestone change the capture state and restore it.

## Assumptions

- **A-36** Keycloak's `ServerConfigStorageProvider` stores a value in the database that survives a restart of the cluster, and a clone of the database carries it (available since 26.2, `D-14`).
- **A-37** Keycloak's `TracingProvider` (`server-spi-private`) gives the SPI the span of the current request when tracing is enabled, and a no-op span otherwise, in 26.6.4 and 26.8.2.
- **A-38** A provider factory's `postInit` runs before Keycloak serves requests, so a node reads its capture record before it captures anything (`R-CAP-2`).
- **A-39** While Milestone 2 runs, the SPI and the proxy come from the same build, so the wire contract changes without backward compatibility (`D-70`).

## Open questions

- **Q-1** `D-64` keeps the proxy's mode out of the clusters, but the capture state still needs to reach every node of a cluster, which the proxy cannot address one by one.
  This draft keeps `D-14`: the proxy pushes a capture record, the SPI stores it in `SERVER_CONFIG` and notifies its cluster.
  The simpler alternative is a static SPI option per node, changed with a rolling restart of the cluster: no capture endpoint, but a restart of every node to wake or sleep, and the proxy cannot see a node's state.
  Which one?
- **Q-2** Should queued batches for a cluster be discarded when the cluster that sent them goes to sleep after an upgrade, for example when the old cluster is already gone, or stay until delivered or until the proxy restarts?
- **Q-3** The default path of the state file: a path relative to the proxy's working directory, or none by default, so the proxy keeps its state only in memory unless the operator configures a file?

## Decisions from the review

- `D-71`: the capture record has no epoch; the single proxy (`D-60`) is the only writer.
- `D-72`: one capture state for both clusters, stored under a key that does not name the cluster, so a cluster started on a cloned database records from its first request if the cluster it was cloned from records.
- Nodes re-read the capture record every refresh interval in addition to the cluster notification, because a node that starts during a change can read the old record and join after the notification, and cluster events are lost in a network split; the interval lets the grace period bound when every node records, at the cost of one small database read per node and interval.
- The proxy derives whether a cluster counts as recording from the age of the cluster's capture record (`R-CAP-10`), not from its own state file, so a restart neither restarts the grace period nor discards batches; the age comes from the node's clock, so the clocks of the proxy and Keycloak need not agree.

## Known limitations

- A node that misses the notification and every refresh, for example because its database is unreachable, captures in its previous state until it reads the record again; the grace period covers a missed notification, not a longer outage.
- The proxy discards the batches of a cluster that is not yet counted as recording (`R-CAP-11`), so changes in the grace period are lost for the other cluster; the operator clones the database only after the grace period.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-6` | `R-WIRE-1`, `R-WIRE-12`, `R-SPI-45`, `R-APL-18` |
| `C-9` | `R-CAP-13` |
| `C-10` | `R-PRX-28` … `R-PRX-32` |
| `C-11` | `R-CAP-6`, `R-PRX-33`, `R-TRC-4` |
| `C-12` | `R-PRX-28` … `R-PRX-33` |
