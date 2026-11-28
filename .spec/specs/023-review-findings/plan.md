# 023 Findings of the code review: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-265` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

- `R-PRX-100`: the proxy waits for the first capture report of each cluster, answered or failed, not for the adoption.
  Before `GREEN` exists, a sleeping `BLUE` is never adopted, as `CaptureMonitor.adopt` waits for every cluster's answer unless one records, so the spec's first wording would have kept the proxy unready.
- `R-PRX-105`: the read-back stays within `switchyard.queue.max-size` by a headroom that the admission keeps (`D-273`), not by counting a batch in memory only once its segment is deleted, which would stall the read-back until a whole segment was read.
- `R-PRE-17`, new: the clocks' check gates the wake and the start of a cutover, at 2 seconds instead of the preflight's warning at 5 (user input).

## Versions

Unchanged; no new dependency.
The wire format gains two optional fields (`D-265`, `D-267`); as both sides of an upgrade run the same Switchyard version (`R-STA-10`), no older reader has to understand them.

## switchyard-common

- `WireHeaders.APPLY_BY`, `Switchyard-Apply-By`: the time in epoch milliseconds after which the target must not apply the batch (`D-265`).
- `ConsentSnapshot` gains `clientGranted`, a `Boolean` that is `true` when the consent grants the client itself as a scope; the client then no longer appears in `scopes` (`D-267`).

## switchyard-spi

This part depends on Keycloak's internals and runs in the main loop.

- **Apply fence** (`R-DLV-18`, `D-265`): `ApplyResource.applyBatch`, after it opened the items, applies them through `Guard.run` in a transaction of its own per attempt: it locks the rows of the batch's users and sessions in ID order without waiting, as the race guard does (`D-38`), and retries with backoff until `Switchyard-Apply-By`.
  With the rows locked, it reads the clock: past the time, or without the locks in time, it rolls back and answers `503` with the code `apply_too_late`, and logs one `WARN` line per minute with the batch and how late it was.
  A later batch of the same user or session that the proxy sends after the timeout waits for the locks, so the earlier apply commits or rolls back first; the answer follows the commit.
  A batch without the header, such as one from a test, applies in a transaction of its own without the locks.
- **User fields** (`R-APL-30`, `D-266`): `UserWriter.scalars` writes `email`, `firstName`, `lastName` and `federationLink` also when the item carries them empty, which clears them; the task checks every other nullable field of `UserUpsert` and `FederatedUserUpsert` against `SnapshotReader`, and writes empty those that the reader always fills.
  A federation link that names no component is refused as today; an empty one unlinks the user.
- **Session notes** (`R-APL-31`, `D-268`): `SessionWriter.update` removes the user session's notes that the item does not carry, and `upsertClientSessions` does the same for each client session's notes, and sets its action and redirect URI also when they are empty.
  Keycloak sets no note on the target alone: each `setNote` of Keycloak 26.6.4 on a user or client session runs while that cluster serves a request for the session, whose capture then sends that cluster's snapshot back (found in T-258).
  The task checks which notes Keycloak sets on the target alone, such as at the creation of a client session, and keeps those that the snapshot cannot carry.
- **Consents** (`R-SPI-71`, `D-267`): `SnapshotReader.consent` sets `clientGranted` instead of listing the client among the scopes, and the writer grants the client itself when it is set and resolves `scopes` against the realm's client scopes only.
- **Resync** (`R-RSY-10`, `D-269`): `Dispatcher.resync` sends with the dispatch timeout instead of `RESYNC_TIMEOUT`, so the guard's locks are held as long as for a live dispatch; a timeout answers `502` with the advice to request the resync again.

## switchyard-proxy

Well-specified with fast tests; Sonnet sub-agents may take these tasks, in parallel where they touch different classes.

- **Clock gate** (`R-PRE-17`, `D-276`): `Preflight.CLOCK_TOLERANCE_MILLIS` becomes 2 seconds, and `ManagementRoutes.refuseVersionMismatch`, renamed `refuseBlockingChecks`, refuses a wake and the start of a cutover on `CLOCK_DIFFERS` as on a version mismatch, from the nodes' latest reports and without a call to the clusters.
  `Advice` shows the nodes as a blocker of the wake and the cutover, as it does for a version mismatch; a clock that drifts during recording shows there and in the failed batches of `D-265`, and stops nothing that already runs.
