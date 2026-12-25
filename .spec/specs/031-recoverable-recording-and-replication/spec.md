# 031 Recoverable recording and replication

Status: accepted; frozen.

## Goal

An operator wakes Switchyard for Keycloak once, clones when Switchyard says it is safe, and can switch and roll back repeatedly within that recording cycle.
On every supported Keycloak version, a committed captured change survives a source process crash or the loss of the controller queue, even before the standby starts.
The operator can tell whether recovery is complete in each direction before relying on rollback.

Personas: the [administrator and on-call SRE](../../personas.md) need a clear next step after a restart, the application owner needs logins to continue during a controller outage, and the security reviewer needs replay not to undo a logout or expose captured data.

## Scope

Four rules replace the earlier Milestone 2 proposal for a durable controller journal:

1. **One recording epoch per wake.** Only the active cluster is woken; the standby inherits proof of this cycle through the database clone.
2. **The source owns recovery.** Every captured change leaves an obligation in the same transaction, not just after a failed send.
3. **The controller queue is disposable for protected changes.** It still coordinates delivery, ordering, retries and request holds throughout the cycle, but accepting a batch is not proof of application.
4. **The target remembers applied obligations.** A receipt lets the target acknowledge a retry without applying the same obligation again.

In scope: both directions, both routes, preparation, overlapping writes during a drain, rollback, sleep, restart and the operator's recovery and demonstration procedures.
Both directions use the same outbox and receipt rules, including upgrades from Keycloak 26.6 to 26.8, without a new mode to configure.
This does not make a reverse database clone possible.

Out of scope:

- Prevention and reconciliation of conflicting concurrent writes across clusters ([017](../017-in-flight-hold/spec.md), `L-37`), exactly-once delivery and a new global write order.
- Durable controller batch storage, a journal key, replicated sequencing, controller failover or automatic completion of an interrupted switch.
- Periodic comparison of individual queue and outbox entries and a new operator-triggered reconciliation command.
- Repairing corrupted spill files, automatically resetting a corrupted queue and a new operation to clear the entire source outbox while recording.
- Automatic outbox eviction, automatic sleep or a configurable outbox size limit to manage database capacity.
- Recovery from loss or restoration of a source database, proof of clone consistency from an epoch alone, and an override of the new safety checks.

## Terms

- **Recording epoch**: a unique identifier for one recording cycle, not a timestamp, a batch sequence or a controller process ID.
- **Routing generation**: a strictly increasing number ordering committed routing and capture decisions across recording cycles of one installation.
  Wake, sleep, cutover and rollback advance it; a new epoch does not reset it.
- **Queue incarnation ID**: identifies the lifetime of one target's delivery buffer, not the recording cycle or proof of application.
  A controller restart replaces both IDs; a successful purge replaces only the named target's ID.
- **Clone-ready marker**: evidence in the active database that the controller confirmed recording for this epoch on the active cluster before the copy was taken.
- **Obligation**: enough durable information for the source to deliver a captured change or an equivalent current state under the existing snapshot rules.
  A value that cannot be read again needs the captured value, not just its key.
- **Protected change**: a captured change backed by a transactional source outbox obligation, regardless of Keycloak version.
- **Original batch**: the source batch before the controller suppresses any items.
- **Delivered batch**: the items sent together in one apply request, which the target applies atomically (`C-6`, `R-APL-1`).
- **Receipt**: durable evidence on the target that it applied a particular source obligation in this epoch, not proof that the source received confirmation.
- **Confirmed**: the source has evidence that every item of the original batch was applied by the intended peer in this epoch or deliberately superseded under the existing replication rules.
  A controller's `queued` answer, a timeout or an empty queue after restart is not confirmation.

## Requirements

These are proposed changes to the living capabilities, not a description of the released behaviour.

### [Capture](../../capabilities/capture.md)

- **R-CAP-25** WHEN a new wake passes the existing proxy freeze barrier, THE controller SHALL persist a fresh epoch and the identity of the active source and start recording on that cluster only.
  Repeated wake requests, retries, controller restarts, cutovers and rollbacks within the cycle keep that epoch.
- **R-CAP-31** WHEN reporting node state, THE SPI SHALL confirm recording for an epoch only after Keycloak's bootstrap has completed on that node and every local transaction that decided not to record before the node switched to recording has completed, and SHALL report the number and age of the oldest such transaction while it waits.
  A transaction registers before it reads the capture view, so none can slip past the switch; it leaves at completion, whether it commits, rolls back or fails.
  Why: Keycloak's reported transaction timeout bounds when a transaction can start its commit, not when it ends, and bootstrap, import and some scheduled tasks run with longer timeouts (T-407); the node knows its open transactions exactly.
  Rejected: waiting the reported timeout, which a started commit outlives and which makes every demonstration wait five minutes by default.
- **R-CAP-26** BEFORE advising the operator to clone, THE controller SHALL have the active cluster persist the clone-ready marker alongside the epoch in its database only after fresh reports confirm recording for that epoch from every known active member.
  Where membership views exist, require all members of each view to confirm and the views within each cache cluster to agree (`R-CAP-17`).
  Where nodes report no transport view (`R-CAP-13`), require at least one such report and also wait one full capture refresh interval from wake.
  On PostgreSQL, after the last required node's first confirmation of recording in this epoch, take the database's next transaction ID and store the marker only once no older transaction is still in progress (`A-102`).
  This covers a commit that the database completes after Keycloak gave up on it, and needs no privileges and no work on each write.
  On other databases, store the marker after the confirmations, but report readiness as unverified for commits that the database completes after Keycloak gave up on them, so that the operator checks the database before cloning (`R-DOC-66`).
  Repeated confirmations do not restart the barrier, and the no-view refresh wait may run concurrently.
  Why: the node's drain (`R-CAP-31`) covers every transaction the node still waits for, and only the database knows about a commit that outlives its client.
  Rejected: a row lock that every write takes and the barrier waits for, which costs every write while recording; database-specific barriers for the untested databases.
  Elapsed time never substitutes for a missing or stale report from a known member, a missing cache cluster, a conflicting view or a node not recording the current epoch.
  A copy taken after wake but before this marker must not qualify merely because its nodes later report recording.
- **R-CAP-27** WHEN the standby starts, THE SPI SHALL read the inherited recording state, epoch and marker before serving, and report them without copying a missing marker from the controller or manufacturing one locally.
  Why: pushing the desired epoch to both clusters would make yesterday's standby indistinguishable from today's clone.
- **R-CAP-28** WHEN sleep ends a cycle, THE SYSTEM SHALL invalidate its authority to replicate or switch, including for a cluster that was offline at sleep, and require a new wake and clone before the next switch.
  An operator can wake and sleep with only the active cluster running.
  Sleep ends all remaining obligations for the cycle and clears pending entries and dead letters as each source receives `SLEEPING` (`R-SPI-85`).
- **R-CAP-32** WHEN a returning cluster reports an epoch that a committed decision has ended, THE controller SHALL instruct that cluster to sleep for the obsolete epoch without granting it the current epoch or changing the serving cluster's state.
  A delayed instruction must not put a newer cycle to sleep.
  A missing report or an epoch mismatch alone is not proof that a cycle ended.
- **R-CAP-29** WHEN the standby restarts on its existing database or, before it first serves public traffic, is rebuilt from a fresh consistent clone of the active database, THE controller SHALL accept the same recording epoch without requiring a standby instance identifier or another wake.
  The operator must stop the previous standby before taking the new clone and keep it stopped.
  The usual clone-ready, catch-up and cutover checks still apply.
- **R-SPI-112** ON every supported Keycloak version, THE SPI SHALL store obligations in a Switchyard-owned outbox table in the Keycloak database and supply a versioned Liquibase changelog to create and upgrade its schema and indexes.
  With Keycloak's default `update` migration strategy, Keycloak must apply the bundled changelog automatically at startup after installation or upgrade of the extension, even when the Keycloak version is unchanged.
  Respect Keycloak's `manual` and `validate` migration strategies rather than running a separate installer.
  A Switchyard upgrade while sleeping may recreate the outbox table instead of migrating its contents (`A-101`).
  A restart or a Keycloak upgrade with the same Switchyard version must preserve locally owned obligations of the active cycle (`R-SPI-87`).
  Neither sleep nor removal of the extension automatically drops the table.
  The changelog must not alter Keycloak's `OUTBOX_ENTRY` table.
  Why: Switchyard needs indexed checks for dispatch state, epoch and queue incarnation without depending on the fields and indexes of Keycloak's internal outbox.
- **R-SPI-101** WHILE recording, WHEN a transaction commits a captured change, THE SPI SHALL commit its obligation in the same transaction, including during initial cloning, a drain and a controller outage.
  A rolled-back change leaves neither an obligation nor an outbound send.
  Single-use writes that Keycloak applies immediately and does not roll back retain their separate handling (`R-SPI-44`).
  Inbound mirror applies remain excluded.
- **R-SPI-114** WHEN persisting an obligation, THE SPI SHALL apply the existing outbox confidentiality rules (`R-SPI-73`, `R-SPI-75`) from the first write through retry and dead-letter storage on every supported version.
  For reconstructible snapshots store only identifiers and delivery metadata, never the snapshot.
  Seal values that cannot be read again under the existing Switchyard item encryption key before persistence, retaining the authenticated fields needed for replay.
  Failure to seal a required value is a local persistence failure (`R-SPI-108`), never a reason to store plaintext.
  Neither payloads nor captured values may appear in logs, metrics, status, error details or administrative outbox responses.
- **R-SPI-108** IF the SPI cannot store any required obligation in the original protected transaction, THEN THE SPI SHALL mark that transaction for rollback and propagate the exception to Keycloak.
  Why: committing the business change and merely logging a gap would break the recovery guarantee.
  An unreachable controller or peer is not a local outbox failure and does not prevent commit.
- **R-SPI-119** WHILE recording, IF a transaction removes every session of a realm in one statement, THEN THE SPI SHALL mark that transaction for rollback and refuse the removal, pointing to signing the users out after the switch.
  Why: the bulk statement raises no row events, so nothing would replicate it, and the write freeze already rejects the administrator's sign-out of all sessions (`C-14`).
  Rejected: a realm-wide logout item, which delivered out of order with a later login could remove a session the other cluster should keep.
