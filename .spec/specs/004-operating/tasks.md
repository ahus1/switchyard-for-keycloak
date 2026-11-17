# 004 Operating between upgrades: tasks

Status: implemented; awaiting milestone review.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
Where a task says so, `./mvnw -B verify -Pextended` must be green as well (`C-15`, `D-50`).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
SPI tasks run in the main loop; the proxy tasks T-56, T-57, T-59 and T-62 go to Sonnet sub-agents, one after the other, because they touch the same management routes.

## Phase A: source version

- [x] **T-55 Source version.**
  `sourceVersion` in `SwitchyardBatch`, `SCHEMA_VERSION` `2` and no convenience constructor; the SPI sets it in capture and resync batches; the apply rejects a batch without it and passes it in its apply context; ingestion rejects it as malformed; the proxy's echo batches keep the original's version (`R-WIRE-1`, `R-SPI-45`, `R-APL-18`, `D-70`).
  Done when: `WireContractTest` covers the round trip and a batch without the field; `CaptureContextTest` and `ResyncTest` show the version; `IngestionTest` rejects a batch without it; `InMemoryEventStoreTest` shows the echo's version; `ApplyIT` shows a batch without it rejected with nothing changed.

## Phase B: proxy state

- [x] **T-56 State file.**
  `StateStore` replacing `ModeStore`, `FileStateStore` and `InMemoryStateStore`, the options `switchyard.state.directory` and `switchyard.state.enabled` with the `dev` and `test` defaults, the startup checks, the blocking and serialized cutover route, and the `503` on a failed write (`R-PRX-28` … `R-PRX-35`, `R-CFG-7`, `D-77`).
  The capture state is part of the store and stays unknown until T-59.
  The e2e proxy image sets `WORKDIR /deployments` and creates `/deployments/data` for its user.
  Done when: `FileStateStoreTest` covers the atomic write, a missing file, an unreadable file, an unknown format version and an unwritable directory; `StateFileTest` restarts a Quarkus test application with the file enabled and keeps its mode; `ConfigTest` covers the defaults.

- [x] **T-57 Queue purge.**
  `SwitchyardEventStore.purge(target)` and `POST /q/switchyard/queue/purge` with its `WARN` line and rejections (`R-PRX-36` … `R-PRX-38`).
  Done when: `InMemoryEventStoreTest` shows a purge that leaves batches in delivery alone; `PurgeTest` covers the response, the `401`, and the `409` while draining and for the routed-to cluster.

## Phase C: capture state

- [x] **T-58 Capture state in the SPI.**
  The capture records of `R-WIRE-12` in `switchyard-common`; the capture endpoint (`D-73`); the record in `SERVER_CONFIG`; the cluster notification (`D-74`); the reads in `postInit` with `dependsOn`, on notification and every refresh interval; the gate in the dispatcher and every capture entry point (`D-75`); `409` for a resync while sleeping; the options `default-capture-state` and `capture-refresh-interval` (`R-CAP-1` … `R-CAP-6`, `R-CFG-7`).
  Until T-59, the e2e environments set the SPI's default capture state to `RECORDING`, so the existing tests keep their batches.
  Done when: `WireContractTest` covers the round trip of the new records; `CaptureStateTest` covers the record format, the default, the gate and the options; `MultiNodeIT` shows a `POST` to one `BLUE` node read by the other through the notification, well within the refresh interval; `./mvnw -B verify -Pextended` is green, because the gate touches every capture path.

- [x] **T-59 Capture state in the proxy.**
  `CaptureMonitor` on the readiness tick with retries (`D-78`), `POST /q/switchyard/capture`, the adoption of the reported state without a state file, the gates of `R-CAP-10` and `R-CAP-11`, and the status (`R-CAP-7` … `R-CAP-11`, `R-PRX-29`, `R-STA-1`).
  The e2e environments and the sandbox wake Switchyard through the proxy and keep the report from before (`D-80`), and the temporary default of T-58 goes away.
  Done when: `CaptureMonitorTest` covers the push, a cluster that answers late, a cluster that reports a different state, and the adoption; `CutoverTest` covers the `409` while a cluster does not record and the capture change while draining; `StatusTest` shows the reports.

