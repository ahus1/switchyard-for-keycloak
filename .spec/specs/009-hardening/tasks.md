# 009 Hardening: tasks

Status: accepted; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order, which follows the investigations of the plan and then the delivery order of the spec.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
Where a task says so, `./mvnw -B verify -Pextended` must be green as well (`C-15`).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
Each task updates in the same change the docs it affects: the reference page for options and codes, the operations guide for what operators set and observe, the architecture guide for the mechanisms, and the threat model for each new endpoint, trust path or mitigation (`R-DOC-38`).
Investigations, SPI tasks and the cutover's state machine run in the main loop, as they depend on Keycloak internals or touch most end-to-end tests; the other proxy tasks go to Sonnet sub-agents, in parallel where they do not depend on each other, and the coordinator reviews and commits.

## Phase A: investigations

- [x] **T-123 Response after the dispatch.**
  Investigation 1 of the plan: the order of commit, after-completion callbacks and the response in Keycloak's Quarkus request handling for 26.6.4, 26.7 and 26.8.2, for the admin REST API, the token endpoint, a redirect and a form post, and any endpoint that answers asynchronously (`A-63`, `D-176`).
  Done when: the plan holds a short note with the source references; a throwaway test that holds the dispatch on a fake proxy shows the client's answer waiting for it on each version, or the task proposes the fallback of `D-176` for review.

- [x] **T-124 Quarkus and Vert.x facts of the proxy.**
  Investigations 2 to 4: the shutdown delay and timeout with SmallRye Health and the Vert.x routes on both ports, the HTTP client's maximum lifetime of pooled connections, and the rejection of unknown properties and environment variables for `@ConfigMapping(prefix = "switchyard")` in Quarkus 3.40.
  Done when: the plan holds a short note for each, with the mechanism that T-133, T-136 and T-137 use.

- [x] **T-125 Keycloak's option names and single-use keys.**
  Investigations 5 and 6: `Config.Scope.getPropertyNames()` for a provider's options from the command line, the environment and `keycloak.conf` on each version (`R-CFG-10`), and the validators' prefixes of 26.7 and 26.8 with a way to tell a bare token ID of 26.6 from the other single-use keys (`R-APL-29`, `L-29`).
  Done when: the plan holds a short note for each; where the result rules out `R-CFG-10` or `R-APL-29`, the task proposes the spec change for review.

- [x] **T-126 SAML logout.**
  Investigation 7: the front-channel and back-channel logout chains and the state Keycloak keeps for them, the order of the artifact binding's answer and the extension's dispatch (T-123), and the least test code for a SAML login and logout, IdP-initiated SSO first (`R-SML-1`, `R-SML-2`).
  Done when: the plan holds a short note with the test approach for T-154 and, if a chain cannot complete across a switch, the limitation proposed for the operations guide.

## Phase B: small, local changes

- [x] **T-127 Awaiting replication in the end-to-end tests.**
  `SharedEnvironment.awaitDelivered()`, which waits until both queues are empty, used wherever a test reads the other cluster outside draining (`R-TST-1`).
  Done when: every end-to-end test that reads a replicated change outside draining awaits it first; the full verify is green, before the answer changes in T-152.

- [x] **T-128 Secret length and plain HTTP.**
  The minimum of 32 UTF-8 bytes for the shared secret in the extension and in the proxy, each with its own constant, and the startup `WARN` for an `http` URL on either side (`R-CFG-11`, `R-LOG-3`).
  Done when: `SecretTest` and `SwitchyardConfigTest` cover a short secret and an `http` URL; the examples' and tests' secrets meet the minimum.

- [x] **T-129 Audit and authentication logs.**
  The caller, the old and the new state for each cutover, sleep, wake, capture change, purge and later clearing of the timeline, and the rate-limited `WARN` line for a failed authentication in the proxy and in the extension (`R-LOG-1`, `R-LOG-2`, `D-178`).
  Done when: `ManagementLogTest` covers each action, a refusal and the rate limit; `ApplyIT` shows the extension's line for a wrong secret.

- [x] **T-130 State file writes and lifecycle warnings.**
  The temporary file and the probe named per instance, and the warnings at shutdown with pending batches, at start with a recording state file, and for nodes reporting another capture state until the proxy has pushed its own (`R-PRX-51`, `R-PRX-52`).
  Done when: `FileStateStoreTest` covers two instances on one directory; `ShutdownReportTest` and `CaptureMonitorTest` cover the warnings.

- [x] **T-131 Delivery pool and failures.**
  The deliverer's pool sized to the delivery concurrency, the rate-limited `WARN` line for a failed delivery, and the resync body of a rejected batch in its `WARN` line and in the status JSON (`R-DLV-14` … `R-DLV-16`).
  Done when: `DeliveryTest` covers as many deliveries in flight as the concurrency, the rate limit and the resync body.

- [x] **T-132 Reasons and next steps in refusals.**
  Every `409` and `503` of the proxy names the reason and the next step in a JSON body (`R-STA-14`).
  Done when: `CutoverTest`, `StatusTest` and `PublicBlockIT` read the reason and the next step of each refusal they cause.