- **Apply-by header** (`D-265`): `Deliverer` sets `Switchyard-Apply-By` to the send time plus `switchyard.delivery.request-timeout` minus five seconds, and treats `503` with `apply_too_late` as a failed attempt that it retries.
- **Startup freeze** (`R-PRX-100`, `D-270`): `CaptureMonitor` records whether each cluster has answered or failed its first capture report; until both have, `WriteGate` decides as if the capture state were `RECORDING`, and `ProxyReadiness` reports not ready.
  With a state file, nothing changes.
- **Cutover requests** (`R-PRX-101`, `R-DLV-19`, `R-PRX-104`, `D-271`):
  - `changeMode` refuses every request with `ENTRY_STEP_RUNNING` while another request is in its entry step, forced or not, as its first check after the parsing.
  - A request that leaves its entry step compares the mode with the one it saw when it entered, and refuses with `MODE_CHANGED_CONCURRENTLY` when it changed.
  - `enterEntryStep`'s timer calls `changeMode(ctx, true)` before `cutoverRun.endEntry()`, so `Ingestion` keeps delivering before it answers until the mode is the draining one.
  - `changeMode` runs the preflight first and computes the refusals after it.
- **Timeline** (`R-STA-24`, `D-272`): `State.cleared` keeps the last `MODE` or `DEADLINE` entry of a drain in progress after the `CLEARED` entry, so `forced()` reads the same answer and the new timeline shows the drain.
- **Forms without a length** (`R-PRX-103`, `D-274`): `readForm` reads a form without `Content-Length`, over HTTP/2 or chunked HTTP/1.1, up to `switchyard.token-body-limit`; past the limit, it forwards what it read followed by the rest of the stream, and skips the marker and the hold as for a large form with a length.
- **Advice** (`R-PRX-102`, `D-275`): `Ingestion.backlog` returns the pending and in-flight counts of `TargetStats` minus the synchronous deliveries in flight toward the target, which it counts from its `synchronous` map, whose size is bounded by the batches in synchronous delivery.
- **Spill accounting** (`R-PRX-105`, `D-273`):
  - While a target may spill, the admission refuses a batch when the queue's bytes plus the batch plus `MAX_BODY_BYTES` (16 MiB) pass `switchyard.queue.max-size`, so the read-back of one batch always has room.
  - The reader refills memory only while the queue's bytes plus the record stay within `switchyard.queue.max-size`.
  - A segment whose delete fails stays in the count and in the list of retired segments; the writer retries the delete at each rollover and logs one `WARN` line per segment.
- **Held requests that disconnect** (`R-PRX-98`): `PublicRoutes` cancels the hold of a request whose connection closes, through the waiter's `cancel`, and frees its slot.

## switchyard-e2e and tests

- `ApplyIT` (`R-TST-17`): checks the known event right after the mixed batch, and the target's send counter before and after.
- `ApplyIT` (`R-DLV-18`): holds the user's row with a database lock past a batch's `Switchyard-Apply-By`, checks that the batch answers `503` at its time and changes nothing, releases the lock, and checks that the user's next batch applies and that a batch past its time is refused at once.
- `DrainingIT` (`R-TST-11`): holds the late batch's apply with a lock on the user's row, as `aHeldDispatchOfARequestToBlueDelaysTheSwitch` does, and checks that the mode stays draining until the lock is released.
- `MultiNodeIT` (`R-TST-12`, `D-277`): the profile writes must succeed, both racing writes set the same field to distinct values, the value on BLUE must be one of them, and GREEN must end with it.
- `FlowsIT` (`R-TST-13`, `R-TST-14`): a new test switches and rolls back with rotation on and `refreshTokenMaxReuse` 0, checking that the latest token works on each cluster and a used one is refused; the logout race accepts only the refusal `invalid_grant` and checks that at least one race produced a refresh batch, through the proxy's ingest counter.
- `SpillIT` or `SpillTest` (`R-TST-15`): each batch applies once and in order per user through the read-back.
  The task uses what the extension already shows about each applied batch, such as its log line; if nothing does, it checks the order in `SpillTest` with a recording `Deliverer` instead.
- `EventStoreEquivalenceTest` and `RequestHoldTest` (`R-TST-16`): the queries use the prefixed keys of open batches; the hold timeout test checks with a recording executor that a timed-out waiter's action does not run.

## Documentation

- `docs/release-notes/0.3.0.md`, under Fixes: one line each for the cleared user fields, the removed session notes, the startup freeze, the out-of-order apply, the cutover requests, the forms without a length and the advice's cost; under Upgrading, that the proxy and the extension must be of the same release, as before, and that a target answers `503` to a batch that arrives too late.
- `docs/operations.md`: the clocks of the proxy and the clusters must agree within five seconds, as tokens already need; a log line `apply_too_late` points there.
- `docs/architecture.md`: the apply's fence in the section on delivery, the startup freeze in the section on the freeze, the spill's headroom in the section on the spill.
- `docs/reference.md`: the code `apply_too_late`, the readiness's new condition, and `CLOCK_DIFFERS` at 2 seconds as a refusal of the wake and the cutover.
- `docs/threat-model.md`: unchanged, as no trust path, endpoint or replicated data changes; the header rides on the authenticated apply request.

