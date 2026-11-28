# 024 Findings of the security review: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the spill's summary first, as the shutdown's report and the failed batches build on the store it changes, then the other fixes, and the closing review.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
Each task updates the docs that describe what it changes, in the same commit, and a change that operators notice adds its line to the release notes of 0.3.0.
Each test that a task adds for a fix is shown failing once against the code without the fix.
The proxy's tasks may go to Sonnet sub-agents; T-267 … T-270 run one after another, as they all change `InMemoryEventStore` or its oracle, while T-271 and T-272 touch other files and may run in parallel with them.
The end-to-end change of `FederatedUsersIT` in T-268 runs in the main loop.

## Handover

The tasks are approved.
T-272 is done: the operations guide sizes the heap at about 1.6 times `switchyard.queue.memory-size` per cluster.
T-267 is done: the spill keeps counters and the headers of its first two unread records, and a record's header carries its size and time of acceptance as associated data.
T-271 is done: a node's report removes the stale reports of its cluster, and reading the status changes nothing.
T-268 is done: the shutdown logs one line per cluster with counts, and the store no longer lists `seqId`s.
T-269 is done: each cluster keeps its latest 100 failed batches, and `POST /q/switchyard/queue/failed/clear` or a purge clears them; `TargetStats` also carries `failedOpen`, the open count that the verdict and the advice read, which the plan does not name, so T-273 folds it into `D-283`.
T-270 is done: the store's entry counts the failed attempts of its batch, `Deliverer` keeps no map per batch, and `Ingestion` counts the synchronous deliveries per target; `hasOpen` stays only as the oracle's private method, which its `blocking` uses.
The maintainer decided that the shutdown line keeps its remedy for parked keys, as a resync from the cluster behind its spill could overwrite the serving cluster's newer changes; instead, the operations guide advises not to change that cluster directly while it is behind its spill.
T-273 is done: the requirements and decisions are folded into the capability files, `TM-6` names the new bounds, the record's layout in `R-PRX-68` and `R-PRX-76` is current, and the operations guide, the release notes, the PRFAQ, the feedback page and the roadmap are reviewed.
All tasks are done, and the feature is accepted.

## Tasks

- [x] **T-267 The spill's summary and the record's header.**
  `SpillCipher`'s header with the size and the time of acceptance as associated data, and `SegmentFiles.Reader.peek()` (`D-280`); `Spill` without `Spilled` and its map, with the counters, `head` and `next`, `BatchWork` with the time of acceptance, and the stats, the purge's range, `readBackFits` and the read-back's check from them (`R-PRX-106`, `D-279`); `spillReport` keeps working from the summary until T-268 replaces it; the architecture guide's section on the spill, and the release notes' Fixes line.
  Done when: the plan's `SegmentFilesTest` and `SpillTest` cases for `R-PRX-106` pass, including the peek's race, and the full verify is green.

- [x] **T-268 The shutdown's report from counters, without the lists of `seqId`s.**
  `discardReport` instead of `spillReport`, and `ShutdownReport` with one `WARN` line per target (`R-DLV-9`, `R-DLV-10`, `R-PRX-52`, `D-286`); `pendingSeqIds` and `inFlightSeqIds` go from the store, the oracle and the tests, and `EventStoreEquivalenceTest` tracks its claims (`D-281`); `FederatedUsersIT` checks the counts and resyncs by the user's ID; the operations guide's shutdown line and resync runbook, the reference's log line, `L-4`, and the release notes' Upgrading line.
  Prerequisites: T-267, as the report reads the spill's summary.
  Done when: the plan's `ShutdownReportTest` and `FederatedUsersIT` cases pass, no main or test code calls the dropped methods, and the full verify is green.

- [x] **T-269 The bounded list of failed batches and its clearing.**
  `Queue.failed` as a deque of 100 with `failedOmitted` and `failedTotal`, filled by one method from the three sources (`R-STA-25`, `D-282`); `TargetStats.failedOmitted`, `StatusResponse.failedBatchesOmitted`, and the open count in the verdict, the advice and the status page's problem note (`D-283`); `clearFailed` and `POST /q/switchyard/queue/failed/clear` with its log line (`R-PRX-107`, `R-LOG-1`, `D-285`); the purge's clearing and `failedBatches` in `Purged`, `PurgeResponse` and its log line (`R-PRX-37`); the oracle's bound and clearing (`D-284`); the reference's endpoint, fields and purge answer, the operations guide's failed dispatches and runbook, and the release notes' Highlights, Fixes and Upgrading lines.
  Prerequisites: T-268, as both change the store and its oracle.
  Done when: the plan's `InMemoryEventStoreTest`, `PurgeTest`, `FailedClearTest`, `AdviceTest`, `StatusTest` and `EventStoreEquivalenceTest` cases for `R-STA-25`, `R-PRX-107` and `R-PRX-37` pass, and the full verify is green.

- [x] **T-270 The failed attempts in the entry, and the state that only tests read.**
  `Entry`'s count of failed attempts, `release` that adds one, `QueuedBatch.failedAttempts`, and `Deliverer`'s backoff from it without its map (`R-PRX-108`, `D-287`); `Ingestion`'s count per target instead of `synchronous`, without `synchronousSeqIds`, and `SwitchyardEventStore` without `hasOpen` (`D-290`); the release notes' Fixes line.
  Prerequisites: T-269, as both change the store.
  Done when: the plan's `DeliveryTest` and `InMemoryEventStoreTest` cases for `R-PRX-108` pass, `Deliverer` holds no map per batch, no code calls the dropped methods, and the full verify is green.

- [x] **T-271 The node reports removed on arrival.**
  `NodeReports.put` removes the reports of gone nodes of the reporting node's cluster, with the log line, and `summary` only reads (`R-STA-26`, `D-288`); the release notes' Fixes line.
  Done when: the plan's `NodeReportsTest` cases pass, and the full verify is green.

- [x] **T-272 The proxy's heap.**
  The operations guide's heap sizing from about 1.6 times `switchyard.queue.memory-size` per cluster plus 40 MB, about 290 MB with the defaults (`R-DOC-52`, `D-289`), and the release notes' Upgrading line.
  Done when: `dev/ci.sh docs lint` passes.

- [x] **T-273 Closing review.**
  The requirements and their decisions folded into the capability files, as the spec's section on restated requirements lists them (`D-278`); `TM-6` in the threat model with the bounds of the fixes; the review of the living documents against the feature's commits, including whether the remedy of `R-DLV-9` and the operations guide names a resync from the behind cluster for parked keys, as a new clone discards that cluster's own changes, with a stop to ask if it needs a change of the spec; and each of `D-279` … `D-290` folded into the requirement it shaped, as its why and alternatives, with a row in the decision log only for one that spans requirements or features.
  Prerequisites: T-267 … T-272.
  Done when: `dev/ci.sh docs lint` passes, and the spec, plan and tasks are accepted with all tasks done.