- [x] **T-133 Markers while asleep and the connections' lifetime.**
  No markers while both clusters sleep, and the maximum lifetime of pooled connections for public traffic and deliveries, with its option (`R-PRX-47`, `R-PRX-48`), by the mechanism of T-124.
  Done when: `MarkerTest` covers markers while asleep; `RoutingTest` and `DeliveryTest` cover a connection replaced after its lifetime.

## Phase C: options and the capture record

- [x] **T-134 Extension options.**
  `proxy-url` instead of `ingestion-url`, no `default-capture-state`, and the startup `WARN` for unknown options with the closest one and the replacement of a removed one, as far as T-125 allows (`R-CFG-3`, `R-CFG-7`, `R-CFG-10`); the examples, the sandbox and the end-to-end environment use the new options.
  Done when: `SwitchyardConfigTest` covers the options and the warnings; the reference page's test passes; the Compose and Kubernetes CI jobs pass.

- [x] **T-135 Capture record removed on sleep.**
  The record removed on `SLEEPING`, a stored `SLEEPING` record counted as asleep until the next wake, and a capture report without record or age while asleep (`R-CAP-1`, `R-CAP-4`, `R-CAP-5`).
  Done when: `OperatingIT` covers a new installation asleep, the record removed on sleep and an old `SLEEPING` record.

- [x] **T-136 Unknown proxy options.**
  The proxy refuses to start with an unknown `switchyard.*` property or `SWITCHYARD_*` variable, naming the closest option and the replacement of a removed one, by the mechanism of T-124; the drain time, maximum retry time, maximum lifetime and `require-secret` options are defined here or in their tasks (`R-CFG-7`, `R-CFG-9`).
  Done when: `ConfigTest` covers a misspelled property, a misspelled variable and a removed option.

## Phase D: proxy lifecycle

- [x] **T-137 Health endpoints and graceful shutdown.**
  Liveness, readiness and startup endpoints on the management interface without the secret, readiness up once the state file is read, and the shutdown delay and timeout of `D-177`, with a delay of 0 in the tests and the end-to-end environment (`R-PRX-49`, `R-PRX-50`).
  Done when: `LifecycleTest` covers the endpoints without the secret, readiness down during the delay and a request in flight that finishes.

- [x] **T-138 Rolling update in the Kubernetes example.**
  The proxy as a `Deployment` with a rolling update, a `ReadWriteMany` claim for the state directory and probes on the health endpoints (`R-K8S-3`).
  Done when: the Kubernetes CI job, extended by a rollout restart of the proxy during the smoke test, passes on minikube.

## Phase E: status, codes and timeline

- [x] **T-139 Codes and the status schema.**
  The enum of codes for states, advice and refusal reasons, the status JSON's schema version, and the codes on the reference page with their unit test (`R-STA-15`, `D-175`).
  Done when: `StatusTest` reads codes and the schema version; the reference page's test fails for an undocumented code.

- [x] **T-140 Timeline.**
  State file format version 2 with the timeline, the time of the last capture change and the drain's deadline; the limit of 100 entries with the dropped count; the clearing endpoint (`R-STA-16`, `R-STA-17`, `R-CAP-18`).
  Done when: `StateFileTest` covers the timeline across restarts, its limit, its clearing and reading format version 1; `OperatingIT` reads the timeline of a sleep and a wake.

- [x] **T-141 Status page counters and the secret option.**
  The page's counters per cluster without IDs, reasons or versions, and `require-secret` with the minimal page (`R-STA-12`, `R-STA-13`).
  Done when: `StatusPageTest` covers the counters, the absence of IDs and both page variants.

- [x] **T-142 Advice.**
  The advice from the proxy's state, with what blocks each step and the command to copy, in the status JSON and on the page (`R-STA-11`, `R-CAP-18`, `D-174`).
  Done when: `AdviceTest` covers the advice per state; `StatusPageTest` shows it on the page.

## Phase F: per-node reports and the preflight check

- [x] **T-143 Node report contract and the proxy's endpoint.**
  `NodeReport` in `switchyard-common`, `POST /q/switchyard/nodes` with the secret, and `NodeReports` with silence after two refresh intervals (`R-CAP-15`, `D-171`).
  Done when: `WireContractTest` covers the round trip and unknown fields; `NodeReportsTest` covers storing, replacing, silence and `401`.

- [x] **T-144 Node reports from the extension.**
  `NodeReporter` with the node name, the view from the transport, the cache clusters from `JGROUPS_PING` and the per-node facts, sent at start, after a capture change and at each refresh interval (`R-CAP-12` … `R-CAP-14`, `A-65`, `A-66`).
  Done when: `MultiNodeIT` shows a report from each node with the same members; `StatelessIT` shows the cache clusters that share the database; the extension works on 26.6.4 without `last_update` and without a transport.

- [x] **T-145 Node counts and the cutover refusal.**
  The node counts per cluster and cache cluster in the status, the names in the status JSON only, a split view, a silent cache cluster, and the cutover refused for a member that does not record or report (`R-CAP-11`, `R-CAP-16`, `R-CAP-17`).
  Done when: `NodeReportsTest` covers the counts, the split and the silent cache cluster; `MultiNodeIT` covers scenario step 2.