## Decisions

- **D-265** The apply locks its users' and sessions' rows first, in a transaction of its own per attempt with the race guard's lock that does not wait and its backoff, and refuses a batch past the time that the proxy sets in `Switchyard-Apply-By`.
  Why: the lock makes a later batch of the same user wait for the earlier apply, and the time refuses an apply that starts after the proxy gave up on it; together they keep the order of `R-DLV-2` without storage on the target.
  The time is absolute, so the clocks must agree within the margin of five seconds, as tokens issued on one cluster and checked on the other already need.
  Alternatives: a fence table of the last `seqId` applied per key, which needs a table of Switchyard's own in Keycloak's database and a stream identity that survives a restart of the proxy; a time relative to the receipt, which misses the time the request waits in Keycloak before it runs; a limitation only, rejected as the overwrite is silent; a lock timeout of the time left in the request's transaction, rejected as `D-38` found lock timeouts above zero not portable, and a failed lock without one leaves a PostgreSQL transaction unusable (found in T-257); a field in the body, rejected as the time belongs to each attempt and not to the batch, and the body is a bare list of items that would need an envelope.
  Revisit if the clocks cannot be kept in sync, or if a target applies batches of users without a row, such as users without import, out of order in practice.
- **D-266** An empty field in a user snapshot clears the field on the target, for the fields that the reader always fills.
  Why: the snapshot is the whole state (`D-26`), and both sides run the same release, so an empty field means empty, not unknown.
- **D-267** The consent snapshot carries the client's own grant as a flag instead of the client's ID among the scopes.
  Why: a string list cannot tell the client from a scope of the same name.
  Alternative: a prefix on the client's entry, rejected as a scope's name may contain it.
- **D-268** The apply replaces a session's notes with the snapshot's.
  Why: the source's notes are the whole state, as `R-SML-3` sends them, and Keycloak sets no note on the target alone.
  Alternative: keeping a note `mirrored_from_peer` as the target's own mark, rejected in T-258 as no code sets it; the apply marks itself through the session's attribute `MIRROR_INBOUND_APPLY` instead.
- **D-269** A resync sends with the dispatch timeout.
  Why: the locks of a resync then last no longer than those of a live write; an operator repeats a resync that timed out, while a user's write cannot wait 10 seconds.
- **D-270** Without a state file, the proxy freezes and stays unready until each cluster answered or failed its first capture report.
  Why: the first round takes about one capture interval, and after it the proxy knows whether any cluster records; waiting for the adoption instead never ends before `GREEN` exists.
- **D-271** One cutover request at a time from the start of its entry step to its mode change, and a request that waited applies only to the mode it saw.
  Why: a forced request that overtakes a waiting one changes the state that the waiting one checked.
- **D-272** Clearing the timeline keeps the entry of the drain in progress.
  Why: whether a drain is forced is read from that entry, and the new timeline should show the drain it belongs to.
  Alternative: a field `forced` in the state file, rejected as the timeline already records it.
- **D-273** While a target may spill, the admission keeps room for one batch of the largest size, 16 MiB, so the read-back stays within `switchyard.queue.max-size`.
  Why: the reader must refill memory before a segment can be deleted, and a reservation at the admission costs operators under 1% of a 2 GiB volume.
- **D-274** A form without a length is read up to the token body's limit and replayed.
  Why: HTTP/2 and chunked requests need no length; refusing them would break clients, and streaming them skips the hold.
- **D-275** The advice's backlog is the counts of `R-PRX-92` minus the synchronous deliveries in flight.
  Why: the same numbers as the status, at O(1) plus the few batches in synchronous delivery.
- **D-276** A node whose clock differs from the proxy's by more than 2 seconds blocks the wake and the start of a cutover, as a version mismatch does; the other checks of the preflight still block nothing (amends `DV-2`).
  Why: the fence of `D-265` holds only while the clocks agree within its 5 seconds, and a refusal before the migration is cheaper than failed batches during it; 2 seconds leave 3 for drift between two reports, which NTP keeps far below (user input).
  Alternatives: marking the node or its cluster not ready, rejected as it would stop the deliveries to a cluster that is otherwise healthy, and the target's `503` already refuses each late batch.
  Revisit if operators report refusals on clocks that NTP keeps in sync, such as on virtual machines that pause.