- [x] **T-60 Operating scenario.**
  `OperatingIT` with the restart of the proxy on the same host ports (`D-81`).
  Done when: `OperatingIT` passes steps 1 to 7 and leaves the shared environment in mode `BLUE` with both clusters recording.

## Phase D: tracing

- [x] **T-61 Tracing in the SPI.**
  The dispatch and apply spans, the injected `traceparent`, the guard's events and the attributes (`R-TRC-1`, `R-TRC-3`, `R-TRC-4`, `R-TRC-6`, `D-76`).
  Done when: `DispatcherTest` shows a `traceparent` for a valid span context and none for an invalid one, and the attributes without user, session or key IDs.

- [x] **T-62 Tracing in the proxy.**
  `quarkus-opentelemetry` off by default, the ingest and deliver spans, the context kept with the queued batch, and the hold's attributes (`R-TRC-2`, `R-TRC-4` … `R-TRC-6`, `D-79`).
  Done when: `IngestionTest` and `DeliveryTest` show the spans' parents and the forwarded `traceparent` with an in-memory span exporter, and none while disabled; `HoldTest` shows the hold's attributes.

- [x] **T-63 Trace end to end.**
  Jaeger in the shared environment and the sandbox, the Keycloak images built with tracing, the proxy with tracing enabled, and `TracingIT` (`D-82`).
  Done when: `TracingIT` finds one trace of a login with the five spans and their attributes; the sandbox traces by default and prints the Jaeger UI's URL; the full verify's duration is reported against the previous one.

## Phase E: documentation and closing

- [x] **T-66 Purge only a cluster that is down.**
  The purge refuses a target that the `ReadinessMonitor` reports ready (`R-PRX-38`, `D-83`); the operations guide's purge steps stop the cluster first.
  Done when: `PurgeTest` covers the `409` for a ready target and the purge of a target that is not ready; `OperatingIT` step 6 shows both `409` answers.

- [x] **T-67 Status page.**
  `GET /` on the management port with the page, its escaping and its headers, the page's line in `docs/operations.md`, and `TM-17` in the threat model (`R-STA-2`, `R-STA-3`, `D-84`); goes to a Sonnet sub-agent.
  Done when: `StatusPageTest` covers the page without a secret, its fields, a value that needs escaping, the headers, and the absence of versions, errors and controls.

- [x] **T-68 Sandbox scripts.**
  `dev/sleep.sh`, `dev/wake.sh` and `dev/purge.sh <cluster>` in the form of `dev/cutover.sh`, and their lines in `docs/sandbox.md` (`R-SBX-10`).
  Done when: `SandboxIT` runs `dev/wake.sh` and `dev/purge.sh GREEN` against the sandbox.

- [x] **T-64 Documentation.**
  `docs/operations.md` (`R-DOC-3`) and `docs/architecture.md` as the plan describes, `L-23` in the known limitations, `TM-7`, `TM-13` and the new `TM-16` in the threat model, and a check of `docs/prfaq.md`.
  Done when: the user has reviewed it.

- [x] **T-69 Block all the extension's paths.**
  The public router blocks `/admin/realms/{realm}/switchyard` as well, and matches both prefixes on the resolved path (`R-PRX-39`, `R-PRX-40`, `D-85`); `ResyncIT` sends its resyncs to `BLUE`'s URL; the operations guide and `TM-3` as the plan describes (`R-DOC-4`); goes to a Sonnet sub-agent.
  Done when: `RoutingTest` covers the variants without reaching the upstream; `PublicBlockIT` shows each variant reaching the extension on `BLUE` directly and `404` through the proxy; `ResyncIT` passes.

- [ ] **T-65 Close the milestone.**
  As T-53: check the requirement → test mapping, remove redundant tests, run `./mvnw -B verify -Pextended`, report the duration of both builds, set the statuses to implemented, and update `docs/prfaq.md` and `AGENTS.md` where needed.
  Done when: the user has reviewed the milestone.
