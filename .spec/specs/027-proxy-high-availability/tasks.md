# 027 Proxy high availability: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
The first task completes the requirement restatements left open when the plan was accepted; its spec revision stops for maintainer review before any implementation task starts.
Each later task follows its prerequisites and leaves a focused, reviewable commit.
Prepare the new coordination pieces behind seams that are not active in the existing deployment until the role switch, so the first implementation phase retains the current single-instance behavior.
If an implementation finding contradicts the spec or plan, stop and report it rather than changing behavior silently.

A task is done when its stated checks pass.
Use focused tests for each task, `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` for a Markdown-only task, and the existing linters for changed code.
At the end of each implementation phase, run `dev/ci.sh verify` from the repository root and report its runtime before marking that phase's last task done.
Raise a full verify over the runtime budget in [Testing](../../../docs/development/testing.md#runtime-budget).
The coordinator updates this handover, ticks each completed task and commits it with `027 T-n: what now holds`; no code starts until the task list is approved.
Operator-visible changes update the next release notes in the same commit, and trust-path changes update the threat model as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.

## Handover

The spec, plan, task list, T-329 requirement revision and hold revision are accepted.
The closing-wait spec, plan and task revisions are accepted.
The earlier decisions in `CA-28` are folded into the constitution.
T-330 persists controller coordination state in format 3 and reads earlier formats.
T-331 orders membership and confirmed fencing behind the state seam.
T-332 prepares versioned state and proxy polling without making them the live routing source.
T-333 prepares controller rules distribution and atomic proxy snapshots without activating split roles.
T-334 prepares proxy-local admission and request counts under one snapshot.
T-335 prepares the controller hold and proxy caller without activating split roles.
T-336 prepares the distributed capture freeze and pending capture orchestration.
T-337 prepares controller cutover and return coordination; T-339 activates its closing and return seams and the capture orchestration.
T-338 prepares status and metrics for both roles.
T-339 activates both roles, their listeners and counter reporting; the migrated `FreezeIT` runs with the split environment in T-340.
T-340 points the extension and the shared test environment at the controller.
T-347 bounds the closing wait and closes the direct-route handover gap.
T-341 updates the distribution and deployment examples for both roles.
T-342 exercises multiple proxies and controller recovery with real Keycloak.
T-343 updates metrics and traces for both roles.
T-344 updates the operator and architecture guidance and verifies the feature.
T-345 is accepted by the maintainer.
T-346 consolidates the delivered requirements into the living capabilities; the feature is frozen.

## Phase A: complete the specification

- [x] **T-329 Every affected requirement has its replacement.**
  Identify the existing requirements touched by the split roles, ports, capture, routing, hold, state, rules, configuration, metrics, tracing, examples and status.
  Complete the spec's restated and withdrawn requirements with their full replacement text, preserving unaffected clauses, and number new requirements using the next free IDs.
  Update the plan's requirement-to-test mapping to name every new and restated requirement, including its existing tests, and record any spec changes needed for review.
  Do not change frozen features or the capability files.
  Done when: the ID and documentation checks pass and the maintainer has reviewed and approved the spec revision and updated mapping.
  Prerequisites: this task list is approved.

## Phase B: prepare the coordination seams

The new pieces in this phase are exercised through focused tests but are not yet the live deployment protocol.
The phase ends with the existing default verify still green.

- [x] **T-330 Controller state survives restart.**
  Extend `StateStore`, `FileStateStore` and the in-memory implementation for desired-state versions, membership, counters and pending barrier intent; read the existing state-file formats and atomically persist the new format before acting.
  Keep the existing mode, capture, route and timeline semantics while the new fields are unused.
  Done when: `FileStateStoreTest` and `StateFileTest` cover old-file migration, round trips, restart and failed writes without exposing uncommitted state.
  Prerequisites: T-329.

- [x] **T-331 Membership orders arrivals, departures and reports.**
  Add controller-side membership, incarnation and counter allocation, registration, closure and authenticated fencing behind the new state seam.
  Preserve members across restart, retain the bounded incarnation history, and reject delayed registration, departure, status and acknowledgement messages as the plan states.
  Done when: `ProxyMembershipTest` covers retries, conditional issuance, same-Pod restart, reordered messages, registration racing departure, write failure, new sessions after controller restart and external-fence confirmation.
  Prerequisites: T-330.

- [x] **T-332 A proxy applies versioned controller state.**
  Add the authenticated long-poll contract and proxy client with one poll in flight, ordered status samples, an atomic local snapshot, first-configuration readiness, isolation and reconnect.
  Cover mode-dependent retry, jitter, connection and long-poll timeouts, version mismatch, and fresh remaining drain time without making the client the live source of routing yet.
  Done when: `ControllerClientTest` and `ProxyMembershipTest` cover applied-before-acknowledged snapshots, joins, delayed replies, session replacement, reconnect and bounded retry without sleeps.
  Prerequisites: T-331.

- [x] **T-333 The controller distributes write rules.**
  Separate controller file loading and reload from the proxy's installed rules, and include validated rules and their hash in desired state.
  An invalid reload keeps the old rules; an isolated proxy retains its installed rules.
  Done when: `RulesReloadTest`, `WriteGateTest` and `ProxyRulesTest` cover propagation, a delayed acknowledgement, invalid reload, versioned atomic replacement and the existing warning reset.
  Prerequisites: T-332.

- [x] **T-334 Local routing counts requests under one snapshot.**
  Extract proxy-local admission from `CutoverRun`, so the applied mode, closing state and per-target in-flight increment are read atomically and release happens once.
  Apply the remaining drain time on a monotonic countdown, including a moved deadline and a late closing update.
  Done when: `RoutingTest` and `CutoverRunTest` exercise concurrent snapshot changes, target counts, disconnects, expiry and extension of an expired countdown.
  Prerequisites: T-332.

- [x] **T-335 Holds can run through the controller.**
  Extract the controller's authenticated, bounded, event-driven hold and a proxy-side asynchronous caller, retaining request key extraction, timeout and cancellation as revised in the plan.
  Enforce the per-target concurrency limit on the proxy, forward and count overflow without a probe, and apply the key and serialized-call byte limits with safe, actionable warnings.
  Prefer HTTP/2 with HTTP/1.1 fallback for TLS and cleartext, keep one poll in flight without restricting concurrent holds to a small pool, and propagate and finish hold spans on every outcome.
  Establish a bypass on controller connectivity failure, not merely on a queued-batch hold timeout; clear it only after a successful poll and application of its state.
  Done when: `RequestHoldTest`, `ControllerHoldTest` and `HttpControllerTransportTest` cover byte boundaries, multibyte and partially omitted keys, warning context and safe paths, release, cancellation, overflow counting, tracing, protocol fallback, concurrent holds and poll, timeout, outage bypass, restart and recovery without token or key logging.
  Prerequisites: T-332.

- [x] **T-336 Capture waits for the distributed freeze.**
  Add the persisted pending start, freeze acknowledgement barrier, prompt pending response and cancellation, and resume the operation safely after controller restart.
  Serialize registration, barrier evaluation, cancellation and the first recording push; retain the existing capture checks and release only after recording stops.
  Done when: `CaptureBarrierTest` covers a join during the barrier, unavailable member, cancellation racing start, restart, rules and freeze acknowledgements, and release warnings.
  Prerequisites: T-331 and T-333.

- [x] **T-337 The controller coordinates drain and return.**
  Split controller cutover coordination from local admission, accept only fresh closing-version counts, and persist the return-version barrier that prevents stopping recording while a known proxy is stale.
  A return ends drain protections immediately and an ended drain's hold call answers without a hold; direct-route handover retains its existing safety checks.
  Done when: `CutoverRunTest` and `RouteHandoverTest` cover joins, delayed zero counts, isolation, return, a fenced proxy, restart and the direct route.
  Prerequisites: T-334, T-335 and T-336.

- [x] **T-338 Status and metrics represent both roles.**
  Prepare the controller's status, advice, timeline and disconnected-proxy gauge, and the proxy's applied-mode, freeze and connectivity metrics, without identity labels on the gauge.
  Show pending capture, per-proxy versions and rules hashes, unacknowledged freeze release and return, and isolation without treating a timeout as fencing.
  Done when: `StatusResponseTest`, `AdviceTest`, `ProxyMetricsTest` and `ManagementMetricsTest` cover the new views and absence of a controller queue from proxy-local metrics; the phase's full verify passes.
  Prerequisites: T-337.

## Phase C: activate and verify the split roles

- [x] **T-339 Each process starts in exactly one role.**
  Activate the prepared services as a single Quarkus application with mandatory `switchyard.role=proxy|controller`; register only the role's routes, workers, storage and readiness.
  Extract the propagated hold trace context at the controller route and verify propagation through the live route.
  Move control and ingestion to the controller's internal regular listener, retain role metrics and health on management listeners, and ensure the proxy's public listener cannot expose control functions.
  Serve the proxy's version-free identification page on its management root without a secret, independently of controller contact (`R-STA-39`).
  Count a request before the freeze check under the same applied snapshot, including a write later refused, and release the count when the refusal ends (`R-PRX-53`, `D-318`).
  Send the proxy's bounded hold, refusal and unknown-write counts with ordered polls, and retain each current incarnation's latest sample with its receipt time and availability (`D-319`).
  Preserve all 1000 bounded unknown keys and `other`, and size and validate the poll body for those counts together with the largest rules report and worst-case JSON escaping.
  Show per-proxy samples in schema-2 status JSON and per-proxy totals and per-target hold counts on the privacy-preserving status page, and warn in preflight when a known active proxy has no sample or has lost contact.
  Update the removed `writes.refused` and `writes.since` fields' consumers, including `FreezeIT`, and document the new schema, sample freshness and counter ownership.
  Name the image's executable JAR `switchyard.jar` and the released JAR `switchyard-<version>.jar`.
  Done when: `RoleConfigTest` and `RoleRoutesTest` cover missing and invalid role, startup resources, listener ownership, the identification page and its headers, body limits, authentication and public refusals; role-routing tests cover a counted refusal, release, no hold or upstream call and a concurrent snapshot change; the image and release build use the new names.
  `ProxyCountersTest`, `ProxyMembershipTest`, `ControllerClientTest`, `RoleRoutesTest`, `StatusTest`, `StatusWritesTest`, `StatusPageTest`, `StatusPageSecretTest` and `PreflightTest` cover maximum-sized escaped polls, the full bounded key set, sample ordering and replacement, restart, distinct recording-start times, availability and age, missing versus zero counts, schema-2 fields, per-proxy page totals and hold counts, privacy, and preflight warnings for active but not safely gone proxies.
  Prerequisites: T-338.

- [x] **T-340 The extension sends to the controller.**
  Replace `proxy-url` with `controller-url` in the extension's options, metadata, dispatch and node reports.
  An explicitly set old option, alone or with the new one, leaves the extension inactive without stopping Keycloak.
  Update the default test environment, sandbox and CI launchers to run one proxy and one controller with the required settings, so the existing end-to-end suite exercises the split.
  Done when: extension `ConfigTest`, `NodeDepartureIT`, the existing capture and direct-route tests, the migrated `FreezeIT`, and `SandboxIT` pass with real Keycloak; the old option is diagnosed.
  Prerequisites: T-339.

- [x] **T-347 Closing waits are bounded and direct handover stays protected.**
  Use the controller's existing `switchyard.hold.timeout` to bound the wait for reported nonzero in-flight counts from the persisted drain deadline, without treating a missing closing acknowledgement or sample as zero.
  Keep the readiness, queue and membership barriers, including for a forced switch, and log the last reported nonzero counts and late-write risk when the bound is used.
  Carry delivery-before-answer across the mode change into direct-route handover without a gap, also under concurrent ingestion, and retain the existing forward timeout and failed-state-write behavior.
  Update the operator-visible option, cutover guidance, architecture, reference, release notes and limitations for the bounded wait, its warning, independent proxy and controller settings, and possible late writes; leave capability folding to T-346.
  Done when: `CutoverRunTest` covers early zero, the timeout boundary, a non-default timeout, missing and stale samples, a fenced or joining member, deadline moves, restart, forced and ordinary switches, readiness, queue checks, warning context and failed state writes.
  `IngestionTest` and `RouteHandoverTest` deterministically cover concurrent ingestion at the transition, continuous synchronous forwarding and its timeout through direct-route handover, and configuration tests cover the controller's option.
  Prerequisites: T-340 and approval of this task revision.

- [x] **T-341 The examples deploy both roles.**
  Update the distribution, Docker image context, Compose and Kubernetes examples, smoke scripts and CI for separate proxies and one controller.
  Kubernetes supplies Pod UID, uses a `Recreate` controller with `ReadWriteOnce` state storage, and exposes the whole controller port only through an internal Service and protected internal ingress; document port-forwarding and fencing.
  Done when: the image and ZIP contain the renamed JAR, and `dev/ci.sh compose kubernetes` and the role listener tests pass.
  Prerequisites: T-347.

- [x] **T-342 Multiple proxies survive and recover.**
  Add `ProxyHaIT` with real `BLUE` and `GREEN`, one controller and two independently addressable public proxies.
  Exercise freeze and rule propagation, switch and rollback, an isolated proxy, its return barrier and fence, controller outage and restart, local drain expiry, hold bypass and recovery, lost queue and absent state.
  Exercise the bounded closing wait with a live proxy reporting an in-flight request, and the missing-proxy acknowledgement barrier.
  Keep the environment-owning test in the `extended` profile and out of the default run.
  Done when: `ProxyHaIT` passes in `./mvnw -B verify -Pextended`, using bounded observable waits and cleanup; the normal shared environment remains green.
  Prerequisites: T-341.

- [x] **T-343 Metrics and traces follow the roles.**
  Update the role-specific metric and span names, Grafana dashboard, example alerts and Prometheus fixtures; keep extension capture and outbox metrics available on Keycloak.
  Done when: `MetricsIT`, `TracingIT` and `dev/promtool.sh` pass with both roles, and the dashboard handles absent controller and proxy series.
  Prerequisites: T-342.

- [x] **T-344 Operators can install and recover the split deployment.**
  Update the operations and architecture guides, reference, sandbox guide, release notes, README, PRFAQ, threat model and slides for the shipped behavior.
  Explain startup and controller-loss effects, stale rules and routing, bypassed holds, lost queue and state recovery, fencing before forced replacement, secrets, TLS, ports, image and JAR names.
  Review `L-4` and `L-33`, feedback and personas against the result.
  Done when: documentation and ID checks pass, the sandbox walkthrough and the examples work as documented, the feature's full verify passes with runtime reported, and `./mvnw -B verify -Pextended` passes.
  Prerequisites: T-343.

## Acceptance and handover

- [x] **T-345 The maintainer accepts the feature.**
  The maintainer tries the split deployment and recovery as an operator, and approves it or names a change to make before acceptance.
  Done when: the maintainer has approved the feature.
  Prerequisites: T-344.

- [x] **T-346 The capabilities hold the delivered requirements.**
  Fold the new, restated and withdrawn requirements into their living capability files; fold each decision that shaped one requirement into its why and remove that decision from the log.
  Review all living documents, limitations, roadmap, feedback, personas, slides, developer guide and code map as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: `CheckIds.java`, lint and docs pass, every requirement and verification mapping resolves, and the spec, plan and tasks are frozen.
  Prerequisites: T-345.
