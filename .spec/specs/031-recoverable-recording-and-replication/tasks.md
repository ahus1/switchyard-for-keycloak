# 031 Recoverable recording and replication: tasks

Status: accepted; all tasks done; frozen.

Implement the accepted [plan](plan.md) for the [specification](spec.md) one task at a time in the order below.
Each task includes its focused tests from the [verification mapping](plan.md#requirement--verification-mapping), including the full scenarios in the named test requirements.
Use controlled clocks, barriers and test-only providers, never production fault options or timing-dependent kills.
Run Keycloak internals work in the main loop.
Stop and report any contradiction with the specification, plan or verified facts; do not work around a failed feasibility gate.

Keep every commit buildable and existing tests green.
T-409 installs the additive schema; T-410 verifies migrations.
From T-411 through T-431 keep the current production paths selected, including the old `Outboxes` selection, wire emission, wake and cutover behavior.
Build the new implementations separately and compose them in focused tests, not as branches in the live request path.
For real Keycloak checks use a test-only provider in `switchyard-e2e-providers` to select the staged components in dedicated containers, with explicit committed fixtures for inputs not built yet.
For controller tests construct the new components with controlled peers and exercise their HTTP boundaries.
T-432 switches the production wiring together and removes the temporary test selector; repeat the cross-component cases with normal packaged artifacts.
Do not expose a partially protected route, introduce an operator rollout flag or allow mixed wire versions.
Update affected guides, release notes, slides and threat model in the same change as visible behavior or trust boundaries.
Markdown-only tasks require `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
Before completing the last task of each phase run `./mvnw -B verify` from the root, report its runtime and raise any [budget overrun](../../../docs/development/testing.md#runtime-budget).
The maintainer accepted a full verify above the budget for the rest of 031, as phase B measured 9:04 min against 7:30; keep reporting the runtime.
After the checks pass, the coordinator ticks the box, updates the handover and commits with `031 T-n: what now holds`.

## Handover

Next: none; the feature is frozen, and the capability files hold its requirements.

## Verification gates

For T-405 through T-408 record versions, exact commands, transaction observations, pass criteria and conclusions in the plan's **Versions and feasibility** section.
T-405 and T-406 update `A-99`'s verification in the specification separately; only the second can establish both sides.
T-407 updates `A-102` and T-408 records the selected alternative under `D-366` in the decision log.
Keep failed assumptions open and stop at the affected task with evidence for review.

Keep multi-node, migration, controlled restart and large-database fixtures in `-Pextended`, adding explicit includes and default excludes in `switchyard-e2e/pom.xml`.
Run the applicable extended cases at each task that uses them, not just at phase boundaries.
For T-405 through T-407, T-409, T-410, T-416 and T-417 exercise each supported minor as the writer under test using `-Dkeycloak.blue.version` and `-Dkeycloak.green.version` from the [supported paths](../../../.github/supported-versions.json).
Keep the transaction probes as regression tests and finish the complete gate matrix before closing T-408.
Default `verify` includes the module tests and the shared-environment continuation case in T-432, not the dedicated restart fixtures.

## Phase A: prove the design against real writers

- [x] **T-405 Identify and prove the source commit boundary.**
  Add `WriterBoundaryIT` using `switchyard-e2e-providers` and real Keycloak 26.6.4, 26.7.5 and 26.8.3 with a shared database and a second observer node (`A-99`, `D-357`, `R-SPI-101`, `R-TST-31`).
  Use test-only enlisted marker writes to trace ordinary, nested and deferred transactions, including the immediate error before client detach, immediate success, lock fallback, worker retries, row-only changes and bulk removals.
  Cover the plan's user, session, offline, event, federation, revocation and single-use matrix, including `R-SPI-33` and `R-SPI-44`.
  Done when: an independent connection after rollback or restart proves each protected marker commits exactly with its writer, the immediate event survives outer rollback independently, and a competing observer never sees premature session work even beyond grace.
  Require a demonstrated writer hook for inserts, updates, removals and bulk writes on every minor that preserves origin, epoch and mirror suppression without relying on a thread-local close callback.
  Prerequisites: task-list approval.

- [x] **T-406 Prove atomic target application.**
  Extend `WriterBoundaryIT` to exercise the existing apply writers with a test receipt, including mixed batches and deferred writes, on the same matrix (`A-99`, `R-APL-1`, `R-APL-38`, `R-TST-36`).
  Where needed, probe synchronous persistence and post-commit cache invalidation as described in the plan.
  Done when: failure after each effect and before each commit leaves neither partial changes nor receipts, both nodes observe committed results and no apply echoes.
  Stop for review if any effect escapes rollback; the source single-use exception does not waive target atomicity.
  Prerequisites: T-405.

- [x] **T-407 Establish whether clone readiness has a finite safe bound.**
  In `CloneBoundaryIT` trace effective timeouts, overrides, delayed cancellation and pre-wake writes queued for another writer on each minor (`A-102`, `R-CAP-26`, `R-CAP-31`).
  Verify the unmodified server reports the `5m` default from Keycloak's `TransactionOptions`, distinct from the `30m` migration, import and export timeout.
  Determine which longer overrides can affect captured writes during wake.
  Use a short explicit Keycloak timeout for real expiry tests; T-428 covers the controller's wait.
  Do not shorten the production wait or add five minutes to each test run.
  Hold a write across wake and delay the writer beyond the reported timeout.
  Then show in `CloneBoundaryIT` that PostgreSQL's snapshot barrier sampled during the delayed commit stays closed until that commit is visible, and opens once no older transaction is open.
  Done when: the recorded evidence establishes that no unprotected change can commit after the barrier, including on fallback paths.
  If not, stop for a specification decision rather than adding a margin.
  Prerequisites: T-406.

- [x] **T-408 Choose the ordering mechanism from evidence.**
  Compare explicit predecessor links with bounded guarded re-reads for snapshot-only work using an isolated PostgreSQL prototype with synthetic attempt states, not production dispatch code (`D-366`, `R-SPI-76`, `R-DLV-26`, `R-TST-32`).
  Race two writers, overlapping multi-owner groups, first insertions, deferred flushes, unsent sealed values, uncertain attempts, logout and deletion across restart.
  Done when: record the write cost and lock behavior, preserve every identity and dependency, and retain explicit ordering wherever the shortcut fails.
  Stop if neither approach avoids lock inversion, unbounded claims and failures under ordinary contention.
  Prerequisites: T-407.

## Phase B: durable records and contracts

- [x] **T-409 Install the extension-owned schema.**
  Register the JPA provider and immutable Liquibase changesets for state, epoch guards, outbox, dispatch, receipts, cuts and the selected owner relations (`R-SPI-112`, `R-CAP-30`, `D-363`, `D-364`, `D-365`).
  Include split membership, terminal outcomes, the six delivery indexes, stable 64-bucket assignment and unindexed versions on mutable coordination rows.
  Done when: `SchemaIT` proves automatic creation on new and existing databases on every supported minor, including 26.6, honors `manual` and `validate`, and leaves Keycloak's own tables untouched (`R-TST-41`).
  Outcome: on 26.6, 26.7 and 26.8 before 26.8.3 Keycloak changes the database before refusing `manual` or `validate`; the maintainer accepted this as `L-53` (`KF-19`).
  Prerequisites: T-408.

- [x] **T-410 Preserve durable state through upgrades.**
  In `SchemaIT` seed representative rows directly in the prior schema fixture, then restart, upgrade only Keycloak and upgrade only the sleeping extension (`A-101`, `R-SPI-87`, `R-TST-41`, `R-DOC-68`).
  Document schema permissions, the sleep prerequisite and manual cleanup after retirement.
  Done when: changesets do not repeat, seeded local entries survive Keycloak upgrades, and the seeded sleeping generation and destination survive extension upgrades even if the outbox is recreated.
  T-426 and T-437 verify the corresponding application behavior.
  Outcome: every supported path passes; the test provider's schema probe now loads entities instead of counting rows.
  Prerequisites: T-409.

- [x] **T-411 Define the version 4 wire contracts.**
  Add the plan's pure Java records and headers in `switchyard-common`, separating epoch, generation, original group, obligation, attempt and queue identity (`R-WIRE-1`, `R-WIRE-12`, `R-WIRE-16`, `R-WIRE-17`, `R-WIRE-18`).
  Update constructor callers and fixtures together; use the strict version 4 validator only in staged paths until T-432 makes the new fields mandatory in production.
  Done when: `WireContractTest` and `ItemCipherTest` verify round trips, epoch and obligation binding, unchanged identity on rebatching, tampering rejection and no invented protection for administrative resync (`R-TST-33`).
  Prerequisites: T-410.
  Outcome: the batch carries `recordingEpoch` and `attemptId`, the item `obligationId` and `groupId`, all in the authenticated data under the unchanged label; `SCHEMA_VERSION` is 4 and no constructor keeps the old shape, as versions are not mixed.

- [x] **T-412 Store and claim scheduling groups.**
  Implement atomic immutable obligations and one dispatch row per group, ordered owner relations, due scans, short non-waiting claims, version checks and durable reservations in a new implementation alongside `JpaOutbox` (`D-358`, `D-364`, `D-365`, `R-SPI-76`, `R-SPI-77`).
  Repeat T-408's competing claims on the actual schema and inspect PostgreSQL insert and due-scan costs with both timestamp indexes before building on them.
  Use a second transaction to simulate the callback update until T-422 supplies the endpoint.
  Done when: `OutboxIT` proves concurrent nodes cannot claim the same work, a busy member prevents a partial claim without stalling unrelated keys, and a stale update cannot overwrite a committed callback.
  Prerequisites: T-411.
  Outcome: `DispatchStore` holds the staged store and `DispatchClaimIT` the PostgreSQL proof, instead of `OutboxIT`, which keeps covering the production `JpaOutbox` until T-432; a queued group still blocks its owners until T-418.

- [x] **T-413 Settle divergent outcomes without losing group identity.**
  Implement terminal dispositions of whole groups, requeue and targeted removal through `OutboxResource` (`R-SPI-103`, `R-SPI-113`, `R-APL-33`, `R-TST-42`, `D-364`).
  Done when: partial failure survives restart, requeue preserves original IDs, stale replies cannot retire new attempts, removal is not confirmation and settlement leaves no orphan rows.
  Prerequisites: T-412.
  Outcome: by the user's decision a group is all or nothing (`D-364`, `R-APL-33` restated), so a partial failure makes the whole group a dead letter and the split and outcome tables and the original group column are gone; `StoreOutboxAdministration` stays staged until T-432; the list reports no attempt count, which the schema does not keep, and the recording time, not the time of the last requeue.

- [x] **T-414 Persist capture and routing decisions at the SPI.**
  Implement conditional generation writes and fresh reads in `SWITCHYARD_STATE`, startup loading, node reports confirming after bootstrap and the local drain, capability evidence and epoch guards (`R-CAP-1`, `R-CAP-5`, `R-CAP-27`, `R-CAP-30`, `R-CAP-31`).
  Done when: the SPI rejects older or conflicting decisions, accepts identical retries, retains the sleeping destination and never manufactures missing clone evidence.
  Prerequisites: T-413.
  Outcome: `StateStore`, `RecordingDrain` and `CaptureSwitch.readState` are staged until T-432, which also adds the recording confirmation and protection evidence to the node report; the bootstrap ends at Keycloak's `PostMigrationEvent`; the guard against a delayed sleep by an ended epoch moves to T-415.

- [x] **T-415 Isolate clones and ended cycles.**
  Scope reads and claims to the local active epoch; turn foreign copied entries into receipts before accepting batches, and clean ended obligations, dispatch metadata, dead letters and receipts in bounded passes even while sleeping (`R-CAP-3`, `R-CAP-28`, `R-SPI-85`, `R-SPI-87`, `R-SPI-105`, `R-SPI-116`).
  Done when: `CaptureIT` and `OutboxIT` prove no copied work is sent, the original source's delivery of it is acknowledged without a second apply, originals remain intact, late commits are cleaned and a delayed sleep cannot erase newer state (`R-TST-30`, `R-TST-35`).
  Prerequisites: T-414.
  Outcome: `CycleStore` holds the staged isolation and cleanup, proven by `CycleStoreTest` and on PostgreSQL by `DispatchClaimIT` instead of `CaptureIT` and `OutboxIT`, which keep covering the production paths until T-432; a sleep names the epoch it ends in the new `endedEpoch` of `RoutingDecision`; the epoch guard stripes that T-414 left out are locked when an epoch starts or ends; acknowledging the original source's delivery without a second apply needs the receipt lookup of T-417.

## Phase C: protected replication components

- [x] **T-416 Capture obligations inside the proven writer.**
  Connect `CaptureContext`, row listeners and provider wrappers to the enlisted writer from phase A, using identifiers for snapshots and sealed values for non-reconstructible items (`R-SPI-8`, `R-SPI-72`, `R-SPI-84`, `R-SPI-101`, `R-SPI-108`, `R-SPI-114`).
  Done when: `WriterBoundaryIT` repeats the probes with real obligations; local write or sealing failure rolls back protected writes, nested events stay separate, inbound apply does not echo and no plaintext leaks through rows, clones or outputs (`R-TST-31`, `R-TST-44`).
  Prerequisites: T-415.
  Outcome: `WriterCapture` and `WriterRowListener` are staged until T-432; every write of a session row records the session's snapshot and events no longer do (`D-369`); a realm-wide session removal is refused while recording (`R-SPI-119`); the preflight check reports 26.6's batched session writes and online sessions only in memory from T-432 (`R-PRE-19`, `R-PRE-20`); `WriterBoundaryIT` drives them through the probe's wrappers instead of the production providers.

- [x] **T-417 Apply a delivered batch with transactional receipts.**
  Validate the whole request, local epoch and inherited marker before effects, fence sleep, and insert missing receipt keys in stable order in `ApplyResource` (`R-APL-1`, `R-APL-36`, `R-APL-38`).
  Implement T-406's proven `SessionWriter` path, including synchronous persistence and post-commit cache invalidation wherever required.
  Seed committed marker and premature-clone fixtures directly until T-428; repeat `WriterBoundaryIT` with real receipts.
  Done when: concurrent retries on two nodes, a later failing item, stale or relabelled work, sleep racing apply and a new batch ID after restart prove atomicity and duplicate suppression without skipping a distinct change (`R-TST-33`, `R-TST-36`, `R-TST-40`).
  Prerequisites: T-416.
  Outcome: `ReceiptGate` is staged until T-432 and served by the test-only `switchyard-staged` resource; a refusal outside the local epoch or before the marker answers 409, a malformed batch or a missing `Switchyard-Apply-By` 400, and a busy stripe or a concurrent receipt retries through the guard (`D-370`); the target applies through Keycloak's own providers with their deferred session writes, as T-406 proved, so there is no synchronous persister; `WriterBoundaryIT` measures the real receipts instead of the probe's.

- [x] **T-418 Dispatch committed work under the common guard.**
  Implement guarded snapshot reads, terminal replay, dependency checks, attempt reservations, retry fences and due transitions for live proxy and relay sends (`R-SPI-10`, `R-SPI-12`, `R-SPI-30`, `R-SPI-76`, `R-SPI-77`, `R-SPI-89`, `R-SPI-90`, `R-SPI-102`, `R-SPI-109`, `R-SPI-110`, `R-SPI-111`, `R-CFG-17`).
  Repeat T-408's crash and ordering races with actual reservations and a controlled receiver; stop if the selected mechanism fails.
  Done when: fake clocks and crash barriers distinguish missing and failed outcomes, non-default grace, prior fences, ready-time exhaustion, cancellation before I/O and independent live and relay budgets (`A-100`, `R-TST-37`).
  Prerequisites: T-417.
  Outcome: `GroupDispatch` holds the staged attempt and `GuardedDispatchIT` the PostgreSQL race; the race found that a session could overtake its user held in another group's failed attempt and that holding back on every failed attempt stalled a hot user, so only an attempt in flight or unanswered before its fence holds back, and a session carries its user's current state (`D-371` to `D-374`).

- [x] **T-419 Dispatch direct work in bounded parallelism.**
  Coalesce notifications, retain periodic recovery and run independent groups in separate guarded worker transactions (`D-362`, `R-SPI-104`, `R-SPI-118`).
  Done when: `OutboxRelayTest` and `DirectRouteIT` demonstrate a held peer cannot block the initiating request, first attempts do not wait for grace, saturation remains bounded, freed slots refill promptly and shutdown accounts for all workers (`R-TST-49`).
  Prerequisites: T-418.
  Outcome: the staged `DirectDelivery` schedules direct attempts on four workers from commit signals and a periodic scan; `DirectDeliveryTest` and `DirectDeliveryIT` stand in for the named tests until T-432 (`D-375`).

- [x] **T-420 Fence controller admission and purge.**
  Check epoch, admission deadline and expected incarnation atomically before sequencing or mutating chains in `Ingestion` and `InMemoryEventStore` (`R-ING-6`, `R-ING-7`, `R-ING-8`, `R-ING-9`, `R-ING-10`, `R-DLV-29`, `R-PRX-37`).
  Done when: rejected requests consume no sequence or queue changes, timely admission survives deadline expiry, restart replaces both IDs and only successful purge replaces its target ID (`R-TST-34`, `R-TST-35`, `R-TST-37`).
  Prerequisites: T-419.
  Outcome: the store holds the queue IDs and runs the staged `Ingestion.admit`'s `AdmissionFence` under its lock before anything changes; `EpochGate` holds delivery to a standby outside the epoch; production ingestion keeps its path until T-432, and the node report's ID comes with T-424.

- [x] **T-421 Carry original identity through delivery.**
  Preserve original source, group, item and attempt through queueing, spill read-back, suppression, echo and parked resync (`R-DLV-26`, `R-DLV-27`, `R-DLV-30`, `R-PRX-84`).
  Done when: existing chains, holds and readiness still govern delivery, a parked key prevents whole-group confirmation, and failure of its separate resync identifies only affected members (`R-TST-32`, `R-TST-36`).
  Prerequisites: T-420.
  Outcome: `OutcomeLedger` resolves each original item as it ends in the store, links parked obligations to the resync batch of their key and fails only the keys a resync left out; the store calls it once T-432 attaches it, and T-423 drains it.

- [x] **T-422 Commit authenticated outcomes on any source node.**
  Add the shared-secret outcome resource and exclude it from public proxy routing (`R-APL-37`, `R-SPI-113`).
  Done when: `OutcomeResourceTest` and `OutboxIT` cover authentication, public refusal, failed commit, callback before `queued`, duplicate delivery to another node, requeue and stale attempts (`R-TST-34`, `R-TST-42`).
  Prerequisites: T-421.
  Outcome: `POST /realms/{realm}/switchyard/outcomes` settles each attempt's groups in the realm in one commit before it answers, retiring confirmed groups and retrying or dead-lettering failed ones; stale, repeated and early outcomes are no-ops or settle once, and the public listener refuses the path.

- [x] **T-423 Bound positive and negative callback delivery.**
  Reserve per-direction capacity before effects, group waiting outcomes and retry callbacks with backoff, not reapplication (`D-361`, `R-DLV-5`, `R-DLV-16`, `R-DLV-25`, `R-DLV-28`, `R-DLV-31`, `R-DLV-32`).
  Done when: lost replies and a saturated source pause only its direction, spill remains usable, reserved work completes and negative outcomes block switching until recorded (`R-TST-36`, `R-TST-42`).
  Prerequisites: T-422.
  Outcome: a window of 10,000 slots per direction bounds the attempts whose outcomes the source has not acknowledged; a full window pauses only its direction, a failed spill write waits in a reserve, and `OutcomeCallbacks` retries each realm's outcomes with backoff until the source stores them; T-432 wires both.

- [x] **T-424 Distinguish failed spill writes from corruption.**
  Roll back failed writes and notify the source to retry; latch unreadable spill faults until restart and distinguish recoverable from unknown work at shutdown (`R-PRX-79`, `R-PRX-80`, `R-DLV-9`, `R-STA-37`).
  Done when: `SpillIT` and shutdown tests prove no automatic reset, no false idle or switch, no impact on the opposite queue and actionable diagnostics (`R-TST-47`).
  Prerequisites: T-423.
  Outcome: failed spill writes, lost parked keys and refused parking settle retryable; an unreadable record latches a `SpillFault` that stops only that queue's delivery, survives a purge, refuses switches with `SPILL_FAULT` and shows in status, metric and alert; the shutdown line separates attempt-carrying batches; idle suppression and the node report's queue ID move to T-425, the restart proof to T-437.

- [x] **T-425 Recover stranded queue acceptances.**
  Exchange queue knowledge through `NodeReports`, enforce expected IDs on all controller sends and implement replacement sweeps and idle retry (`R-SPI-106`, `R-SPI-107`, `R-SPI-115`, `R-SPI-117`, `R-ING-11`).
  Done when: stale reports, late acceptances, competing nodes and replacement between ordering and admission cannot reverse order or revive settled work; every busy state suppresses idle only in its direction (`R-TST-34`, `R-TST-48`).
  Prerequisites: T-424.
  Outcome: the staged `NodeReplies` answers a report with the queue ID, the target's readiness for the reporter's epoch and an idle flag per direction that a spill fault, a parked key or any ledger state of the source clears; proxy sends and resyncs carry the expected queue, a mismatch retries with backoff, and the staged `QueueRecovery` sweeps replaced queues and retries stranded groups with a compare-and-set; T-432 wires the node-report exchange.

## Phase D: routing and integration

- [x] **T-426 Commit decisions before publication.**
  Stage the freeze separately, persist proposals, commit at the destination, publish confirmed generations and copy best-effort (`D-360`, `R-CAP-7`, `R-CAP-8`, `R-CAP-25`, `R-PRX-157`, `R-PRX-161`).
  Exercise the retained pre-upgrade controller file against the staged decision writer and prepare its upgrade instructions for T-432.
  Done when: first installation and sleeping upgrade persist the correct initial route once, failed wake restores the freeze policy, uncertainty retains it and cancellation outranks an unreachable destination's attempt (`R-TST-39`, `R-TST-41`).
  Prerequisites: T-425.
  Outcome: the staged `DecisionWriter` persists proposals above every committed and attempted generation, commits before it publishes and copies afterwards, never copies a wake, restores the freeze only after a definite abort, blocks on uncertainty until a fresh read or a higher cancellation settles it, and initializes once from the retained file or proven first use; the extension's staged decision route commits, copies and reads; T-432 wires the HTTP committer and the transitions, T-427 the recovery.

- [x] **T-427 Recover the authoritative route.**
  Restore settled and proposed state, reconcile fresh reports and conditionally sleep obsolete peers (`A-98`, `R-CAP-32`, `R-PRX-28`, `R-PRX-29`, `R-PRX-100`, `R-PRX-158`, `R-PRX-160`).
  Done when: `ControllerStateTest` covers every `R-TST-39` crash point, equal-generation conflicts, retired peers, uncertain cancellation, expired drains and established versus new proxies without guessing.
  Prerequisites: T-426.
  Outcome: the staged `RouteRecovery` restores, resolves, initializes or adopts the authoritative route from the file and fresh reads, proves first use only by the original source, keeps new proxies unready on conflicts or missing evidence, resumes committed drains at their deadline and lists conditional sleeps for obsolete peers; `RouteRecoveryTest` replaces the named `ControllerStateTest`; T-432 runs it at startup.

- [x] **T-428 Publish clone readiness only after durable confirmation.**
  Implement the member, view, drain and PostgreSQL snapshot barrier in `CaptureMonitor` and `NodeReports`, conditional marker persistence and peer eligibility on both routes (`R-CAP-18`, `R-CAP-26`, `R-CAP-27`, `R-CAP-29`).
  Explain the wait before cloning, its age in the status and the check for databases other than PostgreSQL in the operator checklist.
  Hold a transaction that decided not to record across wake on one node and a delayed commit across the barrier, and verify the marker waits for both.
  Done when: tests cover the drain, the barrier's restart, mixed membership, late joins, stale evidence, repeated reports, the unverified flag and failed persistence; early copies cannot qualify, but a fresh pre-service rebuild can (`R-TST-30`).
  Prerequisites: T-427.
  Outcome: the staged `CloneBarrier` of the controller confirms members, waits for the database and revalidates before the conditional marker, which the extension's `CloneBarrier` writes only while the PostgreSQL barrier is open and only on the epoch's original source; `CloneMarkerIT` proves the delayed commit on PostgreSQL; the wiring, the status fields and the checklist text move to T-432.

- [x] **T-429 Take fixed source cuts.**
  Implement snapshot membership, scoped blocker queries, bounded paging, invalidation on removal and cleanup of abandoned cuts (`D-359`, `R-SPI-93`, `R-PRX-156`, `R-PRX-159`).
  Time representative PostgreSQL cuts with no blocker and one late blocker before integration; stop for review if materialization alone exhausts the 10 s entry budget.
  Done when: concurrent commits neither omit earlier obligations nor extend the cut, reads fail with `503`, a lost `queued` reply does not hide another blocker and stale statistics never authorize progress (`R-TST-38`, `R-TST-43`).
  Prerequisites: T-428.
  Outcome: the extension's `SourceCut` takes a cut with one statement under the state's lock, pages its blockers and is invalidated by a removal, its staged routes answer `503` when the outbox cannot be read, and the controller's staged `SourceCutCheck` joins only exactly admitted attempts; `SourceCutIT` proves the race on PostgreSQL, where a take of 1,000,000 obligations takes 4.1 s and a check without a blocker 7.4 s; the HTTP client, the `OutcomeLedger` matcher and replacing `CutoverCheck`'s count move to T-430, the cleanup's schedule to T-432.

- [x] **T-430 Fence handover and switch entry.**
  Close direct initiation including resync, settle or fence active workers and check both source cuts plus the fixed direct handover set within the single entry deadline (`R-CAP-11`, `R-PRX-111`, `R-PRX-112`, `R-PRX-113`, `R-PRX-153`, `R-PRX-154`, `R-PRX-156`, `R-PRX-162`, `R-DLV-12`).
  Done when: `CutoverTest` covers late admissions, replacement, current evidence, continuous new writes, delayed positives, unresolved negatives, force restrictions, the backlog limit with and without `force` and `409` with unchanged traffic on expiry (`R-TST-43`, `R-TST-49`).
  Prerequisites: T-429.
  Outcome: the extension claims direct groups under a gate that the route change waits for, pages a cut by its blocking groups through a new index and refuses a take above the limit with its exact count; the controller's staged `SwitchEntry` takes and walks both cuts through `CutClient` against `OutcomeLedger.admitted` within one deadline, refuses on negative outcomes, the limit or expiry and lets `force` skip only the limit and the wait; a check of 1,000,000 obligations without a blocker takes 84 ms; wiring it into the switch moves to T-432.

- [x] **T-431 Protect drain and closing.**
  Keep synchronous capture on both sides, cut the drained-from source after proxy and in-flight waits and revalidate before completion or direct handover (`R-PRX-44`, `R-PRX-45`, `R-PRX-155`, `R-PRX-159`).
  Done when: `CutoverTest` covers cancellation, late commits, spill faults, lost queues, continuous destination traffic, delayed callbacks and readiness changes in both directions (`R-TST-46`).
  Prerequisites: T-430.
  Outcome: both sources keep capturing through the drain without new code; the controller's staged `ClosingCheck` takes the drained-from cut after the requests in flight end, without a limit, and allows completion only after a clear walk begun while nothing else held closing, against the current queue and with no failed attempt unacknowledged; it reports the source, blocker and next action, and cancellation invalidates the cut; wiring it and `R-TST-46`'s end-to-end runs move to T-432.

- [x] **T-432 Activate the coordinated protocol across all modules.**
  Wire the tested components into production factories and routes together, remove the temporary selector, old outbox selection and legacy schema emission, and update interoperating fixtures, startup, cloning and sandbox helpers.
  Publish the sleeping upgrade and controller-file instructions and exercise the strict validator against missing fields through production endpoints.
  Retire legacy failure replay and log-body paths as part of activation; never emit sensitive diagnostics while awaiting T-433.
  Keep the default `RecoveryIT` scenario in `verify`: log in, interrupt dispatch, boot the clone, lose accepted work, recover, switch, refresh the same session and roll back (`R-TST-31`).
  Replace the event-based session capture by T-416's `WriterRowListener` and remove the use-batches option from node2 of `WriterBoundaryIT` on 26.6.
  Done when: the packaged extension and controller run the scenario without test-only bypasses, all supported minors require the new contract and no legacy fallback remains.
  Prerequisites: T-431.
  Outcome: the controller and the extension run the coordinated protocol in production on every supported minor: writer capture, the dispatch store, receipts, stored decisions, the clone mark, fixed cuts at entry and closing, outcomes and the queue's recovery; the legacy outbox, the failure replay and the Keycloak log's resync bodies are gone; `RecoveryIT` runs `R-TST-31` in `verify`, and `R-TST-46` moves to T-437.

- [x] **T-441 Report how nodes store user sessions.**
  Split from T-432, as the preflight facts don't depend on the new contract and their tests stand alone; it follows the activation because online sessions only in memory stop replicating there (`D-369`).
  Report the feature `persistent-user-sessions` and the use-batches option among the node's facts; warn about the first and block on the second in the preflight check, wake and cutover (`R-PRE-2`, `R-PRE-19`, `R-PRE-20`, `DV-2`); update the operations guide's section on keeping online sessions in the database and the release notes.
  Done when: `PreflightTest` and `CutoverTest` cover a node with sessions only in memory or written in batches, a node that reports neither and a cluster of mixed nodes, and a wake and a cutover are refused while a node writes in batches.
  Prerequisites: T-432.
  Outcome: nodes report `persistentUserSessions` and `sessionBatches`; the preflight check warns with `SESSIONS_IN_MEMORY` and fails with `SESSIONS_IN_BATCHES`, which refuses a wake and the start of a cutover and blocks the advice's steps; the operations guide, the reference and the release notes describe both, and the guide lists `L-54`.

## Phase E: operator evidence and acceptance

- [x] **T-433 Replace failure replay bodies with actionable diagnostics.**
  Provide targeted remedies and verify withdrawal of `R-SPI-25`, `R-SPI-31`, `R-DLV-20` and `R-RSY-11` behavior while retaining administrative and parked resync (`R-LOG-9`, `R-LOG-13`, `R-LOG-14`, `R-RSY-9`, `R-STA-1`, `R-PRX-46`, `R-PRX-114`).
  Done when: failed and forced delivery diagnostics identify the right source entries without payloads or replay bodies, including targeted removal after handover (`R-TST-42`, `R-TST-44`).
  Prerequisites: T-432.
  Outcome: failed batches, forced cutovers and early answers name outbox entries, users and sessions instead of resync bodies; `DrainingIT` requeues and removes the named entries.

- [x] **T-434 Report recovery without recounting the outbox.**
  Implement scoped oldest-age probes, committed and confirmed rates, sample quality and matching dashboard semantics (`R-STA-41`, `R-STA-43`, `R-STA-45`, `R-MET-28`, `R-MET-29`).
  Done when: query evidence and controlled counters distinguish all trends, absent samples, node churn and stalled confirmation without counting copies, retries or cleanup (`R-TST-38`, `R-TST-45`).
  Prerequisites: T-433.
  Outcome: a refresh counts the outbox only up to one more than the backlog limit, the preflight counts exactly, the status shows whether each outbox shrinks, stays or grows, and the metrics count confirmations and every dead letter.

- [x] **T-435 Show the next safe action before diagnostic detail.**
  Use the shared recovery predicate in status JSON, overview and linked diagnostics (`R-STA-42`, `R-STA-44`, `R-STA-46`).
  Done when: page tests cover clone progress, unknown membership, blocking and rollback advice, stale evidence, refresh links, restricted mode and no private identifiers in HTML; a request still checks fresh evidence (`R-TST-45`).
  Prerequisites: T-434.
  Outcome: the overview starts with the serving cluster and whether the next switch or rollback can be requested now, the status JSON shows the same as `nextSwitch`, the clone progress names no node, and the request still checks again.

- [x] **T-436 Measure recovery cost and direct throughput.**
  Run the plan's extended PostgreSQL fixtures with millions of rows, one versus 64 buckets, independent timestamp indexes and one, two and four worker slots (`D-358`, `D-359`, `D-362`, `D-363`, `D-364`).
  Done when: record capture and catch-up costs, login latency, pool waits, WAL, bucket fairness, dead-letter prefixes, first and last recovery times, contention and fixed-cut budgets; report any need to revisit a decision.
  Prerequisites: T-435.
  Outcome: the measurements keep `D-358`, `D-359`, `D-362`, `D-363` and `D-364`: delivery leaves commits as fast as capture alone, four slots drain 20 times faster than one without slowing logins, 64 buckets avoid one bucket's hotspot at 32 writers, an obsolete queue of 2 million groups recovers in about 3 minutes, and cuts fit the entry budget up to the default limit.

- [x] **T-437 Exercise real recovery across supported upgrade paths.**
  Complete the plan's end-to-end cases on both routes and in both directions, including 26.6 as source and target, missing epoch, offline standby, interrupted publication, receipt replay after later changes, corruption restart and repeated switches (`R-TST-30`, `R-TST-31`, `R-TST-32`, `R-TST-33`, `R-TST-35`, `R-TST-39`, `R-TST-40`, `R-TST-46`, `R-TST-47`).
  Repeat T-410 with application-created state and obligations, and T-417 with a real clone marker, without the staged provider selector.
  Done when: `dev/ci.sh upgrade-paths`, `./mvnw -B verify -Pextended` and the [pinned nightly checks](../../../docs/development/testing.md#the-keycloak-nightly) pass with recorded inputs and runtimes.
  Outcome: every recovery case passes with real Keycloak on both routes and in both directions, on every supported upgrade path and the nightly of the day; the cases fixed a status stall after a sleep, a sweep that never repeated, and a sign-out that a crossing refresh revived.
  Prerequisites: T-436.

- [x] **T-442 Ask for attention only when outbox entries stall.**
  Since the outbox keeps every obligation until the target confirms it (`D-377`), pending entries are the normal state under traffic, and a target that is not ready already shows as its own problem; a verdict of `Attention` for every pending entry flickers with each write and repeats that cause on the source.
  Restate `R-STA-8` so that pending entries alone are information in the outbox column and the status JSON, and the source's verdict is `Attention` with `OUTBOX_PENDING` only when its oldest pending entry is older than a few refresh intervals or no confirmations arrived in the observation interval (`R-STA-45`), while the target and the route are ready; dead letters and `BACKLOG_TOO_LARGE` stay problems.
  Update the reference's status codes, the operations guide's troubleshooting table and the release notes.
  Done when: status tests cover pending entries with a ready target that confirms, a target that is not ready, a stalled oldest entry and missing confirmations, and the page shows `OUTBOX_PENDING` only for the stalls.
  Outcome: pending entries are information; `OUTBOX_PENDING` asks for attention only while the peer is ready and the oldest entry is older than the observation window or no confirmations arrived in it.
  Prerequisites: T-437.

- [x] **T-443 Report a controller shutdown by what is really lost.**
  With the outbox, the sources send every recorded change again after a controller restart, so the shutdown line's `ERROR`, its remedy of a new clone or a resync of the users, and the warning that changes captured while no controller runs do not reach the peer, overstate the loss.
  The report also counts wrongly: parked keys of recorded changes count as lost, although their obligations stay open at the source (`R-DLV-30`), and an administrator's resync counts as recoverable, as it carries an attempt ID since T-432, although its source keeps nothing for it.
  Make an administrator's resync a recorded change (`D-383`): it records outbox obligations in the request's transaction, users and sessions as snapshots read when sent, a missing session's logout, `USER_SESSIONS`, revoked tokens and stored events sealed, and answers `202` with their number; it takes no guard and no `resync` flag, and the controller's mode check applies only to the resync of parked keys, which keeps its path.
  Count parked keys of recorded changes as recoverable, and count an echo (`R-PRX-27`, `R-PRX-83`) that a shutdown discards as recoverable too, as `L-56` already states that a restart before an echoed sign-out arrives leaves the session alive; removing the echo belongs to the tombstones of the roadmap (user decision).
  Log the shutdown lines at `INFO`, and restate the line about recording without a controller as a delay.
  Restate `R-RSY-1`, `R-RSY-2`, `R-RSY-3`, `R-RSY-4` and `R-DLV-9`, withdraw `R-RSY-10`, and update the operations guide's shutdown and resync sections, the reference, the threat model where it names the resync, and the release notes.
  Done when: `ShutdownReportTest` covers recorded batches, parked keys and echoes, `ResyncTest` and `ResyncResourceTest` cover the recorded obligations and the answer, `ResyncIT` shows a resync that answers while the controller stalls and heals the peer afterwards, and `FederatedUsersIT` shows a graceful restart with an administrator's resync in the queue that logs everything at `INFO` and delivers the resync afterwards.
  Prerequisites: T-442.
  Outcome: an administrator's resync is a recorded change that answers with the number of entries, and a controller shutdown or a leftover spill logs at `INFO` that the clusters send everything again, with the echoes counted apart.

- [x] **T-444 Drop the queued batches of an ended recording epoch.**
  A sleep leaves the controller's queues as they are, so batches of the ended epoch wait for a cluster that will not return, keep `pending` above zero, and reach the next cluster started under that name, which refuses them as of another epoch and holds the new standby's queue behind retries until they expire as failed; the operations guide therefore makes a purge a required step after the sleep.
  The sources clear the obligations of the ended epoch at the sleep (`R-TST-35`), so nothing waits for these batches any more.
  Add `R-DLV-33`: WHEN a committed decision ends a recording epoch, or when a queued batch's epoch differs from the established one, THE controller SHALL discard that batch without delivering it, in memory and in its spill, together with the parked keys and failed batches of that epoch, and log one `INFO` line per cluster with their number and `seqId` range; a batch in delivery finishes first.
  Keep the purge as an escape hatch for a stopped cluster's queue that fills up while recording, and the shutdown report (T-443) counts no batch of an ended epoch.
  Make the purge optional in the operations guide: restate the purge section, change checklist step 11 to stopping the old cluster, with the check that its `pending` reaches `0` on its own, and update the reference, `docs/sandbox.md` and the release notes.
  Done when: `InMemoryEventStoreTest` covers discarding in memory, in the spill and with a batch in delivery, and `SwitchRecoveryIT` shows that after a sleep both queues drain to `0` without a purge and a new wake with a fresh clone delivers only batches of the new epoch.
  Prerequisites: T-443.
  Outcome: after a sleep the controller discards the ended epoch's batches, parked keys and failed batches by itself, so the queues drain to `0` without a purge, which stays as an escape hatch.

- [x] **T-445 Fence an uncertain routing commit before resolving it.**
  `DrainingIT` failed at its setup: a status request blocked the event loop on the membership lock while a wake's commit waited for BLUE, so the commit timed out; the read then found generation 1, the controller abandoned the wake, the delayed commit landed afterwards, and BLUE refused every later generation as a conflict.
  The status routes no longer block the event loop (`51fa4012`); a delayed commit can still land after any timeout.
  Add `R-PRX-163` (user decision): the extension keeps a fenced generation in its own single-row table and refuses every commit and copy at or below it; the decision route fences and reads in one transaction; `DecisionWriter.resolve()` fences the proposal's generation at its site before it decides from the read.
  Update the reference where it describes the decision route, and the release notes.
  Done when: `StateStoreTest` covers a fenced generation refused before and after the first decision and a higher one accepted, `DecisionWriterTest` covers a resolve that fences before it reads, abandons a fenced proposal, adopts a stored one and stays uncertain when the fence does not answer, and `DrainingIT`, `SwitchRecoveryIT` and `RecoveryIT` pass.
  Prerequisites: T-444.
  Outcome: the controller fences an uncertain commit's generation on its site before it reads the decision there, so a commit that arrives late is refused instead of leaving the cluster refusing every later decision.

- [x] **T-446 Refuse instead of park while a cluster is behind its spill.**
  While a cluster is behind its spill, the controller parks the keys of the unserved cluster's user and session snapshots and drops its single-use puts (`R-PRX-82`), and resyncs the parked keys after the catch-up (`R-RSY-7`, `R-RSY-9`); this was needed while its queue was the only copy, and causes `L-40` and `L-41`.
  Every change now waits in its source's outbox until the controller confirms it, so the controller refuses a batch with a snapshot, a single-use put or an unknown type with `BEHIND_SPILL`, and queues the cluster's terminal and append-only batches with their echo as before (`R-PRX-164`); the source does not count the refusal towards its retry time (`R-SPI-120`) and keeps each single-use key's groups in order, so a removal never overtakes a refused put (`R-SPI-121`, user decision).
  Withdraw `R-PRX-82`, `R-PRX-85`, `R-RSY-3`, `R-RSY-7` to `R-RSY-9` and the envelope's `resync` flag (`R-WIRE-8`), and restate the requirements that mention parked keys (031's spec); at the fold, `R-PRX-164` supersedes `D-221`, and `D-227` and `D-228` go with `R-RSY-7`; `L-40` is removed and `L-41` narrowed to a delay; the spill itself stays.
  Remove `ParkedKeyResync`, the key file and parking in the store, the extension's resync endpoint for the controller, `Resync.send` and the flag, and the parked keys in the shutdown report, status, status page, metrics, cutover refusal and advice; update the operations guide, the reference, the threat model, the code map and the release notes.
  Done when: `IngestionTest` covers the refusal of a snapshot batch and the queuing of a terminal batch with its echo from a cluster behind its spill, and the acceptance after the catch-up; a source test shows that the refusal neither makes a dead letter after the retry time nor holds back other owners, and that a later group of a single-use key waits for an earlier one that is neither accepted, confirmed nor a dead letter; `SpillIT` shows a single-use record and a user change of the unserved cluster reaching the serving cluster after the catch-up without a resync.
  Prerequisites: T-445.
  Outcome: the controller refuses a snapshot, single-use or unknown batch of a cluster behind its spill, which waits in its source's outbox and arrives after the catch-up, so nothing is parked, lost or resynced by the controller.

- [x] **T-438 Rehearse the operator procedures.**
  Walk the checklist and incident runbook as a first-time administrator and on-call SRE (`R-DOC-60`, `R-DOC-66`, `R-DOC-67`, `R-DOC-68`).
  Cover automatic recovery without unnecessary intervention, fresh clones, sleep, both directions, measured sizing, permissions, cleanup, unsupported restores, dead letters, spill repair and the distinct remedies for `L-32` and `L-50`.
  Done when: `dev/ci.sh compose kubernetes lint docs` passes in dedicated example environments, and the sandbox demonstrates recording without a standby and rebuilding without bypasses.
  Prerequisites: T-437, T-444, T-445 and T-446.
  Outcome: the guide sizes the outbox and receipts from measured figures, rebuilds a standby within the cycle and checks the clone point on every database, and the examples wait for `cloneReady` before they clone.

- [x] **T-447 Show a standby that is not eligible.**
  Show a cluster that records the established epoch without the active source's clone-ready marker as `STANDBY_NOT_ELIGIBLE`, with the remedy to rebuild it, in the status JSON, the status page and the next switch's blockers (`R-STA-48`); update the reference, the operations guide and the release notes.
  Done when: a controller test shows the code for a standby without the marker or with another one, and none for an eligible standby or one of another epoch, and the proxy's module verify passes.
  Prerequisites: T-438.
  Outcome: `STANDBY_NOT_ELIGIBLE` shows in the status, on the page and as a blocker and refusal of a switch, forced or not; not a preflight check (maintainer agreed).

- [x] **T-448 Drop the direct-send counts.**
  Remove the extension's direct send counts by origin and outcome, their field in the node report, the controller's accumulated totals, their status fields and page, the metric and any dashboard panel or alert (`R-SPI-95`, `R-STA-34`, `R-MET-32` withdrawn, `R-CAP-20` restated); update the reference, the observability guide, the code map and the release notes.
  Done when: no code, test or user document names the counts, and the module verifies of the common, extension and controller modules pass.
  Prerequisites: T-447.
  Outcome: the node report carries the process identity instead of the counts, and the controller orders reports and matches departures by it; the counts, their status field, page table, metric and dashboard panel are gone; module verifies and lint pass, see the plan.

- [x] **T-449 Remove the shutdown report.**
  Remove `ShutdownReport`, the store's discard summary and its tests, and log at `INFO` when each role completes its graceful shutdown (`R-DLV-9` withdrawn, `R-PRX-52`, `R-LOG-11`, `R-DOC-26` restated); update the end-to-end tests that read the report's line, the operations guide, the code map, `docs/feedback.md` and the release notes.
  Done when: a test shows the completion line of each role, the controller's module verify passes, and the end-to-end tests that used the report pass.
  Prerequisites: T-448.
  Outcome: the report and the store's discard summary are gone; each role logs the completion of its graceful shutdown at `INFO`; the spill fault's remedy no longer names the shutdown line; verifies and the two end-to-end tests pass, see the plan.

- [x] **T-450 Drop the log line of a batch answered before it was applied.**
  Remove the controller's `ERROR` line for a batch answered before it was applied while the nodes switch between the routes, and what only it uses (`R-PRX-114`, `R-LOG-14` restated); update the reference, the operations guide and the release notes.
  Done when: no code, test or user document names the line, and the controller's module verify passes.
  Prerequisites: T-449.
  Outcome: the controller no longer logs a batch answered before it was applied during a route switch, as `R-SPI-76` keeps later changes of its entities back; the reference, the architecture guide, the threat model and the release notes follow; the verify passes, see the plan.

- [x] **T-451 Leave the order of a route change to the extension.**
  Remove the controller's route handover: the `EMPTYING` phase and `QUEUE_NOT_EMPTY`, delivery before answering in `CONFIRMING` and `LEAVING` and from `Ingestion`'s choice, and the wait for empty queues before the nodes return to `direct` after a drain; keep `ROUTE_NOT_READY`, `ROUTE_NOT_CONFIRMED`, `ROUTE_CHANGE_RUNNING` and the move to `proxy` before a drain (`R-PRX-114`, `R-DLV-8`, `R-PRX-44`, `R-PRX-139` restated, `D-384`).
  Show with an extension test that a direct send of an owner waits while a batch of it is accepted by the controller's queue and not confirmed, also after the controller lost that queue, and is sent once it is confirmed or recovered.
  Update the reference, the operations guide, the architecture guide and the release notes.
  Done when: no code, test or user document names `QUEUE_NOT_EMPTY` or the handover's phases, the extension and controller module verifies pass, and `dev/ci.sh compose` passes its route switch.
  Prerequisites: T-450.
  Outcome: the controller no longer waits for its queues or delivers before answering when the route changes, and `QUEUE_NOT_EMPTY` is gone; extension tests show a direct send waiting for a queued change of its owner, also one a restarted controller lost; the verifies and the compose route switch pass, see the plan.

- [x] **T-439 The maintainer accepts the feature.**
  Present the working upgrade, recovery, rollback and sizing evidence to the maintainer.
  Turn requested changes into tasks before this one.
  Done when: the maintainer explicitly approves the feature.
  Prerequisites: T-451.
  Outcome: the maintainer approved the feature on 2026-12-25 and asked to proceed with the fold.

- [x] **T-440 Fold the accepted feature into living capabilities.**
  Fold all added, restated and withdrawn requirements, verification and single-requirement rationale into the linked capabilities, retaining cross-feature decisions in the log.
  Verify the retired `L-4`, `L-17`, `L-31` and `L-47` and verify the revised remedies for `L-32` and `L-50`.
  Retire `L-17`: a single-use record that could not be delivered now waits in its source's outbox, sealed, and goes again after a controller restart or a requeue of its dead letter, so no resync needs to find it by its hash; restate the operations guide and the threat model so that only a removed dead letter loses the record, and leave the drop behind a spill to `L-40`.
  Drop `L-4` from the README's limitations, as the sources send queued changes again after a controller restart, and change its introduction from five to the four that remain.
  Drop the operations guide's section on refresh token rotation and the PRFAQ's sentence on it, and restate `R-DOC-1` without it: rotation just works, as the session carries its state and the outbox no longer loses an update, so the section's caveat about a lost update no longer applies; the constitution's note (`CA-13`) and `R-TST-13` stay.
  Review the feature's commits against [Keeping the documents current](../../../docs/development/keeping-docs-current.md), including README, PRFAQ, release notes, Keycloak follow-ups, personas, feedback, roadmap, slides, threat model and developer guide.
  Done when: documentation checks, phase verification and `java .github/scripts/CheckIds.java` pass, every requirement resolves and the specification, plan and tasks are accepted and frozen.
  Prerequisites: T-439 and all other tasks.
  Outcome: the capability files hold the feature, also the requirements it made false without naming them; the user docs, release notes and roadmap follow, see the plan.
