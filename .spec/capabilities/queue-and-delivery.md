# Queue and delivery

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of how Switchyard keeps the batches it accepted for each target cluster and delivers them: the queue per target, its order by user, session and single-use key, its limit and the refusal while it is full, its indexes and the futures that holds wait on, the spill of a target's queue to disk, the delivery with its retries and its log lines, the purge, the queue's incarnation, the batches a target returns, and the confirmations and negative outcomes that the controller reports to the source.
It collects the requirements `R-DLV-*` and `R-PRX-*` of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [009](../specs/009-hardening/spec.md), [018](../specs/018-queue-spill/spec.md), [019](../specs/019-queue-complexity/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [040](../specs/040-final-endings/spec.md) and [041](../specs/041-final-endings-follow-ups/spec.md) that concern the queue and the delivery, as they hold now.
Since 027, the single controller owns the queue, the spill and the delivery, and the public proxies keep none of them (`CA-28`, `R-PRX-115`); where a requirement below names the proxy as the one that accepts, queues, spills, delivers, purges or shuts down, it holds for the controller, and its options are the controller's.
A route of replication named `proxy` keeps its name, and goes through the controller.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.queue`: the store's seam `SwitchyardEventStore` and its implementation `InMemoryEventStore` with `TargetStats`, and `FailedBatch`, which only formats the `ERROR` line of a batch that failed; the delivery in `Deliverer`, `DeliveryWorker` and `Deliverable`, which tells whether a target may take batches now; the outcomes of each original batch in `OutcomeLedger`, and their calls to the source in `OutcomeCallbacks`; the spill in `SegmentFiles`, `SpillCipher`, `SpillDirectory`, `SpillPayload` and `SpillCorruptException`; and the queue's metrics in `QueueMetrics`.
`QueuedBatch` sits in `….proxy.common`, and the purge's endpoint in `ManagementRoutes` in the root package ([code map](../../docs/development/code-map.md)).
`InMemoryEventStore` also admits a batch at ingestion, which [Ingestion and nodes](ingestion-and-nodes.md) holds; since 040 it applies no rule about what an item means, and drops, supersedes and echoes nothing.

## Goal

Every batch the proxy accepts for a cluster reaches that cluster's extension, in the order its source committed it for each user, session and single-use record, however long the cluster is away, unless an operator purges it, the cluster rejects or returns it, or it fails for longer than the maximum retry time.
The controller confirms each batch to its source once it is applied, and reports to the source each batch it gives up or the target returns, so the source's outbox keeps every change until it is confirmed, and a lost queue costs no change (`R-DLV-25`, `R-DLV-32`, `R-DLV-34`).
The controller stores, orders and delivers batches without reading what an item means: it drops nothing for a logout or a delete and sends nothing back to the cluster a batch came from, as the extensions decide what is final (`R-APL-40`, `R-APL-41`).
Batches that share nothing are delivered in parallel, and one target that is down does not hold up the other.
The heap that the queue takes stays below a fixed number of bytes per target; beyond it the controller refuses batches, which wait in the sources' outboxes, and only an operator who turns the spill on lets a target that takes no batches for hours cost disk instead.
Each operation on the queue costs the same whether it holds ten batches or tens of thousands.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who sizes the heap and the disk, the [on-call SRE](../personas.md#on-call-sre), who watches the queue while one cluster takes no batches, follows a failed batch to the source's outbox and purges the queue of a cluster that will not return, and the [security reviewer](../personas.md#security-reviewer), who checks what the spill files reveal.

## Scope

In scope: the per-target queue and its order, the queue's incarnation and the discard of an ended recording epoch's batches, the delivery to the apply endpoint with its answers, retries, maximum retry time and log lines, the batches a target returns, the delivery's connection pool, the confirmations and negative outcomes to the source, the queue's limit, its refusal while full and the check of its admission, what the controller keeps in memory of a batch that left the queue, the purge, the refusal of a switch while the queue refuses, the spill of a target's queue to segment files with the summary of the spill the controller keeps in memory, and the queue's indexes, running counts and futures.

Out of scope:

- The ingestion endpoint, the `seqId`, the readiness of a cluster (`R-DLV-11`), the admission to the recording epoch and the queue's incarnation, and the pass-through of releases (`R-ING-*`, `R-PRX-165`), which [Ingestion and nodes](ingestion-and-nodes.md) holds, with the logout rules, the echoes and the refusal behind the spill that 040 withdrew (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-83`, `R-PRX-84`, `R-PRX-164`).
- The cutover's entry step and closing step, which deliver before answering (`R-DLV-12`, `R-DLV-13`, `R-DLV-19`, `R-PRX-44`, `R-PRX-45`), the hold of public requests while draining (`R-PRX-19` … `R-PRX-22`, `R-PRX-64` … `R-PRX-67`), the refusal of a cutover with a spill (`R-PRX-12`), and the maximum lifetime of a pooled connection (`R-PRX-48`), which [Routing and cutover](routing-and-cutover.md) holds.
- The status JSON and page, the spill's state in them (`R-STA-23`), the queue's admission and its rates (`R-STA-51`, `R-STA-52`) and the advice, which [State and status](state-and-status.md) holds; the list of failed batches went in 041 (`R-STA-25`, `R-STA-50`).
- The options `switchyard.queue.*` and `switchyard.delivery.*` (`R-CFG-16`), which [Configuration](configuration.md) holds, and the preflight's check of the spill's space (`R-PRE-16`), which [Preflight and hardening](preflight-and-hardening.md) holds.
- The apply on the target, its fence with `Switchyard-Apply-By` (`D-265`), its receipts, its refusal of a crossing change and the lists in its answer, and the source's endpoint for the outcomes (`R-APL-37`, `R-APL-38`, `R-APL-40` … `R-APL-43`), which [Apply and resync](apply-and-resync.md) holds.
- The source's outbox, which keeps every change until it is confirmed, moves a failed one to dead letters, settles, sends again or parks a returned one, retries a missing reference and holds its groups back while the controller's queue refuses (`R-SPI-107`, `R-SPI-113`, `R-SPI-122`, `R-SPI-127`, `R-SPI-128`), which [Capture](capture.md) holds.
- The queue's metrics and traces (`R-MET-10` … `R-MET-13`, `R-MET-23`, `R-TRC-7`, `R-TRC-8`), which [Observability](observability.md) holds.

## Requirements

### The queue and its order

- **R-DLV-1** WHILE a target cluster is not ready (`R-DLV-11`), THE PROXY SHALL not send batches to that cluster and SHALL keep them queued.
- **R-DLV-2** WHILE a target cluster is ready, THE PROXY SHALL send its queued batches to the SPI apply endpoint of the batch's realm such that batches sharing a user ID, a session ID or a single-use key hash are delivered one at a time in increasing `seqId` order, while batches that share none are delivered concurrently up to the configured concurrency limit (`C-8`, `CA-9`).
  (As restated by 003; the 001 text ordered by user ID only, and 002 added the session ID.)
  The store keys a batch by `u:<userId>`, `s:<sessionId>` and `k:<hash>` (`D-25`, `CA-9`); the key `r:<realm>` of a batch with single-use keys serves only the hold of a CIBA poll and does not order deliveries (`D-210`); a batch with no key shares nothing and is ready as soon as it is queued.
  Why one at a time per key: a later snapshot of a user or session must not be overtaken by an earlier one, and the writes of one single-use record, such as a device code and its approval, must apply in order, while the hash does not reveal the key (`CA-9`).
  A single user's capture rate is thus bounded by the target's apply latency (`L-1`).
  The first store walked the queue in `seqId` order with a set of blocked users, those of the batches in delivery and of every batch it skipped, and claimed a batch none of whose users was blocked (`D-8`).
  Why then: one ordered queue with a set of blocked users was simple to get right, kept the store's seam independent of the scheduling, and mapped to a database query for the planned JDBC store; it was linear in the queue's length, fine for the skeleton, to be revisited if long queues made the drain slow.
  [019](../specs/019-queue-complexity/spec.md) did revisit it: the indexes of `R-PRX-91` replace the walk and keep the same order.
- **R-DLV-6** WHILE delivery to one target is blocked, THE PROXY SHALL continue delivery to the other target.
- **R-DLV-7** WHEN a cluster that was not ready at startup becomes ready, THE PROXY SHALL deliver every batch queued for it while it was not ready, without operator action.
- **R-PRX-36** (restated, 031, 040, 041) THE proxy SHALL not discard queued batches when the capture state or the mode changes, or while their target cluster is unreachable or gone; it removes a batch only when the target acknowledges it, when the target returns it (`R-DLV-34`, `R-DLV-35`), when `R-DLV-5` gives it up after the maximum retry time and counts it as failed, when `R-DLV-33` discards it as a batch of an ended recording epoch, or on an explicit purge (`R-PRX-37`).
  (As restated by 009; the 004 text had no maximum retry time.)
  The end that 018 added is the same kind: a batch whose write to the spill fails (`R-PRX-79`); an unreadable spill ends no batch, as it stops the delivery through its queue until the controller restarts (`R-PRX-80`); a rejection with `422` counts as an answer of the target (`R-DLV-4`).
  (The T-440 fold restated it for 031: the 018 text lost the batches of an unreadable spill, and the discard of an ended epoch was missing; 040 removed the drops of `R-PRX-24` and the batch that the logout rules emptied, `R-PRX-94`, and added the return; 041 added the return of a missing reference.)
