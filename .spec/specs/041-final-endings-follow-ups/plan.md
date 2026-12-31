# 041 Follow-ups of final endings: technical plan

Status: accepted; frozen.

This plan implements the [accepted specification](spec.md) within the rules of the [constitution](../../constitution.md).
The controller drops its list of failed batches and refuses by a watermark it shares with a check of its own; the extensions settle updates by later updates, retry missing references, and stop sending while the controller's queue is full.

## Spec changes

Proposed for the maintainer's approval; the last task moves them into the capability files with the spec's own.

- **R-SPI-127** (restated) the clause for a synchronous answer reads: WHEN the controller forwards a batch during a cutover (`C-8`) and the target answers `missing_reference`, THE controller SHALL answer the source `queued` and report the outcome with the code by the call of outcomes, as for a forwarded `CROSSING_CHANGE`, and THE SPI SHALL retry the group the same way.
  Why: the forwarded answer then needs no new `DeliveryOutcome` and no second mapping in the extension; the source already waits for the outcome of a `queued` answer, and the call follows within the delivery (`D-395`).
  `R-TST-53`'s "the answer forwarded during a cutover starts the same retry" stays, and is verified through that call.
- The "Still open" of `A-107` reads: the plan checks that the outbox's queries of the catch-up and of settling at recording use their indexes and keep their cost per call as the outbox grows from 10,000 to 1,000,000 entries; a comparison of catch-up times with and without the spill is not made, as a backlog of several times `memory-size` with two nodes per cluster is no realistic production setup (user input, `D-405`).
- **R-TST-54** and **R-TST-53** (restated) "the tests SHALL show" covers unit tests as well as end-to-end tests; each behaviour is shown where it is deterministic, and the end-to-end tests show only what needs two running clusters (user input, `D-406`).

## Versions

Keycloak 26.6, 26.7 and 26.8 as in 031; no new dependency.
No schema change: the retry of a missing reference uses the retry columns of `SWITCHYARD_DISPATCH` that a failed group already uses, the warning once per group and the controller's gate are held in memory, and settling updates uses the existing settle and mark of 040.
`SwitchyardBatch.SCHEMA_VERSION` rises from 5 to 6 for `R-WIRE-20` and `R-WIRE-21`, without compatibility for version 5.
The release notes go into `docs/release-notes/0.7.0.md`, the next version.

## Design

### Removing the list of failed batches (`R-STA-50`, `R-PRX-107`, `R-PRX-37`, `R-PRX-108`)

- `InMemoryEventStore.Queue` loses `failed`, `fail` and `clearFailed`; the store loses `failed(target)`, `clearFailed(target)` and the listeners of `onWriteFailed`, and `Purged` loses `failedBatches`.
- `ManagementRoutes` loses the route `POST /q/switchyard/queue/failed/clear`, so a request gets the router's `404`, and the verdict `FAILED_BATCHES`; `StatusResponse.Target` loses `failedBatches` and `failedBatchesOmitted`, `StatusPage` its notice, and `StatusCode` the code.
- `FailedBatch` stays only to format the diagnostics of the `ERROR` line of a `422` and an expiry; nothing keeps it.
- The counters `failed` and `rejected` of `TargetStats` and `QueueMetrics` stay.
- Tests: `FailedClearTest` goes; `InMemoryEventStoreTest`, `EventStoreEquivalenceTest`, `StatusTest`, `AdviceTest` and `PurgeTest` drop their checks of the list; `ManagementRoutesTest` checks the `404`.

### Every way out of the queue as failed (resolves `A-105`)

Each way a batch leaves the controller's queue, checked against `R-DLV-32`:

| Way out | Today | After 041 |
|---|---|---|
| `422` not applicable (`Deliverer.finish`) | `store.complete(FAILED)` → `ledger.fail` → negative outcome, dead letter at the source | unchanged |
| expiry after `max-retry-time` (`InMemoryEventStore.expire`, `end`) | `ledger.fail("expired")` → negative outcome | unchanged, without the list |
| `409 CROSSING_CHANGE` | `store.returned` → `ledger.returned` → the source decides (`R-SPI-122`) | unchanged |
| `409 missing_reference` | retried in the lane as an unknown `409` | `store.returned` with the code → the source retries (`R-DLV-35`) |
| spill write failure | `ledger.spillWriteFailed` → retryable outcome, and the list | retryable outcome only |
| purge, end of the epoch | `ledger.abandon`, no negative outcome | unchanged: not a failure; the source sends again when it reschedules the stranded group (`R-SPI-117`), and the cuts count it until then |
| call of outcomes refused with `400`/`404` | dropped | unchanged: the attempt stays open at the source, which `QueueRecovery` reschedules (`R-SPI-117`) |