- **D-277** The multi-node race test takes BLUE's database as the oracle for the order of the racing writes: BLUE ends with the write that committed last, and GREEN must end with the same value.
  Why: the test cannot see the `seqId`s, as the extension logs none and the extended profile runs without tracing, and a batch that reaches the proxy out of commit order makes GREEN differ from BLUE, which the check catches as well (user input).
  Alternative: logging the `seqId` of the proxy's answer in the extension's debug line and reading it in the test, rejected as it changes the extension for a test and adds nothing the comparison misses.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-APL-30` | `ApplyIT`: a user whose email, first and last name are cleared on the source shows them empty on the target; an unlinked user loses the federation link |
| `R-APL-31` | `ApplyIT`: a note removed from a user session and from a client session, and a cleared action, are gone on the target |
| `R-SPI-71` | `ApplyIT`: a consent of a client whose ID equals a scope's name, granting both, replicates both |
| `R-RSY-10` | `ResyncIT`: a resync against a proxy that does not answer returns within the dispatch timeout and a live write of the same user then succeeds |
| `R-DLV-18` | `ApplyIT` as above; `DeliveryTest`: the header is set and a `503` `apply_too_late` is retried |
| `R-PRX-102` | `AdviceTest` and `IngestionTest`: the backlog equals the old computation for pending, in-flight and synchronous batches, spilled ones included |
| `R-PRX-105` | `SpillTest`: a full spill reads back without the counted bytes passing the maximum; `SegmentFilesTest`: a failed delete keeps the bytes counted and is retried |
| `R-PRX-100` | `CaptureAdoptionTest` and `WriteGateTest`: without a state file, a frozen write is refused and the proxy is not ready until each cluster answered or failed; with `GREEN` down and `BLUE` sleeping, the proxy becomes ready and the write passes |
| `R-PRX-101` | `CutoverTest`: a forced request during an entry step is refused; a request whose mode changed during its entry step is refused |
| `R-DLV-19` | `CutoverTest`: a batch ingested during the preflight after the entry step is delivered before it is answered |
| `R-PRX-103` | `HoldTest`: a token request over HTTP/2 without a length is held and its marker stripped; a form past the limit arrives whole |
| `R-PRE-17` | `PreflightTest`: a node 3 seconds off fails the check and one 1 second off passes; `PreflightTest` and `CutoverTest`: the wake and the start of a cutover are refused with `CLOCK_DIFFERS`, naming the node; `AdviceTest`: the advice names the node as a blocker |
| `R-PRX-104` | `CutoverTest`: a cluster that becomes not ready during the preflight refuses the cutover |
| `R-STA-24` | `CutoverTest`: after clearing the timeline during a forced drain, the closing step still skips the pending batches, and the timeline shows the drain |
| `R-PRX-98` | `RequestHoldTest`: a held request whose connection closes frees its slot at once |
| `R-TST-11` … `R-TST-17` | the tests themselves; each task shows the test failing against a change that the test is meant to catch, such as removing the fix or the waiter's `cancel` |
| `R-SPI-8`, `R-PRX-26`, `R-PRX-71` (restated) | the existing tests of the behaviour they now describe: `GuardIT`, `InMemoryEventStoreTest`, `SpillTest` |

## Risks

- The apply's deadline (`D-265`) refuses every batch when a cluster's clock runs more than five seconds ahead of the proxy's: the failed batches show in the status and the `WARN` lines name the clock, and the operations guide names the cause.
- Locking rows before the apply may wait on a live write of the same user on the target; it retries only until `Switchyard-Apply-By`, so it answers before the proxy gives up.
- The fence's row locks turn an apply that changes nothing, such as a user snapshot that equals the target's state, into a write: on PostgreSQL the lock is written to the row and the commit waits for the write-ahead log, as for the capture's guard (`D-38`).
  A performance test is to measure it (user input); if it costs too much, an apply could compare the snapshot before it locks, or use the database's advisory locks where they exist.
- The task of `D-268` found no note that Keycloak sets on the target alone; a later Keycloak version may add one, which the apply would then remove until that cluster's next snapshot.
- A hold's registrations on a batch that stays undelivered while its target is not ready accumulate after their requests time out, as the queue's review noted; `R-PRX-98` accepts them until the batch ends, and the batch's expiry counts only ready time.
  This plan does not change it; the living documents' review lists it as a limitation if the task of `R-PRX-98` cannot remove the registration with the cancellation.