- **R-PRX-108** (restated, 031, 040, 041) WHEN a batch leaves its target's queue, in any way, such as applied, returned (`R-DLV-34`, `R-DLV-35`), failed, purged, ended by a sleep or discarded with an ended epoch (`R-DLV-33`), THE proxy SHALL keep nothing of it in memory but its counters; the number of its failed attempts, which sets its backoff (`R-DLV-5`), SHALL leave with it.
  Why: data per batch outside the queue needs a removal on each way out, and a new way out forgets it; the delivery kept the failed attempts in a map of its own that only a `204`, a `422` or the expiry cleared, so a purged, emptied or dropped batch left its count behind.
  (The T-440 fold restated it for 031: an unreadable spill no longer loses its batches, but stops the delivery until a restart (`R-PRX-80`); 040 replaced the batch emptied by a logout, which no longer exists, with the return; the 040 text also kept a failed batch's entry in the list of failed batches, which 041 removed with `R-STA-25`.)
  The store's entry counts the failed attempts of its batch, and the claimed batch carries the count to the delivery, which keeps the backoff's policy (`D-287`).
  Why: the entry already leaves the queue on every way out, so the count needs no removal of its own.
  Rejected: removing the delivery's map entry on the purge, the logout, the sleep and the lost spill, as each new way out would need one more removal.
- **R-PRX-109** THE proxy SHALL keep its queue and its spill (018) for the proxy-only route and the drain.
- **R-DLV-26** (restated, 031, 040) WHEN recovering or retrying work, THE SYSTEM SHALL preserve the existing per-key ordering, user-before-session dependencies and apply deadlines without relying on a surviving controller `seqId` or in-memory hold.
  (The 031 text also preserved the logout and deletion suppression and echoes, which 040 withdrew, as the extensions keep an end final from their outboxes, `R-APL-40`.)
  A duplicate, a partial batch removal or an older acknowledgement must not undo a newer confirmed change or silently discard an outstanding item.
  Receipts prevent repeated application of the same obligation, not conflicts with a different change or the first delivery of outstanding work.
- **R-DLV-27** (031) WHILE using the proxy route, including during a drain, THE controller SHALL continue to buffer and order deliveries, enforce readiness, queue bounds and request holds, and distinguish pending recovery from an empty, caught-up queue after restart.
  The direct route continues to bypass this queue outside its existing handover.

### The queue's incarnation and ended epochs

- **R-DLV-29** (031) WHEN the controller starts, THE controller SHALL assign a fresh incarnation ID to each target queue before accepting work.
  Normal cutover and rollback do not change either ID.
- **R-DLV-33** (031) WHEN a committed decision ends a recording epoch, or when a queued batch's epoch differs from the established one, THE controller SHALL discard that batch without delivering it and without an outcome, in memory and in its spill, and log one `INFO` line per cluster with their number and `seqId` range.
  A batch in delivery finishes first, and is discarded if it comes back for another attempt.
  The sources clear the obligations of the ended epoch at the sleep (`R-TST-35`), so nothing waits for these batches, and without this they would wait for a cluster that does not return, or reach the next cluster started under that name, which refuses them as of another epoch.
  A purge stays as the escape hatch for the queue of a stopped cluster that fills up while recording (`R-PRX-37`).
  (The 031 text also discarded the failed batches of that epoch, whose list 041 removed, `R-STA-50`; the T-487 fold restated it.)

### Delivery

- **R-DLV-3** WHEN the target responds with success, THE PROXY SHALL mark the batch delivered and continue with the next one.
- **R-DLV-4** (restated, 041) WHEN the target responds with a not-applicable rejection, THE controller SHALL count the batch as failed, report it to the source (`R-DLV-32`) and continue with the next one.
  (The earlier text kept the batch visible in the status.)
- **R-DLV-5** (restated, 031, 040, 041) IF the delivery fails in any way other than those of `R-DLV-4`, `R-DLV-34` and `R-DLV-35`, THEN THE proxy SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID, a session ID or a single-use key hash with it, until the batch has failed for longer than a maximum retry time, 5 minutes by default and set by an option, counting only the time while the target is ready; THEN it SHALL stop retrying it, and count and report the failure under `R-DLV-32` and `R-LOG-13`.
  (041 excluded the return of `R-DLV-35`, and 040 the return of `R-DLV-34`, which are not retried; 031 replaced the `ERROR` line with the resync body of its users and sessions; as restated by 009; the 001 text ordered by user ID only and retried without end, 002 added the session ID, and 003 the single-use key hash.)
  The backoff starts at `switchyard.delivery.initial-backoff`, `100ms`, and doubles per attempt up to `switchyard.delivery.max-backoff`, `10s`; the maximum retry time is `switchyard.delivery.max-retry-time`.
  A `409` with any code but `CROSSING_CHANGE` and `missing_reference`, such as `apply_retry` for contention on the target's locks, is a failure that this rule retries.
  Why the maximum retry time: a batch that always fails, for example with a `500` from a bug in the apply, would otherwise block the later batches of its users and sessions for good, and a drain would never end; 5 minutes is longer than a node's restart behind a ready load balancer (`CA-22`).
- **R-DLV-18** WHEN a delivery times out, THE system SHALL ensure that the timed-out apply does not commit on the target after a later batch of the same user or session, so the batches of a user or session still apply in `seqId` order (`R-DLV-2`).
  A batch with single-use keys is checked again after the lock of their stripes (`R-APL-45`), which closed `L-43`.
  The proxy sends each attempt with the header `Switchyard-Apply-By`, the time in epoch milliseconds after which the target must not apply the batch: the send time plus `switchyard.delivery.request-timeout`, minus 5 seconds for the clocks and the commit, or minus half the timeout when it is shorter than 10 seconds.
  It treats the target's `503` with the code `apply_too_late` as a failed attempt, which it retries under `R-DLV-5`.
  The target locks the rows of the batch's users and sessions before it applies, and refuses the batch once the time has passed, so a later batch of the same user or session waits until the earlier apply has committed or rolled back ([Apply and resync](apply-and-resync.md), `D-265`).
  The time is absolute, so the clocks of the proxy and the clusters must agree within the 5 seconds; a node whose clock differs by more than 2 seconds blocks the wake and the cutover ([Preflight and hardening](preflight-and-hardening.md), `R-PRE-17`, `D-276`).
  Why: a delivery that timed out left its apply running on the target, which could commit after the next batch of the same user, and overwrite it silently.
- **R-DLV-17** THE maximum retry time of `R-DLV-5` SHALL start to count for a spilled batch only once it is read back and tried, and count only the time while the target is ready, so a target that takes no batches for hours fails no spilled batch.
- **R-DLV-8** (restated, 027, 031) WHILE the controller's mode is `BLUE` or `GREEN`, WHEN the controller accepts a batch, THE controller SHALL answer the extension once it has queued the batch, and deliver it under `R-DLV-2` … `R-DLV-5` in the background; WHILE draining, in the closing step and in the entry step, it SHALL deliver the batch before it answers, and answer with outcome `queued` once the forward timeout, `200ms` by default, expires (`CA-22`, `D-67`).
  A route change neither delivers before it answers nor waits for the queues to empty (`R-PRX-114`, `D-384`).
  Returning from a drain ends this drain-time protection immediately (`R-PRX-140`).
  (031 withdrew the delivery before answering during a route handover, which 027 had added together with the closing step's handover to the direct route without a gap, `D-320`; 009 answered after queueing in a steady mode; the 001 text delivered before answering in every mode.)
  Why: the dispatch timeout then covers only the way to the controller, not the target's database, its JVM and the batches queued before it, so a slow or busy target no longer costs a change when the timeout runs out; while draining, both clusters serve traffic, and delivering before answering keeps a fresh login after a password change, bearer-token and admin REST calls and single-use records causal without widening the hold.
  [Routing and cutover](routing-and-cutover.md) says when the entry step starts delivering before answering (`R-DLV-12`, `R-DLV-19`).
- **R-DLV-14** THE proxy's connection pool for deliveries to each cluster SHALL hold as many connections as the delivery concurrency allows batches in flight.
  Why: the deliverer used Vert.x's default pool of 5 connections per host, so a concurrency above 5 had no effect.
- **R-DLV-15** (restated, 040) WHEN a delivery to a cluster fails with a status other than `200` or `422` and is no return of `R-DLV-34`, or times out, THE proxy SHALL log a `WARN` line with the cluster, the status and the `seqId`, at most once per cluster and status per minute (`D-178`).
  (The 009 text named `204`, the apply's answer of success until 040 answered `200` with a body, `D-389`; a returned batch is logged at `DEBUG`, as the source decides what to send again.)
- **R-DLV-16** (restated, 031) WHEN the target's extension rejects a batch with `422`, THE controller SHALL report the permanent rejection under `R-DLV-32` and `R-LOG-13`: its `ERROR` line keeps the reason and the batch's diagnostic identifiers, such as the user IDs and the user session IDs of its items, read from their clear fields (`R-WIRE-16`), without a resync body, and direct operators to the source's outbox, which keeps the batch's entries as dead letters (`R-SPI-113`).
  (031 replaced the resync body of the `ERROR` line and the status; 041 removed the status's list of failed batches, `R-STA-50`.)
  Why the IDs: Keycloak's user and session IDs are usually random UUIDs that identify no one without the database, though a user of a federation without import has an ID `f:<provider>:<external ID>`, whose external ID can be the LDAP username; they name the users and sessions concerned, and usernames, emails and other attributes stay out of the log, the status page and the traces.
- **R-DLV-20** (withdrawn, 031) Negative outcomes refer to the existing obligations instead of asking the source to recreate them from keys (`R-DLV-32`).

### Confirmations and negative outcomes

- **R-DLV-25** (restated, 031, 040) WHEN every item of a protected batch answered as `queued` is applied, THE controller SHALL confirm the original batch as a whole through an asynchronous, authenticated call to the source cluster.
  An immediate `applied` response or a successful direct apply needs no separate callback.
  The confirmation carries the target's list of its attempts from the answer to the apply (`R-APL-42`, `R-APL-43`).
  (The 031 text also confirmed an item that the controller deliberately superseded, which 040 withdrew with the controller's drops, `R-PRX-24`.)
- **R-DLV-30** (restated, 031, 040) WHILE any original item is still pending, THE controller SHALL withhold confirmation of the entire batch even if it delivered every other item.
  Delivery failure, expiry, a return and a purge confirm nothing.
  (The 031 text also counted an item that the queue dropped, such as a session snapshot suppressed by a matching logout, as superseded, which 040 withdrew with the drops.)
- **R-DLV-31** (031) THE controller SHALL bound pending confirmations in memory per direction, retaining delivery identifiers rather than payloads and accounting for work already in flight.
  WHEN the buffer fills because callbacks are slow or the source is unreachable, THE controller SHALL pause new deliveries in that direction, continue sending confirmations and resume delivery as capacity returns without blocking the opposite direction.
  Group confirmations already waiting for the same source, realm and epoch into bounded calls without adding a batching delay.
- **R-DLV-28** (031) IF the source is unreachable or its confirmation reply is lost, THEN THE controller SHALL retry the confirmation with backoff, not repeat a successful apply merely to obtain another reply from the source.
  A controller crash before confirmation leaves the source's unconfirmed work recoverable under `R-SPI-107`.
- **R-DLV-32** (031) WHEN the controller abandons accepted work because of a permanent rejection, exhausted retries or a failed spill write, THE controller SHALL report the negative outcome and reason to the source for the original delivery attempt.
  Use the same authentication, bounded buffering, backoff and acknowledgement after commit as for positive confirmations (`R-APL-37`, `R-DLV-28`, `R-DLV-31`).
  Until the source records the outcome, the controller must block a switch rather than treat the failed work as drained.
  Controller loss before acknowledgement leaves unresolved work recoverable under `R-SPI-107`.
- **R-DLV-34** (040) WHEN the target refuses a delivered batch with `CROSSING_CHANGE`, THE controller SHALL remove the batch from its queue without retrying it, report the outcome `returned` with what the refusal names to the source as `R-DLV-32` reports a negative outcome, and continue with the next batch of the lane.
  The controller counts a returned batch neither as delivered nor as failed, and treats a `409` as a return only when its body carries the code `CROSSING_CHANGE`.
  Why: a refused batch that waited in the lane would hold back the end that settles it (`R-SPI-122`).
  Rejected: retrying a refused batch in the controller's lane (`R-DLV-5`), which deadlocks when both clusters delete a user while each holds an earlier unconfirmed update of it: each refuses the other's update, and each deletion waits in the lane behind its own refused update.
- **R-DLV-35** (041) WHEN the target answers a delivered batch with `missing_reference`, THE controller SHALL remove the batch from its queue without retrying it, report the outcome to the source with the code and what the answer names, as `R-DLV-32` reports a negative outcome, count it neither as delivered nor as failed, and continue with the next batch of the lane.
  Why: the source retries it with its own backoff and limit on both routes (`R-SPI-127`), so the time the operator has for the edit on the second cluster does not depend on the route; a retry in the controller's lane would give up after `switchyard.delivery.max-retry-time`, 5 minutes by default, and hold the lane's later batches of the same users and sessions meanwhile.
  `Deliverer.finish` reads a `409` as `missing_reference` when its body names a kind and a name, records the version header as for `200` and `422`, and returns the batch through `store.returned`; `OutcomeLedger.returned` reports every obligation of the batch as a failure to retry with the code, and the one whose item names the object carries its kind and name; a batch forwarded during a cutover answers `queued`, and its outcome follows by the call (`R-SPI-127`).

### The queue's limit

- **R-DLV-10** (restated, 031, 041) IF a batch would take the bytes of the batches still queued or being delivered for a target cluster beyond its limit in force, THEN THE PROXY SHALL not store it, respond `503` with the code `QUEUE_FULL` and the reason, count each rejected batch as `rejected` for that target in the status, and log at `INFO` one line when the queue starts to refuse batches after it accepted them without a refusal for the interval of `R-STA-45`, and one line, with how long it refused and how many batches, once it has accepted them again for that interval without a refusal, and the changes between refusing and accepting within such a period at `DEBUG`, and no line per rejected batch, as the source's outbox keeps it and sends it again (`D-30`, `R-SPI-109`).
  (The 031 text logged one `WARN` line when the queue became full and one `INFO` line when it accepted batches again; 031 removed the key file and the parked keys; as restated by 018; the 002 text had one limit, the configured maximum, for the batches' JSON in memory; 024 restated the rationale of the lost batches for the shutdown's counts.)
  The bytes are those of the batches' ingested JSON in memory and those the spill takes on disk, its records with the 64 bytes each adds, the records read back from segments not yet deleted; the proxy SHALL write no record to the spill that would take them beyond the limit, whatever it reserved at admission, and fails such a write as a write to a full disk (`R-PRX-79`), so the files never take more than `switchyard.queue.max-size` (`D-233`).
  The limit in force is `switchyard.queue.max-size`, `2G` by default, for the unserved cluster while the spill is on; and `switchyard.queue.memory-size`, `64M` by default, for the serving cluster, for both targets while draining, as neither spills then, and for both when the spill is off (`R-PRX-75`).
  While a target may spill, the admission also keeps room for one batch of the largest size, 16 MiB, plus a record's 64 bytes, so it rejects a batch that much before `switchyard.queue.max-size` (`D-273`).
  Why the reserve: the reader must refill memory before a segment can be deleted, and a reservation at the admission costs operators under 1% of a 2 GiB volume; `R-PRX-105` states the bound during the read-back.
  Why a bound in bytes and a refusal (`D-30`): an unbounded queue ends in an out-of-memory error, and the restarted proxy loses every queued batch and starts in its initial mode, so the administrator has to restart the migration; refusing new batches keeps the order of the stored ones.
  A batch the controller refused stays in the source's outbox, and one it gave up is reported to the source (`R-DLV-32`), so no lost batch needs a resync body; a line per batch would flood the log.
  Why `INFO`: the outboxes keep the refused changes (`R-SPI-81`), so a full queue needs no action of its own, unless it lasts, which the status shows (`R-STA-51`) (user input); why per period: a catch-up refuses and accepts again every cycle (`R-DLV-36`), which would log two lines per cycle for hours.
  `RefusalPeriods` ends a period after a minute (`NodeReports.RATE_WINDOW_MILLIS`) of accepting, judged by the timer of a second that also samples the rates of `R-STA-52` (`D-400`).
  Rejected: evicting old batches to make room for new ones.
  Why two limits: a bound of `switchyard.queue.max-size` in memory would let the default `2G` reach the heap; the serving cluster's queue refuses batches at `64M`, as before the spill.
- **R-DLV-36** (041) WHEN a target's queue refused a batch because it was full (`R-DLV-10`), THE controller SHALL keep refusing that target's batches with `QUEUE_FULL` until the bytes of its queue fall below three quarters of its limit in force, and SHALL then accept batches again up to the limit, judging each batch and each check (`R-PRX-167`) by the bytes and the limit at that moment, so a purge or a restart that empties the queue ends the refusal at once; WHILE batches wait for the spill's writer beyond its bound (`R-PRX-86`), THE controller SHALL refuse batches with the same `QUEUE_FULL` and answer checks (`R-PRX-167`) that the queue does not accept batches, without a low watermark of its own.
  Why: without a low watermark the queue frees room one delivered batch at a time, so each node that the room wakes (`R-SPI-128`) sends a few batches of which one fits, and the others cost a claim, an upload and a settle for a refusal; from three quarters of its limit an opening takes a burst, which leaves about one refusal per node per cycle, and the rest keeps the target busy while the sources refill it; a quarter rather than half of the limit keeps the cycles of filling and draining short and the queue fuller, a smoother sawtooth, at the price of more cycles, each of which the outcome calls start without delay (`R-SPI-128`, user decision); the state that the machines use is the one the status shows (`R-STA-51`), so both agree (user decision); the spill's read-back waits for room in memory for the same reason (`R-PRX-70`).
  Why the limit at that moment: the limit in force changes only with the mode while the spill is on, when draining sets `memory-size` (`R-DLV-10`), and a switch waits for an empty spill (`R-PRX-12`, `BACKLOG_SPILLED`), so the memory part, never above `memory-size`, does not exceed the new limit; a stored state would need a reset of its own for a purge and a restart.
  Why the spill's writer shares the answer: with the spill on, the queue has room on disk and no urgency to take more batches, and a call of outcomes after deliveries makes a node check again soon (user decision); the spill is opt-in and planned for removal, so it gets no code of its own.
  Rejected: a credit that the controller grants the sources in its answers, or a controller that fetches the batches, which avoid refusals altogether but change the protocol of both sides; a fixed pause after a refusal, which leaves the queue idle when the target drains it fast.
  Why a flag in the store's queue (`D-399`): `InMemoryEventStore` keeps `refusing` with `refusingSince` and `lastRefusal`, set under the store's lock at the first refusal for room and judged at each admission and check against the limit at that moment, as one lock already orders admissions; a purge and a restart clear it without a reset of their own.
- **R-DLV-37** (041) IF a batch is larger than its target's limit in force (`R-DLV-10`), with the reserve of the read-back while the target may spill, so that it would not fit into an empty queue, THEN THE controller SHALL refuse it with `413` and the code `BATCH_TOO_LARGE`, with a reason that names the batch's size, the option of the limit and its value, log it at `WARN` once per target until the limit changes, and count it neither as a refusal for lack of room (`R-DLV-36`) nor as a reason to refuse other batches.
  Why: such a batch never fits, so a `QUEUE_FULL` would close its node's gate (`R-SPI-128`) while each check finds the queue accepting, and the node would send it, be refused and close its gate again, holding back all its other groups; as a failure of its own the source retries it while the controller is ready and moves it to a dead letter after `outbox-max-retry-time` (`R-SPI-81`), with the reason and the action to raise the option; it needs a `memory-size` below the 16 MiB a batch may take, which no production setup should have, but the answer makes the cause explicit (user decision).
  Rejected: a minimum of 16 MiB for `memory-size`, which needs a path of its own for the tests that force a full queue with a small one.
  Why `413` (`D-402`): it is the status for a body too large, judged before the room, and the extension leaves its gate open for any code but `QUEUE_FULL`, so it treats the answer as a failure of the group; the batch counts not as `rejected`.
- **R-DLV-9** (withdrawn, 031) The controller no longer reports, at a graceful shutdown, the batches its queue discards nor that the clusters record: a shutdown loses no recorded change, as the sources send their changes again to the next controller (`R-DLV-30`), so the lines named nothing to act on; `R-LOG-11` says when the shutdown completed (maintainer decision).
  The counts of `D-286` went with it; the store still keeps no list of `seqId`s for a report (`D-281`).

### Purge, admission and switches

- **R-PRX-37** (restated, 031, 041) WHEN the controller receives an authenticated `POST /q/switchyard/queue/purge` that names a target cluster, THE controller SHALL remove every batch queued for that cluster that is not in delivery, delete its spill files, and replace only that queue's incarnation ID as part of the purge, leaving the recording epoch and the source outboxes unchanged; it SHALL log an `INFO` line with the number of batches, their `seqId` range and the number of failed batches cleared, and respond with the same.
  (041 removed the emptying of the list of failed batches and their number in the log line and the answer, `R-STA-50`; 031 added the incarnation ID, and with no parked keys there is no key file to delete, `R-PRX-164`; 024 restated it; the 004 text logged a `WARN` and had no spill, which 018 added.)
  The existing purge restrictions (`R-PRX-38`) and the exclusion of batches in delivery remain.
  The body is `{"target":"BLUE"}` or `{"target":"GREEN"}`; a missing or unknown target answers `400`.
  Why `INFO`: the operator asked for the purge and its answer reports the same, so the line records an action and asks for none.
  Why the incarnation ID: a purge is not supersession, so the sources keep the purged batches' obligations and send them again (`R-DLV-30`), and a dispatch checked against the purged queue cannot enter its replacement (`R-ING-10`).
- **R-PRX-38** IF a purge is requested while the mode is draining, for the cluster that the mode routes to, or for a cluster that is ready (`R-DLV-1`), THEN THE PROXY SHALL reject it with `409` and the reason, with the codes `PURGE_WHILE_DRAINING`, `PURGE_ROUTED_TARGET` or `PURGE_READY_TARGET`.
  The readiness is the `ReadinessMonitor`'s last tick (`D-83`).
  Why: the purge is an escape hatch for a cluster that will not return, for example when the queue of a stopped `BLUE` fills up before its clone starts; a cluster that answers ready still serves or may serve users, and the purged batches would be missing there for good.
  Rejected: no check, so an operator could purge a running rollback target by mistake; a check that the cluster is unreachable, so a cluster that is up but fails its readiness, for example because its database is down, could not be purged; a confirmation parameter, which an operator sends by habit; a fresh readiness probe per purge, slower with the same answer.
  Accepted risk: a cluster that is starting, such as a fresh clone before it is ready, can be purged, which drops the batches it needs since waking; the operations guide warns against it.
  Revisit: when operators report a purge they needed while the cluster was ready, or a purge that dropped a starting clone's batches.
- **R-PRX-107** (withdrawn, 041) The clearing endpoint goes with the list of failed batches (`R-STA-25`, `R-STA-50`); a request to it answers `404`.
  The 024 text was: WHEN the proxy receives an authenticated `POST /q/switchyard/queue/failed/clear` whose body names a target cluster, THE proxy SHALL empty that cluster's list of failed batches and its omitted count, keep `failed`, log an `INFO` line with the caller's address and the number of batches cleared, and respond with the same.
  The body is that of the purge, and a missing or unknown target answers `400`.
  Why: once the operator has resynced the failed batches or decided not to, the status and its verdict show what is still open, without a restart that loses the queue.
  The clearing is refused in no mode, and answers `200` with `0` when nothing is open (`D-285`).
  Why: it changes no queue, delivery or route, only what the status reports.
  Rejected: a resync that clears the failed batches it covers, as whether a resync covers a batch, and whether the target applied it, is not reliable to tell, so the operator clears them.
- **R-PRX-167** (041) WHEN a node of a source checks the controller (`R-SPI-128`), authenticated as its batches are, THE controller SHALL answer whether its queue for the source's peer accepts batches (`R-DLV-36`) and whether that peer is ready (`R-DLV-11`), without reading a body or storing anything.
  Why both: the batches need room in the queue, the releases a peer to pass them to (`R-SPI-128`), and the controller knows both without asking the peer again (user input).
  The check is `GET /q/switchyard/admission?source=BLUE`, authenticated as `/q/switchyard/events`, and answers `200` with `accepting` and `peerReady` (`R-WIRE-21`); it counts nothing.
- **R-PRX-168** (041) WHEN an operator requests a switch without `force`, IF the queue toward the switch's target refuses batches at that moment (`R-DLV-36`), THEN THE controller SHALL refuse the switch at once with `409` and `QUEUE_FULL`, naming the target, before the entry step and its wait of 10 seconds (`R-DLV-12`, `R-DLV-13`), and leave traffic on the serving cluster; a switch with `force` SHALL pass the full queue, as it passes the outbox entries that the controller has not accepted (`R-PRX-162`).
  Why a forced switch goes: the operator who forces a switch accepts that changes still in the outboxes arrive after it, which a full queue only adds to; refusing it would leave no way to switch while the target's queue stays full (maintainer's review).
  Why: the refusal then names its cause, a catch-up that is still running, and the operator waits for it instead of searching the cluster's log and its connection to the controller (user decision); the same code as the status's warning and the extension's answer, so one code means one state.
  Why before the entry step: during a catch-up the queue holds batches older than 10 seconds, so the entry step would refuse with `BACKLOG_TOO_OLD` at once and hide the cause, and a wait cannot end a catch-up that takes minutes.
  Rejected: `OUTBOX_NOT_ACCEPTED` or `BACKLOG_TOO_OLD` with the status's `REFUSING` as the hint, which hides the cause from a caller that reads only the answer; a check at the end of the entry step, which `BACKLOG_TOO_OLD` precedes.
  `ManagementRoutes.enterEntryStep` asks the store after the check of the established epoch, and the refusal names forcing as the other way.

### Spill

- **R-PRX-68** (restated, 040) WHILE the mode is `BLUE` or `GREEN`, WHEN the batches in memory for the unserved cluster pass `switchyard.queue.memory-size`, as their JSON bytes, THE proxy SHALL append each further batch for that target as one record to the target's current segment file, without forcing it to disk, and keep appending until it has read every segment back; then it SHALL delete them and queue in memory again.
  A record is a header in clear, with the batch's `seqId`, its size, its time of acceptance and the length of the rest, followed by the nonce, the batch's trace context (`R-TRC-7`) and the batch serialised again as the JSON of the wire format, both encrypted (`R-PRX-76`), and the tag; the proxy serialises the batch it holds after parsing, as it does not keep the bytes it received, and parses the record again when it reads it back.
  The files are binary, not JSON lines, so a record adds only 64 bytes to the batch's JSON: 36 for the header, 12 for the nonce and 16 for the tag, and no encoding of the encrypted bytes; the items' bodies stay encrypted end to end and keep their own encoding inside the JSON.
  (024 added the size and the time of acceptance to the header, `R-PRX-106`; the 018 header held the `seqId` and the length, and a record added 44 bytes; until 040 the proxy serialised the batch after the rules of `R-PRX-24` and `R-PRX-25`.)
  The segments, of 64 MiB each, and the disk bound are `R-PRX-71`.
  Why a spill (`D-131`, `D-206`): operators size storage for a queue more readily than heap, so memory stays fixed and only the disk grows while a cluster is away, which is mostly planned work: the new cluster is built, its database cloned and migrated, or the old one stopped and kept for a rollback; disk is cheaper than heap, appending and reading in order needs no search, and the bodies stay encrypted with a key the proxy never holds (`D-97`).
  Why an overflow of memory only (`D-206`): the goal is to save memory and to make the sizing simple, one option in bytes for the heap and one for the disk; the proxy empties the files when it starts, so a restart, graceful or not, loses the queue as before (`L-4`), which drops the save at a graceful stop, the read-back at startup, `seqId` values above the spilled ones and a torn last record.
  Why only the unserved cluster's queue: a logout ingested from a cluster changes the queue for that same cluster, the batches of the other cluster waiting to be applied there (`R-PRX-24`, `R-PRX-25`); a spilled batch there would be neither visible to the second rule nor rewritable by the first, and that queue is normally empty, as the other cluster takes no traffic; the queue for the unserved cluster holds the serving cluster's own changes in order, which the ordering keys keep and no rule rewrites.
  Since 040 no rule rewrites either queue; the serving cluster's queue still does not spill, as it is normally empty and bounded by `switchyard.queue.memory-size` (`R-DLV-10`), and the cutover into draining is still refused while a target spills (`R-PRX-12`).
  Why not while draining (`D-131`): a spill while draining needs the logouts of spilled batches in memory, or a hold that answers `503` after its timeout while a spill exists; instead the cutover into draining is refused while a target spills (`R-PRX-12`).
  Why inside the store (`D-222`): the spill lives inside `InMemoryEventStore` as a source that refills memory in `seqId` order, not as a second `SwitchyardEventStore`, as the claims, the logout rules and the accounting all work on batches in memory and the spill only defers when a batch becomes one.
  Rejected: an embedded H2 or PostgreSQL queue, or a `JdbcSwitchyardEventStore` (`C-12`, `CA-1`); keeping the files across a graceful stop, as `D-131` planned, for a restart that already interrupts traffic; a threshold in batches, which does not translate into heap; forcing each record to disk, which adds latency for a crash that loses the batches in memory anyway; an index of the spilled batches' keys in memory; a flag on session snapshots so the target skips an update of a missing session, which changes the wire format and loses the healing of sessions; a separate store that wraps the memory store, which the rules would have to look through.
  Revisit: if operators need the queue across a restart or a crash.
- **R-PRX-71** (restated, 023, 031) THE proxy SHALL write the spill as segment files of 64 MiB each, a constant and no option, and delete a segment once every record in it is read back, so delivered batches free the disk during a catch-up; a target's queue in memory and its spill files together stay within `switchyard.queue.max-size` (`D-233`).
  (031 removed the parked keys; the 018 text bounded the disk by `switchyard.queue.max-size` plus at most two segments and 44 bytes per batch.)
  The admission counts each spilled batch as its record and the bytes on disk not yet freed, plus the incoming batch, and the writer refuses a record that would pass the maximum (`R-DLV-10`).
  Why (`D-233`): operators size the volume from the option alone, and the proxy never writes more; the record the proxy serialises can be larger than the ingested batch, and the echoes took no reservation until 040, so only the writer can guarantee the bound.
  Rejected: counting the ingested bytes only, which needed a margin of two segments and about 2% on the volume.
- **R-PRX-69** THE proxy SHALL NOT block the event loop on the spill files: it SHALL read and write them with non-blocking file I/O where its platform offers one, and otherwise on a thread of its own per target, not Vert.x's shared worker pool; that writer appends the batches in `seqId` order, each write completes or fails for its own batch, with no buffer of the proxy's own across batches, as the operating system buffers them already.
  Each target has one writer thread and one reader thread, `switchyard-spill-writer-BLUE` and so on, started at its first spill (`D-224`).
  Why: a write or read can block on the disk, and a blocked event loop stalls all public traffic; without a buffer across batches, an error such as a full disk surfaces at the write of the batch concerned and not at a flush of several, so the proxy knows which batch it failed (`R-PRX-79`).
  Why threads of their own: on Linux, only io_uring does file I/O without blocking, and Quarkus 3.40 ships Netty 4.1, which has none for files; Vert.x's `AsyncFile` opens an `AsynchronousFileChannel` on the shared worker pool, whose blocking writes would hold up the other blocking work there, such as the capture monitor and the management routes; only the unserved cluster spills, but either can be it, and a reader that reads a segment does not delay a write, so the batches waiting for the writer stay below their bound (`R-PRX-86`).
  Rejected: one thread for both targets; an executor shared with other work; `AsyncFile` on the shared worker pool, which blocks a worker as a thread of its own would.
  Revisit: when the platform ships io_uring for files.
- **R-PRX-86** (restated, 031) WHEN the proxy spills a batch, THE proxy SHALL assign its `seqId` and hand it to the target's writer under the queue's lock, keep it in memory until the writer has written it, without forcing it to disk, and answer the extension with `202` and its `seqId` (`R-ING-1`) once it is handed over, without waiting for the write; IF 10,000 batches already wait for the target's writer, THEN THE proxy SHALL reject the batch as one beyond the queue's maximum (`R-DLV-10`), with the reason that the spill's disk is behind.
  Why at the hand-off: the disk leaves the extension's request path, so a slow write, such as a stall of a disk in a container short of memory, does not hold the extension's send for a batch that the proxy then writes and delivers; a batch in the hand-off waits in memory as one in the queue does, and a restart drops it as it drops them, while the source's outbox still holds its obligations and sends them again (`R-DLV-30`), so the answer promises no more than it does for a batch in memory; a failed write is the rare case, and its negative outcome returns the obligations to the source's outbox (`R-PRX-79`).
  Why a bound: without one, a stalled disk lets the waiting batches grow in the heap without limit while Keycloak keeps sending; 10,000 batches of about 4 KB are about 40 MB per target, a constant and no option, which the heap holds and a disk that keeps up never reaches; the refused batch stays in the source's outbox, which sends it again, as for a full queue.
  Rejected: answering once the record is written, so a failed write reaches the extension and its log, as a disk slower than the dispatch timeout then fails the send although the proxy delivers the batch.
  (The T-440 fold restated its Why for 031: the extension logs no resync body, and a refused or dropped batch stays in the source's outbox.)
- **R-PRX-70** THE proxy SHALL read records back into memory only once the batches in memory for the target fall below half of `switchyard.queue.memory-size`, and then up to it, SHALL read only up to the end of the last completed write, which the writer publishes in memory, so it never meets a partial record, and SHALL switch back to memory only under the queue's lock, after it read every record written, so no batch passes another.
  Why half: refilling after each delivered batch would read one record at a time; a fixed low-water mark needs no option.
- **R-PRX-106** WHILE a target's queue spills, THE proxy SHALL keep in memory a summary of the spill, not data per spilled batch, and keep in each batch's record what the read-back and the accounting need, such as its size and its time of acceptance, so the heap that the spill takes does not grow with the number of spilled batches.
  The status's counts of `R-STA-23`, the oldest batch's age, and the purge's number of batches and `seqId` range (`R-PRX-37`) SHALL stay exact.
  Why: the proxy kept a few hundred bytes of heap for each spilled batch, so a long spill of small batches could exhaust the heap that the spill exists to save.
  Rejected: a bound on the number of spilled batches, a second limit that operators would size, while the data in memory is not needed.
  The spill keeps counters, the metadata of its first unread record and of the record after it when the writer wrote it second, and the reader peeks at the next record's header (`D-279`).
  Why: the counts, the oldest batch, the purge's range and the read-back's bound need only the first unread record and the totals; the record after it covers the one race, a record written between the reader's peek and its lock.
  Rejected: a summary per segment, as it still needs the first unread record within its segment and adds state; reading the next record ahead whole, as it holds a batch of up to 16 MiB outside the queue's accounting; peeking under the lock, as a slow disk would then block the ingestion.
  The header of a record carries the batch's size and its time of acceptance next to its `seqId`, in clear and authenticated as the encryption's associated data (`R-PRX-68`, `R-PRX-76`, `D-280`).
  Why: the reader reads them without decrypting the record, and they tell no more than the record's length and the file's times already do; the header grew by 20 bytes, which the queue's maximum counts, 1% for refresh batches of 2 KB.
  Rejected: the size and the time in the encrypted payload, as the peek would then read and decrypt the whole record.
- **R-PRX-105** THE proxy SHALL keep a target's queue in memory and its spill files together within `switchyard.queue.max-size` also while it reads the spill back, and keep a segment's bytes in the count until its file is deleted, retrying a delete that failed.
  The reader refills memory only while the queue's counted bytes plus the next record stay within the maximum, and the reserve that the admission keeps while a target may spill leaves room for one batch of the largest size (`R-DLV-10`, `D-273`).
  A segment whose delete fails stays in the count and among the segments to delete; the writer retries the delete at each rollover to a new segment, and the proxy logs one `WARN` line per such segment.
  Why: the read-back counted a batch in memory before its segment left the disk, so the queue could pass its limit by about one segment, and a segment whose delete failed left the count while it stayed on disk.
  Rejected: counting a batch read back in memory only once its segment is deleted, which would stall the read-back until a whole segment was read.
- **R-PRX-72** (restated, 027, 041) THE controller SHALL write the spill files, when the operator turns the spill on, to a directory of their own, `switchyard.queue.spill-directory`, apart from the state file's (`switchyard.state.directory`, `R-PRX-28`), and the container image SHALL set no spill directory.
  The option has no default (`R-CFG-16`); an operator who turns the spill on gives the controller a directory of its own, apart from the state file's; a public proxy needs no spill directory (`R-CFG-19`).
  Why: operators can give it a volume of their own, sized from `switchyard.queue.max-size`; it needs no persistence, as the controller empties it when it starts, so a Kubernetes `emptyDir` with a size limit suffices, while the state file needs a persistent volume.
  (The 027 text had the container image set a directory of its own, `/home/build/spill`, and the default `spill`, relative to the controller's working directory.)
- **R-PRX-73** IF the spill directory cannot be created, emptied or written when the proxy starts, THEN THE proxy SHALL refuse to start and name the directory and the cause.
  Why: the default `switchyard.queue.max-size` of `2G` is safe only with a disk behind it; a proxy that starts without one could take up to `2G` of its heap for a queue and run out of memory while the other cluster is built, which is what the queue is for.
- **R-PRX-74** WHEN the proxy starts with the spill on, IF the free space of the spill directory is below `switchyard.queue.max-size`, THEN THE proxy SHALL log a `WARN` line with the free space and the space needed, and start.
  Why: a disk that fills while the other cluster is built refuses batches, which costs a resync, and operators expect that least; the check is a hint, not a refusal, as other files may share the volume and free space changes; the preflight checks it again later (`R-PRE-16`).
- **R-PRX-75** (restated, 041) WHERE the operator leaves `switchyard.queue.spill-directory` empty or unset, THE proxy SHALL NOT spill, SHALL bound the queue by `switchyard.queue.memory-size` and ignore `switchyard.queue.max-size`, and SHALL log at its start which of the two it uses; `R-PRX-74` and `R-PRX-81` apply only with the spill on.
  Since 041 this is the default (`R-CFG-16`).
  Why: an operator with no disk, or one who prefers the loss and the resync to the disk, runs the queue in memory as before the spill.
  (The 018 text turned the spill off only for an empty value set by the operator.)
- **R-PRX-76** (restated, 031) THE proxy SHALL encrypt and authenticate each record of a spill file with AES-GCM under a random key it generates once per process and keeps only in memory, never written or configured, with a nonce from a counter that never repeats under that key, and the record's header with the batch's `seqId` as the associated data, so a record cannot be swapped for another and its header cannot be changed.
  (024 extended the associated data from the `seqId` to the whole header, `D-280`; 031 removed the key file of parked keys.)
  The key is AES-256, generated at the process's first spill and shared by both targets; the nonce is 4 random bytes chosen with the key and an 8-byte counter that all of them share (`D-225`).
  Why encrypt: the bodies are already encrypted end to end (`D-97`), but the clear fields of a spill of gigabytes are a bulk record of which users signed in to which clients and when, which can reach volume snapshots, backups or a reused disk; as the proxy empties the files when it starts, a key that lives as long as the process suffices, so there is nothing to configure, rotate or store, and a copied volume or the files left by a crash stay unreadable.
  Why a counter: it never repeats under one key, while random 96-bit nonces would need a bound on the number of records; the random prefix keeps two processes on a copied volume apart, though their keys differ anyway.
  Rejected: encrypting only the clear fields, as encrypting the whole record is simpler and needs no knowledge of the batch's fields; random nonces per record.
- **R-PRX-77** (restated, 031) THE proxy SHALL create the spill files readable and writable only by its own user.
  (031 removed the key file.)
  Why: the records are encrypted, but the files' sizes and times still show the traffic, and a narrow mode costs nothing.
- **R-PRX-78** THE proxy SHALL keep the order of each user's and session's batches across the change from memory to file and back, and claim spilled batches under the same rules as the others (`D-25`).
- **R-PRX-79** (restated, 031) WHEN a write to a spill file fails, for example because the disk is full, THE controller SHALL cut the segment back to the end of its last complete record, drop the batch, count it as failed, and report the failed attempt under `R-DLV-32` and `R-LOG-13`.
  (031 replaced the `ERROR` line with its resync body.)
  Why: the controller has answered the extension already (`R-PRX-86`), so the source learns of the failure from the negative outcome, and its outbox returns the obligations to automatic retry (`R-SPI-113`).
- **R-PRX-80** (restated, 031) WHEN a spill record cannot be read, decrypted or parsed, THE controller SHALL stop delivery through the affected queue, log an `ERROR` naming the target, cause and unread batch count, and report the failure and operator action in status.
  Do not reset the queue automatically or confirm unread work.
  Block cutover and rollback while the fault persists, including completion of an ongoing switch.
  A purge does not clear the fault.
  After the operator restarts the controller, use normal queue replacement and recovery checks (`R-DLV-29`, `R-SPI-107`, `R-PRX-156`, `R-PRX-159`).
  (The 018 text deleted the spill files, counted the unread batches as lost and asked for a new clone, until a purge or a sleep.)
  Why: with the rules above and the files emptied at each start, only a bug, a faulty disk or tampering leaves such a record; the sources still hold the unread work in their outboxes, so the controller confirms none of it, and a restart replaces the queue.
  Rejected: skipping the record and continuing, as AES-GCM authenticates every other record.
  Revisit: if such records occur.
- **R-PRX-81** (restated, 031) WHEN the controller starts, THE controller SHALL delete the spill files left in the spill directory, and, when it finds any, log one `INFO` line with their number, without reading them, saying that the clusters keep the changes in their outboxes and send them again (`R-DLV-30`).
  (The 018 text also deleted the key file and logged an `ERROR` line with the number of parked keys and the recovery action for the lost changes.)
  Why: the line follows a stop that loses nothing the clusters recorded, so it names no recovery action.
- **R-PRX-85** (withdrawn, 031) Replaced by the refusal of `R-PRX-164`: the controller parks no keys, so it keeps no key file.

### Indexes and waiting without polling

- **R-PRX-91** THE proxy SHALL index every batch queued in memory per target by its ordering keys: a chain per key and a ready set, so a claim takes the lowest `seqId` of the ready set in O(log n) up to the limit of batches in delivery, and the end of a batch removes it from its k chains and adds each successor that now heads all its chains to the ready set in O(k log n).
  The indexes cover the waiting batches too, not only those in delivery, as a completion would otherwise scan to find the next batch to release; they cover the batches in memory only, so their size follows `switchyard.queue.memory-size` and not `switchyard.queue.max-size` (`A-79`).
  A batch that a batch before it blocks is not looked at until that batch ends; a batch that shares no key with it is in the ready set from the start and passes the waiting ones.
  The indexes are chains per hold key, a ready set, a map of the batches in backoff, a set of the failing batches and running counts, kept in the store under its lock (`D-256`).
  Why: the least that gives each operation its cost, with nothing a second thread must keep consistent; batches enter memory in `seqId` order, so a chain needs no sorting; with n batches and the walk of `D-8`, draining a backlog cost O(n²).
  Rejected: a map of futures with a compare-and-set; a graph of dependencies; Kahn's counts of open predecessors per batch.
  Revisit: Kahn's counts are the fallback if the scaling test shows that the wakes cost more.
- **R-PRX-92** THE proxy SHALL keep per target running counts of the pending, in-flight and failing batches and their bytes, take the oldest batch from the head of the queue, and expire only the failing batches, so the status, the metrics and the advice cost O(1), the expiry O(failing), and the ingest's check whether a batch of the target waits for delivery (`R-MET-11`) O(1).
  A batch waits when the ready set holds one or a batch is in backoff; a batch that waits behind one in delivery does not count (`D-263`).
  The oldest accepted time is the first batch's in the queue, as the oldest `seqId` is its key (`D-259`).
  Why: batches are accepted in `seqId` order, and a spilled batch keeps its time while it is read back before any later batch enters memory; a clock that steps back shows a smaller age for a moment.
  Rejected: a second index by accepted time.
- **R-PRX-93** (withdrawn, 040) The queue keeps no index of logouts, as no rule compares batches any more (`R-PRX-24`, `R-PRX-25` withdrawn).
  The 019 text was: THE proxy SHALL find the batches that `R-PRX-24` and `R-PRX-25` compare through the chains of the user and the session and an index of the queued logouts and deletions by user and session, so the rules cost O(items of the batch × the queued batches that name the same user or session) and no longer scan the source cluster's queue.
- **R-PRX-94** (withdrawn, 040) No batch loses an item, or its last item, in the queue, as the controller drops nothing (`R-PRX-24` withdrawn).
  The 019 text was: WHEN `R-PRX-24` drops items from a queued batch that is not in delivery, THE proxy SHALL leave the batch in the chains of its original keys, and SHALL end the batch at once, completing its futures, when no item is left.
  Why: a batch that keeps its keys delivers a smaller body and ends sooner, and its successors wait a short time for a key it no longer needs, which is rare and costs less than rebuilding the chains; a batch with no item has nothing to deliver, and a wait on it would end only at its next poll.
- **R-PRX-26** (withdrawn, 040) The status counts no dropped items, as the controller drops none (`R-PRX-24`, `R-PRX-25` withdrawn).
  The 023 text was: WHEN the proxy drops all items of a queued batch, THE proxy SHALL end the batch at once without delivering it (`R-PRX-94`), and count the dropped items per target cluster in the status.
  (The 003 text kept such a batch in the queue with its `seqId` and delivered it empty; 019 ends it instead.)
  The proxy counts the items that `R-PRX-24` drops from queued batches and those that `R-PRX-25` drops from an ingested batch as `droppedItems`; an ingested batch that `R-PRX-25` leaves without items is never queued, as for `R-PRX-84` ([Ingestion and nodes](ingestion-and-nodes.md)).
- **R-PRX-95** THE proxy SHALL give each queued batch in memory a future that completes with its end, and find for each hold key the latest queued batch with that key, which the ingest replaces and whose end does not clear a newer batch's entry.
  A held request (`R-PRX-19`), or a batch whose key a batch before it still holds, waits on one future only, of a batch that blocks it; when that completes, it checks its keys again and waits on the next blocking batch, or goes on.
  The hold asks the store for the future of the latest queued batch that names its keys, and the store completes it outside its lock (`D-257`).
  Why one future: waiting on all keys at once needs a join that costs O(k) per wake and can wait on futures that a later ingest replaced; one future at a time stays simple and still ends, as each wake follows the end of one batch.
  Why the store: it knows the batches and their ends; one future per batch costs an object per queued batch, which the heap holds.
  Rejected: a callback registered with the store, which would run under its lock; a future created only when a hold asks.
- **R-PRX-96** THE future of a batch SHALL complete only with the end of the batch, not with a failed attempt: while a batch retries, its successors that share a key stay blocked, and the order holds (`D-25`).
  A batch whose attempt failed leaves the ready set until its backoff has passed, and a timer then rechecks whether its target is ready: if it is, the batch rejoins the ready set; if not, it waits for the target's ready event, not for another timer, so a long outage costs no wake.
  THE proxy SHALL count the time that a batch has failed only while its target is ready (`R-DLV-5`) from the start of the batch's current ready stretch, without a scan of the queue.
  The store promotes the batches whose backoff has passed when it claims, and has no timer of its own (`D-260`).
  Why: the deliverer's timer and the delivery worker's tick call the claim already.
  Rejected: a scheduler per target.
- **R-PRX-97** (restated, 040) THE proxy SHALL always make progress: each future completes on every end of its batch; nothing waits while holding the queue's lock or on a batch after itself in `seqId` order, so no cycle of waits forms; and a hold keeps its timeout and its bound of 1,000 held requests, so a missed event costs a timeout, not a stuck request.
  The futures complete on the Vert.x context of their waiter, so no callback runs on the writer's or the reader's thread of the spill or blocks the event loop.
  Every attempt of a delivery ends within `switchyard.delivery.request-timeout` with `complete` or `release` (`Deliverer`), and the store has no lease of its own, so a claim never outlives its attempt and needs no further end event.
  Every end of a queued batch, a delivery, a rejection, a return, a give-up, a purge, the loss of the spill, a discard with an ended epoch, goes through one method that removes it from all indexes and collects its future (`D-258`).
  Why: the indexes stay consistent, and every future completes, only if no path forgets one.
  (040 added the return of `R-DLV-34` and removed the drop as superseded or emptied; the discard of `R-DLV-33` came with 031.)
- **R-PRX-98** WHEN a hold times out or its request is cancelled, THE proxy SHALL mark its waiter as cancelled, which the future skips when it completes, and SHALL NOT remove it from the future at once.
  Why: the waiters that a future holds are bounded by the 1,000 held requests, each waiting on one future, and vanish when the future completes, so the lazy cleanup does not leak.
  Revisit: removing a cancelled waiter at once is an optimization for later, with its own list per batch.
- **R-PRX-99** (restated, 031, 040) A batch read back from the spill SHALL join the chains, the ready set and the map as it enters memory, and wait only on the entries there, never on a batch still on disk: memory holds the lowest `seqId`s of the target, so a batch on disk never comes before one in memory.
  (031 removed the parked keys, which joined no chain; 040 removed the echoes of `R-PRX-27` and `R-PRX-83` and the batches for a cluster behind its spill of `R-PRX-164`, which took their place in the chains as any batch queued after the batches already there.)

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-264` The store keeps its one lock for both targets until a measurement shows a cost.
  Why: with the indexes, each critical section is short, and a lock per target changes the operations that reach the other target's queue.
  Revisit: after the scaling test and a run with the spill's threads.
- `D-284` The oracle of `EventStoreEquivalenceTest` takes the bound of the failed batches and their clearing (`R-STA-25`, `R-PRX-107`); both went in 041, and the oracle follows the refusal by a watermark of `R-DLV-36` instead.
  Why: they change what the store returns, not how it indexes, and the oracle compares behaviour (`D-261`).
- `D-290` The proxy drops the state and the methods that only tests read: the map of batches under synchronous delivery became a count per target, and the store's `hasOpen` went; the oracle keeps its own as a private method of its `blocking`.
  Why: the same rule as `D-281`, found by a scan for main methods that only tests call; the map was bounded by the batches in flight, so this simplifies and fixes no growth.
  Kept: the extension's counters of failed dispatches and guard timeouts, which its debug log reads, and accessors and hooks of a line each.

## Assumptions

- **A-77** The spill directory's disk writes and reads faster than the proxy ingests batches, so the reader catches up once the target takes batches again.
- **A-79** The indexes' memory, a few hundred bytes per batch and per key, is not counted in `switchyard.queue.memory-size`, which counts the batches' JSON bytes; it follows the number of batches in memory, so it stays small beside the batches at the default and is no concern at the small values that tests set.
- **A-81** The spill is scratch space that a restart of the proxy discards (`D-206`), so the format of its records may change without a migration.
- **A-105** (041) Every batch that the controller abandons reaches its source as a negative outcome (`R-DLV-32`), which the source keeps as a dead letter, or retries for a failed spill write (`C-8`) and a missing reference (`R-SPI-127`); an outcome call that the source refuses with `400` or `404`, which the controller drops, leaves the attempt open at the source, which sends it again once it stops waiting for it, and which the cuts count as outstanding until then; so removing the list loses no failure that needs action.
  Verified by: the [041 plan](../specs/041-final-endings-follow-ups/plan.md#every-way-out-of-the-queue-as-failed-resolves-a-105) checked each way a batch leaves the queue as failed against `R-DLV-32`, a `422`, an expiry, a return, a missing reference, a failed spill write, a purge, the end of an epoch and a refused call of outcomes, and none keeps a failure only in the list; `DeliveryTest` and `OutcomeLedgerTest` (the expiry's negative outcome) cover them.
- **A-107** (041) Without the spill, a cluster catches up after a long outage about as fast as with it: the changes that do not fit in the controller's memory wait in the outboxes of the other cluster's nodes, which send them, oldest first, whenever the queue accepts again (`R-SPI-128`), instead of the controller reading them back from its spill files.
  "About as fast" means at most twice the time with the spill.
  The plan restated what checks it: the outbox's queries of the catch-up and of settling at recording use their indexes and keep their cost per call as the outbox grows from 10,000 to 1,000,000 entries; a comparison of catch-up times with and without the spill is not made, as a backlog of several times `memory-size` with two nodes per cluster is no realistic production setup (user input).
  Why by the queries (`D-405`): a slow catch-up in production would come from a query that scans the outbox, such as a missing index, which grows with the backlog; a run of two clusters with such a backlog is slow and brittle, and its time says little about production; settling at recording, which now runs for every `USER_UPSERT` and `SESSION_SYNC`, is the new hot path.
  Rejected: `CatchUpIT`, comparing catch-up times with and without the spill.
  Revisit: if operators report a catch-up that takes much longer than the outage, and then whether the spill should be on by default.
  Verified by: `RecoveryCostIT` on PostgreSQL logs each statement's plan with `auto_explain` at 10,000 and 1,000,000 entries; pages read: `replaceable` 8 and 11, the due scan 4 and 5, the claim 53 and 65, after the claim's check for earlier ends (`heldByEnds`) was found scanning `SWITCHYARD_OWNER`, 11,456 pages at 1,000,000 entries, and fixed by a join on the owner table's key, without a schema change.

## Verification

| Requirements | Verified by |
|---|---|
| `R-DLV-1` … `R-DLV-8` | `DeliveryTest`, `InMemoryEventStoreTest`; `R-DLV-2` and `R-DLV-5` with shared user IDs, session IDs and single-use key hashes |
| `R-DLV-5`, `R-DLV-15`, `R-DLV-16` | `DeliveryTest` (the maximum retry time counted only while ready, the rate limit, the report without a resync body, a `200` with a body as success) |
| `R-DLV-10` | `InMemoryEventStoreTest` (a batch that would pass the limit), `DeliveryTest`, `SpillTest` (the limits in force per target, the writer's bound on the files) |
| `R-DLV-36`, `R-DLV-37`, `R-DLV-10` (041) | `InMemoryEventStoreTest` (the watermark, the limit at the moment, a purge, `TOO_LARGE`), `SpillTest` (the writer's backlog refuses without a watermark), `EventStoreEquivalenceTest`, `IngestionTest` (the `INFO` lines per period with a fake clock, `413`), `QueueFullIT` (the refusal in the status, no upload and no dead letter, the delivery once the cluster is back) |
| `R-DLV-35`, `R-DLV-4`, `R-DLV-5` (041) | `DeliveryTest` (`missing_reference` leaves the lane, reported with the code, neither delivered nor failed; any other `409` retried), `OutcomeLedgerTest` (the call carries the code, kind and name), `IngestionTest` (a forward answers `queued`), `FinalEndingsIT` |
| `R-PRX-167` | `ManagementRoutesTest` (the check route, its authentication, the queue toward the peer, no side effect), `OutcomeCallbacksTest` (the flag of `R-WIRE-21`) |
| `R-PRX-168` | `CutoverTest` (`409 QUEUE_FULL` before `BACKLOG_TOO_OLD`, traffic unchanged; a forced switch goes while the queue still refuses) |
| `A-105` | `DeliveryTest`, `OutcomeLedgerTest` (each way out of the plan's table, the expiry's negative outcome included) |
| `A-107` | `RecoveryCostIT` (`replaceable` by owner key, the due scan with retrying groups and dead letters, and the claim, each at 10,000 and 1,000,000 entries) |
| `R-DLV-14` | `DeliveryTest` (as many deliveries in flight as the concurrency) |
| `R-DLV-17`, `R-PRX-78` | `SpillTest` (order across memory, spill and back; claims), `DeliveryTest` (the retry time of a read-back batch) |
| `R-DLV-18` | `DeliveryTest` (the header is set and a `503` `apply_too_late` is retried), `ApplyIT` (a batch past its time while the user's row is locked answers `503` and changes nothing; the user's next batch applies) |
| `R-PRX-36` … `R-PRX-38` | `InMemoryEventStoreTest`, `PurgeTest`, `OperatingIT` step 6 |
| `R-PRX-68`, `R-PRX-70`, `R-PRX-71`, `R-PRX-76`, `R-PRX-77`, `R-PRX-79`, `R-PRX-80` | `SegmentFilesTest` (record layout, segments of a small size, read up to the published end, delete after read, next segment created ahead, truncate after a failed write, tampered and swapped records, file modes), `SpillTest` (a store with a memory size of a few batches) |
| `R-PRX-69`, `R-PRX-86` | `SpillTest` (the writer's thread, the answer at the hand-off, a failed write counted as failed, the 10,000 bound with a blocked writer), `IngestionTest` (the answer at the hand-off) |
| `R-PRX-72` … `R-PRX-75`, `R-PRX-81` | `SpillStartTest` (an unwritable directory refuses the start, leftover files deleted with the `INFO` line, the free-space warning, the spill off, a configuration without the option), `SpillIT` (its own directory) |
| `R-PRX-72` | `SpillStartTest`, `RoleConfigTest` (store ownership by role), the image smoke test in the full verify (separate spill and state directories) |
| `R-DLV-8` | `CutoverRunTest`, `IngestionTest` (the forward timeout, delivery before answering while draining, none at a route change), `RouteRoutesTest`, `RouteHandoverTest` (the return from a drain), `DeliveryTest`, `ProxyHaIT` |
| `R-PRX-106` | `SpillTest` (exact counts, oldest batch and purge range while spilling and reading back, and the peek's race), `SegmentFilesTest` (the peek and the authenticated header) |
| `R-PRX-105` | `SpillTest` (a full spill reads back without the counted bytes passing the maximum), `SegmentFilesTest` (a failed delete keeps the bytes counted and is retried) |
| `R-PRX-37` for the spill and the incarnation ID | `PurgeTest`, `InMemoryEventStoreTest`, `ManagementLogTest` (the log line) |
| `R-PRX-107` | Withdrawn in 041; `PurgeTest` (the clearing route answers `404`) |
| `R-PRX-108` | `DeliveryTest` (the backoff from the count the claimed batch carries), `InMemoryEventStoreTest` (the count, and nothing left after a purge) |
| `R-PRX-91`, `R-PRX-92`, `R-PRX-99` | `InMemoryEventStoreTest`, `EventStoreEquivalenceTest` |
| The withdrawn `R-PRX-26`, `R-PRX-93`, `R-PRX-94` | `InMemoryEventStoreTest`, `IngestionTest` (nothing dropped or superseded, the answer `queued`) |
| `R-PRX-95` … `R-PRX-98` | `InMemoryEventStoreTest`, `RequestHoldTest`, `DeliveryTest` |
| The cost of `R-PRX-91` and `R-PRX-92` | `EventStoreScalingTest` (`R-TST-10`) |
| The spill end to end | `SpillIT` (`R-TST-8`) |
| `R-DLV-25`, `R-DLV-28`, `R-DLV-30`, `R-DLV-31` | `OutcomeLedgerTest`, `OutcomeCallbacksTest`, `IngestionTest`, `RecoveryIT` |
| `R-DLV-32`, `R-DLV-5`, `R-DLV-16`, `R-PRX-79` | `OutcomeLedgerTest`, `OutcomeCallbacksTest`, `DeliveryTest`, `OutboxIT`, `SpillIT` |
| `R-DLV-26`, `R-DLV-27` | `GroupDispatchTest`, `DispatchStoreTest`, `InMemoryEventStoreTest`, `GuardedDispatchIT`, `DirectRouteIT` |
| `R-DLV-34`, and `R-DLV-5` for a return | `DeliveryTest` (a returned batch is not retried, its outcome names the refusal, the next batch of the lane goes), `OutcomeLedgerTest` (the outcome `returned`, not counted as failed), `FinalEndingsIT` |
| `R-DLV-29` | `InMemoryEventStoreTest`, `PurgeTest` |
| `R-DLV-33` | `InMemoryEventStoreTest`, `SpillTest`, `OutcomeLedgerTest`, `SwitchRecoveryIT` |
| `R-PRX-80` | `SpillTest`, `SpillIT` |
| `R-PRX-109` | `RouteRoutesTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the queue and the delivery (`R-DLV-1` to `R-DLV-8`), with `D-8`.
- [002](../specs/002-single-upgrade/spec.md) restated `R-DLV-2` and `R-DLV-5` for sessions, and added the shutdown's lines and the queue's limit (`R-DLV-9`, `R-DLV-10`), with `D-25` and `D-30`.
- [003](../specs/003-multi-node/spec.md) restated `R-DLV-2`, `R-DLV-5` and `R-DLV-9` for single-use records and revoked tokens (`CA-9`), and added the batch whose items were all dropped (`R-PRX-26`).
- [004](../specs/004-operating/spec.md) added the purge (`R-PRX-36` to `R-PRX-38`), with `D-83`.
- [005](../specs/005-completeness/spec.md) restated `R-DLV-9` for stored events.
- [009](../specs/009-hardening/spec.md) restated `R-DLV-5`, `R-DLV-8` and `R-PRX-36` for the maximum retry time and the answer after queueing (`CA-22`, `D-67`), and added the delivery's pool and log lines (`R-DLV-14` to `R-DLV-16`).
- [018](../specs/018-queue-spill/spec.md) added the spill (`R-PRX-68` to `R-PRX-81`, `R-PRX-85`, `R-PRX-86`, `R-DLV-17`) and restated `R-DLV-9`, `R-DLV-10` and `R-PRX-37`, with `D-131`, `D-206`, `D-222`, `D-224`, `D-225` and `D-233`.
- [019](../specs/019-queue-complexity/spec.md) added the indexes and the futures (`R-PRX-91` to `R-PRX-99`), with `D-256` to `D-260` and `D-264`.
- [023](../specs/023-review-findings/spec.md) added the fence of a timed-out apply and the bound during the read-back (`R-DLV-18`, `R-PRX-105`), and restated `R-PRX-26` and `R-PRX-71`, with `D-273`; the apply's side of the fence is `D-265` in [Apply and resync](apply-and-resync.md).
- [024](../specs/024-security-review/spec.md) added the summary of the spill, the clearing of the failed batches and the batch that leaves nothing behind (`R-PRX-106` to `R-PRX-108`), and restated `R-DLV-9`, `R-DLV-10` and `R-PRX-37` for the shutdown's counts and the bounded list of failed batches, with `D-279` to `D-281`, `D-284` to `D-287` and `D-290`.
- [026](../specs/026-durable-replication/spec.md) kept the queue for the proxy route and the drain, and handed a batch the proxy gives up to the source's outbox (`R-PRX-109`, `R-DLV-20`).
- [027](../specs/027-proxy-high-availability/spec.md) moved the queue, the spill and the delivery to the single controller (`CA-28`), and restated `R-DLV-8` for the route handover and the return from a drain and `R-PRX-72` for the controller's spill directory, with `D-320`.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the queue's incarnation and the discard of an ended epoch's batches (`R-DLV-29`, `R-DLV-33`), the order kept across recovery and the queue kept for the proxy route (`R-DLV-26`, `R-DLV-27`), and the confirmations and negative outcomes to the source (`R-DLV-25`, `R-DLV-28`, `R-DLV-30` to `R-DLV-32`); it restated `R-DLV-5`, `R-DLV-16`, `R-PRX-79` and `R-PRX-80` to report to the source instead of logging resync bodies, `R-DLV-8` without delivery before answering at a route change (`D-384`), `R-PRX-37` for the incarnation ID, `R-PRX-81` for the `INFO` line, and `R-DLV-10`, `R-PRX-71`, `R-PRX-76`, `R-PRX-77` and `R-PRX-99` without the key file and the parked keys; and it withdrew `R-DLV-9`, `R-DLV-20` and `R-PRX-85`; the T-440 fold restated `R-PRX-36`, `R-PRX-86` and `R-PRX-108` for the unreadable spill that stops the delivery and the discard of an ended epoch.
- [040](../specs/040-final-endings/spec.md) added the return of a batch that the target refuses with `CROSSING_CHANGE` (`R-DLV-34`); restated `R-DLV-5`, `R-DLV-15`, `R-PRX-36`, `R-PRX-97` and `R-PRX-108` for it, `R-DLV-25` and `R-DLV-30` without the batches the queue dropped, `R-DLV-26` without the logout and deletion suppression and echoes, and `R-PRX-68` and `R-PRX-99` without the rules and the echoes; and withdrew `R-PRX-26`, `R-PRX-93` and `R-PRX-94`, as the controller drops nothing.
- [041](../specs/041-final-endings-follow-ups/spec.md) added the return of a missing reference (`R-DLV-35`), the refusal of a full queue until it falls below three quarters of its limit and of a batch too large (`R-DLV-36`, `R-DLV-37`), the check of the queue's admission (`R-PRX-167`), the refusal of a switch without `force` while the queue refuses (`R-PRX-168`), `A-105` and `A-107`; restated `R-DLV-4`, `R-DLV-5`, `R-PRX-37` and `R-PRX-108` without the list of failed batches, `R-DLV-10` for its log lines per period, and `R-PRX-72` and `R-PRX-75` for the spill off by default; and withdrew the clearing (`R-PRX-107`), with `D-285` kept in its text.
  The fold also restated `R-PRX-36`, `R-DLV-16`, `R-DLV-18` and `R-DLV-33`, which 041 made stale without restating them, and folded `D-399` into `R-DLV-36`, `D-402` into `R-DLV-37` and `D-405` into `A-107`; `D-400` stays in the decision log, as it serves `R-DLV-10` and `R-STA-52`.
