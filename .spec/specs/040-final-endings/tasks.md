# 040 Final endings: tasks

Status: accepted; all tasks done; frozen.

Tasks implement the accepted [plan](plan.md) for the [specification](spec.md), one at a time, in this order.
Each task includes its focused tests from the [verification mapping](plan.md#requirement--verification-mapping); prefer unit tests for error paths and keep end-to-end time for the scenarios of `R-TST-50` to `R-TST-52`.
Tasks that touch the apply, the capture or the outbox (T-455 to T-462) run in the main loop; the controller tasks (T-463 to T-466) may go to Sonnet sub-agents, and the coordinator reviews and commits.
Keep every commit buildable and the existing tests green; a test of a withdrawn rule goes in the task that removes the rule.
Do not allow mixed wire versions; the schema version rises once, in T-454.
Update the guides, the reference and the release notes in the task whose change users or operators notice; T-468 reviews them as a whole.
Markdown-only tasks require `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
Before completing the last task of each phase run `./mvnw -B verify` from the root, report its runtime and raise any [budget overrun](../../../docs/development/testing.md#runtime-budget).
After the checks pass, the coordinator ticks the box, updates the handover and commits with `040 T-n: what now holds`.
Push the branch only when the implementation is complete (user decision).

## Handover

Done: 040 is folded into the capability files and frozen; next is 041, the follow-ups of final endings (roadmap).

## Phase A: contracts and schema

- [x] **T-454 Define the version 5 wire contracts.**
  Add `CrossingChange`, `ApplyAnswer` with the listed attempts per item, `Release`, `ObligationOutcomes.Attempt.listed` and the refusal's names in `ObligationOutcomes.Failure`; raise `SwitchyardBatch.SCHEMA_VERSION` to 5 and update every caller, without compatibility for version 4 (`R-WIRE-19`).
  Done when: `WireContractTest` round-trips the new records and `./mvnw -B verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs` passes.
  Prerequisites: none.
  Outcome: `CrossingChange` with its reasons `end`, `serving` and `listed` and the `409` body `CrossingChange.Refusal` (`CROSSING_CHANGE`), `ApplyAnswer` with a listing per item, `Release` with at most 100 obligations, `ObligationOutcomes.Attempt.listed` and `Failure.crossing`; schema version 5; the apply still answers `204` until T-459; module verify 223 s.

- [x] **T-455 Install the schema of 040.**
  New change sets in `switchyard-changelog-1.xml`: `SWITCHYARD_OUTBOX.SETTLE_ON_OUTCOME`, `SWITCHYARD_DISPATCH.NO_RELEASE`, the state `PARKED`, `SWITCHYARD_RECEIPT_LIST`, `SWITCHYARD_LISTED_ATTEMPT`, `SWITCHYARD_RELEASE` and `SWITCHYARD_KEY_STRIPE` with its 256 rows, with `NCLOB` and no `oid` columns; their entities; the purge of an ended epoch covers the new tables (`R-SPI-85`).
  Done when: the schema test on each supported minor and on PostgreSQL passes, `CycleStoreTest` covers the new tables, and the module verify passes.
  Prerequisites: none.
  Outcome: four new tables and two flags in five change sets, 13 entities; `SOURCE_CLUSTER` on the listed attempts and the releases lets clone isolation drop the original's rows (plan updated); `CycleStoreTest` covers the purge and the isolation, `SchemaIT` passes on PostgreSQL with 26.6.4, 26.7.5 and 26.8.3; module verify 220 s.

## Phase B: the extension decides

- [x] **T-456 Read the serving cluster and gate direct sends on the peer check.**
  The serving cluster from the stored decision's `destination` (`D-386`); `PeerReadiness` takes over `Dispatcher`'s readiness and gates every direct send of a batch or a release (`R-SPI-126`, `D-393`); `Dispatcher`'s `BEHIND_SPILL` handling goes (`R-SPI-120` withdrawn).
  Done when: `ServingTest` covers each kind of decision, `PeerReadinessTest` covers no send while the check fails, the backoff and the resume, and the module verify passes.
  Prerequisites: none.
  Outcome: `Serving` reads the destination of the stored decision; `PeerReadiness` checks the other cluster after an unanswered direct send, from 100 ms up to once a minute, and wakes the replication when it is ready again; `Dispatcher` stays the node's sender (plan corrected); direct sends wait until both clusters store the same epoch and marker; `DirectRouteIT` and `DirectDeliveryIT` pass; module verify 227 s; phase A root verify 760 s.

- [x] **T-457 Tell unknown outcomes from answers of the extension.**
  An answer counts as the target extension's only with `Switchyard-Version` and a known code; the controller sets the header on its own answers; `QueueRecovery` fences the groups of an old incarnation until the new one was seen plus the request timeout; a single-use-only group with an unknown outcome gets `NO_RELEASE` (`D-387`, `A-103`).
  Done when: `GroupDispatchTest` covers a `502`, an HTML page, a timeout and a known code on both routes, `QueueRecoveryTest` covers the fence, and the module verify passes.
  Prerequisites: T-455.
  Outcome: `WireCodes` lists the codes of the apply and of the controller, and `NodeReply` carries the controller's request timeout; the controller sets `Switchyard-Version` on every answer to an ingest; `Dispatcher` makes any other answer, or one without a known code, an unknown outcome that keeps the fence, and on the direct route an unanswered send; `QueueRecovery` and the recheck after an acceptance make lost groups due at the time the new queue was seen plus the request timeout, as their fence; `DispatchStore.noRelease` marks single-use-only groups with an unknown outcome; `DispatcherTest` covers the answers on both routes (the timeout in its existing test), and the `QueueRecovery` cases of `GroupDispatchTest` cover the fence and `NO_RELEASE`; module verify 236 s; `RecoveryIT`, `SwitchRecoveryIT`, `SpillIT` and `OperatingIT` pass.

- [x] **T-458 Refuse crossing updates in the apply.**
  The refusals of `R-APL-40`, `R-APL-41` and `R-APL-43` in `BatchApplier` after `Guard`'s locks and before the receipt, with one owner-key join per batch (`D-388`), answered `409 CROSSING_CHANGE` with the names; the single-use stripe lock in the apply and in the writer (`D-390`); `loggingOut()` goes (`R-APL-39` withdrawn).
  Done when: `CrossingRefusalTest` covers each reason, dead letters, the serving rule on and off, an end never refused and no receipt on a refusal; `CrossingRefusalIT` on PostgreSQL and H2 covers the join, the lock against a local end in progress and the stripe, and measures the join with a large outbox (plan's risks); the module verify passes.
  Prerequisites: T-454, T-455, T-456.
  Outcome: `CrossingRefusals.check` runs inside `ReceiptGate.admit` after the epoch check and the receipt lookup, before any receipt, under `Guard`'s rows and the key stripes, so a copy with a receipt is never refused and a refusal rolls back everything; `ApplyResource` answers `409 CROSSING_CHANGE` with the names and logs it at `INFO`, rate-limited; `DispatchStore.ownObligations` is the one owner-key join and `listedAttempts` reads `SWITCHYARD_LISTED_ATTEMPT`; `KeyStripes` locks `SWITCHYARD_KEY_STRIPE` in stripe order, the writer waiting before Keycloak changes the cache, the apply without waiting; `loggingOut()` is gone and a sync creates a missing session; `CrossingRefusalTest` passes on H2, and `CrossingRefusalIT` on PostgreSQL and H2: the join of 101 owner keys takes a median of 2.3 ms on PostgreSQL and 2.2 ms on H2 with 1,000,000 obligations, a held stripe answers busy within 6 ms, and the writer waits for the apply's stripe; the lock against a local end of a user or session in progress stays `Guard`'s row locks (`GuardIT`); module verify 227 s.

- [x] **T-459 Settle and list in the apply.**
  `R-APL-42`: settle or mark the target's replaced obligations, make parked groups due, store the list with the receipt, answer `200` with the list and repeat it for a copy (`D-389`); each settled obligation gets its release row.
  Done when: `SettleTest` covers settled without an open send, marked with one, ends kept, lists stored and repeated; the module verify passes.
  Prerequisites: T-458.
  Outcome: `Settling` settles, in the apply's transaction, the target's own updates that an applied item replaces and that have no open send (release row with `DUE_AT` now, owner rows and empty groups removed, a parked group made due), marks those with an open send `SETTLE_ON_OUTCOME` and lists their attempts in `SWITCHYARD_RECEIPT_LIST`; a reserved group counts as an open send, as its sender may have read its members; the apply answers `200` with `ApplyAnswer` and a copy repeats the stored list through `ReceiptGate.admit`; module verify 311 s.

- [x] **T-460 Settle at recording and hold back after an end.**
  `R-SPI-123` in `WriterCapture`; `R-SPI-124` and the restated `R-SPI-76`, `R-SPI-83` and `R-SPI-74` in `DispatchStore.blockedOwners` and `outstanding`, parked groups not blocking except a later group with the same single-use key.
  Done when: `WriterCaptureTest` and `DispatchStoreTest` cover these cases and the module verify passes.
  Prerequisites: T-459.
  Outcome: `Settling.atRecording` runs in `WriterCapture` before the transaction records its own items, also for the survivors of a rolled-back transaction; `DispatchStore.claim` refuses an update group held by an earlier end of another group, by `createdAt` and then group ID, in any state including dead letters, and leaves held groups out of the extras; `outstanding` skips parked groups and `earlierSingleUse` counts them; module verify 231 s.

- [x] **T-461 Handle returned batches at the source.**
  `R-SPI-122`: settle the marked obligations, split the unnamed ones into groups of their own, send again with the backoff, park the rest, wake parked groups on an apply, one send per capture refresh interval otherwise, no dead letter and no retry time; `R-APL-43`: store the listed attempts under `Guard` when the item retires, on the direct answer and in `OutcomeResource` (`D-392`).
  Done when: `GroupDispatchTest` and `OutcomeResourceTest` cover each branch and the module verify passes.
  Prerequisites: T-457, T-460.
  Outcome: `DispatchStore.returned` settles the marked obligations, splits the unnamed ones into a group due at once on the first return and after the backoff on a further one, backs off a refused update that was listed or whose refusing obligations all have receipts, and parks the rest until the capture refresh interval; `Settling` wakes the parked groups of the applied entities; a repeated outcome changes nothing; the direct route (`GroupDispatch`) and the proxy route (`ApplyResource.outcomes`) run it and store the lists with the retirement under `Guard`, and a lock not taken is a certain failure on the direct route and a `503` on the proxy route so the controller reports again; deviation from the plan: the new column `SWITCHYARD_DISPATCH.RETURNED_AT` replaces the counter of returns, the retry time starting at the latest of creation, readiness and return; owner keys hashed for federated users without import are not locked on the proxy route; module verify 227 s.

- [x] **T-462 Release retired obligations.**
  `R-SPI-125` and `R-APL-44`: release rows on every retirement, the claim with `SKIP LOCKED` and the moved due time, batches of 100 sent back to back while more are due, the direct route's endpoint, deletes on the target in one transaction and the acknowledgement after commit (`D-391`).
  Done when: `ReleaseTest` and `ReleaseIT` on PostgreSQL pass, and the root `./mvnw -B verify` passes with its runtime reported.
  Prerequisites: T-461.
  Outcome: `ReleaseStore` claims due release rows with `SKIP LOCKED`, skips obligations that a local receipt list still names and moves the due time past the send timeout; `Releases` sends up to 100 per realm while recording and the next at once only after a full one, backing off from the group's retry fence on a failure; the target's `POST /realms/<realm>/switchyard/releases` deletes the receipt lists, receipts and listed attempts of the source in one transaction and answers `204`; `ReleaseTest` (8) and `ReleaseIT` (2, PostgreSQL, extended profile) pass; the proxy route's pass-through follows in T-463; fixed alongside: the e2e probe and `GuardedDispatchIT` compile against the new dispatch settings, and `ApplyIT` and `WriterBoundaryIT` expect the apply's list answers and crossing refusals; root verify 754 s.

## Phase C: the controller only delivers

- [x] **T-463 Return refused batches and pass releases through.**
  `Deliverer` and `OutcomeLedger`: `409 CROSSING_CHANGE` becomes the outcome `returned` and the lane goes on (`R-DLV-34`, restated `R-DLV-5`); a `200` carries the list into the outcome `confirmed`; `POST /q/switchyard/releases` passes a release to the other cluster without storing it (`R-PRX-165`).
  Done when: `DelivererTest`, `OutcomeLedgerTest` and `ManagementRoutesTest` cover them and the proxy verify passes.
  Prerequisites: T-454.
  Outcome: `Deliverer` ends a batch refused with `409 CROSSING_CHANGE` as returned, outside the attempt metrics, and the ledger reports each refused obligation with the reason `CROSSING_CHANGE` and its refusal; any other `409` retries; a `200` hands the answer's lists to the confirmed outcome, and a synchronous answer that has lists or a refusal says `queued`, as only the callback carries them; `ReleaseRelay` passes `POST /q/switchyard/releases` to the other cluster with the shared secret and answers `204` after its `2xx`, `400` for a malformed release and `502` otherwise; deviation: the cases are in `DeliveryTest`, `OutcomeLedgerTest` and a new `ReleaseRouteTest`, as `DelivererTest` and `ManagementRoutesTest` do not exist; proxy verify 3m17s.

- [x] **T-464 Remove the controller's item rules and the state behind the spill.**
  Remove superseding, dropping, echoes, the logout index, the refusal behind the spill, `behindSpill`, the answer `applied` with `seqId` 0, `ItemKind`, the forwarded-delete log line and their counters, codes and status fields (withdrawn `R-PRX-24`, `R-PRX-25`, `R-PRX-26`, `R-PRX-27`, `R-PRX-83`, `R-PRX-84`, `R-PRX-93`, `R-PRX-94`, `R-PRX-164`, `R-LOG-9`, `R-MET-24`; restated `R-PRX-41`, `R-DLV-26`, `R-DLV-30`, `R-STA-13`, `R-STA-23`, `R-MET-10`; `D-394`).
  Done when: `InMemoryEventStoreTest` and `IngestionTest` show no drop, no echo, no `503` and only `queued`, the tests of the removed rules are gone, and the proxy verify passes.
  Prerequisites: T-458, T-463.
  Outcome: the controller's queue drops, supersedes and echoes nothing and refuses nothing behind the spill; the ingest answers `queued` only; `ItemKind`, `BehindSpillTest`, `StatusCode.BEHIND_SPILL`, the status fields `droppedItems`, `echoedLogouts`, `behindSpill` and `behindSpillItems`, the counters of dropped items and of the items behind the spill, and the outcomes `refused` and `superseded` are gone; `InMemoryEventStoreTest` shows that a logout or deletion drops and echoes nothing, `IngestionTest` that a snapshot behind the spill and a batch behind a queued deletion are `queued`; `EventStoreEquivalenceTest` accepts one difference; `SpillIT` no longer waits for `behindSpill`; the dashboard's and the rules file's panels and alerts for the removed counters go in T-466; proxy verify 3m11s.

- [x] **T-465 Wait at the entry for the updates of the cluster that is not serving.**
  `SwitchEntry` reads that cluster's cut without its incarnation and without matching in-flight attempts (restated `R-PRX-156`).
  Done when: `SwitchEntryTest` and `SourceCutIT` cover both clusters and the proxy verify passes.
  Prerequisites: T-456.
  Outcome: the switch's destination is the cluster that is not serving; its cut is read without an incarnation and with no admissions, and a replaced queue does not refuse it; the cut route accepts a page without an incarnation; a `PARKED` group now blocks every cut, which T-461 had missed; `SourceCutIT` times the page without an incarnation (3-5 ms at 10,000 and 100,000 members on PostgreSQL); proxy verify 209 s.

- [x] **T-466 Show parked groups, receipts and refusals.**
  `R-STA-49` in the status and its page from the node reports; `R-MET-36` in the extension; the rules file and dashboard (`R-MET-25`, `R-MET-26`) without the items behind the spill and with the new gauges and the warning on `reason="serving"`.
  Done when: `StatusResponseTest`, `StatusPageTest`, `ExtensionMetricsTest`, `QueueMetricsTest` and the dashboard and rules test of `R-TST-5` pass, and the root `./mvnw -B verify` passes with its runtime reported.
  Prerequisites: T-462, T-464.
  Outcome: the capture report's outbox summary carries the parked groups with the oldest return, the receipts and the listed attempts, each counted up to one more than the backlog limit; the status's `capture.outbox` adds `parkedGroups`, `oldestParkedAgeMillis`, `receipts` and `listedAttempts`, and the page two columns; the extension's gauges `switchyard_parked_groups`, `switchyard_receipts` and `switchyard_listed_attempts`, and counters `switchyard_crossing_refused_total` (a batch once per reason and item type, registered from the start), `switchyard_settled_total` and `switchyard_released_total`; the dashboard loses the dropped and behind-spill panels and gains a crossings row, the rules lose the behind-spill alerts and gain `SwitchyardServingChangeCrossed` with a promtool fixture; `ExtensionMetricsTest` is `SwitchyardMetricsTest`; root verify 774 s.

## Phase D: proof and documents

- [x] **T-467 Prove final endings end to end.**
  `FinalEndingsIT` on both routes for `R-TST-50`, `R-TST-51` and `R-TST-52`, with a controller restart, the spill, a drain and dead letters; the restated `R-TST-32` in the existing tests.
  Done when: the new tests pass in the default or extended profile as `docs/development/testing.md` decides, and the root `./mvnw -B verify` passes with its runtime reported.
  Prerequisites: T-465, T-466.
  Outcome: `FinalEndingsIT` (16 cases, extended profile, about 6.5 min) cuts the links between the clusters and the controller with a relay (`SwitchyardEnvironment.startWithClusterLinks`) and covers a controller restart, the spill, a drain, dead letters and the direct route; a PAR record ends only when its authorization completes on 26.8, so the single-use case completes a login through it.
  `SpillIT` test 2 asserts the converged state: GREEN learns of BLUE's refusals only once the controller reaches it again (`R-DLV-28`).
  Receipts of earlier cases, such as of a dead letter, may stay (`R-SPI-125`), so the receipt check covers only the case's own crossing.
  Root `./mvnw -B verify` passes in 12 min 35 s.

- [x] **T-468 Update the user documents.**
  The operations guide (`R-DOC-69`, `R-DOC-53`, `R-DOC-55`, the section on a cluster behind its spill folded in), the architecture guide, the reference, the release notes of 0.6.0, the threat model and the examples.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass.
  Prerequisites: T-467.
  Outcome: the operations guide gains "Crossing changes" and "Changes on the cluster that is not serving", which replaces the section on a cluster behind its spill; the outbox sizing names releases and the receipts that stay; the alerts and the dashboard name `SwitchyardServingChangeCrossed` and the Crossings row.
  The architecture guide, the threat model, the reference, the code map, the new-item-type recipe (end, update, covers, replaces) and the release notes of 0.6.0 (final endings, parked changes, `L-41` instead of `L-56`) follow; the 0.3.0 notes link to the new section.

- [x] **T-471 Cut the internals from the operations guide.**
  With the outbox keeping every change until the other cluster applied it, operators no longer need the queue's sizing, the dispatch's internals, the race guard or the cut's mechanics; the guide keeps what operators set and observe, and the architecture guide keeps the internals.
  Without code changes: one diagram in "How Switchyard works"; the queue's sizing reduced to its defaults and volume, and the outbox sized from the metrics instead; "Failed dispatches and resync" folded into dead letters and a short resync; the race guard's waits moved to the dispatch timeout; the outbox, the runbook, the cutover and the route without internal mechanics.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass, and no operator-facing step, option, status field or limitation is lost.
  Prerequisites: T-468.
  Outcome: the operations guide has one diagram, a short section on the controller's queue, the outbox sized from the metrics, failed dispatches as dead letters plus clearing the controller's list, no race guard section (its waits moved to the dispatch timeout and L-55), and a shorter outbox, runbook, cutover and route; the PRFAQ's long-build answer names the outbox; links in the reference, threat model, architecture guide and release notes follow the moved anchors; `dev/ci.sh lint docs` and CheckIds pass.

- [x] **T-469 The maintainer accepts the feature.**
  Present the evidence to the maintainer: the end-to-end results of `R-TST-50` to `R-TST-52`, the cost of the apply's join (`T-458`), and the receipts shrinking by releases during a long recording.
  Turn requested changes into tasks before this one.
  Done when: the maintainer explicitly approves the feature.
  Prerequisites: T-471.
  Outcome: the maintainer accepted the feature on 2026-12-27, after FinalEndingsIT 16/16, the join at 2.3 ms on PostgreSQL and 2.2 ms on H2, and ReleaseTest and ReleaseIT.

- [x] **T-470 Fold into the capability files.**
  Move every new, restated and withdrawn requirement into its capability file, fold the decisions that shaped one requirement into it, close `L-56` and `L-37`, restate `L-41`, revise `D-37` and `D-366`, supersede `D-55`, `D-381`, `D-226` and the echo of `D-46` and `D-221`, update the roadmap and `docs/feedback.md`, and freeze the spec, plan and tasks.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass.
  Prerequisites: T-469 and all other tasks.
  Outcome: 040's requirements and their decisions are in their capability files; a hunt against the code also withdrew or restated what 031 and 040 had made obsolete there, such as the ingest's `BEHIND_SPILL` and echo answers, the lost-batch counter, the controller's drops and the logout-emptied batch, and superseded `D-37`, `D-301` and `D-304` in the log; `L-43` restated, as 040 already locks a single-use key's stripe and only a stall between the deadline check and that lock remains; the failed-batch list is left for 041.
