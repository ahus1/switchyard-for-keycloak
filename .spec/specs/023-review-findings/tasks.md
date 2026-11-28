# 023 Findings of the code review: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the extension's fixes first, then the proxy's, then the missing tests and the closing review.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
Each task updates the docs that describe what it changes, in the same commit, and a change that operators notice adds its line to the release notes of 0.3.0.
Each test that a task adds is shown failing once against the code without the fix, as `R-TST-11` … `R-TST-17` ask for the new tests.
The tasks of the extension and of the end-to-end tests run in the main loop, as they depend on Keycloak's internals; the proxy's tasks T-260 … T-264 may go to Sonnet sub-agents, T-262, T-263 and T-264 in parallel with each other and with T-260, as they touch other classes.

## Handover

T-260, T-262, T-263 and T-264 are done: the clocks gate the wake and the cutover at 2 seconds; a proxy without a state file freezes until the first capture reports; forms without a length are read and a disconnected hold frees its slot, while its registration on the batch stays until the batch ends, for T-266's limitation; the advice counts its backlog from `TargetStats`, and the spill keeps a 16 MiB headroom for its read-back.
T-261 is done: one cutover request at a time, and a cleared timeline keeps the drain's entry.
T-265 is done: each new test failed once against the change it guards; the multi-node race test takes BLUE's database as its oracle instead of the `seqId`s (`D-277`).
T-266 is done: the decision log, `L-42`, the threat model, the PRFAQ's preconditions, the roadmap and the pitfalls are current.
All tasks are done, and the feature is accepted.

## Tasks

- [x] **T-257 The apply's fence.**
  `WireHeaders.APPLY_BY`; the row locks in ID order and the deadline in `ApplyResource.applyBatch`, with the `503` `apply_too_late` and its `WARN` line; the header and the retry in `Deliverer` (`R-DLV-18`, `D-265`); the operations guide on the clocks, the architecture guide's section on delivery, the reference's code, and the release notes' Fixes and Upgrading lines.
  Done when: the plan's `ApplyIT` and `DeliveryTest` cases for `R-DLV-18` pass, and the full verify is green.

- [x] **T-258 Cleared user fields and replaced session notes.**
  `UserWriter.scalars` and the check of every nullable field of `UserUpsert` and `FederatedUserUpsert` against `SnapshotReader` (`R-APL-30`, `D-266`); `SessionWriter`'s notes, actions and redirect URIs (`R-APL-31`, `D-268`), after listing in the plan the notes that Keycloak sets on the target alone, if any.
  Prerequisites: T-257, as both change `ApplyResource`'s callers.
  Done when: the plan's `ApplyIT` cases for `R-APL-30` and `R-APL-31` pass, and the full verify is green.

- [x] **T-259 The client's own consent and the resync's timeout.**
  `ConsentSnapshot.clientGranted`, the reader and the writer (`R-SPI-71`, `D-267`); `Dispatcher.resync` with the dispatch timeout and its `502` (`R-RSY-10`, `D-269`).
  Prerequisites: T-258.
  Done when: the plan's `ApplyIT` case for `R-SPI-71` and `ResyncIT` case for `R-RSY-10` pass, and the full verify is green.

- [x] **T-260 The clocks gate the wake and the cutover.**
  `Preflight.CLOCK_TOLERANCE_MILLIS` at 2 seconds, `refuseBlockingChecks` with `CLOCK_DIFFERS`, and the advice's blocker (`R-PRE-17`, `D-276`); the reference's code and the operations guide.
  Done when: the plan's `PreflightTest`, `CutoverTest` and `AdviceTest` cases for `R-PRE-17` pass, and the full verify is green.

- [x] **T-261 One cutover request at a time, and the cleared timeline.**
  The refusals `ENTRY_STEP_RUNNING` and `MODE_CHANGED_CONCURRENTLY`, the order of `changeMode` and `endEntry`, and the preflight before the refusals (`R-PRX-101`, `R-DLV-19`, `R-PRX-104`, `D-271`); `State.cleared` keeps the drain's entry (`R-STA-24`, `D-272`); the reference's code.
  Prerequisites: T-260, as both change `ManagementRoutes.changeMode`.
  Done when: the plan's `CutoverTest` cases for `R-PRX-101`, `R-DLV-19`, `R-PRX-104` and `R-STA-24` pass, and the full verify is green.

- [x] **T-262 The startup freeze.**
  `CaptureMonitor`'s first round, `WriteGate` and `ProxyReadiness` without a state file (`R-PRX-100`, `D-270`); the architecture guide's section on the freeze and the reference's readiness.
  Done when: the plan's `CaptureAdoptionTest` and `WriteGateTest` cases pass, and the full verify is green.

- [x] **T-263 Forms without a length, and held requests that disconnect.**
  `readForm` over HTTP/2 and chunked HTTP/1.1 (`R-PRX-103`, `D-274`); the hold's cancellation on a closed connection (`R-PRX-98`), and whether the cancellation also removes the batch's registration, for the plan's last risk.
  Done when: the plan's `HoldTest` and `RequestHoldTest` cases pass, and the full verify is green.

- [x] **T-264 The advice's backlog and the spill's accounting.**
  `Ingestion.backlog` from `TargetStats` (`R-PRX-102`, `D-275`); the admission's headroom, the reader's refill and the retried deletes (`R-PRX-105`, `D-273`); the architecture guide's section on the spill and the reference's admission.
  Done when: the plan's `AdviceTest`, `IngestionTest`, `SpillTest` and `SegmentFilesTest` cases pass, and the full verify is green.

- [x] **T-265 The missing tests.**
  `DrainingIT`, `MultiNodeIT`, `FlowsIT`, the read-back's order, `EventStoreEquivalenceTest`, `RequestHoldTest` and `ApplyIT` as the plan lists them (`R-TST-11` … `R-TST-17`).
  Prerequisites: T-257, for the order of applies that `R-TST-12` and `R-TST-15` check.
  Done when: each new test passes, failed once against the change it is meant to catch, and the full verify is green.

- [x] **T-266 Closing review.**
  The decisions `D-265` … `D-277` and the amendment of `DV-2` in the decision log; the review of the living documents against the feature's commits, including a limitation for the hold's registrations if T-263 did not remove them, and `docs/feedback.md` for the clocks' tolerance.
  Prerequisites: T-257 … T-265.
  Done when: `dev/ci.sh docs lint` passes, and the spec, plan and tasks are accepted with all tasks done.