- **R-SPI-102** WHEN a protected transaction commits on the proxy route, including during a drain, THE SPI SHALL attempt the existing bounded synchronous post-commit dispatch before answering the client when ordering and readiness permit, and leave outstanding obligations available to the relay without depending on that callback running.
  The original transaction never waits for a network acknowledgement.
- **R-SPI-118** WHILE the steady direct route is active, THE SPI SHALL deliver protected changes in the background without making the original request wait for a dispatch lock, a worker slot or a peer response.
  Make committed work immediately eligible for its first ordered attempt, even if the post-commit notification is lost.
  Aim for a few hundred milliseconds of scheduling delay under normal load, not a guaranteed delivery deadline or a new operator setting.
  Keep the existing ordering, readiness, retry and confirmation rules.
- **R-SPI-103** WHILE recording, THE source SHALL retain each protected obligation until confirmed, including after queue acceptance, spill, controller purge, loss of a reply or process restart.
  A confirmation covers only the work it identifies, never a later change to the same key.
  Dead letters remain visible for operator action; explicit administrative removal or ending the cycle abandons recovery, not a successful apply.
- **R-SPI-104** WHEN a source node or controller restarts or connectivity returns, THE relay SHALL automatically resume outstanding work for its own source and epoch without requiring a list of affected users, a fresh clone or a surviving controller queue.
  An unavailable peer during preparation must not exhaust the retry budget or cause unbounded duplicate queue growth.
- **R-SPI-105** WHEN starting on a database clone, THE standby SHALL turn the original source's copied outbox entries, including dead letters, into receipts for their epoch, source, realm and obligation ID, in one transaction before it accepts batches, without sending them.
  The clone already holds each copied entry's change, because an entry commits with its change; the original source remains responsible for delivery, and the standby acknowledges these obligations as applied when they arrive.
  This relies on each transaction inserting its own obligation, never merging into an obligation of another transaction.
- **R-SPI-116** WHEN relaying work, checking switch blockers or reporting outbox statistics and recovery rates, THE SYSTEM SHALL consider only obligations belonging to the local source and its active recording epoch.
  Exclude obsolete work even before cleanup completes, without hiding a stale cluster's capture state or counting cleanup as successful delivery.
- **R-SPI-106** WHEN a protected source receives `queued`, THE SPI SHALL associate the outstanding work with the target queue's accepting incarnation and avoid resending it merely because the peer has not confirmed it yet.
- **R-SPI-117** WHEN a fresh node report response indicates that the target is ready and its delivery direction is idle (`R-ING-11`), THE source SHALL make outstanding obligations still marked `queued` for that epoch and queue incarnation eligible for ordered relay retry, even if the incarnation has not changed.
  Only retry an attempt already recorded as queued before the report was sent and still in that same state when claimed.
  Ignore stale responses and recheck eligibility under the existing relay claims, ordering, backoff and retry fences so concurrent reports cannot duplicate a retry or revive confirmed or dead-lettered work.
  Keep the original obligation IDs for receipt checks.
  An idle report never confirms delivery or retires an obligation.
- **R-SPI-107** WHEN the source learns of a new incarnation of its target's queue, THE SPI SHALL promptly make unconfirmed work queued by earlier incarnations of that queue in the current epoch eligible for ordered redelivery, without waiting for a new user request or an operator action.
  A delayed response from an earlier incarnation must not undo recovery or supersede a newer acceptance.
- **R-SPI-115** WHEN dispatching to the controller, THE SPI SHALL send the expected target queue incarnation ID used to check ordering for that attempt, including live, relay and resync sends.
  If the ID is unknown, obtain it from a node report response before dispatch.
  On mismatch, treat the rejection as retryable and recheck ordering under `R-SPI-107` and `R-SPI-76` before sending with the returned ID.
  Never just substitute a new ID on an attempt cleared for the previous queue.
  Direct sends to the peer do not use queue incarnation IDs.
- **R-SPI-109** IF a direct or controller dispatch fails, times out or is rejected, THEN THE source SHALL durably mark the outstanding obligation as failed rather than leave it indistinguishable from a new entry.
  A retry does not restart the initial grace period or clear a failure merely by starting.
  Successful application, acceptance by the current queue or transition to a dead letter replaces the failed state.
- **R-SPI-110** WHEN a committed entry still awaiting its initial dispatch outcome reaches the configured `direct-apply-window` in age (`5s` by default), THE source SHALL classify it as stale and eligible for recovery on either route.
  This grace period governs recovery of a missing initial outcome, not scheduling the first direct attempt or permission to start a drain.
  Measure age from the entry's original creation time across source nodes, not from the last poll or process start.
  A known failure blocks switching immediately and need not wait for the grace period before recovery.
  Neither path bypasses claims, ordering or the retry fence of `R-SPI-90`.
- **R-SPI-111** WHEN sending a batch to the controller, THE SPI SHALL set `Switchyard-Accept-By` to the send time plus `direct-apply-window`, including on relay and resync attempts.
  The deadline limits admission, not the caller's wait or the lifetime of accepted work.
- **R-SPI-120** WHEN the controller refuses a batch with `503` and the code `BEHIND_SPILL` (`R-PRX-164`), THE extension SHALL retry its groups with the backoff of any failure, and SHALL count the controller as not ready until it answers a batch without that code, so the wait does not count towards `outbox-max-retry-time` (`R-SPI-81`).
  Why: the controller refuses the batch until the cluster has caught up with its spill, which can take hours, while the default retry time is an hour; the groups would otherwise become dead letters that an administrator must requeue, although nothing failed.
  Rejected: a longer default retry time, which would also keep a batch that the controller can never deliver longer before an administrator sees it.
- **R-SPI-121** WHILE a group that holds an item of a single-use key is neither confirmed, accepted into the current queue of its target, nor a dead letter, THE extension SHALL NOT send a group recorded later that holds an item of the same key, neither before it nor in the same request.
  Why: a single-use put and its removal are sealed (`R-SPI-75`), so the later send cannot carry the earlier one's state as a snapshot does (`R-SPI-76`); a removal sent before its put leaves the record on the other cluster for the rest of its lifespan, as when the controller refuses the put while its cluster is behind its spill (`R-PRX-164`) and accepts the removal at once (user decision).
  A claim orders its groups by their random IDs, not by the time they were recorded, which is why a later group cannot join the earlier one's request either.
  Groups of different keys, and snapshots, keep the order of `R-SPI-76`, so a refused put holds back nothing but its own key.
  Keep the independent defaults of `300ms` each for lock acquisition and live dispatch, `200ms` for controller forwarding and `5s` for relay dispatch.

### [Wire format](../../capabilities/wire-format.md)

- **R-WIRE-17** WHEN creating a replication batch, THE SYSTEM SHALL carry the originating recording epoch as `recordingEpoch` in the envelope on both routes and all supported Keycloak versions.
  Resyncs use the epoch of the resync request; retries, outbox replays, spill read-back and controller-generated echoes retain the original epoch even if the batch ID changes.
  Work from different epochs must never be combined or relabelled for a later cycle.
- **R-WIRE-18** WHEN sending a protected item, THE SYSTEM SHALL carry its immutable obligation ID on both routes, bound to the item by authenticated data.
  Preserve the ID across retries, snapshot re-reads, spill, queue replacement and rebatching, even when the batch or attempt ID changes.
  A later change to the same key gets a different ID.

### [Ingestion](../../capabilities/ingestion-and-nodes.md), [delivery](../../capabilities/queue-and-delivery.md) and [apply](../../capabilities/apply-and-resync.md)

- **R-ING-6** WHEN the controller accepts work for a standby that has not joined the current epoch, THE controller SHALL buffer it under the existing queue bounds and withhold delivery until the standby proves it belongs to that epoch.
- **R-ING-7** IF the controller has not yet established its active recording epoch or the batch epoch is absent or differs from it, THEN THE controller SHALL reject the batch before sequencing, queueing or changing other queued work.
  While the controller recovers, the source retains the rejected obligation and retries it under its original epoch (`R-SPI-104`, `R-SPI-109`).
- **R-ING-8** WHEN answering a node report, THE controller SHALL return the current incarnation ID of the reporting source's target queue; WHEN acknowledging a queued batch, it SHALL return the ID under which that batch was accepted.
- **R-ING-11** WHEN answering a node report, THE controller SHALL indicate whether the target is ready for the same active, clone-ready epoch and the corresponding queue incarnation has no unresolved work for that direction.
  The queue must be healthy and have no accepted work in memory, in transit to disk, on disk, in delivery or waiting for retry.
  No positive or negative callbacks for that direction may be pending or in flight.
  Assess these conditions together without a gap between delivery and callback tracking.
  Unknown state or a spill fault must not signal idle; work in the opposite direction alone must not suppress the signal.
- **R-ING-10** IF an authenticated dispatch lacks the expected target queue incarnation ID or it differs from the current ID, THEN THE controller SHALL reject the dispatch before sequencing or modifying any queue and return the current target queue ID.
  Check the ID atomically with admission so a concurrent purge cannot admit work checked against the previous queue into its replacement.
- **R-ING-9** IF `Switchyard-Accept-By` is missing, malformed or expired at admission, THEN THE controller SHALL reject the batch before sequencing it or changing any queue, even if the request arrived before the deadline.
  A batch already accepted may be delivered after that deadline under the existing apply rules.
- **R-DLV-29** WHEN the controller starts, THE controller SHALL assign a fresh incarnation ID to each target queue before accepting work.
  Normal cutover and rollback do not change either ID.
- **R-APL-36** WHEN receiving a batch on either route, THE target SPI SHALL independently check `recordingEpoch` against its own authorized recording cycle and reject the entire batch without applying any item or confirming success if the epoch is absent, mismatched or no longer active.
  A matching epoch does not replace the clone-ready check.
