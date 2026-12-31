# 041 Follow-ups of final endings: tasks

Status: accepted; all tasks done; frozen.

Tasks implement the accepted [plan](plan.md) for the [specification](spec.md), one at a time, in this order.
Each task includes its focused tests from the [verification mapping](plan.md#requirement--verification-mapping): deterministic unit tests with injected clocks and probes, and end-to-end tests only where the mapping names them (`D-406`).
Tasks that touch the apply, the capture or the outbox (T-473, T-476 to T-478, T-481) run in the main loop; the controller tasks (T-474, T-475, T-479, T-480, T-482) and the sandbox task (T-483) may go to Sonnet sub-agents, and the coordinator reviews and commits.
Keep every commit buildable and the existing tests green; a test of a withdrawn rule goes in the task that removes the rule.
Do not allow mixed wire versions; the schema version rises once, in T-472.
Update the guides, the reference and the release notes of 0.7.0 in the task whose change users or operators notice; T-485 reviews them as a whole.
Markdown-only tasks require `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
Before completing the last task of each phase run `./mvnw -B verify` from the root, report its runtime and raise any [budget overrun](../../../docs/development/testing.md#runtime-budget).
After the checks pass, the coordinator ticks the box, updates the handover and commits with `041 T-n: what now holds`.
Push the branch only when the implementation is complete.

## Handover

Done: 041 is folded into the capability files and frozen; next is login failures (016), the next item of Milestone 2 in the roadmap.

## Phase A: contracts

- [x] **T-472 Define the version 6 wire contracts.**
  `MissingReference` with its kinds and its refusal body `MissingReference.Refusal` (`missing_reference`), `ObligationOutcomes.Failure.missing`, `ObligationOutcomes.accepting`, `Admission(accepting, peerReady)`, the codes `missing_reference`, `QUEUE_FULL` and `BATCH_TOO_LARGE` in `WireCodes`; raise `SwitchyardBatch.SCHEMA_VERSION` to 6 and update every caller, without compatibility for version 5 (`R-WIRE-20`, `R-WIRE-21`).
  Done when: `WireContractTest` round-trips the new records and `./mvnw -B verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs` passes.
  Prerequisites: none.
  Outcome: `MissingReference` with ten kinds and its `409` body `MissingReference.Refusal`, `ObligationOutcomes.Failure.missing`, `ObligationOutcomes.accepting` (the controller sends `true` until T-480 reads the queue), `Admission`, and `missing_reference` in `WireCodes.APPLY`; schema version 6; `BATCH_TOO_LARGE` joins `WireCodes.INGEST` in T-479 with its `StatusCode`, as the controller's tests require every ingest code to be one; module verify 261 s.

## Phase B: dead letters at the source

- [x] **T-473 Settle updates at recording.**
  `Settling.atRecording` takes every kind in `CrossingRefusals.UPDATES` as well as the ends, settles the earlier obligations they replace, dead letters included, and marks those with an open send; an unreadable session form is kept (restated `R-SPI-123`, `R-SPI-83`, `A-106`, `D-403`).
  `RecoveryCostIT` reads `replaceable` by owner key, the due scan with retrying groups and dead letters, and the claim with `EXPLAIN` at 10,000 and 1,000,000 entries (`A-107`, `D-405`).
  Done when: `SettleTest` and `WriterCaptureTest` cover the cases of the mapping, `RecoveryCostIT` shows each query on its index without growing with the outbox, and the module verify passes.
  Prerequisites: none.
  Outcome: `Settling.atRecording` also takes the transaction's snapshots of users and sessions (`CrossingRefusals.replacesAtRecording`: a user kind replaces either user kind, a sync only one of its readable form) next to its sealed ends and `SINGLE_USE_PUT` items; `RecoveryCostIT.recordingAndCatchUpQueriesStayOnTheirIndexesAsTheOutboxGrows` logs each statement's plan with `auto_explain` and found the claim's check for earlier ends (`heldByEnds`) scanning `SWITCHYARD_OWNER` by obligation, 11,456 pages at 1,000,000 entries; it now joins the owner and container keys on the owner table's key, without a schema change; pages read at 10,000 and 1,000,000 entries: `replaceable` 8 and 11, due scan 4 and 5, claim 53 and 65; module verify 233 s.

- [x] **T-474 Remove the controller's list of failed batches.**
  The list, its clearing route, the verdict `FAILED_BATCHES`, the status fields and the page's notice go; `FailedBatch` only formats the `ERROR` line; the counters stay (`R-STA-50`, `R-STA-1`, `R-STA-23`, `R-STA-25`, `R-PRX-107`, `R-PRX-37`, `R-PRX-108`, `R-LOG-1`, `A-105`).
  The end-to-end tests that used it follow: `SwitchRecoveryIT` repairs by a further change on `GREEN`, `DrainingIT`'s step 7 goes, and `ControllerNode.clearFailed` goes (`R-TST-46` restated, `R-TST-53`).
  Done when: `InMemoryEventStoreTest`, `StatusTest`, `PurgeTest`, `ManagementRoutesTest` (`404`), `DeliveryTest` and `OutcomeLedgerTest` (each way out of `A-105`) pass, `FailedClearTest` is gone, `SwitchRecoveryIT` and `DrainingIT` pass, and the proxy verify passes.
  Prerequisites: T-473.
  Outcome: the list, its clearing route (now `404`, checked in `PurgeTest`, as there is no `ManagementRoutesTest`), the verdict, the status fields, the page's notice and the purge's `failedBatches` are gone; the advice `RESYNC` follows rejected batches only; `onWriteFailed` stays, as it counts a failed spill write and logs its `ERROR` line, but keeps nothing; `OutcomeLedgerTest` gains the expiry's negative outcome, and the other ways out of `A-105` already had their tests; `SwitchRecoveryIT` repairs by a further change on `GREEN`; `DrainingIT` loses step 7 and the mappings of `R-LOG-13`, `R-DLV-5` and `R-PRX-159` follow; the reference, the operations guide, the threat model, the examples and the release notes follow; the requirement texts change in T-487; proxy verify 189 s, `SwitchRecoveryIT` and `DrainingIT` 274 s.

## Phase C: missing references

- [x] **T-475 Return a missing reference to its source.**
  `Deliverer.finish` takes a `409 missing_reference` out of the lane through `store.returned` with the kind and name, reported by the call of outcomes, neither delivered nor failed; a forwarded batch answers `queued` (`R-DLV-35`, restated `R-DLV-4`, `R-DLV-5`, `D-395`).
  Done when: `DeliveryTest`, `OutcomeLedgerTest` and `IngestionTest` cover them and the proxy verify passes.
  Prerequisites: T-472, T-474.
  Outcome: `Deliverer.finish` reads a `409` that is not `CROSSING_CHANGE` as `missing_reference` when it names a kind and a name, records the version header as for `200` and `422`, and returns the batch through `store.returned(seqId, refusal)`; any other `409` is retried in the lane as before; `OutcomeLedger.returned` reports every obligation of the batch as a failure to retry with the code, and the one whose item names the object carries its kind and name; a forward during a cutover answers `queued` by the same path as a forwarded `CROSSING_CHANGE`, so ingestion needed no change; the reference says such a batch is not retried by the controller; proxy verify 201 s.

- [x] **T-476 Refuse missing references in the apply.**
  `MissingReferenceException` at each site of the plan in the writers and `BatchApplier`; `ApplyResource` answers `409` with the kind and name after the rollback and counts it by kind (restated `R-APL-7`, `R-MET-37`, `D-396`).
  `ApplyIT`'s missing references expect `409` on each supported version while a foreign email stays `422`, and `WriterBoundaryIT`'s rejected later item expects `409`.
  Done when: `ExtensionMetricsTest`, `ApplyIT` and `WriterBoundaryIT` pass, and the module verify passes.
  Prerequisites: T-472.
  Outcome: `MissingReferenceException`, a `NotApplicableException`, names the user and client of a session, the federation provider, realm role, client role (`clientId/role`), client, group, identity provider, organization, organization group (alias and group path) and client scope of a user, the provider of a federated user, the client scope of a verifiable credential and the client and user of `BatchApplier`; a partial update of a user that does not exist names the user, as the restated `R-APL-7` says, unlike the plan's list that kept it not applicable; `ApplyResource` logs it at INFO rate-limited per kind; the counter is covered by `SwitchyardMetricsTest`, as there is no `ExtensionMetricsTest`; `VerifiableCredentialsIT` expects `409` too; `WriterBoundaryIT.sessionRowWritesRecordSessionSnapshots` no longer expects the count to grow after T-473 (`051b4c2e`); spi verify 55 s, `ApplyIT` and `VerifiableCredentialsIT` 175 s, `WriterBoundaryIT` 120 s.

- [x] **T-477 Retry a missing reference at the source.**
  `Dispatcher` and `GroupDispatch` take `missing_reference` from either route as a failure with the backoff and the retry time, ranked below a returned crossing; `WARN` once per group and node from a bounded set; the retry counter; the dead letter after `outbox-max-retry-time` (`R-SPI-127`, restated `R-SPI-81`, `D-397`).
  `FinalEndingsIT` on the proxy route: a user change naming a role made on `BLUE` only applies once the role exists on `GREEN`.
  Done when: `GroupDispatchTest` with a fake clock and `DispatcherTest` cover the cases of the mapping, `FinalEndingsIT` passes, and the root `./mvnw -B verify` passes with its runtime reported.
  Prerequisites: T-475, T-476.
  Outcome: a missing reference is a certain failure ranked between a queued answer and a returned crossing, so a crossing in another realm of the batch wins; on the proxy route the outcome call settles it as a limited retry with the same backoff and expiry (`DispatchStore.RetryLimit`), while the batch's other failures keep the plain retry; the dead letter's reason is `missing_reference <kind> <name>`; the retries counter is tagged by `kind`; `OutcomeResourceTest` and `DispatchStoreTest` cover the proxy route's settling; `FreezeIT` now creates its client while asleep, as its service-account user's change waited for a client that only `BLUE` had and no longer becomes a dead letter; `FinalEndingsIT` 287 s, `FreezeIT` 87 s; root verify 1104 s with `FreezeIT` failing before its fix, then the e2e module verify 490 s.

- [x] **T-478 Check the deadline again after the single-use lock.**
  `ApplyResource` checks the deadline between `lockKeys` and `ReceiptGate.admit` and answers `503 apply_too_late` (`R-APL-45`, closes `L-43`).
  Done when: `ApplyResourceTest` with a hook after the stripe lock shows the refusal without a receipt or a write, and the module verify passes.
  Prerequisites: none.
  Outcome: `ApplyResource.admitAfterLocks` takes the stripe lock, a hook, the second check with an injected clock and then the admission; the test is in `ReceiptGateTest`, which has the schema on H2, the recording state and the receipt count that `ApplyResourceTest` lacks, and shows that the stall comes after the stripe lock, that no receipt is written and that a batch at its deadline still applies; the never-released mark of a single-use-only group with an unknown outcome (`D-387`) stays, as this feature does not lift it; the reference, the architecture guide and the release notes describe the second check; spi verify 37 s.

## Phase D: the controller's admission

- [x] **T-479 Refuse by a watermark and judge batches too large.**
  The refusing flag in `InMemoryEventStore.Queue`, cleared below three quarters of the limit at that moment, by a purge and by a restart; `accepting(target)`; `Rejection.TOO_LARGE` answered `413 BATCH_TOO_LARGE`; refusal periods logged at `INFO` from a timer of a second; the gauge `switchyard.queue.accepting`; the warning's severity in the rules file (`R-DLV-36`, `R-DLV-37`, restated `R-DLV-10`, `R-MET-38`, restated `R-MET-22`, `D-399`, `D-400`, `D-402`).
  Done when: `InMemoryEventStoreTest`, `IngestionTest` with a fake clock, `QueueMetricsTest` and the rules test of `R-TST-5` pass, and the proxy verify passes.
  Prerequisites: T-472.
  Outcome: the store judges `TOO_LARGE` before room, sets `refusing` at a refusal for room and clears it below three quarters of the limit that `Ingestion` names as in force, or by a purge; `accepting` is also false while the spill's writer is behind, which sets no watermark (`SpillTest`); `RefusalPeriods` ends a period after a minute (`NodeReports.RATE_WINDOW_MILLIS`) of accepting, judged by the timer of a second; `InMemoryEventStoreReference` follows the same rules for `EventStoreEquivalenceTest`; `refusingSince` and `lastRefusal` come with the status in T-480; the alert `SwitchyardBatchRejected` stays a page, as the spec restates only `SwitchyardQueueNearLimit`; proxy verify 3 min 20 s, `MetricsIT` 74 s.

- [x] **T-480 Show the admission and the rates, and refuse a switch while refusing.**
  The check route `GET /q/switchyard/admission?source=` and the flag in each call of outcomes (`R-PRX-167`, `R-WIRE-21`, `D-398`); the status's `admission`, `refusingSince`, `lastRefusal`, `QUEUE_FULL` as a warning, and the rates from samples of the counters, on the page too (`R-STA-51`, `R-STA-52`, `D-401`); the switch refused with `409 QUEUE_FULL` before `BACKLOG_TOO_OLD` (`R-PRX-168`).
  Done when: `ManagementRoutesTest`, `OutcomeCallbacksTest`, `StatusTest`, `StatusPageTest` and `RatesTest` pass, and the proxy verify passes.
  Prerequisites: T-479.
  Outcome: `InMemoryEventStore.admission` keeps `refusingSince` and `lastRefusal`, both cleared by a purge, and judges as `accepting`, so a refusal while the spill's writer is behind counts too; `Rates` samples `acceptedTotal` and `deliveredTotal` each second of `Ingestion.tick` over the interval that `NodeReports.window` gives the source that sends to the target, `UNKNOWN` below two samples, cleared by a purge; `QUEUE_FULL` is `ATTENTION` in the verdict and refuses a switch, forced or not, after the epoch check and before `BACKLOG_TOO_OLD`; the status test is `ManagementRoutesTest` and the page test `StatusPageViewTest`; proxy verify 206 s.

- [x] **T-481 Gate the proxy route on the controller's admission.**
  `ControllerReadiness` per node with the backoff of `R-SPI-80`, a check at once on an accepting call of outcomes; `Dispatcher.send` waits while refusing and `release` while the peer is not ready; `QUEUE_FULL` and no answer close the gate and restart the retry time, `413` fails the group; `Replication` reads no candidates while closed and wakes on opening (`R-SPI-128`, restated `R-SPI-81`).
  `SpillIT` or a new `QueueFullIT`, whichever starts fewer environments: the queue refuses, the outbox keeps the changes without uploading them again, and everything arrives once the cluster is back (`R-TST-54`).
  Done when: `ControllerReadinessTest`, `DispatcherTest` and `ReplicationTest` pass, the end-to-end test passes, and the root `./mvnw -B verify` passes with its runtime reported.
  Prerequisites: T-477, T-480.
  Outcome: `ControllerReadiness` per node, closed at start, checks through `ControllerProbe` only when a sender asks (`demand`), with the backoff of `GroupDispatch.backoff` since the first failure, and opens only on a check; an accepting call of outcomes checks at once; `Dispatcher` sends on the proxy route only while it is open and releases only while the peer is ready, a `QUEUE_FULL` or no answer closes it, and `readySince(PROXY)` is now while closed, so the retry time does not run; `Replication.live` and the delivery's candidates wait while closed, and the gate's opening wakes the delivery; `QueueFullIT`, in the extended profile as it starts its own environment with the spill off and a `16K` queue, shows the refusal in the status, no upload and no dead letter past a `10s` `outbox-max-retry-time`, and the delivery once the cluster is back (95 s); its single log line found that a period's line started in lower case, fixed in its own commit; root verify 719 s.

## Phase E: spill off, sandbox, documents

- [x] **T-482 Turn the spill off by default.**
  `switchyard.queue.spill-directory` without default; the Dockerfile, `examples/kubernetes/controller.yaml` and the proxy's test properties drop it; tests that spill set it (restated `R-CFG-16`, `R-PRX-75`, `R-PRX-72`, `D-404`).
  Done when: `SpillDirectoryTest` and `SpillIT` pass, and the proxy verify passes.
  Prerequisites: T-481.
  Outcome: `SpillDirectoryTest` is `SpillStartTest`, which now also starts from a configuration without the option; `ManagementRoutesTest`, `CutoverTest`, `PurgeTest` and `StatusPageTest` set a spill directory in their profiles, and the spill case of `StatusTest` (`R-STA-23`) moved to `StatusPageTest`, which T-487 records in the capability's mapping; `SpillIT` uses `/tmp/spill`, and the sandbox sets `/tmp/spill` too, so it still shows a spill (`R-SBX-26`); the operations guide, the reference, the architecture guide and the release notes describe the spill as an option; proxy verify 199 s, `SpillIT` 112 s.

- [x] **T-483 Publish the sandbox's databases.**
  The eleventh and twelfth port after the public port, a fixed password on loopback, and the JDBC URLs in the env file; the end-to-end tests keep random ports and generated passwords (`R-SBX-33`).
  Done when: a sandbox run shows the ports, the env file, a restart and a clone, `docs/sandbox.md` says so, and the e2e module compiles.
  Prerequisites: none.
  Outcome: `SandboxIT` reads the JDBC URLs, `DATABASE_USERNAME` and the fixed `DATABASE_PASSWORD` from the env file and connects to `BLUE`'s database on its published port, and to `GREEN`'s after `rebuild-green` clones it into the same container; the bindings are fixed host ports, so a restart keeps them; the sandbox prints both URLs at start; `SandboxIT` now looks for thirteen free ports; `SandboxIT` 79 s.

- [x] **T-484 Prove the whole feature.**
  Run the end-to-end tests of the mapping together after T-482, with the spill off by default.
  Done when: the root `./mvnw -B verify` and the extended profile pass with their runtimes reported.
  Prerequisites: T-482, T-483.
  Outcome: the root verify passes in 714 s (common, extension 317, controller 1314, distribution 9, end-to-end 137 with 3 skipped), above the budget of 7:30 as before this feature (719 s); its first run failed once in `TracingIT`, whose hold span reached Jaeger before the public request's span, and the test now waits for both; the extended profile passes in 1899 s with 109 tests, `FinalEndingsIT` 275 s, `RecoveryCostIT` 193 s, `QueueFullIT` 86 s.

- [x] **T-485 Update the user documents.**
  The operations guide (`R-DOC-70`, `R-DOC-71`, restated `R-DOC-26`), the architecture guide, the reference and the examples (`R-DOC-72`, restated `R-DOC-55`), the threat model (the check route; `TM-7`'s clearing goes), and the release notes of 0.7.0, reviewed as a whole.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass.
  Prerequisites: T-484.
  Outcome: the operations guide describes the queue's default (memory, refusing until three quarters, dead letters only after the source's retry time) and the spill in its own section, the counters starting from zero after a restart, and the dashboard's new panel; the architecture guide adds the controller's gate, `QUEUE_FULL` and `BATCH_TOO_LARGE`, and the retry of `409 missing_reference`; the Grafana dashboard gains "Queue accepts batches" and the queue alert names `memory-size`; the release notes of 0.7.0 have four highlights; the threat model already covered the check route and no clearing remained; `dev/ci.sh lint docs` and `CheckIds` pass.

- [x] **T-488 Let a forced switch pass a full queue.**
  A switch requested with `force` while the queue toward its target refuses batches goes ahead, as it passes the outbox entries that the controller has not accepted; only a switch without `force` is refused with `409 QUEUE_FULL` (restated `R-PRX-168`, `R-DOC-71`, maintainer's review at T-486).
  The spec, the plan, the reference, the operations guide and the release notes follow.
  Done when: `CutoverTest` shows the refusal without `force` and the forced switch, and the proxy verify passes.
  Prerequisites: T-485.
  Outcome: `ManagementRoutes.enterEntryStep` asks whether the queue accepts batches only for a request without `force`, and the refusal now names forcing as the other way; `CutoverTest` shows the refusal, then a forced switch to `GREEN` while the queue still refuses; the operations guide's queue section and Force a cutover, the reference and the release notes follow, and the spec's `R-PRX-168` gains why; proxy verify 214 s.

- [x] **T-489 Reword the highlights of 0.7.0.**
  A change that names a missing object is retried; a full queue no longer leads to dead letters; the controller without a spill needs no disk space to plan, which simplifies setup and operations (maintainer's review at T-486).
  Done when: `dev/ci.sh lint docs` passes.
  Prerequisites: T-485.
  Outcome: the highlights read "A change that names a missing object is retried", "A full controller queue no longer leads to dead letters" and "Simpler setup and operations without a spill", the last saying that free disk space no longer needs to be calculated; lint and docs pass.

- [x] **T-490 Show that the spill is off.**
  The status JSON says per target whether the spill is on (`spill.enabled`), and the page's Spill section says with the spill off that it is off and that the queue stays in memory up to `switchyard.queue.memory-size`, instead of a table of zeros (restated `R-STA-23`, maintainer's review at T-486).
  The spec, the reference and the release notes follow.
  Done when: `StatusTest`, `StatusPageTest` and `StatusPageViewTest` show both states and the proxy verify passes.
  Prerequisites: T-485.
  Outcome: `StatusResponse.Spill.enabled` comes from `SpillDirectory.enabled()`; the page's Spill section says with the spill off that `switchyard.queue.spill-directory` is not set and names the memory size, and keeps the table with the spill on; `StatusPageViewTest` renders both, `StatusTest` reads `false` without a directory and `StatusPageTest` `true` with one; the reference and the release notes follow; proxy verify 234 s.

- [x] **T-491 Warn on rejected batches instead of paging.**
  The example alert `SwitchyardBatchRejected` becomes a warning that fires after 5 minutes of refusals, as a refused batch waits in the outbox of the cluster that sent it (restated `R-MET-22`, maintainer's review at T-486); the operations guide's alert table and the release notes follow.
  Done when: `dev/promtool.sh` passes with a fixture in which a short burst of refusals raises no alert and refusals for 5 minutes a warning, and `dev/ci.sh lint docs` passes.
  Prerequisites: T-485.
  Outcome: the rule is a warning with `for: 5m` and reads the refusals over `[2m]`, not `[5m]`, as a longer window carries a burst of three minutes past the 5 minutes; `queue.test.yaml` shows a burst of three minutes without an alert at 6 minutes, which fails with `[5m]`, and refusals without end as a warning at 6 and 20 minutes; the operations guide's alert table, the release notes and the testing guide follow; promtool, lint and docs pass.

- [x] **T-486 The maintainer accepts the feature.**
  Present the evidence: the end-to-end results, the query plans of `RecoveryCostIT` at 10,000 and 1,000,000 entries, and the runtimes.
  Turn requested changes into tasks before this one.
  Done when: the maintainer explicitly approves the feature.
  Prerequisites: T-488, T-489, T-490, T-491.
  Outcome: the maintainer accepted the feature after T-488 to T-491; the spec's scope line that a missing user or realm stays rejected is restated in T-487 to match `R-APL-7` and the code, which answer `409` and retry; the root verify of 714 s stays over the budget, as it was before this feature (719 s).

- [x] **T-487 Fold into the capability files.**
  Restate the spec's scope line on a missing user or realm to match `R-APL-7` (maintainer at T-486); move every new, restated and withdrawn requirement and the plan's spec changes into their capability files, fold the decisions that shaped one requirement into it, close `L-43`, settle `A-105` to `A-107`, fold `D-282`, `D-283` and `D-285`, update the roadmap and `docs/feedback.md`, and freeze the spec, plan and tasks.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass.
  Prerequisites: T-486 and all other tasks.
  Outcome: the requirements of 041 and the plan's spec changes are in their capability files, with `D-395` to `D-399` and `D-401` to `D-405` folded into the requirement or assumption each shaped, and `D-400` and `D-406` in the decision log; `D-282`, `D-283` and `D-285` stay folded into the withdrawn `R-STA-25` and `R-PRX-107`; the spec's scope line keeps only a missing realm and a foreign username or email not applicable, as `R-APL-7` and the code retry a missing user; `L-43` is closed; `A-105` to `A-107` are settled; the mapping of `R-STA-23` names `StatusPageTest` and `StatusPageViewTest`; the roadmap and `docs/feedback.md` follow; `dev/ci.sh lint docs` and `CheckIds` pass.
