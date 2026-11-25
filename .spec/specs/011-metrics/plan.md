# 011 Metrics: technical plan

Status: done, awaiting acceptance.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [013 plan](../013-completeness/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-215` and are in [decisions.md](../../decisions.md).
Facts marked "to verify" are checked in the investigations of the first tasks, in the Keycloak source of 26.6.4, 26.7.5 and 26.8.2 and in the Quarkus of each.

## Spec changes

Approved in the review of the plan; the spec states them:

- `R-MET-4` and `R-MET-7` say "without a maximum"; Micrometer's Prometheus registry adds a `_max` gauge to every timer and distribution summary, which neither the extension nor the proxy can switch off for one meter.
  Approved: "without buckets"; the `_max` series stays, and the dashboard and the rules file do not use it.
  Why: avoiding it needs two counters, which Prometheus shows as `…_bytes_sum_total` and `…_count_total` instead of the spec's `_sum` and `_count`, or a filter in Keycloak's registry, which the extension does not own; one series per meter is no cost.
- `R-MET-10` counts delivery attempts as `delivered`, `retried` or `failed`; a batch that the proxy gives up after the maximum retry time (`R-DLV-5`) ends without an attempt of its own.
  Approved: a batch given up counts as `failed` as well, as the status JSON lists both under `failed`, so the page alert on failed deliveries covers both.
- `R-MET-2` and `R-MET-3`'s example name the state `recording`; the status JSON and the wire name the capture states `RECORDING` and `SLEEPING`.
  Approved, though the tags mix cases: tag values that name a Switchyard value keep its spelling, such as `USER_UPSERT`, `GREEN`, `DRAINING_TO_GREEN` and `RECORDING`, so a query matches what the status page shows; values that only the metrics have, such as the outcomes and the readiness, are lower case, as Keycloak's own tags are.

## Versions

Unchanged: `BLUE` 26.6.4, `GREEN` 26.8.2, the extension compiled against 26.6.4, Quarkus 3.40.
The extension keeps `micrometer-core` as `provided`, as Keycloak brings it.
The proxy adds `quarkus-micrometer-registry-prometheus` from the Quarkus BOM.
The sandbox pins `quay.io/prometheus/prometheus` and `mirror.gcr.io/grafana/grafana` to a tag each, as it pins its other images.
The wire format does not change.

## Investigations first

Each ends with a short note in this plan and, where a result differs from the spec, a proposed spec change:

1. Keycloak's registry in the extension: that `Metrics.globalRegistry` holds Keycloak's Prometheus registry when a provider factory's `postInit` runs, in all three versions, and holds none with `--metrics-enabled=false`, so the extension can tell whether metrics are on once at start.
   `switchyard_apply_skipped_events_total` on `Metrics.globalRegistry` shows that the registry is there by the first apply (`ApplyIT`), not that it is there at `postInit`.
2. The capture hooks while asleep (`R-MET-3`): for each entry point of `CaptureContext`, the wire type it records and whether it reads anything before the commit, such as the stored session row that names a removed session's user.
   The note lists where the type is only known after a read, such as `SESSION_LOGOUT` against `SESSION_SYNC` and `FEDERATED_USER_UPSERT` against `USER_UPSERT`, and the type the count uses there; the operations guide states the same.
3. Quarkus' Micrometer extension in the proxy: that `/q/metrics` moves to the management interface with `quarkus.management.enabled=true` and its TLS, and which `quarkus.micrometer.binder.*` options switch off the HTTP server, HTTP client and Vert.x metrics while the JVM and system binders stay (`R-MET-17`).
4. Keycloak's request histogram (`A-74`): that `http_server_requests_seconds_bucket` and its `uri` tag for the login and token endpoints are the same in all three versions.
   Done for `A-75`'s part: `http-metrics-histograms-enabled` is a runtime option in 26.6.4, 26.7.5 and 26.8.2 (`HttpOptions`, no `buildTime`), so the sandbox sets it at start without another image; `metrics-enabled` is a build option that maps to `quarkus.micrometer.enabled`.

## Investigation notes

### T-201 Keycloak's registry in the extension

- Quarkus' Micrometer extension adds the Prometheus registry to `Metrics.globalRegistry` in `MicrometerRecorder.configureRegistries`, a runtime-init recorder, alike in Quarkus 3.33.2.1 (26.6.4) and 3.40.1.1 (26.8.2).
- Keycloak initializes its provider factories in `QuarkusKeycloakApplication.onStartupEvent`, on Quarkus' `StartupEvent`, which follows every runtime-init recorder, in all three versions.
- `metrics-enabled` is a build option that maps only to `quarkus.micrometer.enabled`, so with it off Quarkus adds no registry.
- A probe provider on `quay.io/keycloak/keycloak` 26.6.4, 26.7.5 and 26.8.2 with `start-dev` showed, per version:
  - with `--metrics-enabled=true`, an empty `Metrics.globalRegistry` in `init` and Keycloak's `PrometheusMeterRegistry` in `postInit`;
  - with `--metrics-enabled=false`, an empty registry in both.
- So the holder of `D-215` decides in the factory's `postInit`, not in `init`, once: metrics are on when `Metrics.globalRegistry.getRegistries()` is not empty.
  The plan's risk of a registry that joins after the factories start does not apply.

### T-202 The capture hooks while asleep

Every entry point checks `dispatcher.recording()` first: the two `record` methods for events and admin events, `userWritten` for the wrapped user provider and federated storage, `SessionRowListener` for `sessionChanged`, the single-use and revocation methods, and the stored events.
Each knows its target's key from its arguments, so the merge by user, session and key works without a read; the types:

| Entry point | Target or item | Type while recording | Type counted while asleep |
|---|---|---|---|
| `LOGIN`, `CODE_TO_TOKEN`, `REFRESH_TOKEN`, `CLIENT_LOGIN`, `sessionChanged` | session | `SESSION_SYNC`, or none if the session is gone | `SESSION_SYNC` |
| `captureOffline`, `LOGOUT` of a revoked client, `REVOKE_GRANT` of a refresh token, refresh token reuse | session, or logout if gone | `SESSION_SYNC` or `SESSION_LOGOUT`, after reading the session | `SESSION_LOGOUT` |
| `LOGOUT`, the admin's removal of a session | logout | `SESSION_LOGOUT` | `SESSION_LOGOUT` |
| `userWritten`, and a user with a session target in the same transaction | user | `USER_UPSERT` for a local user, `FEDERATED_USER_UPSERT` for one without import that has federated data, none otherwise | `USER_UPSERT` for a local ID, `FEDERATED_USER_UPSERT` for another (`StorageId.isLocalStorage`) |
| `userWritten` with a removal | delete, which drops the user's other targets | `USER_DELETE` | `USER_DELETE`, with the same drop |
| Admin `users/{id}/logout` | user logout | `USER_LOGOUT` | `USER_LOGOUT` |
| `REVOKE_GRANT` of a client, admin `users/{id}/consents/{client}` | grant revoke | `GRANT_REVOKE` | `GRANT_REVOKE` |
| Single-use `put`, `putIfAbsent`, `replace`, `remove` | item by key, rollback keeps the immediate ones | `SINGLE_USE_PUT`, `SINGLE_USE_REMOVE` | the same |
| A revoked token | item by token ID | `TOKEN_REVOKE` | the same |
| `eventStored`, `adminEventStored` | item | `STORED_EVENT`, `STORED_ADMIN_EVENT` | the same |

- `USER_SESSIONS` comes only from a resync, which needs Switchyard to record, so the asleep count never has it.
- Only four reads happen before or at the commit: the stored row of a session the admin removes, for its user ID, which the count does not need; the session of a target that may be a logout; the local or federated user; and whether a revoked grant's client had online sessions, which is a field of the item.
  While asleep the extension skips all four; the single-use, revocation and stored-event items are built from the arguments as today, which costs no read.
- So the asleep count differs from what recording would send in three places, which the operations guide states with the sizing:
  - a session target that may be a logout counts as `SESSION_LOGOUT`, also when the session lives on, as the online form after a revoked client's logout does, so these logouts count up to one too many per session and the syncs one too few;
  - a session gone by the commit counts as `SESSION_SYNC` instead of none;
  - a federated ID without federated data counts as `FEDERATED_USER_UPSERT` instead of none.
- The commit decides by the capture state at that moment: while recording it reads and sends, so a target recorded while asleep is read as usual; the admin's removal of a session recorded asleep then sends its logout without a user ID, as a session without a stored row does already (`R-SPI-21`).

### T-203 Quarkus' Micrometer and Keycloak's request histogram

Checked in the sources of `quarkus-micrometer` and `quarkus-micrometer-registry-prometheus` 3.40.1.2, and on running nodes of Keycloak 26.6.4, 26.7.5 and 26.8.2.

- `PrometheusRegistryProcessor` adds the routes of `quarkus.micrometer.export.prometheus.path`, `metrics` by default, with `.management()`, so with `quarkus.management.enabled=true` the proxy serves `/q/metrics` on port 9000 only, with the port's `quarkus.management.ssl.*` settings, as the health endpoints do (`R-MET-9`).
  The proxy's `ManagementRoutes` check the secret only under `/q/switchyard/*`, so `/q/metrics` needs no exception.
- The binders are build options, which suits the proxy, as its build sets them:
  - `quarkus.micrometer.binder.http-server.enabled=false` and `quarkus.micrometer.binder.http-client.enabled=false`;
  - `quarkus.micrometer.binder.vertx.enabled=false`, which also switches off the HTTP server binder, as `HttpBinderProcessor` needs both;
  - `quarkus.micrometer.binder.netty.enabled=false`, as Netty's allocator metrics are on by default and not wanted either;
  - the JVM and system binders stay on by default (`binder-enabled-default=true`), for `R-MET-17`.
- Keycloak's `http_server_requests_seconds_bucket` has the tags `method`, `outcome`, `status` and `uri` on all three versions, with the same buckets from 1 ms to 30 s, at `:9000/metrics` with `--metrics-enabled=true --http-metrics-histograms-enabled=true`, where `--http-metrics-histograms-enabled` is a start option (`A-75`).
- The `uri` tag is a template on all three versions, with no realm name: `/realms/{realm}/protocol/{protocol}/auth` for the login page and `/realms/{realm}/protocol/{protocol}/token` for the token endpoint, as `A-74` assumes; no spec change.

### T-206 A login asleep, with and without metrics

Measured once on a single Keycloak 26.8.2 node in `start-dev` with the extension asleep, its proxy unreachable, and alternately `--metrics-enabled=false` and `--metrics-enabled=true`, in two rounds.
Each run sent 300 warm-up logins and timed 2,000 logins of `admin-cli` with the password grant in sequence.

| Run | Metrics | Median | 90th percentile | Mean |
|---|---|---|---|---|
| 1 | off | 20.57 ms | 23.42 ms | 21.01 ms |
| 1 | on | 20.81 ms | 23.67 ms | 21.25 ms |
| 2 | off | 21.20 ms | 24.79 ms | 21.74 ms |
| 2 | on | 20.91 ms | 24.02 ms | 21.39 ms |

- The difference between on and off is smaller than the difference between two runs of the same setting, so counting while asleep adds no measurable time to a login (`R-MET-3`).
- With metrics on, the node counted 2,300 `SESSION_SYNC` items and one `USER_UPSERT` in the state `SLEEPING`, one session per login, and sent nothing.

### T-214 Sizes per item type

Measured once in the end-to-end environment with a temporary test that is not kept: 20 of each action against one `BLUE` node, which recorded, reading the deltas of `switchyard_capture_batch_bytes` and `switchyard_capture_items_total` on that node.
The user had a password and two realm roles, and each session one client.

| Action | Batches per action | Items per action | Bytes per action |
|---|---|---|---|
| Login with the code flow | 2 | 2 `SESSION_SYNC` | 4,052 |
| Refresh | 1 | 1 `SESSION_SYNC` | 2,026 |
| Change to a user by the admin API | 1 | 1 `USER_UPSERT` | 1,909 |
| Logout with the refresh token | 1 | 1 `SESSION_LOGOUT` | 697 |
| Revocation of an access token | 1 | 1 `TOKEN_REVOKE` | 638 |

- Each batch held one item, so a size includes the batch's envelope; the operations guide rounds them to 2.0, 1.9, 0.7 and 0.6 KB, and they match its sizes per change.

## switchyard-spi

### Meters

- One class, `SwitchyardMetrics`, creates every meter once when the factory starts, for the fixed sets of their tags: the item types times the two capture states, the three failure outcomes and the two apply outcomes (`R-MET-19`).
  When investigation 1 shows that metrics are off, it is a no-op instance whose methods return at once; the capture hooks reach it through the `Dispatcher`, as they reach the capture state.
- The meters, as Prometheus shows them:

| Meter | Type | Tags |
|---|---|---|
| `switchyard_capture_items_total` | counter | `type`, `state` |
| `switchyard_capture_batch_bytes` | summary, `_sum` and `_count` | none |
| `switchyard_capture_send_seconds` | timer with the buckets 25, 50, 100, 200, 300 and 1,000 ms | none |
| `switchyard_capture_send_failures_total` | counter | `outcome`: `timeout`, `failed`, `rejected` |
| `switchyard_guard_lock_wait_seconds` | timer, `_sum` and `_count` | none |
| `switchyard_apply_batches_total` | counter | `outcome`: `applied`, `rejected` |
| `switchyard_apply_skipped_events_total` | counter, unchanged | `kind` |
| `switchyard_build_info` | gauge `1` | `version`, from `Switchyard.VERSION` |

- The timer's buckets come from `serviceLevelObjectives`, without `publishPercentileHistogram`, so it has six buckets and `+Inf` (`R-MET-5`).

### Capture

- While recording, the commit counts the items of the batch per type, records the body's length in the batch size and times the send; the size is the length of the JSON body the proxy receives, which the proxy counts against its limit.
- `Dispatcher.send` tells a timeout (`HttpTimeoutException`) from another failure; the dispatch span keeps `failed` for both, so `R-TRC-4` does not change.
  The `dispatchFailures` count and its `DEBUG` line stay, and each increment also counts in the failure counter (`R-SPI-12`).
- `Guard.run` measures from the first attempt to the lock taken or the deadline, over all retries (`R-MET-7`).
- `ApplyResource` counts each answer to a batch: `204` as `applied`, every other as `rejected`.

### Asleep counting

- While asleep and metrics are on, each capture entry point records the key it would record while recording, without reading a snapshot, a row or a user, and the commit counts the items per type after the merge, without the guard, the cipher or a send (`D-216`).
- While asleep and metrics are off, every entry point returns at once, as today (`D-75`, `R-CAP-3`).

## switchyard-proxy

### Meters

- One bean, `ProxyMetrics`, registers every meter at start: gauges and function counters that read the state the proxy keeps already, and counters only where the proxy keeps no count (`D-218`).
- The meters, as Prometheus shows them:

| Meter | Type | Tags | Source |
|---|---|---|---|
| `switchyard_queue_batches` | gauge | `target` | `TargetStats` |
| `switchyard_queue_bytes` | gauge | `target` | `openBytes`, added to `TargetStats` |
| `switchyard_queue_oldest_age_seconds` | gauge | `target` | `TargetStats`, `0` when empty |
| `switchyard_queue_limit_bytes` | gauge | `target` | `switchyard.queue.max-size` |
| `switchyard_queue_received_total` | counter | `target`, `outcome`: `accepted`, `rejected` | `Ingestion` |
| `switchyard_queue_dropped_items_total` | function counter | `target` | `TargetStats.droppedItems` |
| `switchyard_delivery_attempts_total` | counter | `target`, `outcome`: `delivered`, `retried`, `failed` | `Deliverer.finish`, `Deliverer.expire` |
| `switchyard_replication_lag_seconds` | timer with the buckets 25, 50, 100, 200, 500 and 1,000 ms | `target`, `draining`: `true`, `false` | `Deliverer.finish` |
| `switchyard_delivery_slot_seconds_total` | counter | `target` | `Deliverer.send` to `finish` |
| `switchyard_delivery_concurrency` | gauge | `target` | `switchyard.delivery.concurrency` |
| `switchyard_hold_requests_total` | counter | `target`, `outcome`: `released`, `timeout` | `RequestHold` |
| `switchyard_mode` | gauge per value | `state` | `StateBeans` |
| `switchyard_capture_desired` | gauge per value | `state` | `StateBeans` |
| `switchyard_cluster_ready` | gauge per value | `cluster`, `state`: `ready`, `not_ready` | `ReadinessMonitor` |
| `switchyard_cluster_capture` | gauge per value | `cluster`, `state`: `RECORDING`, `SLEEPING`, `UNKNOWN` | `CaptureMonitor`, `UNKNOWN` while unreachable |
| `switchyard_writes_refused_total` | counter | `rule`: the rule's name, or the key of an unknown write | `WriteGate` |
| `switchyard_writes_unknown_total` | counter | `key` | `WriteGate`, within `WriteStats`' bound |
| `switchyard_build_info` | gauge `1` | `version`, from `quarkus.application.version` | |

- A held request that overflows the limit is not held, so the hold counter does not count it.
- The unknown write's key in either counter is the key that `WriteStats` counts, so both stay within its 1,000 keys and `other`.
- Rule names come from the rules file and change only when it reloads; a reload that renames a rule leaves the old series until the proxy restarts.

### Replication lag

- The store marks a batch as fresh when it accepts it and finds no batch of the target waiting: no open batch that is neither claimed nor shares a key with a claimed one (`R-MET-11`, `D-217`).
  A batch in backoff after a failed attempt is waiting.
- `QueuedBatch` carries the time of acceptance and whether the batch is fresh and was stored while draining; `Deliverer.finish` records the lag of a fresh batch at its `204`, which also covers the apply that `Ingestion` waits for while draining.

### Configuration

- `application.properties` switches off the HTTP server, HTTP client and Vert.x binders, keeps the JVM and system binders, and leaves `/q/metrics` on the management interface, without the secret (`R-MET-9`, `R-MET-17`).
- The status page and the health endpoints do not change.

## Dashboards and alerts

- `examples/metrics/` holds `grafana/switchyard.json`, the one dashboard; `prometheus/switchyard-rules.yaml`, the rules file; `prometheus/prometheus.yaml`, the scrape configuration the sandbox uses and the operations guide quotes; and the provisioning files of Grafana for the sandbox (`D-219`).
  The ZIP carries them as `examples/metrics/` with the other examples.
- The dashboard has the variables `datasource` and `target`; its top row and the rows below follow `R-MET-21`, and the latency heatmap's description says to start Keycloak with `--http-metrics-histograms-enabled=true` when the panel is empty.
- The rules file has three groups by severity, with the label `severity` of `page`, `warning` or `info`, and the thresholds of `R-MET-22`.
  The alert on a batch lost to an unreadable line names a metric of [018](../018-queue-spill/spec.md); it waits there, and the rules file gains it with 018.

## switchyard-e2e

- The sandbox starts Prometheus and Grafana in parallel with the other containers, only when it runs as the sandbox, with the files of `examples/metrics/` mounted from the repository (`R-SBX-24`).
  `SandboxAddress` gives them fixed ports after the debug ports, the public port plus 9 and 10, `8089` for Prometheus and `8090` for Grafana by default, and the sandbox prints both URLs with the others when they are ready.
  Grafana's admin password comes from the sandbox's secrets, as Keycloak's does.
- Every Keycloak node of the environment, in the sandbox and the tests, adds `--http-metrics-histograms-enabled=true`, next to `--metrics-enabled=true`, which they have already, so both run one configuration and the tests run the asleep counting path (`R-SBX-24`).
  The path with metrics off has unit tests only, as `--metrics-enabled` is a build option and another image would cost a start of its own.
- `SandboxIT` checks that Prometheus and Grafana answer as ready, and that Grafana lists the dashboard (`R-SBX-25`).
- `MetricsIT`, on the shared environment, scrapes a node of each cluster and the proxy after a refused write and an unknown write, and checks:
  - that every metric the reference lists is in a scrape, and every `switchyard_` metric of a scrape is in the reference, with its type (`R-TST-6`);
  - that every metric name in the dashboard's queries and the rules file's expressions is in a scrape, Keycloak's latency histogram included, or in the test's list of names that appear only later, such as the metrics of 018 (`R-TST-5`);
  - that no tag of the proxy's metrics holds an ID, a path or the secret of the test (`R-MET-20`).
  As every meter with fixed tags exists from the start, a scrape lists them without traffic; only the counters tagged by rule or key need the two writes (`D-220`).
  It starts no container and restarts none.
- The tests of the extension and the proxy check the counts: the per-type counts while recording and while asleep with the merge, each send outcome, the applies, the lag's freshness with a backlog, held and claimed batches, the slot seconds, the received and dropped counts and the state gauges.

## Documentation

- The operations guide gains a section "Metrics": how to turn them on in Keycloak and the proxy, the port and path of each, the scrape configuration, the sum over a cluster's nodes with a query (`R-DOC-45`, `R-DOC-48`), the queue sizing from the capture counts with sizes per item type measured in the e2e environment (`R-DOC-49`), and each alert of the rules file with what to do, linking to the file.
- The reference gains a section "Metrics" with every metric, its type, unit, tags and meaning (`R-DOC-46`), and the Quarkus options the proxy sets.
- The architecture guide: the asleep counting path, the meters' holder, and the lag's freshness.
- The feedback page asks which variables, panels and thresholds operators change (`R-DOC-47`).
- The threat model: the flooded queue's residual names the alert on the queued bytes (`R-DOC-50`); `TM-17` names `/q/metrics` next to the status page, and the table of entry points lists it.
- The code map, the sandbox's guide and the release notes of 0.3.0 under Highlights.

## Decisions

- `D-215` The extension's meters live in one holder created once at start, which is a no-op when Keycloak has no registry.
  Why: `R-MET-19` asks for no measurable cost when metrics are off and no lookup by name when on; a holder with fields per tag value gives both, and the capture code reaches it as it reaches the capture state.
  Rejected: `Metrics.counter(name, tags)` at each event, as `StoredEventWriter` does today, which looks up the meter on every call; checking the registry on every event.
  Revisit: when Keycloak gives providers a registry of their own.
- `D-216` While asleep with metrics on, the capture context records only keys and counts at the commit; it enlists in the transaction as it does while recording.
  Why: the merge needs only the keys, and the commit is the one point that knows the transaction's items are final; reusing the recording maps keeps one merge for both states.
  Rejected: counting at each entry point, which counts an item that the merge would fold twice; reading snapshots while asleep, which costs every write for months between upgrades.
- `D-217` The store marks a batch fresh when it accepts it, and the batch carries the mark and the time of acceptance to the deliverer.
  Why: only the store knows at that moment which batches wait, under the lock it holds already; the deliverer then needs no query, and a persistent store (018) stores two fields more.
  Rejected: a lag from the source's commit, which the spec rejects; a lag for every batch, which the spec rejects; asking the store at delivery, when the waiting batches have changed.
  Revisit: when 018 stores batches on disk, whether the mark survives a restart.
- `D-218` The proxy's gauges read the state the proxy keeps for the status JSON, and new counters only cover what has no count yet.
  Why: one source for the status page and the metrics, so they cannot disagree, and the store's seam (`C-12`) gains no Micrometer type.
  Rejected: counters inside the store, which every store would need to implement.
- `D-219` The dashboard, the rules file and the sandbox's Prometheus and Grafana configuration live in `examples/metrics/`, which the ZIP carries.
  Why: the sandbox, the tests and the ZIP read the same files, and operators find them next to the other examples.
  Rejected: resources in a module's JAR, which the sandbox would have to extract; a top-level folder of its own, which needs another rule in the staging of the ZIP.
- `D-220` The checks of names, `R-TST-5` and `R-TST-6`, run in one end-to-end class on the shared environment, against a scrape.
  Why: only a running Keycloak shows what its registry exports under Switchyard's names; a scrape takes milliseconds on the environment that starts anyway.
  Rejected: unit tests of the names in each module, which would not show Keycloak's or Quarkus' naming; starting Prometheus in the tests, which the spec rules out.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-MET-1`, `R-MET-2`, `R-MET-18`, `R-TST-6` | `MetricsIT` (names, types, tags) |
| `R-MET-3`, `R-MET-4`, `R-MET-5`, `R-MET-6`, `R-SPI-12` | `SwitchyardMetricsTest`, `CaptureContextTest` (per type, merge, asleep), `DispatcherTest` (outcomes), `ApplyIT` (counts on a node's scrape) |
| `R-MET-7` | `GuardTest` or `RaceGuardIT`, whichever holds the lock already |
| `R-MET-8` | `ApplyIT` |
| `R-MET-9`, `R-MET-17`, `R-MET-20` | `ManagementMetricsTest` (proxy, Quarkus test: path on the management port, no secret, no HTTP metrics), `MetricsIT` |
| `R-MET-10`, `R-MET-11`, `R-MET-12` | `InMemoryEventStoreTest` (fresh mark), `DelivererTest`, `ProxyMetricsTest` |
| `R-MET-13`, `R-MET-14`, `R-MET-15`, `R-MET-16` | `ProxyMetricsTest`, `RequestHoldTest`, `WriteGateTest` |
| `R-MET-19` | `SwitchyardMetricsTest` (no-op without a registry), investigation 1 |
| `R-MET-21`, `R-MET-22`, `R-TST-5` | `MetricsIT`, review in the sandbox |
| `R-SBX-24`, `R-SBX-25` | `SandboxIT` |
| `A-74`, `A-75` | investigation 4 |
| `R-DOC-45` … `R-DOC-50` | review, markdownlint, lychee, CheckIds |

## Risks

- The asleep counting enlists in every transaction that writes, as recording does, while metrics are on; this is the cost that sizing needs, and operators who keep metrics on between upgrades pay it.
  A one-off measurement outside the build compares the time of a login asleep with and without metrics, and the plan notes the result; the build does not repeat it, as it would need another image.
- The fresh mark skips a batch that arrives before the deliverer claims the previous one, so under steady load the lag samples fewer batches than it delivers, mostly the ones that found the proxy idle.
  Finding a waiting batch scans the open batches until the first one that waits, usually the first; with many batches held behind the same user in delivery the scan grows with them, under the store's lock.
- Grafana's dashboard format changes between major versions; the pinned image keeps the sandbox stable, and the dashboard names its schema version.
