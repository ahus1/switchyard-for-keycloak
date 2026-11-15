# 001 Walking skeleton: tasks

Status: implemented; awaiting milestone review (T-19).

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
The coordinator then ticks the box and commits.

Every task:

- adds SPDX headers to new source files (`D-2`);
- adds only the tests the plan maps to the requirements it covers, and no tests for later tasks;
- removes tests that no longer serve a purpose, as named in the task, so `./mvnw -B verify` stays fast;
- stops and reports if the spec, the plan or a verified fact turns out to be wrong, instead of working around it.

## Phase A: build and risk

- [x] **T-1 Build skeleton.**
  Parent `pom.xml` with the versions of the plan, `--release 21`, the Quarkus BOM for test dependencies, and the modules `switchyard-common`, `switchyard-spi`, `switchyard-proxy` and `switchyard-e2e` (`D-2`, `D-3`).
  Enforcer rule in `switchyard-common` (`D-4`, `R-WIRE-5`); SPI shading of `switchyard-common` without relocation (`C-1`); Quarkus build of `switchyard-proxy` to `target/quarkus-app`; Failsafe for `*IT` in `switchyard-e2e`.
  Done when: `./mvnw -B verify` builds all modules with no tests, and adding a forbidden dependency to `switchyard-common` fails the build (checked once by hand, not committed).

- [x] **T-2 Container environment without the proxy.**
  `SwitchyardEnvironment` in `switchyard-e2e` `src/main`: private network, PostgreSQL for `BLUE`, `BLUE` Keycloak 26.6.4 with the SPI JAR and the options of the plan, `cloneBlueDatabase()` with `pg_dump -Fc` and `pg_restore`, `startGreen()` with Keycloak 26.8.2 on the clone, generated secrets and admin passwords, and `realm-test.json` (`R-SBX-1` groundwork).
  `--hostname` points to a placeholder URL until T-16 adds the proxy.
  Done when: an `EnvironmentIT` starts `BLUE`, clones its database, starts `GREEN`, and both report `/health/ready` and the test realm through the admin API.
  `EnvironmentIT` is an exploration test; T-16 removes it.

- [x] **T-3 Spike: session start time (D-7).**
  In `switchyard-spi`, a `SessionWriter` that creates a user session through `UserSessionPersisterProvider.createUserSession(model, false)` from a detached model with a given ID, start time, last refresh time and notes, loads it with `session.sessions().getUserSession(realm, id)`, and adds client sessions with `startedAt` and `userSessionStartedAt` notes.
  A temporary test-only realm resource drives it; it is removed in T-6, which reuses `SessionWriter`.
  Done when: a `SessionStartSpikeIT` logs in on `BLUE` directly (no proxy), copies that session to `GREEN` through `SessionWriter` several seconds later, reads it back on `GREEN` with its original start times, and refreshes the `BLUE`-issued refresh token on `GREEN` successfully, with `GREEN` on 26.8.2 and, in a second run, `BLUE` and `GREEN` swapped so 26.6.4 is the target.
  If it fails, stop and report; the deprecated `importUserSessions` is not a fallback.
  On success, change `D-7` in the plan and in `decisions.md` from "spike" to "verified".

## Phase B: wire contract and SPI

- [x] **T-4 Wire contract.**
  Records and Jackson annotations of the plan in `switchyard-common`, including `IngestResponse` and `DeliveryOutcome` (`R-WIRE-1` … `R-WIRE-4`).
  Done when: `WireContractTest` covers a round trip of each item type, unknown fields ignored, and an unknown `type` failing with `InvalidTypeIdException`.

- [x] **T-5 SPI configuration and user locks.**
  `SwitchyardConfig` from the SPI options (`R-CFG-3`), the startup `WARN` for a missing value (`R-SPI-16`), and `UserLocks` (`D-6`, `R-SPI-13`, `R-SPI-15`).
  Done when: `UserLocksTest` covers ordered acquisition without deadlock for overlapping user sets, release from another thread, and proceeding after a timeout with a counted `WARN`.

- [x] **T-6 Apply endpoint.**
  `SwitchyardRealmResourceProviderFactory` with the bearer check, `MIRROR_INBOUND_APPLY`, `USER_UPSERT`, `SESSION_SYNC` (new and existing, using `SessionWriter`), `SESSION_LOGOUT`, not-applicable rejections with rollback, and no events on the target (`R-APL-1` … `R-APL-10`, `R-CFG-4`, `R-CFG-6`, `R-SPI-4`).
  Remove the spike resource of T-3 and `SessionStartSpikeIT`; `ApplyIT` keeps only its start time check, on the 26.6.4 → 26.8.2 direction, because `EndToEndIT` covers the way back.
  Done when: `ApplyIT` covers each requirement as mapped in the plan, including a session that started several seconds earlier, a double application, a rejection that leaves nothing behind, a wrong secret, and an applied session that produces no batch at a stub ingestion endpoint.

- [x] **T-7 Capture and dispatch.**
  `SwitchyardEventListenerProviderFactory`, `CaptureContext` with `enlistPrepare` and `enlistAfterCompletion`, de-duplication, synchronous `POST` with timeout, failure logging and counters (`R-SPI-1` … `R-SPI-3`, `R-SPI-5` … `R-SPI-15`).
  Done when: `CaptureIT`, with a stub ingestion endpoint in the test JVM, covers the batch contents for login, code-to-token, refresh and logout, no batch on a rolled-back login, a stalling and a rejecting stub that do not delay the login beyond the timeout or fail it, no secrets in the log, and concurrent refreshes of one user arriving in snapshot order.
  `CaptureIT` sets a password on `BLUE` through the admin API and checks that the captured hash logs the user in on `GREEN`; then remove the password part of `ApplyIT` and the `BLUE` database query it needs.