No way out keeps a failure only in the list, so `A-105` holds.

### Settling updates at recording (`R-SPI-123`, `R-SPI-83`, resolves `A-106`)

- `Settling.atRecording` takes every item whose kind is in `CrossingRefusals.UPDATES` as well as the ends, so `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `SESSION_SYNC` and `SINGLE_USE_PUT` settle the earlier obligations they replace through `DispatchStore.replaceable` and `settleReplaced`, dead letters included, and mark those with an open send.
- `CrossingRefusals.replaces` matches an update only to an obligation of the same user (either user kind), or the same session in the same form, or the same single-use key; sealed kinds such as `TOKEN_REVOKE` are not in `UPDATES`, so they are never settled.
- The send reads the user at send time and picks `USER_UPSERT`, `FEDERATED_USER_UPSERT` or no item (`R-SPI-24`), so a user obligation of either kind carries what the earlier one would; this resolves `A-106`.
- One difference from the apply: an obligation whose form cannot be read counts as the same session for a refusal (`sameForm`), which errs on refusing; settling at recording errs the other way and keeps it (`D-403`).

### Missing references (`R-APL-7`, `R-SPI-127`, `R-DLV-35`, `R-WIRE-20`, `R-MET-37`)

- **Common.** A record `MissingReference(kind, name)` with an enum of kinds: `USER`, `REALM_ROLE`, `CLIENT`, `CLIENT_ROLE`, `GROUP`, `ORGANIZATION`, `ORGANIZATION_GROUP`, `CLIENT_SCOPE`, `IDENTITY_PROVIDER`, `USER_FEDERATION_PROVIDER`.
  The apply's refusal body `MissingReference.Refusal(error = "missing_reference", item, kind, name)`, where `item` names the item as a `422` does; `WireCodes.APPLY` gains the code; `ObligationOutcomes.Failure` gains an optional `missing` with kind and name.
- **Writers.** `MissingReferenceException extends NotApplicableException` with the `MissingReference`; thrown at each site that lacks an object today: `SessionWriter` (user, client), `UserWriter` (federation provider, realm role, client role, client, group, identity provider, organization group, organization, client scope), `FederatedUserWriter` (provider missing), `VerifiableCredentialWriter` (client scope), `BatchApplier` (client, user).
  The other throws, such as no username, a username or email of another user and a user of another provider, stay `NotApplicableException`.
- **Apply.** `ApplyResource.Refusal.of` maps the subtype to `409` with the body above, after the rollback, and counts it by kind (`switchyard.apply.missing.references`, tag `kind`).
- **Controller.** `Deliverer.finish` reads the `error` of a `409`: `CROSSING_CHANGE` as today, `missing_reference` calls `store.returned(seqId, missing)`, which leaves the lane at once and reports the outcome with the code through `OutcomeLedger.returned`; it is neither delivered nor failed, and the version header is recorded as for `200` and `422`.
  A forwarded batch answers `queued` and its outcome follows by the call (`D-395`).
- **Source.** `Dispatcher` parses the direct `409 missing_reference` as a known answer, and `GroupDispatch` takes it, from either route, as a failure that retries with the backoff of `R-SPI-80` and the retry time of `R-SPI-81`, below the rank of a returned crossing, so a batch refused for both settles by `R-SPI-122`.
  It logs `WARN` once per group and node, with realm, kind, name, the cluster that lacks it and the advice to make both clusters agree, remembered in a bounded in-memory set of group IDs (`D-397`), and counts the retry (`switchyard.outbox.missing.reference.retries`).
  After `outbox-max-retry-time` the group becomes a dead letter with the reason, as any failure.

### Second deadline check (`R-APL-45`, closes `L-43`)

`ApplyResource`'s guarded work checks the deadline again between `lockKeys`, which takes the single-use stripes last, and `ReceiptGate.admit`, and refuses with the same `TooLate`, which answers `503 apply_too_late` and rolls back.
`ApplyResourceTest` stalls the thread after the stripe lock with a test hook and sees the refusal; no receipt and no write remain.

### The controller's admission (`R-DLV-36`, `R-DLV-37`, `R-DLV-10`, `R-STA-51`, `R-MET-38`)

- `InMemoryEventStore.Queue` keeps `refusing` and `refusingSince`, set under the store's lock at the first refusal for room, and cleared by the first admission or check that finds the queue's bytes below three quarters of the limit in force at that moment; a purge, which empties the queue, and a restart, which starts with an empty store, clear it.
  `accepting(target)` is `!refusing && !writerBehind`; the spill writer's backlog of `R-PRX-86` refuses with the same answer without touching `refusing`.
- A batch larger than the limit in force, less the read-back reserve while the target may spill, is refused before the room check with a new `Rejection.TOO_LARGE`, answered `413 BATCH_TOO_LARGE` with the size, the option and its value; it neither sets `refusing` nor counts as `rejected`, and logs `WARN` once per target until the limit changes (`D-402`).
- `Ingestion` replaces its `WARN`/`INFO` pair with a period per target: one `INFO` line at the first refusal after a quiet interval of `R-STA-45`, `DEBUG` for each change within it, and one `INFO` line with the duration and the count once a whole interval passed without a refusal, judged by a Vert.x timer of one second (`D-400`).
- `QueueMetrics` registers `switchyard.queue.accepting` per target, `1` or `0`.
- `StatusResponse.Target` gains `admission` (`ACCEPTING` or `REFUSING`), `refusingSince` and `lastRefusal`; the verdict shows `QUEUE_FULL` as a warning while refusing, as `BACKLOG_TOO_LARGE` shows; the page shows the state, and while accepting a note when `lastRefusal` falls within the interval.

### Rates (`R-STA-52`)

The timer of the admission samples, per target, the counters `switchyard.queue.received{outcome=accepted}` and `switchyard.delivery.attempts{outcome=delivered}` into a ring that covers the interval of `R-STA-45` (`NodeReports.window`), and the status shows the two rates per second over the oldest and newest samples, or `UNKNOWN` with fewer than two; a purge and a start clear the ring.
The page shows them next to the queue's size.

### The check route (`R-PRX-167`, `R-WIRE-21`)

- `GET /q/switchyard/admission?source=BLUE`, authenticated by `BearerAuth` as `/q/switchyard/events`, answers `200` with `Admission(accepting, peerReady)`, where `accepting` is the store's `accepting(source.peer())` and `peerReady` the delivery worker's readiness of the peer (`R-DLV-11`); it reads no body, stores nothing and counts nothing.
- `OutcomeCallbacks.pass` sets `ObligationOutcomes.accepting` from the same store call when it builds each call.

### The extension's gate on the proxy route (`R-SPI-128`, `R-SPI-81`)

- `ControllerReadiness`, beside `PeerReadiness`, keeps the last check's `accepting` and `peerReady`, runs one check at a time per node on the thread `switchyard-controller-check` with the backoff of `R-SPI-80` from 100 ms to a minute, and notifies listeners when `accepting` turns true; `Dispatcher` owns it as it owns `PeerReadiness`.
- `Dispatcher.send` on the proxy route returns "waits" without a request while `accepting` is false; `Dispatcher.release` on the proxy route waits only while `peerReady` is false.
- A `503 QUEUE_FULL` or a send without an answer closes the gate, resets `proxyReadySince`, which restarts the retry time, and starts the backoff; a `413 BATCH_TOO_LARGE` is a failure of the group and leaves the gate open.
  An answer to a node report sets nothing in the gate.
- `Replication`'s candidates return no page while the proxy route's gate is closed, and the gate's listener wakes the relay, as `PeerReadiness.onReady` does.
- `OutcomeResource.handle` starts a check at once when `accepting` is true in the call, and never opens the gate itself.

### Switch refused while the queue refuses (`R-PRX-168`)

`ManagementRoutes.enterEntryStep` asks `store.accepting(target)` for a request without `force` after the established epoch and before `BACKLOG_TOO_OLD`, and refuses with `409 QUEUE_FULL` naming the target; traffic stays.

### Spill off by default (`R-CFG-16`, `R-PRX-75`, `R-PRX-72`, `R-DOC-72`)

- `SwitchyardConfig.Queue.spillDirectory()` becomes an `Optional<String>` without default; `SpillDirectory` keeps its start log line of which limit applies.
- The Dockerfile drops `SWITCHYARD_QUEUE_SPILL_DIRECTORY` and the copied directory; `examples/kubernetes/controller.yaml` drops the volume and its mount.
- `switchyard-proxy/src/test/resources/application.properties` drops `target/spill`; the unit tests that spill set it in their profile; `SpillIT` and `SwitchyardEnvironment` set it where a test forces the spill; `dev/ShutdownDefaultsCheck.java` keeps its explicit directory.

### Sandbox databases (`R-SBX-33`)

- `SandboxAddress` gains `blueDatabasePort()` and `greenDatabasePort()`, the eleventh and twelfth port after the public port.
- `SwitchyardEnvironment.startDatabase` binds them with `sandbox.binding` in sandbox mode, as the sandbox binds its other ports; `cloneBlueDatabase` restores into the same `GREEN` container, so the port stays.
- `Secrets.sandbox` returns a fixed database password on loopback; `SandboxMain.writeEnvFile` writes `SWITCHYARD_BLUE_JDBC_URL` and `SWITCHYARD_GREEN_JDBC_URL`.
- The end-to-end tests keep random ports and generated passwords.

### Tests that used the list (`R-TST-53`)

`SwitchRecoveryIT` replaces the requeue and `clearFailed` with a further change on `GREEN` that settles the dead letter, `DrainingIT` reads the dead letter from the source's outbox, and `ControllerNode.clearFailed` goes.

## Decisions

- **D-395** A forwarded `missing_reference` answers `queued`, and the outcome follows by the call of outcomes.
  Why: the same path as a forwarded `CROSSING_CHANGE`, so `DeliveryOutcome` and `IngestResponse` keep their values and the extension has one mapping.
  Why it tests well: a queued batch needs the path through the call anyway, so the source has one input to test, and each step on the controller is tested on its own (user input).
  Alternatives rejected: an outcome `returned` with the code in `IngestResponse`, which adds a second path to the same retry.
  Revisit: if the outcome call's delay shows in the cutover's latency.
- **D-396** A missing reference is a subtype of `NotApplicableException` with the kind and name, answered `409` with the error `missing_reference`, told from `CROSSING_CHANGE` by the body.
  Why: the writers already throw at each missing object, and the controller already reads the body of a `409`.
  Alternatives rejected: a status code of its own, such as `424`, which proxies in front of Keycloak may not pass through unchanged.
  Revisit: none.
- **D-397** The warning of a missing reference is logged once per group and node, from a bounded in-memory set.
  Why: a column of its own needs a schema change for a log line; a second node or a restart logs it once more, which is harmless.
  Alternatives rejected: logging every retry, which repeats every backoff for an hour.
  Revisit: if operators see the line too often across nodes.
- **D-398** The gate of the proxy route is `ControllerReadiness` per node, probing `GET /q/switchyard/admission`.
  Why: it mirrors `PeerReadiness` of `R-SPI-126`, and a `GET` without a body costs the controller one store read.
  Alternatives rejected: a gate shared through the database (rejected by the spec).
  Revisit: none.
- **D-399** The admission state is a flag in the store's queue, judged under its lock at each admission and check against the limit at that moment.
  Why: one lock already orders admissions; a purge and a restart clear it without a reset of their own (`R-DLV-36`).
  Revisit: none.
- **D-400** The refusal periods of `R-DLV-10` and the rates of `R-STA-52` share one Vert.x timer of a second per controller.
  Why: a period ends without any ingest or check, so it needs a clock; one timer serves both.
  Revisit: none.
- **D-401** The rates come from samples of the existing counters, cleared at a purge and a start.
  Why: no counter of its own; the window is the one of `R-STA-45`.
  Revisit: none.
- **D-402** A batch above the limit in force is judged before the room and refused with `413 BATCH_TOO_LARGE`; the extension treats it as a failure of the group.
  Why: `R-DLV-37`; a `413` is the status for a body too large, and the extension leaves its gate open for any code but `QUEUE_FULL`.
  Revisit: none.
- **D-403** Settling at recording keeps an obligation whose session form cannot be read.
  Why: the apply errs on refusing, settling errs on sending; a form that cannot be read is a corrupt row, which the dead letter shows.
  Revisit: none.
- **D-404** The spill directory has no default; tests that spill set it.
  Why: `R-CFG-16`.
  Revisit: with the later feature that removes the spill.
- **D-405** `A-107` is checked by `RecoveryCostIT` on PostgreSQL, not by timing a catch-up end to end: each query that the catch-up and settling run is read with `EXPLAIN` at 10,000 and 1,000,000 entries, must use its index, and must not grow with the outbox beyond the rows it returns.
  Why: a slow catch-up in production would come from a query that scans the outbox, such as a missing index, which grows with the backlog; a run of two clusters with a backlog of several times `memory-size` is no realistic setup, slow and brittle, and its time says little about production (user input).
  The new hot path is settling at recording, which now runs for every `USER_UPSERT` and `SESSION_SYNC`, so every login reads `DispatchStore.replaceable` by owner key.
  Alternatives rejected: `CatchUpIT` comparing catch-up times with and without the spill.
  Revisit: if operators report a catch-up that takes much longer than the outage.
- **D-406** Behaviour is verified by deterministic unit tests wherever it can be; end-to-end tests cover only what needs two running clusters, and add no environment start of their own where an existing test class can carry the case; an existing end-to-end test moves to unit tests only where that saves time, and a unit test does not repeat what a needed end-to-end test shows.
  Why: end-to-end tests are slow and brittle, and a duplicate costs upkeep without finding more (user input).
  Revisit: none.

## Requirement → verification mapping

Unit tests carry the behaviour (`D-406`), and an end-to-end test moves to them only where that saves time; a unit test does not repeat what an end-to-end test that is needed anyway already shows.
The clocks, timers and HTTP clients they need are injected, as `GroupDispatchTest` and `PeerReadinessTest` already do, so no test sleeps.
The end-to-end tests are listed last, each with what only it can show.

| Requirement | Verified by |
|---|---|
| `R-STA-50`, `R-STA-1`, `R-STA-23`, `R-STA-25`, `R-PRX-107`, `R-PRX-37`, `R-PRX-108` | `InMemoryEventStoreTest`, `StatusTest`, `PurgeTest`, `ManagementRoutesTest` (`404` of the clearing route, no verdict `FAILED_BATCHES`) |
| `A-105` | `DelivererTest`, `OutcomeLedgerTest`: each way out of the table |
| `R-SPI-123`, `R-SPI-83`, `A-106` | `SettleTest`, `WriterCaptureTest`: an update settles a dead letter and an unsent obligation of the same user or session, marks an open send, keeps the other form, a sealed kind and an unreadable form |
| `R-APL-7`, `R-WIRE-20`, `R-MET-37` | `ExtensionMetricsTest` for the counter; `WireContractTest`; `ApplyIT` for the `409` with kind and name and the rollback, for each kind, including a missing user for a session, as the writers look objects up in Keycloak's models, which only a running Keycloak of each supported version has |
| `R-DLV-35`, `R-DLV-5`, `R-DLV-4` | `DelivererTest`: `missing_reference` leaves the lane, reported with the code, neither delivered nor failed; `OutcomeLedgerTest`: the call carries the code, kind and name; `IngestionTest`: a forward answers `queued` and its outcome follows by the call (`D-395`) |
| `R-SPI-127`, `R-SPI-81` | `GroupDispatchTest` with a fake clock: retry with backoff and retry time, `WARN` once, dead letter after the limit, crossing first, the same retry from an outcome call and from a direct answer; a session group retrying behind its user's group, and a later group of the same user settling the retrying one |
| `R-APL-45`, `L-43` | `ApplyResourceTest` with a hook after the stripe lock that moves the clock past the deadline |
| `R-DLV-36`, `R-DLV-37`, `R-DLV-10`, `R-MET-38` | `InMemoryEventStoreTest`: the watermark, the limit at the moment, a purge, the writer's backlog, `TOO_LARGE`; `IngestionTest` with a fake clock: the `INFO` lines per period, `413`; `QueueMetricsTest` |
| `R-PRX-167`, `R-WIRE-21` | `ManagementRoutesTest`: the check route, its authentication, no side effect; `OutcomeCallbacksTest` for the flag |
| `R-SPI-128` | `ControllerReadinessTest` with a fake probe and clock: one check per backoff, a check at once on an accepting call and none on a refusing one, only a check opens, releases gated on the peer only; `DispatcherTest` for `QUEUE_FULL`, no answer and `413`; `ReplicationTest`: no candidates read while closed, a wake on opening, a node whose first due group another node holds |
| `R-PRX-168` | `CutoverTest`: `409 QUEUE_FULL` before `BACKLOG_TOO_OLD`, traffic unchanged; a forced switch goes |
| `R-STA-51`, `R-STA-52` | `StatusTest`, `StatusPageTest`, `RatesTest` with a fake clock |
| `R-MET-22` | the rules test of `R-TST-5` (`MetricsIT`, unchanged), `dev/promtool.sh` (`queue.test.yaml`: a short burst of refusals raises no alert, refusals for 5 minutes a warning) |
| `R-CFG-16`, `R-PRX-75`, `R-PRX-72` | `SpillDirectoryTest`: no spill without a directory, the start line; `SpillIT` with its own directory |
| `A-107`, scaling | `RecoveryCostIT` (`D-405`): `replaceable` by owner key at recording, the due scan with retrying groups and dead letters, and the claim, each with `EXPLAIN` at 10,000 and 1,000,000 entries |
| `R-SBX-33` | a sandbox run: the ports, the env file, a restart and a clone |
| `R-DOC-70`, `R-DOC-71`, `R-DOC-72`, `R-DOC-55`, `R-DOC-26` | review of the guides; `dev/ci.sh docs` |

End-to-end, in existing classes where they fit (`R-TST-53`, `R-TST-54`):

- `FinalEndingsIT`, on the proxy route only: a user change naming a role made on `BLUE` only applies once the role is created on `GREEN`; a later update settling a dead letter is shown by `SwitchRecoveryIT` alone.
  Only two clusters show that the writers, the apply's answer, the controller and the source's retry fit together; the proxy route passes all of them, and `DispatcherTest` covers the direct route's answer.
- `SwitchRecoveryIT`: the replay after a lost confirmation repaired by a further change, without a requeue.
- `SpillIT` or a new `QueueFullIT`, whichever starts fewer environments: with a small `memory-size` and the other cluster stopped, the queue refuses, the source's outbox keeps the changes without uploading them again, and once the cluster is back everything is delivered; the switch's refusal and the status stay in `ManagementRoutesTest` and `StatusTest`, which show them fully.
  Only a running controller and extension show that the gate, the check route and the outcome calls close and reopen the loop.

The forward during a cutover, the dead letter after the retry time, a batch too large and the watermark's numbers stay in unit tests.

Existing end-to-end tests that 041 touches:

- `DrainingIT`'s scenario step 7, a delivery that keeps failing until its dead letter is requeued, goes: it read `failedBatches`, and each of its links has a unit test, the give-up and its `ERROR` line in `DeliveryTest`, the negative outcome in `OutcomeLedgerTest`, the dead letter in `GroupDispatchTest`, the dead letter holding the closing step in `SourceCutCheckTest`, and the requeue in `OutboxResourceTest`; the capability files' mappings for `R-DLV-5`, `R-DLV-32`, `R-PRX-159` and `R-LOG-13` drop `DrainingIT` (`D-406`).
- `ApplyIT`'s test of missing references expects `409` with the kind and name; the email of another user stays `422`.
- `WriterBoundaryIT`'s rejected later item expects `409`, as it names a missing role; what it shows, the transaction's boundary on a real database, stays an end-to-end test.
- `SwitchRecoveryIT`'s replay keeps its lock and its restart, which only a running pair shows; its repair by a requeue and `clearFailed` becomes a further change on `GREEN`.

## Documents to update

- `docs/operations.md`: a failed change as a dead letter at its source; missing references and the log line; a full queue, `REFUSING`, rates, `QUEUE_FULL` for a switch, dead letters only an hour after a catch-up; the spill in a section of its own; the counters after a restart; drop the list and its clearing.
- `docs/architecture.md`: settling by updates, missing references, the gate of the proxy route, the watermark, the spill as an option.
- `docs/reference.md`: `missing_reference`, `BATCH_TOO_LARGE`, the check route, the status fields, the metrics, the spill option's empty default; drop `FAILED_BATCHES`, `failedBatches` and the clearing route.
- `docs/sandbox.md`: the database ports, the password, the env file.
- `docs/release-notes/0.7.0.md`, `docs/threat-model.md` (the check route; the residual risk of `TM-7` for the clearing goes), `examples/metrics/` (the alert's severity, the gauge), `examples/kubernetes/`, the Dockerfile.
- `.spec/capabilities/` for every requirement above; `.spec/known-limitations.md` (close `L-43`); `.spec/decisions.md` (fold `D-282`, `D-283`, `D-285`); `.spec/roadmap.md`.

## Risks

- Settling at recording adds a read by owner key to every login that records a user or session change; `RecoveryCostIT` checks its index and its cost at 1,000,000 entries before the task ends.
- A catch-up without the spill may be slower than with it; the scaling check finds the queries that grow with the backlog, and the spec revisits the default if operators report it.
- Many nodes closing and opening their gates in step may send in bursts; the watermark leaves room for a burst, and the outcome calls spread over the nodes.
- A missing reference that the operator never creates holds its group, and those that depend on it, for an hour before the dead letter; the log line and the counter show it.
- A test of the second deadline check needs a stall at a precise point; a test hook in `ApplyResource` and an injected clock keep it deterministic.
