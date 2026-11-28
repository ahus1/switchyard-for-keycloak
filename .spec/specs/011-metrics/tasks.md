# 011 Metrics: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, since their results shape the extension's holder and the asleep path, then the extension, the proxy, the dashboards and the sandbox, the end-to-end checks and the documentation.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
The investigations, the extension's tasks and the end-to-end tests run in the main loop, since they depend on Keycloak's internals; the proxy's tasks with fast tests, T-207 … T-210, go to Sonnet sub-agents, in parallel where they do not depend on each other, and the coordinator reviews and commits each.

## Handover

All tasks are done, and the feature is accepted.

## Phase A: investigations

- [x] **T-201 Keycloak's registry in the extension.**
  Whether `Metrics.globalRegistry` holds Keycloak's Prometheus registry when a provider factory's `postInit` runs, on 26.6.4, 26.7.5 and 26.8.2, and holds none with `--metrics-enabled=false` (investigation 1).
  Done when: the plan's investigation notes say when the holder can decide whether metrics are on, checked in the source and on a running node of each version.

- [x] **T-202 The capture hooks while asleep.**
  For each entry point of `CaptureContext`, the wire type it records and whether it reads before the commit (investigation 2).
  Done when: the plan's investigation notes list each entry point with its type, and the types known only after a read with the type the count uses instead.

- [x] **T-203 Quarkus' Micrometer and Keycloak's request histogram.**
  `/q/metrics` on the proxy's management interface with its TLS, the `quarkus.micrometer.binder.*` options that switch off the HTTP server, HTTP client and Vert.x metrics (investigation 3), and `http_server_requests_seconds_bucket` with its `uri` tag for the login and token endpoints on each Keycloak version (`A-74`, investigation 4).
  Done when: the plan's investigation notes name the options and the `uri` values per version; a difference from `A-74` is a proposed spec change.

## Phase B: extension

- [x] **T-204 The meters' holder.**
  `SwitchyardMetrics`, created once at start and a no-op without a registry, with `switchyard_build_info`, `switchyard_apply_batches_total` in `ApplyResource`, and `switchyard_apply_skipped_events_total` moved into it (`R-MET-1`, `R-MET-2`, `R-MET-8`, `R-MET-18`, `R-MET-19`, `D-215`).
  Prerequisites: T-201.
  Done when: `SwitchyardMetricsTest` covers the no-op without a registry and every meter with its fixed tags present from the start, and `ApplyIT` reads the apply counts on a node's scrape.

- [x] **T-205 The capture metrics while recording.**
  The items per type and state, the batch size, the send time with its six buckets, the failure counter with `timeout` told from `failed`, and the guard's lock wait (`R-MET-3`, `R-MET-4`, `R-MET-5`, `R-MET-6`, `R-MET-7`, `R-SPI-12`).
  Prerequisites: T-204.
  Done when: `CaptureContextTest` and `DispatcherTest` cover the counts per type and each send outcome, the dispatch span keeps `failed` for a timeout, the guard's wait is covered in the test that holds the lock already, and `ApplyIT` reads the capture counts on a node's scrape.

- [x] **T-206 Counting while asleep.**
  With metrics on, the entry points record only keys while asleep, and the commit counts the items per type after the merge, without the guard, the cipher or a send; with metrics off, they return at once as today (`R-MET-3`, `D-216`).
  Prerequisites: T-202, T-205.
  Done when: `CaptureContextTest` covers the counts asleep with the merge, and no read, guard or send; the one-off measurement of a login asleep with and without metrics is in the plan's investigation notes.

## Phase C: proxy

- [x] **T-207 Micrometer on the management interface.**
  `quarkus-micrometer-registry-prometheus`, the binders of T-203, `ProxyMetrics` with `switchyard_build_info` and the gauges of the mode, the desired capture state, and each cluster's readiness and capture state (`R-MET-9`, `R-MET-14`, `R-MET-17`, `R-MET-18`, `R-MET-20`, `D-218`).
  Prerequisites: T-203.
  Done when: `ManagementMetricsTest` shows `/q/metrics` on the management port without the secret and without HTTP server metrics, and `ProxyMetricsTest` covers each gauge's values.

- [x] **T-208 Queue and delivery metrics.**
  The queue's batches, bytes, oldest age and limit, the received and dropped counts, the delivery attempts with a batch given up as `failed`, the slot seconds and the concurrency (`R-MET-10`, `R-MET-12`).
  Prerequisites: T-207.
  Done when: `ProxyMetricsTest` and `DelivererTest` cover each count, an attempt of each outcome, an expired batch, and the slot seconds of overlapping deliveries.

- [x] **T-209 The replication lag.**
  The fresh mark in the store, the time of acceptance and the draining flag on `QueuedBatch`, and the lag recorded at a `204`, also for the apply that `Ingestion` waits for (`R-MET-11`, `D-217`).
  Prerequisites: T-208.
  Done when: `InMemoryEventStoreTest` covers a batch fresh on an empty queue, not fresh behind a waiting or backed-off batch, and fresh behind batches in delivery or held only behind one in delivery; `DelivererTest` covers the lag with both values of `draining` and the six buckets.

- [x] **T-210 Holds and writes.**
  The held requests per outcome, the refused writes per rule or key, and the unknown writes per key within `WriteStats`' bound (`R-MET-13`, `R-MET-15`, `R-MET-16`).
  Prerequisites: T-207.
  Done when: `RequestHoldTest` and `WriteGateTest` cover each outcome, an overflow not counted, a rule's refusal, an unknown write's key and the bound's `other`.

## Phase D: dashboards and sandbox

- [x] **T-211 The dashboard and the rules file.**
  `examples/metrics/` with the dashboard, the rules file, the Prometheus configuration and Grafana's provisioning (`R-MET-21`, `R-MET-22`, `D-219`).
  Prerequisites: T-206, T-209, T-210.
  Done when: the ZIP carries `examples/metrics/`, Prometheus' `promtool check rules` passes on the rules file, and the dashboard loads in Grafana.

- [x] **T-212 Prometheus and Grafana in the sandbox.**
  Both containers in the sandbox only, with the files of T-211 mounted, on the fixed ports `8089` and `8090` of `SandboxAddress` with their URLs printed, and `--http-metrics-histograms-enabled=true` on every node of the environment (`R-SBX-24`, `R-SBX-25`).
  Prerequisites: T-211.
  Done when: `SandboxIT` shows both ready on their fixed ports and the dashboard listed, the sandbox's guide lists both URLs, and the dashboard shows each panel with data in the sandbox during a switch.

## Phase E: end to end

- [x] **T-213 The names against a scrape.**
  The reference's section "Metrics" (`R-DOC-46`), and `MetricsIT`, which scrapes a node of each cluster and the proxy after a refused write and an unknown write (`R-TST-5`, `R-TST-6`, `R-MET-20`, `D-220`).
  Prerequisites: T-212.
  Done when: `MetricsIT` passes without starting or restarting a container, and the full verify stays within the runtime budget.

## Phase F: documentation and closing

- [x] **T-214 Guides and closing.**
  The operations guide's section "Metrics" with the sizes per item type measured in the environment, the architecture guide, the feedback page, the threat model's flooded queue and `TM-17`, the code map, the sandbox's guide and the release notes of 0.3.0 (`R-DOC-45`, `R-DOC-47`, `R-DOC-48`, `R-DOC-49`, `R-DOC-50`); the review of the living documents against the feature's commits.
  Prerequisites: T-213.
  Done when: markdownlint, lychee and `CheckIds.java` pass, the extended tests are green, and the spec, plan and tasks are accepted with all tasks done.