- [x] **T-146 The extension's preflight endpoint.**
  `GET /realms/master/switchyard/preflight` with the secret, the workflows per realm with their reasons, user-managed access and the database vendor (`R-PRE-5`, `R-PRE-6`, `R-PRE-8`, `A-64`, `D-172`).
  Done when: `PreflightIT` reads the facts of a workflow with a delayed step, one with `schedule.after` and one that passes, and gets `401` without the secret.

- [x] **T-147 The proxy's preflight check.**
  `Preflight` with its checks, statuses and next steps, run on request and before each wake and cutover; the version check refusing wakes, cutovers and batches; the tested minor releases from `supported-versions.json`; the clock check (`R-PRE-1` … `R-PRE-4`, `R-PRE-6`, `R-PRE-7`, `R-PRE-9`, `R-STA-10`, `DV-2`).
  Done when: `PreflightTest` covers each check and status; `PreflightIT` covers scenario steps 1 and 3.

## Phase G: cutover and drain

- [x] **T-148 Cutover state machine.**
  `CutoverRun` with the drain time, the deadline moved by a new request, the return to the origin, `400` for a draining mode, the closing step with the requests in flight and the target's queue, and a restart during a drain; the end-to-end tests request `BLUE` or `GREEN` with `drain=0s` where they requested draining modes (`R-PRX-11`, `R-PRX-12`, `R-PRX-42` … `R-PRX-45`, `D-173`, `D-176`).
  Done when: `CutoverTest` covers each transition; `DrainingIT` covers scenario steps 4 and 5 and a held dispatch that delays the switch.

- [x] **T-149 Maximum retry time.**
  The first failure and the ready time per batch, and the batch dropped as failed after the maximum retry time with its resync body (`R-DLV-5`, `CA-22`).
  Done when: `DeliveryTest` covers the time counted only while the target is ready; `DrainingIT` covers scenario step 7.

- [x] **T-150 Forced cutover.**
  `force=true` skipping the waits for pending batches, the resync body logged and kept, and the timeline entry (`R-PRX-46`, `L-32`).
  Done when: `CutoverTest` covers a forced cutover in each step; `DrainingIT` covers scenario step 8; `./mvnw -B verify -Pextended` is green.

## Phase H: the answer after queueing

- [x] **T-151 Entry step.**
  The wait for the batches queued toward the target at the cutover request, with the refusals for a batch older than 10 seconds and for a queue not applied within 10 seconds, and their timeline entry (`R-DLV-12`, `R-DLV-13`).
  Done when: `CutoverTest` covers both refusals; `DrainingIT` covers scenario step 6.

- [x] **T-152 Answer after queueing.**
  In modes `BLUE` and `GREEN`, the proxy answers once it has queued a batch and delivers in the background; during a cutover's steps it delivers before it answers (`R-DLV-8`, `CA-22`, `D-67`).
  Done when: `IngestionTest` covers the answer per mode and step; the full verify and `./mvnw -B verify -Pextended` are green.

## Phase I: single-use keys and SAML

- [x] **T-153 Single-use keys across 26.7.**
  The translation of used client assertions and JWT authorization grants between the key formats, as T-125 decided (`R-APL-29`); `L-29` moves to the removed limitations.
  Done when: `ApplyIT` covers scenario step 9 in both directions.

- [x] **T-154 SAML.**
  A SAML client in the end-to-end realm and `SamlIT` with the approach of T-126: a login on one cluster, the session across the switch, single logout and a rollback (`R-SML-1`, `R-SML-2`); `Routing` pins a SAML `LogoutResponse` by its cookie marker while draining (`D-182`), with a case in `RoutingTest`.
  Done when: `SamlIT` covers scenario step 10; a logout chain that cannot complete across a switch is named in the operations guide and the known limitations.

- [x] **T-156 Logout state.**
  A `SamlIT` test first, failing without the change: a front-channel logout started on `BLUE` whose next `LogoutResponse` reaches `GREEN` after the drain ends.
  Then the Hibernate listener on the session rows and the send when the request's session closes (`D-184`), the required `state` in `SessionSync`, the state and notes written at the apply and the state returned by `DetachedUserSession` (`R-SML-3`).
  `L-34` narrows to user sessions that Keycloak keeps only in memory; the operations guide, the architecture guide and the threat model follow.
  Done when: `SamlIT` covers the rest of scenario step 10 on each supported version, and `CaptureIT` a state change without an event.

## Phase J: documentation and closing

- [x] **T-155 Guides, PRFAQ and closing.**
  The operations guide for the timeouts across regions, the bypass at the load balancer and the proxy's update while asleep; the architecture guide for the per-node reports, the cutover's steps and the answer after queueing; a check that the threat model covers each item of `R-DOC-38`; the PRFAQ; the statuses of this spec, plan and tasks (`R-DOC-35` … `R-DOC-38`).
  Done when: markdownlint, lychee and CheckIds pass; the full verify and `./mvnw -B verify -Pextended` are green, with the runtime reported.