- **R-APL-38** WHEN applying a protected item on any supported Keycloak version, THE target SPI SHALL commit a receipt for its epoch, source, realm and obligation ID in the same transaction as the change.
  Store only those identifiers in the receipt, never the item or its payload.
  A failed transaction leaves neither change nor receipt.
  A session write that Keycloak defers past the commit keeps Keycloak's semantics, as after a native write: the source sends it as a batch of its own, and if it fails on the target, the receipt stands and Switchyard does not reconcile the cache with the database.
  After validating the request, acknowledge an already receipted item as applied without repeating its effects, including for concurrent retries on different nodes.
  Apply all remaining items in order and commit their changes and new receipts together, or roll them all back.
  Return one outcome for the delivered batch, never a partial success.
  Keep receipts across restarts and switches until sleep ends the cycle, then clear them.
- **R-APL-39** WHILE the target's outbox holds its own `SESSION_LOGOUT` of a session that the other cluster has not confirmed yet, THE target SPI SHALL apply a `SESSION_SYNC` of the same session ID and form without re-creating the session, and answer it as applied.
  Update a session that exists as before; read the outbox in the apply's transaction.
  The other cluster confirms the logout only after it removed its own copy, so a sync that crossed the logout cannot bring the session back while the entry stays, not even after a restart of the controller or as a dead letter; a sync still queued when the confirmation arrives stays with the controller's echo (`R-PRX-27`, `L-56`).
- **R-DLV-25** WHEN every item of a protected batch answered as `queued` is applied or deliberately superseded, THE controller SHALL confirm the original batch as a whole through an asynchronous, authenticated call to the source cluster.
  An immediate `applied` response or a successful direct apply needs no separate callback.
- **R-DLV-32** WHEN the controller abandons accepted work because of a permanent rejection, exhausted retries or a failed spill write, THE controller SHALL report the negative outcome and reason to the source for the original delivery attempt.
  Use the same authentication, bounded buffering, backoff and acknowledgement after commit as for positive confirmations (`R-APL-37`, `R-DLV-28`, `R-DLV-31`).
  Until the source records the outcome, the controller must block a switch rather than treat the failed work as drained.
  Controller loss before acknowledgement leaves unresolved work recoverable under `R-SPI-107`.
- **R-PRX-164** WHILE a cluster is behind its spill and the controller routes no traffic to it, WHEN the controller ingests from that cluster a batch that holds a state snapshot (`USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_SESSIONS`, `SESSION_SYNC`), a `SINGLE_USE_PUT` or an item type that it does not know, THE controller SHALL refuse the whole batch with `503` and the code `BEHIND_SPILL` before it changes anything, and SHALL queue the cluster's other batches, of terminal and append-only items only, as any batch, with the echo of `R-PRX-83`.
  Why: that cluster's state is as old as its spill, up to hours, so a snapshot read there now would bring back what the spill ends, or overwrite newer state on the cluster that serves; the source's outbox keeps the refused batch and sends it again once the cluster has caught up (`R-SPI-120`), when its send reads the current state, which then holds both clusters' changes (`R-SPI-76`); a single-use put waits too, as a replace can change a record's notes, such as the approval of a device code, and the extension keeps it ahead of its removal (`R-SPI-121`); an unknown type counts as a snapshot, as a new type of a later version could grant access when forwarded late (user decision).
  Terminal items go on at once, so a sign-out, a revoke or a deletion on that cluster still reaches the serving cluster without waiting for the catch-up.
  Rejected: parking the keys of the snapshots in a key file and asking the cluster to resync them after the catch-up, and dropping single-use puts (`R-PRX-82`, `R-PRX-85`, `R-RSY-7` of 018), which were needed while the controller's queue held the only copy of a change, and which lost the single-use puts (`L-40`); refusing every batch of that cluster, which would hold back its sign-outs and leave without their echo the sessions that the spill brings back.
- **R-DLV-33** WHEN a committed decision ends a recording epoch, or when a queued batch's epoch differs from the established one, THE controller SHALL discard that batch without delivering it and without an outcome, in memory and in its spill, together with the failed batches of that epoch, and log one `INFO` line per cluster with their number and `seqId` range.
  A batch in delivery finishes first, and is discarded if it comes back for another attempt.
  The sources clear the obligations of the ended epoch at the sleep (`R-TST-35`), so nothing waits for these batches, and without this they would wait for a cluster that does not return, or reach the next cluster started under that name, which refuses them as of another epoch.
  A purge stays as the escape hatch for the queue of a stopped cluster that fills up while recording (`R-PRX-37`).
- **R-SPI-113** WHEN a delivery fails permanently or exhausts its retry budget, THE source SHALL move the affected outstanding obligations to dead letters with the reason, whether notified by the controller or sending directly.
  For an unchanged batch this covers the entire batch.
  After suppression, the negative outcome identifies the obligations represented by the failed delivery.
  Do not dead-letter deliberately superseded items or a successful separate delivery, or confirm the original batch while any obligation remains unresolved (`R-DLV-30`).
  A failed spill write returns the original obligations to automatic retry under `R-SPI-109`.
  Neither outcome confirms the batch or creates replacement obligations.
  Repeated or late outcomes must not undo a requeue, a newer attempt or a successful confirmation, including when a negative outcome arrives before `queued`.
- **R-DLV-30** WHILE any original item is still pending, THE controller SHALL withhold confirmation of the entire batch even if it delivered or dropped every other item.
  A session snapshot suppressed by a matching logout is superseded.
  Delivery failure, expiry and purge are not supersession.
- **R-DLV-31** THE controller SHALL bound pending confirmations in memory per direction, retaining delivery identifiers rather than payloads and accounting for work already in flight.
  WHEN the buffer fills because callbacks are slow or the source is unreachable, THE controller SHALL pause new deliveries in that direction, continue sending confirmations and resume delivery as capacity returns without blocking the opposite direction.
  Group confirmations already waiting for the same source, realm and epoch into bounded calls without adding a batching delay.
- **R-DLV-28** IF the source is unreachable or its confirmation reply is lost, THEN THE controller SHALL retry the confirmation with backoff, not repeat a successful apply merely to obtain another reply from the source.
  A controller crash before confirmation leaves the source's unconfirmed work recoverable under `R-SPI-107`.
- **R-APL-37** WHEN any source node receives a delivery confirmation from the controller, THE SPI SHALL authenticate the call with the shared secret, retire only matching obligations for that source, realm, epoch and delivery attempt, and acknowledge success only after commit.
  A repeated confirmation of completed work succeeds without another change; a stale confirmation cannot retire newer work.
  The public proxy must not expose this endpoint.
- **R-DLV-26** WHEN recovering or retrying work, THE SYSTEM SHALL preserve the existing per-key ordering, user-before-session dependencies, apply deadlines, logout and deletion suppression and echoes without relying on a surviving controller `seqId` or in-memory hold.
  A duplicate, a partial batch removal or an older acknowledgement must not undo a newer confirmed change or silently discard an outstanding item.
  Receipts prevent repeated application of the same obligation, not conflicts with a different change or the first delivery of outstanding work.
- **R-DLV-27** WHILE using the proxy route, including during a drain, THE controller SHALL continue to buffer and order deliveries, enforce readiness, queue bounds and request holds, and distinguish pending recovery from an empty, caught-up queue after restart.
  The direct route continues to bypass this queue outside its existing handover.

### [Routing and cutover](../../capabilities/routing-and-cutover.md)

- **R-CAP-30** WHEN recording or sleeping, THE SPI SHALL persist the capture state, committed routing generation and public traffic destination together in `SWITCHYARD_STATE` and return them in capture status, including the direction and deadline for a drain.
  The clone inherits the decision.
  Sleep retains the destination with a new generation, deactivates the epoch and clears clone readiness.
  Switchyard upgrades must preserve this state even when they recreate the outbox.
- **R-PRX-157** BEFORE publishing a routing or capture state change to any proxy, THE controller SHALL durably commit the next generation through the SPI of the destination of that decision.
  When no committed routing generation exists, initialize `SWITCHYARD_STATE` from the decision the controller is about to publish, even if the route is unchanged.
  The same rule applies to first installation and upgrade.
  No separate startup migration is required, and repeating an unchanged publication does not advance the generation.
  Commit wake and sleep on the serving cluster, drain entry, deadline changes and completion on the drain target, and cancellation on the cluster traffic returns to.
  Copy routing changes to the other recording cluster and sleep to the peer on a best-effort basis without delaying publication or requiring its acknowledgement.
  Never propagate a wake to the standby or let a delayed copy replace a newer generation.
  Why: operators must be able to cancel a drain back to BLUE even when GREEN is unavailable (`R-PRX-140`).
  A proposed change is not a committed decision, and a generation must never identify two decisions.
- **R-PRX-161** WHEN an operator cancels a drain or its closing step while a routing commit on the drain target is uncertain, THE controller SHALL allow cancellation without waiting for that target by committing the next higher generation on the cluster traffic returns to.
  The cancellation must outrank every attempted generation, including the uncertain one, and must itself be confirmed committed before publication.
  A delayed commit or reply for the superseded decision must not undo the cancellation.
  This does not authorize automatic failover or guessing a generation after state loss.
- **R-PRX-163** WHEN the controller resolves a routing commit whose outcome is unknown, THE controller SHALL first fence that commit's generation at its commit site, so that the commit, if it arrives later, is refused, and only then read the site: a stored decision is settled, any other is abandoned.
  The extension refuses every commit and copy at or below the highest fenced generation, under the same lock as a commit, also before the cluster stores any decision.
  A fence that does not answer leaves the commit uncertain, and the controller fences again.
  Why: a read alone cannot tell a lost commit from a delayed one; a delayed wake that lands after the controller abandoned it starts an epoch that only a sleep naming it can end, so the cluster refuses every later decision and the controller is stuck, and a delayed sleep would stop recording while the controller believes it records.
  Rejected: sending a conditional sleep for an unknown epoch above the committed generation, which repairs only a late wake; resuming the proposal by committing it again, which a restart must not do (`R-PRX-158`).
- **R-PRX-160** WHEN recovering without a controller state file and only one cluster is reachable after cloning, THE controller SHALL restore `SLEEPING` and route to that cluster if a fresh read of its persisted decision confirms `SLEEPING` with itself as the destination.
  A cached report, a default sleeping state without a committed generation or a copy naming the absent peer does not suffice.
  Why: the next wake must commit on the serving cluster before any further switch, so its own sleeping decision cannot survive that wake.