## Phase C: proxy

- [x] **T-8 Proxy skeleton and configuration.**
  Quarkus application, `@ConfigMapping` of the plan with startup failure on a missing secret, management interface on port 9000, constant-time bearer check (`R-CFG-1`, `R-CFG-2`, `R-CFG-4`, `R-PRX-9`).
  Done when: `ConfigTest` and `SecretTest` pass, and the main router has no switchyard route.

- [x] **T-9 State seams.**
  `SwitchyardEventStore`, `Sequencer` and `ModeStore` with in-memory implementations and per-user scheduling (`D-8`, `R-CFG-5`, `R-ING-2`).
  Done when: `InMemoryEventStoreTest` covers strictly increasing `seqId`s, per-user order with a skipped and a backed-off entry, concurrency across disjoint users, independence of the two targets, and compare-and-set of the mode.

- [x] **T-10 Ingestion.**
  `POST /q/switchyard/events` storing for the peer and answering with `seqId` and outcome (`R-ING-1` … `R-ING-5`).
  Done when: `IngestionTest` covers acceptance in every mode, `401`, `400` for malformed envelopes and unknown clusters, and nothing stored on rejection.

- [x] **T-11 Readiness and delivery.**
  `ReadinessMonitor`, `DeliveryWorker`, backoff and synchronous delivery with the forward timeout (`R-DLV-1` … `R-DLV-8`, `R-PRX-16`).
  Done when: `DeliveryTest`, with Vert.x stub upstreams, covers holding while not ready, catch-up when ready, per-user order with concurrency across users, rejection marked failed, retry with backoff that blocks only that user, one blocked target not blocking the other, and `queued` after the forward timeout.

- [x] **T-12 Status.**
  `GET /q/switchyard/status` (`R-STA-1` … `R-STA-3`).
  Done when: `StatusTest` covers the counts, the failed list without item contents, and `401`.

- [x] **T-13 Reverse proxy.**
  Starts with a minimal proof that `vertx-http-proxy` 4.5.35 supports the needed `originRequestProvider` and header interception; if it does not, stop and report.
  Then the public route: mode-based upstream, `Forwarded` replacement, the `404` for `/realms/*/switchyard/*`, streaming bodies, and the mode read once per request (`R-PRX-1`, `R-PRX-2`, `R-PRX-8`, `R-PRX-14`, `R-PRX-16`).
  Done when: `RoutingTest` covers these against stub upstreams, including a large streamed body.

- [x] **T-14 Markers.**
  Cookie and code markers (`D-9`), token body buffering up to the limit, and draining routing (`R-PRX-3` … `R-PRX-7`).
  Done when: `MarkerTest` covers adding and stripping both markers, unknown markers passing unchanged, cookie attributes unchanged, hybrid, JARM and `form_post` responses unchanged, a body over the limit streamed unchanged, and draining routes by marker in both directions.

- [x] **T-15 Cutover.**
  `POST /q/switchyard/cutover?mode=…` with the transition table, readiness and backlog checks, and compare-and-set (`R-PRX-10` … `R-PRX-13`, `R-PRX-15`).
  Done when: `CutoverTest` covers every allowed and a disallowed transition, a not-ready and a backlogged target, a batch in synchronous delivery not counting as backlog, `401`, and the initial mode.

## Phase D: end to end and sandbox

- [x] **T-16 Proxy in the environment and the end-to-end test.**
  Proxy container from `ImageFromDockerfile` started first, with `--hostname` of both clusters set to its public URL (`D-10`), and the simulated browser of the plan.
  Remove `EnvironmentIT`, which `EndToEndIT` now covers.
  Done when: `EndToEndIT` runs steps 1–13 of the spec's scenario (`R-E2E-1`), and `CaptureIT` and `ApplyIT` still pass.

- [x] **T-16a Shared test environment.**
  One environment per test JVM with prebuilt Keycloak images and a parallel database start (`D-12`); `CaptureIT`, `ApplyIT` and `EndToEndIT` move onto it, and `IngestionStub` is replaced by observing batches through the proxy.
  Done when: all container tests pass on the shared environment, the full verify reports its duration, and starting the environment counts once per run, plus one fresh `GREEN` for the end-to-end scenario.

- [x] **T-17 Draining test.**
  Done when: `DrainingIT` covers the draining split of `R-E2E-2`.

- [x] **T-18 Developer sandbox.**
  `SandboxMain`, `dev/sandbox.sh`, `dev/status.sh`, `dev/cutover.sh`, `dev/.generated/sandbox.env`, port 8080 by default, and `docs/sandbox.md` (`R-SBX-1` … `R-SBX-9`).
  Done when: `SandboxIT` starts the sandbox non-interactively, checks the generated file and the status endpoint, and stops it with no containers left; and a manual walkthrough of `docs/sandbox.md` with a browser works.

- [x] **T-18a Rename the clusters to `BLUE` and `GREEN` (`D-15`).**
  Rename `OLD`/`NEW` everywhere: the enum and modes, configuration keys, cookie and code markers (`D-9`), the wire field `cluster`, status, scripts, the constitution, spec, plan, docs and tests; add each cluster's Keycloak version to the status.
  `BLUE` takes the role of `OLD` in the scenarios.
  Done when: no `OLD`/`NEW` cluster names remain outside `attic/` and the decision log's history, and `./mvnw -B verify` is green.

- [ ] **T-19 Close the milestone.**
  Check that every requirement in the plan's mapping has its test, remove tests that only repeat what another test covers, and report the duration of `./mvnw -B verify`; set the spec, plan and tasks status to implemented, and update `docs/prfaq.md` and `AGENTS.md` where the result differs from what they describe.
  Done when: the user has reviewed the milestone.