- **R-PRX-158** WHEN recovering from controller state loss with fresh reports from both clusters, THE controller SHALL recover the destination and capture state from the highest committed generation, even across epochs.
  A newer sleeping decision supersedes an older recording report from a peer that missed sleep.
  A newer wake does not authorize replication to a stale peer.
  Resume replication between the clusters only when both report `RECORDING` with the same active epoch and matching clone-ready marker.
  Never infer the route from queue contents.
  Before the drain is committed, keep the previous route and require a new switch request to repeat entry checks.
  Once committed, resume the drain toward its recorded destination or enter closing if its deadline has passed, even if publication was interrupted.
  Recovery does not waive proxy coordination, readiness or catch-up checks.
  If the latest decision cannot be established, including conflicting decisions at the same generation, remain unready and report the conflict rather than guessing a route.
- **R-PRX-153** BEFORE routing the first public request to the destination of a switch in either direction, THE controller SHALL require fresh evidence of the matching clone-ready epoch, recording, transactional capture and receipt support on both clusters, and passage of the queue and outbox checks under `R-PRX-156`.
  Keep the existing bounded entry step, readiness, route handover and freeze checks.
- **R-PRX-154** IF that evidence is unavailable or recovery is incomplete, THEN THE controller SHALL refuse the switch with `409`, identify the blocker and leave traffic on the serving cluster.
  Neither `force` nor a cached report from a previous cycle may bypass the epoch or protected recovery checks, except that `force` skips the backlog limit and the wait for the entry cuts under `R-PRX-162`.
  A controller restart alone does not authorize a switch.
- **R-PRX-155** WHILE a drain allows requests to finish on both clusters, THE SYSTEM SHALL keep capturing each source's writes under the same epoch, including requests begun before the drain, without requiring a single writer or a global pause in logins.
- **R-PRX-156** WHEN cutover or rollback entry begins, THE controller SHALL require every obligation committed on either source before entry to be applied, deliberately superseded or accepted by the current target queue before starting the drain.
  Wait for missing initial outcomes even within the dispatch grace period, including when the source node crashed before sending.
  Failed attempts, dead letters and acceptance by an obsolete queue incarnation remain blockers.
  Later commits do not extend this fixed backlog and remain subject to the existing live delivery and handover rules.
  Do not require an empty outbox or wait for confirmation callbacks for work already accounted for by the current queue.
  If the controller cannot establish this within the existing entry deadline, refuse the switch under `R-PRX-154` without restarting the deadline.
- **R-PRX-162** IF a source's outstanding obligations of the epoch exceed `switchyard.drain.max-backlog`, by default 100,000, THEN THE controller SHALL refuse a cutover or rollback with `409 BACKLOG_TOO_LARGE`, naming the source, its exact count and the limit, before any node leaves the direct route.
  Refuse on the nodes' reports when they already exceed the limit, otherwise on an exact count of the source's outstanding obligations before the take, and finally on the take's own count, invalidating that cut.
  Do not apply the limit to a choice of the route, to the closing cut of `R-PRX-159` or to the return to the direct route.
  A request with `force` skips the limit and the wait for the entry cuts; the obligations left in them are delivered later, logged and kept in `forcedCutover` under `R-LOG-14` (`L-32`).
- **R-PRX-159** WHEN the proxies have stopped routing new requests to the drained-from cluster and the bounded in-flight wait of `R-PRX-139` is satisfied, THE controller SHALL check a fixed backlog of obligations committed by that cluster through that point before completing the switch.
  Require application, deliberate supersession or acceptance by the current destination queue as at entry (`R-PRX-156`), including changes committed during the wait and entries still within dispatch grace.
  Then complete the existing destination queue and readiness checks.
  A controller restart or queue replacement invalidates evidence from the old queue; recheck the backlog before completing the switch.
  Neither later commits nor the destination's own outbox extend this backlog.
  Keep serving the destination while waiting, without requiring either outbox to empty or waiting for delayed positive confirmations.

### [Status](../../capabilities/state-and-status.md), [preflight](../../capabilities/preflight-and-hardening.md) and [operator guidance](../../capabilities/docs.md)

- **R-PRE-19** WHEN the preflight check runs and a node reports that the feature `persistent-user-sessions` is disabled, THE preflight check SHALL warn about its cluster that online sessions do not replicate and their users sign in again after a switch, naming the feature to enable.
  Why: session obligations come from the session rows a transaction writes (`D-369`), and online sessions held only in memory write none; offline sessions and users still replicate, so an installation may accept signing its users in again (`L-54`).
  The node reports the feature among its facts (`R-PRE-7`); a node that does not report it raises no warning.
  Rejected: refusing to start, which would block such an installation; capturing in-memory sessions from events, a second capture path without the outbox's guarantees.
- **R-PRE-20** WHEN the preflight check runs and a node reports that Keycloak writes user sessions in batches (`spi-user-sessions--infinispan--use-batches`, on 26.6), THE preflight check SHALL report `ERROR` for its cluster, naming the option to remove, and THE controller SHALL refuse a wake and a cutover while any node reports it.
  Why: the batch worker writes session rows outside the transaction of the change and of an inbound apply, so the capture can neither bind them to the change nor tell a mirrored write from a local one, and changes would be lost or echoed for certain; 26.7 and later removed the option.
  Rejected: refusing to start, which would stop Keycloak where the extension is installed asleep for a fit check; a warning, which would let a switch lose changes.
- **R-PRE-21** WHEN the preflight check runs and a cluster's outbox holds more outstanding entries of the recording epoch than `switchyard.drain.max-backlog`, THE preflight check SHALL warn about that cluster with its exact counts of pending entries and dead letters, and name what brings it below the limit.
  Why: the status counts the outbox only up to one more than the limit on every refresh, so it tells that a switch will be refused but not by how much (`D-378`); the preflight runs on request, so an exact count there costs the database only then.
  Rejected: an `ERROR`, as the switch itself refuses the backlog (`R-PRX-162`) and `force` may skip it.
- **R-STA-46** WHEN presenting recording and recovery, THE controller SHALL reveal detail in stages through the existing overview, linked diagnostics and authenticated status JSON (`R-STA-2`, `R-STA-3`, `R-STA-13`).
  On the overview, a [first-time administrator](../../personas.md#administrator-new-to-switchyard) must see who serves traffic, whether recording is active, the health of both clusters and the next safe action without interpreting counters or comparing identifiers.
  Lead with the decision for the current step: when to clone, whether to wait or intervene during catch-up, or whether to request a switch or rollback.
  Keep blockers, unknown readiness and warnings that change the action visible without opening diagnostics.
  For the [on-call SRE](../../personas.md#on-call-sre), distinguish delayed work from known loss or unknown outcomes and link the verdict to supporting evidence in diagnostics.
  Show per-direction rates, observation intervals, outstanding work and confirmation delays there, not as a second dashboard on the overview.
  Keep epoch, queue incarnation and obligation IDs and raw errors in authenticated status JSON, not in either HTML view.
  Preserve the selected view and refresh setting across updates.
- **R-STA-41** WHEN reporting recording and recovery, THE controller SHALL show the epoch, clone readiness, outstanding or unknown work in each direction and the next safe operator action.
  Report source outbox protection separately from target receipt support.
  Distinguish waiting for the active nodes, ready to clone, wrong or premature clone, catching up, blocked recovery and ready to switch.
- **R-STA-47** WHILE a source's reported outstanding obligations exceed `switchyard.drain.max-backlog`, THE controller SHALL flag that source in the status JSON and on the status page as blocking a switch under `R-PRX-162`, with the count and the limit.
  A controller copy and its source obligation are not two independent lost changes.
- **R-STA-44** WHEN reporting a settled serving mode, THE controller SHALL name the serving cluster and the destination of the next switch or rollback on the status page and in status JSON, and explicitly state whether the operator can request it now.
  For example, after switching to GREEN, show `Rollback to BLUE: ready to request`, `catching up`, `blocked` or `unknown`, with the reason and next safe action when not ready.
  Use the same prerequisites as switch entry, never report readiness from stale or missing evidence, and distinguish a switch in progress from a settled route.
  This advice does not authorize a switch: the request still runs fresh checks and the bounded entry step.
- **R-STA-45** WHILE recovering, THE controller SHALL show in both status outputs whether outstanding work in each direction is shrinking, steady, growing or unknown, comparing rates of newly committed and confirmed obligations over the same recent interval.
  Show the rates and observation interval when available, and flag outstanding work with no confirmations during that interval.
  Count each obligation once, not attempts, queue copies, dead-letter transitions or administrative removals.
  Report insufficient or stale observations as unknown, not zero progress.
  Delayed confirmations can hide successful delivery, so neither a rate nor a trend may determine switch readiness.
- **R-STA-48** WHILE a cluster records the established epoch without the clone-ready marker of the epoch's active source, THE controller SHALL show that cluster with the code `STANDBY_NOT_ELIGIBLE` and the remedy to rebuild it from a new clone, in the status JSON, on the status page and as a blocker of the next switch.
  Why: the controller delivers nothing to such a cluster (`R-CAP-27`), and before, only a backlog that did not shrink and a switch refused with `BACKLOG_TOO_OLD` showed it (T-438, maintainer decision).
- **R-STA-43** WHEN reporting outbox status through capture reports, node reports, status JSON or the status page, THE SYSTEM SHALL NOT require a full recount of outstanding entries on each refresh.
  Distinguish estimates, last observed values and unavailable statistics from current exact counts.
  Missing statistics must not appear as an empty outbox.
- **R-STA-42** WHEN reporting clone readiness, THE controller SHALL expose `cloneReady` in the status JSON and show the next action on the status page without requiring operators to compare epoch identifiers.
  While waiting, show how many active members have confirmed recording out of the known total, or say that membership is unknown.
  While nodes or the database barrier wait for transactions that began before recording, show in the status JSON and on the page how long the barrier has waited and the age of the oldest transaction it waits for, where known.
  On databases other than PostgreSQL show that readiness is unverified for commits the database completes after Keycloak gave up on them, and link the operator's check.
  When using the no-view fallback, show the wait and indicate in both JSON and the page even after readiness that Switchyard cannot verify whether every node has reported.
  Only after the marker is stored for the current epoch may the page advise cloning the named source and starting the standby from that clone.
  Show the epoch in authenticated status JSON for troubleshooting.
- **R-LOG-13** WHEN reporting replication failures, THE SYSTEM SHALL retain diagnostic identifiers, failure reasons and available trace IDs without emitting resync request bodies in logs or failed-batch status.
  Direct operators to the source outbox, not to replay requests from logs.
- **R-LOG-14** WHEN a forced cutover leaves pending batches, THE controller SHALL identify the source, realm, epoch, affected users and sessions and corresponding source outbox entry IDs in the diagnostic logs, without payloads or resync bodies.
  Retain the same identifiers for a forced cutover in authenticated `forcedCutover` status, not on the public page.
  Use the IDs accepted by the existing outbox administration calls (`R-APL-33`), not a controller sequence number.
- **R-DOC-66** THE guides and examples SHALL explain wake, clone, repeated switches, sleep and re-cloning, source database capacity for the whole backlog, and recovery after controller loss in both directions.
  Keep the upgrade checklist and examples to what operators must do, what they will see and how to tell when to proceed (`R-DOC-16`, `R-STA-46`).
  When Switchyard recovers automatically, describe the visible effect and the sign of recovery, not the internal steps or a manual equivalent.
  For example, after a controller restart, show how to tell that both directions are catching up without asking operators to replay changes, reconcile data or clone again solely because the queue was lost.
  Keep safety prerequisites and exceptions at the step they affect.
  Link symptoms that require intervention to the runbook, which SHALL distinguish when to wait from when and how to act.
  Explain how recovery works in the architecture guide.
  Explain that without membership views a node that never reports could miss changes, and tell operators to compare reporting nodes with their deployment before cloning.
  Explain that a pre-recording write committed after the snapshot could be absent from both the clone and the outbox.
  For databases other than PostgreSQL, instruct operators to check that no database transaction that started before the clone-ready time is still open before cloning, and show how for each supported database.
  Show how to correct the cause and requeue dead letters, distinct from deliberately reconciling current state through the administrative resync API.
  Demonstrate toggling recording without a standby and rebuilding the standby before switching in a new cycle, without a demo bypass.
  Explain that a purged buffer can refill from either source's outbox.
  For an unreadable spill, direct operators to inspect the controller logs, correct the underlying problem, restart the controller and monitor recovery in both directions.
  Spill corruption alone does not require a new clone: outstanding changes recover automatically after restart.
  Source outbox removal still targets explicit IDs or all dead letters (`R-APL-33`), not all pending work.
  For forced cutover (`L-32`) and early acknowledgement during route handover (`L-50`), explain how to inspect the identified entries and determine which cluster has the correct state.
  Remove only confirmed obsolete obligations by ID to stop further source retries.
  Removal cannot recall a queued or in-flight copy, and purging the queue alone cannot prevent replay.
  Once outstanding copies have settled or been safely discarded, verify both sides and use administrative resync from the authoritative cluster for affected users and sessions that still differ.
  Explain the rebuild procedure of `R-CAP-29` and why operators must not restore an older standby snapshot: it may lack changes already delivered that Switchyard will not send again.
  Warn that Switchyard cannot reliably detect an older snapshot from the same recording cycle.
- **R-DOC-67** THE operations guide SHALL explain how to estimate outbox storage from measured database growth and the longest expected interruption to delivery or confirmation, and how to monitor free space, backlog age and growth on both sources.
  Include the initial clone and an unavailable rollback target.
  Size target receipt storage for all protected items applied over the entire recording cycle, not just the outstanding backlog.
  Before space runs out, expand storage or, if abandoning the upgrade or rollback window, put Switchyard to sleep while the database can still commit cleanup.
  If the database is full, restore write capacity first: protected writes can fail and clearing the outbox itself requires writes.

- **R-DOC-68** THE operations guide SHALL describe the schema changes, required permissions, why operators must put Switchyard to sleep before upgrading Switchyard itself, and how to remove the retained database objects manually after retiring the extension.
  Tell operators to verify `SLEEPING` before upgrading rather than rely on startup to refuse an unsafe upgrade: recreating the outbox while recording would discard outstanding changes.
  Preserve the controller state file across an upgrade from a version without routing generations: the cluster cannot recover the route on its own until the first decision is committed there.
  Distinguish installing the extension from automatic schema creation and upgrades under Keycloak's default migration strategy.
  The threat model shall cover identifiers visible in outbox rows and receipts, encrypted values retained in dead letters and copies carried into database clones.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

Prefer a simple, deterministic unit test whenever it can verify the behaviour.
Use real Keycloak for SPI behaviour and end-to-end tests only for guarantees that depend on the components working together.
No acceptance case depends on random faults, chaos runs or killing processes at just the right moment.

- **R-TST-49** THE tests SHALL hold direct delivery open and verify that the originating request completes with a committed obligation before releasing the peer.
  With a controlled scheduler verify prompt first dispatch without waiting for grace, coalesced notifications under continuous writes, saturated workers and recovery after a missed notification.
  Race two nodes changing the same key with handover in both directions of migration.
  Verify no direct attempt starts after proxy-route acknowledgement, no unresolved direct attempt is overtaken and drain-time dispatch remains synchronous.
- **R-TST-30** THE tests SHALL cover wake retries, missing members, a premature clone, a previous epoch, copied outbox rows, delayed sends, a standby offline at sleep, repeated switches in one cycle and a new wake requiring a fresh clone.
  Verify that standby startup turns copied pending entries and dead letters into receipts before accepting batches, without dispatch, that the original source's later delivery is acknowledged without a second apply and that the originals stay intact on the source.
  Verify that missing known members or conflicting views block readiness even after a refresh interval.
  With a controlled clock and no transport view, check just before and exactly one refresh interval after wake, including a known node still sleeping.
  Verify that a node confirms only after bootstrap and once its transactions that decided not to record have completed, including one that fails, with a late first confirmation and repeated reports.
  On PostgreSQL verify that a transaction older than the barrier's sample blocks the marker until it ends; elsewhere verify the unverified flag; verify that new requests continue during the wait.
  Verify that neither status JSON nor the page indicates readiness before marker persistence and that both distinguish fallback readiness from verified membership.
  Verify that a standby restart and a fresh rebuild before first serving both retain the epoch and still require catch-up before cutover.
- **R-TST-31** THE tests SHALL verify recovery after interruption between source commit and dispatch, loss of queued work after controller acceptance, and loss of confirmation after peer commit, including a lost reply.
  Verify in real Keycloak that a protected change and its obligation commit or roll back together, and that the relay recovers committed work even if the initial dispatch never runs.
  Inject a local outbox write failure and verify that the request fails, no business change or partial outbox entry commits and no rolled-back change is dispatched.
  Verify cutover and rollback end to end after loss of the controller queue.
  Cover both routes, both directions, changes during the outage, an initially absent standby and rollback of the source transaction on every supported minor.
  Verify that a 26.6 source retains a change rejected while the controller's epoch is unknown and delivers it automatically once the same epoch is recovered.
- **R-TST-40** THE tests SHALL lose confirmation after apply, switch traffic, change the same key on the target and replay the original obligation after restart with a different batch ID.
  Verify that the newer value survives, the retry succeeds and a distinct obligation for the same key still applies.
  Cover both routes, concurrent duplicates, transaction rollback and receipt cleanup at sleep, including a 26.6 target.
- **R-TST-32** THE tests SHALL exercise overlapping live dispatch and relay, repeated changes to a key, terminal items, spill, the refusal behind a spill, echo and suppression, stale confirmations, queue saturation, dead letters and the switch checks under continuous traffic.
  During a drain, delay the confirmation of a change accepted by the current queue and verify that a second change to the same key still dispatches synchronously and applies in order before the callback.
  Verify that an uncertain earlier dispatch or acceptance by a replaced queue instead holds the dependent batch without delaying unrelated keys.
  Verify that replay of a receipted obligation cannot undo a later password change or logout and a queue acknowledgement alone never retires protected work.
- **R-TST-33** THE tests SHALL verify that a valid current batch applies on each route, but a missing epoch, a batch delayed across sleep and wake, or an old batch relabelled with the current epoch changes nothing at the target and receives no success acknowledgement.
  Include a direct send, a replay from the outbox and an echo.
- **R-TST-34** THE tests SHALL cover restart detection by an idle source, delayed replies from the old controller, a callback racing the `queued` response, a lost callback reply, duplicate confirmation on another source node and refusal of unauthenticated calls.
  Replace the queue by restart or purge between the source's ordering check and admission of a later change to the same key.
  Verify that missing and stale IDs return the current ID without consuming a sequence number or changing either queue, and that the earlier stored value is replayed before the later change.
- **R-TST-48** THE tests SHALL leave an obligation marked `queued` after its controller queue becomes idle without changing incarnation and verify automatic retry with the original ID and no repeated target effects.
  Cover a busy opposite direction, an unready target, spill faults, in-flight delivery, a refusal behind a spill and delayed positive and negative callbacks.
  Race reports from two nodes with a new acceptance, confirmation and dead-letter transition; verify that only the unchanged earlier attempt can be claimed once and that the idle signal alone never retires it.
- **R-TST-35** THE tests SHALL verify that an accepted purge triggers redelivery only for the affected queue's outstanding protected work, a refused purge changes neither ID, and sleep clears the cycle's obligations instead of triggering redelivery.
  Commit an old obligation after sleep cleanup and bring back a cluster that missed sleep after the next wake.
  Verify that obsolete work is neither replayed, counted nor treated as a switch blocker and that obsolete obligations, dead letters and receipts are removed automatically.
  Verify that a delayed sleep instruction cannot disturb a newer cycle, its obligations, receipts or persisted route.
- **R-TST-47** THE tests SHALL simulate an unreadable spill and verify that only the affected queue stops delivery, neither incarnation changes automatically, status and logs identify the remedy and a switch is blocked.
  Verify that a controlled restart replaces both incarnations and recovers outstanding work from the source outboxes without a new clone.
- **R-TST-36** THE tests SHALL verify whole-batch confirmation for mixed applied and superseded items and independent pause and resumption of delivery when a slow source fills its confirmation buffer.
  Fail a later item in one apply request and verify that no new change or receipt from that request commits.
- **R-TST-42** THE tests SHALL verify automatic retry after spill failure, dead letters after permanent rejection or retry exhaustion, and refusal of a switch while the negative outcome is pending or unresolved at the source.
  Cover a lost reply, a negative outcome before `queued`, and a duplicate after operator requeue without creating new obligations.
  Verify that failure logs and failed-batch status omit resync bodies while an administrative resync still works.
  For forced cutover and early handover acknowledgement, verify that diagnostic IDs select the original source entries and that removing one prevents its retry without removing a newer obligation for the same key.
- **R-TST-37** THE tests SHALL cover both routes with a controlled clock at the grace boundary, including a missing first attempt, a failed attempt within the grace period, a retry, a dead letter, an obsolete queue incarnation and a delayed confirmation after delivery.
  Check just before and exactly at a non-default grace boundary, independently of the live dispatch timeout.
  Cover late admission, delivery after timely admission and a lost response where the retry fence outlasts the grace period.
- **R-TST-43** THE tests SHALL suppress initial dispatch of a committed change and request a switch within the grace period, starting from each route.
  Verify that the destination receives no public traffic before the change passes the entry checks, including when the queue accepts it after entry starts.
  Cover successful recovery under continuous later writes, a delayed confirmation and a `409` with unchanged routing when the entry deadline expires.
- **R-TST-46** THE tests SHALL verify closing in both directions with a committed but undispatched change from an in-flight request and with loss of an accepted drain-time batch on controller restart.
  Verify that an empty replacement queue cannot complete the switch, the destination continues serving, and closing completes after recovery and queue drain despite continuous destination writes and delayed confirmations.
- **R-TST-38** THE tests SHALL verify that refreshing status does not require a full outbox count and that a stale zero cannot authorize a switch when a blocker exists.
- **R-TST-45** THE tests SHALL verify explicit readiness for each destination before and after a switch, including catch-up, dead letters, stale evidence and a new blocker between displaying readiness and requesting rollback.
  For clone preparation, healthy catch-up and blocked rollback, verify that the overview gives the next action and any blocker without opening diagnostics, that diagnostics explain the verdict and that neither HTML view exposes replication identifiers or raw errors.
  Verify that refresh retains the selected view and that following the diagnostics link preserves a disabled refresh.
  With a controlled clock, verify shrinking, steady and growing backlogs, no confirmations and insufficient samples without counting retries or manual removals as progress.
- **R-TST-39** THE tests SHALL cover missing controller state before cloning, during entry, after drain commit but before publication, during an expired drain, after rollback and while both clusters sleep.
  Verify cancellation back to BLUE while GREEN is down, a failed or delayed copy and a lost destination commit reply.
  For both outcomes of an uncertain deadline change or drain completion on GREEN, verify that cancellation commits a higher generation on BLUE before publication, even after a controller restart with its state file.
  Verify that an unconfirmed cancellation is not published and that a late reply or GREEN's return cannot reverse a committed cancellation.
  With GREEN still down, verify that an intact settled state file restores BLUE, but a missing file and BLUE's recording report alone cannot establish the latest route after cloning.
  After sleep on GREEN and retirement of BLUE, verify that GREEN alone restores sleeping mode and routing to GREEN even when the configured initial mode is BLUE.
  Reject a lone stale report, a default sleeping state and a sleeping decision naming the absent peer.
  Verify that established proxies keep their mode until recovery and that uncommitted changes and conflicting decisions at the same generation cannot authorize a new route.
  Sleep on GREEN while BLUE is offline, lose the controller state file and verify that GREEN's newer sleeping decision wins over BLUE's stale recording report even if the configured initial mode is BLUE.
  Verify that the next wake advances the generation without authorizing the old standby.

- **R-TST-44** THE tests SHALL verify that reconstructible snapshots leave no stored payload, receipts contain only identifiers and a captured value that cannot be read again survives restart and replay without appearing in plaintext in the outbox or its clone.
  Check failure and dead-letter paths for disclosure through the outputs of `R-SPI-114`, and verify rollback on a required sealing failure.
- **R-TST-41** THE tests SHALL verify automatic schema creation on fresh and existing Keycloak databases and automatic schema upgrade when only Switchyard is upgraded while sleeping, using real Keycloak with its default migration strategy and no operator SQL.
  Include Keycloak 26.6 without Keycloak's own `OUTBOX_ENTRY` table.
  Verify that a Switchyard upgrade preserves the sleeping destination and generation even when the outbox is recreated.
  With no committed generation and BLUE configured as the initial mode, verify that the first publication persists BLUE on a fresh installation and GREEN when the controller restores GREEN from an existing state file.
  Repeating either publication must not create another generation.
  Verify that a restart and a Keycloak upgrade preserve locally owned obligations of the active cycle, changesets do not run twice and Keycloak's own outbox entries remain untouched.

## Restated and withdrawn from earlier specs

Only the changed parts are stated here; unrelated behaviour stays in force.
Besides the capability files above, [preflight and hardening](../../capabilities/preflight-and-hardening.md), [observability](../../capabilities/observability.md) and [configuration](../../capabilities/configuration.md) hold them.

- **R-PRE-2** (restated) THE preflight check SHALL block a fourth thing as `ERROR`: a node whose Keycloak writes user sessions in batches, which refuses a wake and a cutover (`R-PRE-20`).
- **R-PRX-28** (restated) WHEN restarting with an intact state file, THE controller SHALL restore the recorded mode and desired capture state without requiring both clusters to report.
  Record the proposed decision and generation before requesting the destination commit so a restart can distinguish an uncertain attempt from a settled decision.
  Never reuse an uncertain generation, and resolve its outcome with the destination before publishing a route unless superseded under `R-PRX-161`.
- **R-PRX-29** (restated) WHEN starting without a state file, THE controller SHALL recover capture and routing under `R-PRX-158`, retain the original active source during confirmed pre-clone preparation, and use the configured initial mode only when it establishes that no committed routing generation exists.
  After cloning, require fresh reports from both clusters unless the sleeping destination establishes its own decision under `R-PRX-160`.
  A missing report alone proves neither sleep nor that cloning has not yet happened.
- **R-PRX-100** (restated) WHEN starting without a state file, THE controller SHALL publish the existing write freeze and remain unready until it can establish capture state and routing under `R-PRX-29`.
  Until routing is established, preserve the mode of already configured proxies and keep new proxies unready rather than publishing the configured initial mode.

- **R-WIRE-1** (restated) THE batch envelope SHALL include the mandatory `recordingEpoch` of `R-WIRE-17`.
- **R-WIRE-12** (restated) THE capture record and report SHALL include the committed generation and destination even while sleeping, and the recording epoch and clone-ready marker when present.
- **R-WIRE-16** (restated) THE SPI SHALL include `recordingEpoch` in each encrypted item's authenticated data alongside the existing fields, so changing the envelope's epoch invalidates the item.
- **R-APL-1** (restated) THE SPI SHALL require `R-APL-36` in addition to authentication before applying the batch in one transaction.
- **R-APL-33** (restated) WHEN an administrator requeues or removes an outbox entry by ID, THE extension SHALL act on every entry recorded in the same source transaction for the same realm, and SHALL list each entry with the ID of that group.
  A group is applied in one transaction with one outcome (`R-APL-38`), so it fails, waits and is sent again as a whole (`D-364`).
- **R-CAP-3** (restated) WHILE sleeping, THE SPI SHALL neither capture nor send nor take the race guard, and SHALL reject incoming replication batches rather than apply them.
- **R-CAP-1** (restated) WHEN storing capture state, THE SPI SHALL use `SWITCHYARD_STATE` instead of Keycloak's `SERVER_CONFIG`, persist the cycle identity while recording and distinguish recording from clone readiness.
- **R-CAP-5** (restated) WHEN returning the capture report, THE SPI SHALL include the stored epoch, clone readiness and local protection capability alongside the capture state and age.
- **R-CAP-7** (restated) WHEN capture changes, THE controller SHALL persist the desired state, address wake only to the active cluster and sleep to both, and return both clusters' status.
- **R-CAP-8** (restated) WHEN retrying a capture change, THE controller SHALL retry wake only on the original active source and never stamp a standby into the cycle.
- **R-CAP-11** (restated) WHEN checking recording before a switch, THE controller SHALL also require the evidence of `R-PRX-153`.
- **R-CAP-18** (restated) WHEN advising a clone, THE controller SHALL require `R-CAP-26` rather than elapsed time alone.
- **R-SPI-8** (restated) WHEN capturing a protected change, THE SPI SHALL record its obligation in the triggering transaction while retaining guarded post-commit reads for rereadable snapshots.
- **R-SPI-10** (restated) THE SPI SHALL use bounded synchronous live dispatch on the proxy route and background delivery for protected changes on the steady direct route (`R-SPI-102`, `R-SPI-118`).
- **R-SPI-30** (restated) THE SPI SHALL retain non-waiting guard locks and bounded backoff, using the dispatch timeout from commit for live proxy dispatch and the relay attempt budget for background work.
- **R-SPI-12** (restated) IF post-commit dispatch fails, THEN THE SPI SHALL let the client request complete, count the failure and retain the obligation for retry.
- **R-SPI-72** (restated) WHEN dispatch or locking fails, THE SPI SHALL retain the original transactional obligation rather than first creating one after failure.
- **R-SPI-76** (restated) WHEN an earlier attempt for an entity in a batch or the user of one of its sessions is in flight, THE SPI SHALL defer the whole batch so neither live dispatch nor relay overtakes that work.
  An attempt is in flight from the moment it may have been sent until it resolves or its retry fence expires; a reserved but unsent attempt defers nothing, and overlapping reservations that defer to each other never drain (T-408).
  For a rereadable snapshot the later sender reads the current state under the guard, so it carries every earlier change.
  A sealed value cannot be read again, so the later send does not carry it, but it may still overtake one: a terminal item's effect shows in that current state as an absent entity, which the send ends too, and the item stays safe to apply late or twice; an insert-only item changes no state that a snapshot writes.
  Both hold only while every sealed kind is terminal or insert-only and its key is never reused (`R-SPI-75`, `D-366`); a single-use key is the exception, as a put can replace a record and a removal can follow it, so its sealed items keep their order under `R-SPI-121`.
  Unresolved obligations that are due are claimed into the batch rather than overtaken, up to the claim bound.
  Do not count the transaction's own entries as earlier work.
  Once the current target queue accepts the earlier work, the controller enforces ordering: dispatch later changes through that queue without waiting for the confirmation callback, including synchronously during a drain.
  Acceptance by a replaced queue does not establish order in its successor, and queue acceptance alone never authorizes a direct send that bypasses pending work.
- **R-SPI-77** (restated) WHEN completing a relay attempt, THE SPI SHALL retire only confirmed obligations under `R-SPI-103`, not entries merely accepted by the controller.
  Hold the race guard through the send, but allow the scheduling row lock to end at claim commit when a durable attempt reservation prevents competing sends through the entire attempt and retry fence.
  A stale outcome must not change the result of a newer claim or an administrative action.
- **R-SPI-84** (restated) THE SPI SHALL use transactional capture on every supported version without a log-only fallback or a dependency on Keycloak's own outbox.
- **R-SPI-85** (restated) WHEN a recording epoch is known to have ended, THE SPI SHALL automatically remove its obligations, dead letters and receipts, including rows committed after the initial cleanup, without removing the persisted routing decision or requiring another wake.
- **R-SPI-87** (restated) WHEN starting, THE SPI SHALL preserve local obligations of the active cycle and remove the other source's copies under `R-SPI-105`.
- **R-SPI-25** (withdrawn) Every captured change has a durable obligation, so dispatch failures no longer need a logged resync request.
- **R-SPI-31** (withdrawn) Lock timeout leaves the obligation for retry instead of sending without the lock and logging a resync request.
- **R-DLV-20** (withdrawn) Negative outcomes refer to the existing obligations instead of asking the source to recreate them from keys.
- **R-RSY-11** (withdrawn) The `outbox` resync flag served `R-DLV-20` only.
  Keep administrative resync.
- **R-RSY-1** (restated) WHEN an administrator with the `manage-users` role of a realm sends `POST /admin/realms/{realm}/switchyard/resync` with a list of user IDs and a list of session IDs with their user IDs, THE SPI SHALL record, in the request's transaction, an outbox obligation for each item that `R-RSY-1` lists, and answer `202` with the number it recorded (`D-383`).
  Users and sessions are recorded as snapshots, which the send reads, so a user or session gone by then is sent as its deletion or logout; a session without a row when the request runs, its user's `USER_SESSIONS`, revoked tokens (`R-RSY-5`) and stored events (`R-RSY-6`) are sealed as read.
  The obligations carry no `resync` flag; they are ordered behind the earlier changes of the same users and sessions, retried, confirmed and kept as dead letters like every recorded change, and survive a controller restart.
  The resync is the only administrator's call that records entries, and only from the current state (`R-APL-33`).
- **R-RSY-2** (restated) WHEN the SPI records a resync, THE SPI SHALL take no guard; the send reads and sends its entries under the guard like every recorded change (`R-SPI-32`), and a failure leaves them for retry instead of failing the administrator's request.
- **R-RSY-3** (withdrawn) No batch carries the `resync` flag any more: an administrator's resync is an ordinary recorded change, accepted in any mode (`R-RSY-1`), and the controller asks no cluster to resync parked keys (`R-PRX-164`).
  The operations guide tells administrators to resync on the cluster that serves, as a resync on the other one sends its older state (user decision).
- **R-WIRE-8** (withdrawn) The envelope carries no `resync` flag, which served `R-RSY-3` only; the wire contract's version 4, which this feature introduces, drops it without another version.
- **R-RSY-7**, **R-RSY-8** (withdrawn) The controller parks no keys and asks no cluster to resync them, and the extension has no endpoint for that resync; the source's outbox keeps the refused batch instead (`R-PRX-164`, `R-SPI-120`).
- **R-RSY-4** (restated) IF a resync request is not authorized, names no users, sessions, revoked tokens or stored events, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without recording anything; WHILE the cluster sleeps, THE SPI SHALL answer `409`.
- **R-RSY-10** (withdrawn) A resync no longer sends while the request runs, so it holds no row locks for the administrator's request (`D-383`).
- **R-DLV-5** (restated) WHEN delivery retries expire, THE controller SHALL count and report the failure under `R-DLV-32` and `R-LOG-13`.
- **R-DLV-16** (restated) WHEN a target rejects delivery with `422`, THE controller SHALL report the permanent rejection under `R-DLV-32` and `R-LOG-13`.
- **R-PRX-79** (restated) WHEN a spill write fails, THE controller SHALL report the failed attempt under `R-DLV-32` and `R-LOG-13` after rolling back the incomplete write.
- **R-PRX-80** (restated) WHEN a spill record cannot be read, decrypted or parsed, THE controller SHALL stop delivery through the affected queue, log an `ERROR` naming the target, cause and unread batch count, and report the failure and operator action in status.
  Do not reset the queue automatically or confirm unread work.
  Block cutover and rollback while the fault persists, including completion of an ongoing switch.
  A purge does not clear the fault.
  After the operator restarts the controller, use normal queue replacement and recovery checks (`R-DLV-29`, `R-SPI-107`, `R-PRX-156`, `R-PRX-159`).
- **R-STA-1** (restated) THE controller SHALL retain failed-batch diagnostics without resync bodies in authenticated status.
- **R-STA-8** (restated) THE verdict SHALL give `Attention` with `OUTBOX_PENDING` for a cluster's pending outbox entries only when its fresh counts show that they stall while its peer is ready: when the oldest pending entry is older than the observation interval of `R-STA-45`, or no confirmations arrived during it although entries are pending.
  Pending entries alone are information in the outbox column of the page and in the status JSON, not a condition: the outbox keeps every obligation until the peer confirms it (`D-377`), so entries are pending under any traffic, and a peer that is not ready already shows as a condition of its own.
  Dead letters and `BACKLOG_TOO_LARGE` stay problems.
- **R-STA-19** (restated) WHEN an active proxy has not acknowledged a desired version that the controller published less than two seconds ago, THE status page SHALL count it as applying the change, not as behind, raise no notice for it, and refresh after one second until it acknowledges or the two seconds pass.
  The rest of `R-STA-19` stands.
  Why: the controller publishes a change within its tick and the proxy acknowledges it with its next poll, well within a second; a page that rendered in that moment showed a healthy proxy as behind until its next refresh, ten seconds later.
- **R-STA-37** (restated) WHEN the controller loses its queue, THE status and operator guidance SHALL distinguish automatic recovery of outstanding obligations from changes known to be lost or requiring investigation, rather than recommending resync solely because the queue was lost.
- **R-RSY-9** (withdrawn) With no resync of parked keys there is none to retry or give up (`R-PRX-164`).
- **R-LOG-9** (restated) WHEN the controller forwards a `USER_DELETE` from a cluster behind its spill, THE controller SHALL log an `ERROR` line with the source cluster, the batch ID, the realm, the user ID and the trace ID if the batch carries one.
  The rest of the `R-LOG-9` rationale stands; the lines for dropped single-use puts and for a resync that gives up go, as the controller drops no put and asks no resync (`R-PRX-164`).
- **R-PRX-46** (restated) THE controller SHALL report a forced cutover under `R-LOG-14` instead of supplying resync bodies.
- **R-PRX-114** (restated) WHEN the operator chooses the route `direct`, THE controller SHALL commit it and have the nodes send directly without waiting for its queues to empty and without delivering batches before it answers; it SHALL answer once the node report shows every live node of both clusters using `direct`, and otherwise keep the route `proxy` and refuse the choice with `ROUTE_NOT_CONFIRMED` and the nodes that do not use it within the bound of the entry step; WHILE a choice of `direct` waits, it SHALL refuse another choice of the route and a cutover with `ROUTE_CHANGE_RUNNING`.
  WHEN the drain's closing step ends with the route `direct`, or the nodes return from `direct` to `proxy`, THE controller SHALL change the route the nodes use without a handover of its own.
  The `ERROR` line for a batch answered before it was applied while the nodes switch between the routes, the wait for empty queues and its refusal `QUEUE_NOT_EMPTY` are withdrawn.
  Why: the extension sends no change of an entity while an earlier change of it is in flight or accepted by a queue and not yet confirmed (`R-SPI-76`), in the cluster's shared database, so a batch in the controller's queue cannot arrive after a newer direct send, whichever route each node uses (`L-50` removed, `D-384`, maintainer decision).
- **R-DLV-8** (restated) The route handover no longer delivers before it answers (`R-PRX-114`); draining, the closing step and the entry step still do.
- **R-PRX-139** (restated) The sentence on the route handover delivering batches before answering is withdrawn with the handover (`R-PRX-114`).
- **R-MET-29** (restated) THE extension SHALL report oldest pending entry age on every supported version without substituting zero based on version.
- **R-MET-28** (restated) THE dashboard SHALL describe the same outbox gauge semantics for every supported version.
- **R-DOC-60** (restated) THE operations guide SHALL describe the Switchyard-owned outbox and automatic retries on both routes on all supported versions.
- **R-SPI-89** (restated) THE extension SHALL retain `Switchyard-Apply-By` on every direct send, calculated from send time rather than capture time, without making the originating user request wait for delivery.
- **R-SPI-90** (restated) WHEN a send has an uncertain result, THE SPI SHALL defer retry until at least the attempt's `Switchyard-Apply-By` for direct delivery or `Switchyard-Accept-By` for controller ingestion plus the clock-skew margin, including after source restart.
  Expiry rules out new admission of that attempt, not earlier acceptance with a lost reply.
- **R-CFG-17** (restated) THE SPI SHALL use the existing `direct-apply-window` for direct apply, controller admission and initial dispatch grace, without adding another option.
- **R-SPI-93** (restated) WHEN checking the outbox for a switch, THE SPI SHALL determine from current database state whether any blocker of `R-PRX-156` or `R-PRX-159` exists for the applicable backlog and return `503` if the read fails.
  A switch must not depend on an exact backlog count or on sampled statistics.
- **R-DLV-9** (withdrawn) The controller no longer reports, at a graceful shutdown, the batches its queue discards nor that the clusters record: a shutdown loses no recorded change, as the sources send their changes again to the next controller (`R-DLV-30`), so the lines named nothing to act on; `R-LOG-11` says when the shutdown completed (maintainer decision).
- **R-PRX-52** (restated) The `WARN` line of a shutdown while a cluster records and the `ERROR` line per target whose queued changes the controller loses go with `R-DLV-9`; the lines at the start stand.
- **R-LOG-11** (restated) WHEN a proxy, controller or extension starts, begins its graceful shutdown or completes it, a proxy registers or confirms departure, or a component recovers its connection, THE component SHALL log the transition at `INFO`, with its role and available instance, incarnation and version identifiers.
- **R-DOC-26** (restated) The runbook's counters that are lost unless resynced no longer list a batch discarded on shutdown, as a shutdown loses no recorded change (`R-DLV-30`).
- **R-SPI-95**, **R-STA-34**, **R-MET-32** (withdrawn) The extension no longer counts its direct send attempts by origin and outcome, and the controller no longer accumulates or shows them: every change waits in its source's outbox until confirmed, so the outbox's counts, its committed and confirmed rates and its dead letters show both routes' health (`R-STA-45`, `R-MET-27`), and the resync origin sends nothing since the controller asks no resync (`R-PRX-164`, maintainer decision).
- **R-CAP-20** (restated) The clause on the accumulated direct-send totals of `R-STA-34` goes with that requirement.
- **R-PRX-81** (restated) WHEN the controller starts, THE controller SHALL delete the spill files left in the spill directory, and, when it finds any, log one `INFO` line with their number, without reading them, saying that the clusters keep the changes in their outboxes and send them again (`R-DLV-30`).
  Why: the line follows a stop that loses nothing the clusters recorded, so it names no recovery action.
- **R-PRX-37** (restated) WHEN the controller purges a target's delivery buffer, THE controller SHALL replace only that queue's incarnation ID as part of the purge, leaving the recording epoch and source outboxes unchanged.
  The existing purge restrictions (`R-PRX-38`) and exclusion of batches in delivery remain; with no parked keys there is no key file to delete (`R-PRX-164`).
- **R-PRX-84** (restated) WHEN the rules of `R-PRX-25` drop every item of a batch, THE controller SHALL queue nothing, take no `seqId`, answer `202` with the outcome `applied`, so the source retires the batch's superseded obligations, and count the batch as `superseded` (`R-MET-10`).
  Why: the controller no longer parks items (`R-PRX-164`), so the only batch left without items is one whose items a logout or a delete superseded; the `204` answer without an outcome served a batch without obligations, which every recorded change now has.
- **R-ING-1** (restated) The sentence on the `204` answer is replaced: a batch that `R-PRX-164` refuses is answered `503` with `BEHIND_SPILL`, and one whose items `R-PRX-25` dropped all as `R-PRX-84` says; the last paragraph of `R-PRX-25` follows `R-PRX-84` as restated here.
- **R-PRX-82**, **R-PRX-85** (withdrawn) Replaced by the refusal of `R-PRX-164`: the controller neither parks the keys of the snapshots of a cluster behind its spill, nor drops its single-use puts, nor keeps a key file.
- **R-DLV-10**, **R-PRX-71**, **R-PRX-76**, **R-PRX-77**, **R-PRX-99** (restated) The mentions of the key file and of parked keys are removed: the queue's limit counts the batches in memory and the spill's records, the spill's key is generated at the process's first spill, the spill files are readable only by the controller's user, and batches for a cluster behind its spill join the chains as any batch.
- **R-PRX-12** (restated) The `BACKLOG_SPILLED` refusal names a target with spilled batches only, as there are no parked keys or resync of them (`R-PRX-164`).
- **R-STA-23** (restated) The status page and its JSON show per target whether it spills, its spilled batches and their bytes, and whether its cluster is behind its spill, without parked keys or a resync of them.
- **R-MET-10** (restated) The counter of received batches has the `outcome` of `accepted`, `rejected`, because the queue is full, `refused`, because its cluster is behind its spill (`R-PRX-164`), or `superseded`, for a batch whose items `R-PRX-25` dropped all (`R-PRX-84`), instead of `parked`.
- **R-MET-24** (restated) THE controller SHALL count the items of a cluster behind its spill in one counter with the tags of the source cluster, the item type and the `action` of `refused`, `forwarded` or `echoed`, without a gauge of parked keys or a counter of resyncs.
- **R-MET-25** (restated) The dashboard shows the items of a cluster behind its spill by type and action without the parked keys and the resyncs.
- **R-DOC-55** (restated) The reference lists the code `BEHIND_SPILL` and the metrics of `R-MET-24` as restated, instead of the gauge of parked keys, the counter of resyncs and the extension's endpoint for the controller's resync.
- **R-PRX-111** (restated) WHEN entering a drain from the direct route, THE controller SHALL require every node to return to the proxy route and confirm the pre-switch backlog is settled under `R-PRX-153`.
  Before acknowledging the proxy route, each node must stop new direct attempts and account for in-flight attempts, including work started during handover.
  Settle or fence them before allowing dependent proxy sends or starting the drain.
- **R-DLV-12** (restated) WHEN a pre-entry obligation reaches the destination queue during entry, THE controller SHALL include it in the existing entry delivery checks even though it was not queued at the request.
- **R-PRX-112** (restated) WHEN entering a switch, THE controller SHALL refuse the outbox blockers of `R-PRX-156` on either cluster, reporting the affected source and remedy.
- **R-PRX-44** (restated) BEFORE completing closing, THE controller SHALL also require the drained-from source check of `R-PRX-159`.
  The clause that begins the direct-route handover as the closing step ends, without a gap in delivery before answering, is withdrawn with the handover (`R-PRX-114`, `D-384`).
- **R-PRX-45** (restated) WHILE that backlog is unresolved or cannot be checked, THE controller SHALL remain in closing and report the affected source, blocker and next action.
- **R-PRX-113** (restated) IF a current capture report cannot be obtained, THEN THE controller SHALL NOT substitute a cached report to authorize a switch.

## Constitution and limitations that this changes

The [constitution amendments](../../decisions.md#constitution-amendments) cover transactional capture and receipts (`C-3`, `CA-30`), rollback on local obligation failure (`C-5`, `CA-31`), delivery recovery and bounded entry (`C-8`, `CA-32`) and persistent routing decisions (`C-12`, `CA-33` through `CA-35`).
`CA-36` scopes synchronous live dispatch to the proxy route and preserves ordering for background direct sends (`C-3`, `C-4`, `C-5`).
Review `C-6`, `C-9` and `C-14` for the mandatory authenticated epoch, source-version symmetry and the clone prerequisite.

The proposal narrows `L-4` and `L-31` for captured changes and removes `L-47` on 26.6.
`L-32` and `L-50` remain possible: a late first delivery after a forced cutover or route handover can overwrite a newer change.
Their remedies change to targeted outbox inspection, removal of obsolete work and reconciliation under `R-DOC-66` and `R-LOG-14`.
The proposal does not claim to solve `L-37` or `L-43`.
`R-PRX-164` removes `L-40`, as no single-use put is dropped, and narrows `L-41` to a delay: a change of a cluster behind its spill reaches the serving cluster once that cluster has caught up, carrying its current state.
It adds `L-54`: online sessions kept only in memory no longer replicate, since session changes are captured from their rows (`D-369`, `R-PRE-19`).

## Assumptions

- **A-98** The source databases survive process replacement and operators fence replaced instances, including the single controller.
  Verified by: still open for the restart scenarios; recovery of recording and routing must not require a surviving controller state file, queue or spill files.
- **A-99** Each supported Keycloak version can persist obligations and receipts atomically with the changes it captures and applies respectively.
  Verified by: `WriterBoundaryIT` for the source side on 26.6.4, 26.7.5 and 26.8.3 (plan, [source boundary evidence](plan.md#source-boundary-evidence-t-405)); for the target side on the same versions for the apply's own transaction, while session writes that Keycloak defers past the commit keep Keycloak's semantics ([target application evidence](plan.md#target-application-evidence-t-406)).
- **A-100** Source nodes have clocks synchronized closely enough to measure the initial dispatch grace period.
  Verified by: `R-PRE-17` checks reported clock offsets at wake and cutover, not continuously during delivery.
- **A-101** Operators upgrade Switchyard itself only while it sleeps, with no recording cycle or outstanding obligations to carry across versions.
  Verified by: operators check the sleeping state before the upgrade (`R-DOC-68`).
- **A-102** On PostgreSQL, a transaction with an uncaptured write that its node no longer waits for holds a transaction ID until its commit is visible, so a snapshot taken after the node's confirmation shows it as in progress.
  Verified by: T-407; the configured transaction timeout bounds only the start of a commit, not its end, so the timeout is not the bound.

## Ideas for the plan

Use `JpaEntityProvider` to register the bundled Liquibase changelog with Keycloak.
Keep `SWITCHYARD_STATE` separate from the cycle's outbox and receipts so their cleanup cannot erase routing history.
For destructive Switchyard upgrades, add a Liquibase precondition to refuse migration while recording only if a simple, portable check of the existing capture state suffices.
Otherwise rely on the documented upgrade procedure (`A-101`) rather than adding custom migration code.

Use a test provider inside a Keycloak container to suppress the initial dispatch or trigger a transaction rollback deterministically (`C-15`).
For example, unit-test redelivery by passing a new queue incarnation ID to the decision logic, without restarting a controller.
Prefer a controlled restart over a process kill where a real restart matters.

Identify each delivery explicitly rather than confirming through a `seqId` watermark, as unrelated keys can finish out of order.

Assess the cost of existing per-node counts and oldest-entry queries with millions of outstanding entries before adding statistics.
Use a check for the first matching blocker for cutover rather than repeatedly counting the entire backlog.
