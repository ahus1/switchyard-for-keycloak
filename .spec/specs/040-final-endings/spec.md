# 040 Final endings

Status: accepted; frozen.

## Goal

A sign-out, a deleted user or a used single-use record stays final on both clusters, and a change on the serving cluster is not overwritten by an older change from the other cluster.
The extensions of the two clusters decide this from their own outboxes, not from the order in which the controller delivers, so a controller restart, a dead letter, a spill or a drain that ended can no longer bring back a session or a user (`L-56`).
A cluster that applies a change from the other cluster settles its own changes that the applied one replaces, so it never sends the other cluster's state back to it (user input).
The controller then only stores, orders and delivers batches: it drops nothing for a logout or a delete, sends nothing back to the cluster it came from, and no longer refuses a cluster behind its spill.
Each source releases the obligations it has retired, which bounds the receipts of [031](../031-recoverable-recording-and-replication/spec.md); without that, they grow until Switchyard sleeps.
It is a Milestone 2 item of the [roadmap](../../roadmap.md), before release 1.0, and merges two roadmap items: "a sign-out that waits for a crossing update" and "logout tombstones and bounded receipts" (user decision).

Personas: the [Security reviewer](../../personas.md#security-reviewer) wants a sign-out and a deletion that no failure of the controller can undo; the [Application owner](../../personas.md#application-owner) wants a user who signed out to stay signed out after the cutover; the [On-call SRE](../../personas.md#on-call-sre) wants the extension's tables to stop growing during a long recording, and to see which changes wait and why; the [New contributor](../../personas.md#new-contributor) wants the controller free of rules about what an item means.

## Scope

In scope:

- The refusal of an incoming update that an unconfirmed end of the target covers, on both clusters, and of an incoming update that crosses an unconfirmed change of the serving cluster, on the serving cluster only.
- Settling, in the transaction of an apply, the target's own changes that the applied item replaces, and listing in the confirmation those it can no longer recall.
- Parking a refused group at its source until the change that refused it arrives, and settling or sending it again then.
- Releases of retired obligations from each source, which delete the target's receipts.
- Withdrawing the controller's logout and delete rules, its echoes and its refusal behind the spill (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-83`, `R-PRX-164`).
- Status, metrics, docs and tests for all of the above.

Out of scope:

- Expiry of sessions and single-use records, which each cluster applies on its own clock; a session that a sync brings back after it expired is removed by the next expiry run, as it is expired there too.
- Sessions kept only in memory (`L-34`).

## Terms

- **End**: a `SESSION_LOGOUT`, `USER_DELETE` or `SINGLE_USE_REMOVE`.
  Since 031 the extension records no `USER_LOGOUT` and no `GRANT_REVOKE`: a sign-out of all sessions seals a `SESSION_LOGOUT` per session, and a revoked consent is a change of its user, which follows `R-APL-41` like any other (`L-41`, user decision).
- **Update**: a `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `SESSION_SYNC` or `SINGLE_USE_PUT`, the items that can create again what an end removed.
  A `USER_SESSIONS` only removes sessions, and a `TOKEN_REVOKE` and the stored events only add, so none of them is an update or an end.
- **Entity**: a user, a session in one form, or a single-use key; an item's entity is the one it sends, so a session's item belongs to its session, not to its user.
- **Covers**: a `SESSION_LOGOUT` covers its session in its form, a `USER_DELETE` the user and all its sessions, and a `SINGLE_USE_REMOVE` its key.
- **Replaces**: an item replaces an obligation of an update when what the obligation would send is overwritten or removed by it: an upsert of a user replaces the user's obligations, a `SESSION_SYNC` the obligations of its session in its form, a `SINGLE_USE_PUT` the earlier puts of its key, and every end the obligations of the updates of what it covers.
  Nothing replaces an end.
- **Attempt**: one send of an obligation, under its own attempt ID; sending an obligation again is a new attempt, with a snapshot read again.
- **Open send**: an attempt of which a copy might still be applied: in flight, accepted into a queue of the controller in any of its incarnations, or with an unknown outcome.
- **Unknown outcome**: an attempt whose answer did not come from the target's extension with its own code: a timeout, a connection that broke after the request was sent, an error of an intermediate proxy or load balancer such as `502` or `504`, or a batch in a controller's queue that was lost, also when the controller then reports the loss (`R-DLV-29`).
  An attempt with an unknown outcome stays an open send until its apply deadline passed (`R-DLV-18`), and for a batch the old controller held when it restarted or its queue was purged, until the source saw the new incarnation and one `switchyard.delivery.request-timeout` passed, as the old process sends nothing after it stopped; a batch with only single-use keys, which no lock fences (`L-43`), stays an open send until the recording epoch ends.
- **Serving cluster**: the cluster whose stored decision routes all traffic to it, and during a switch's drain the cluster that traffic drains to; a switch's entry does not change it.
- **Settle**: retire an obligation as superseded without sending it again.
- **Park**: keep a refused group without a retry time, until a change from the other cluster settles it or makes it due again.
- **Release**: a message from a source that names obligations it has retired and of which it has no open send.

## Requirements

### [Apply and resync](../../capabilities/apply-and-resync.md)

- **R-APL-40** WHEN applying a batch with an update of an entity that an end of the target covers, while that end's obligation is in the target's outbox and not confirmed, also as a dead letter, THE target SPI SHALL refuse the whole batch with `409` and the code `CROSSING_CHANGE`, naming the refused updates and the ends that refuse them, and change nothing.
  THE SPI SHALL read the outbox under the same locks of `Guard` as the apply, so the apply waits for a local end in progress or sees it, and SHALL never refuse a batch because of its ends.
  Why: the update was read on the other cluster before it applied the end, so applying it would bring back what ended; the end reaches the other cluster unhindered and settles the update there (`R-APL-42`, `R-SPI-122`), so nothing is lost and nothing waits in a queue.
  Why a dead letter refuses: a sign-out that keeps failing stays final on the cluster where it happened, until an administrator sends it again or removes it.
  Rejected: tombstones written where an end happens and where it is applied, cleared by a watermark (earlier draft): they needed the start time of a session to tell an offline session created again under the same ID, cover times compared across the clocks of the clusters, and slots claimed in each recording transaction with a database clock that never goes back; the unconfirmed end in the outbox already is that tombstone (user decision).
  Rejected: a sign-out that waits for a crossing update, which refuses the end until the target's own update is confirmed: it holds the target's queue behind the end, and deadlocks while the target is behind its spill (user input).
  Rejected: answering the update as applied without applying it, as `R-APL-39` did: it loses a user that the other cluster created again under the same ID after it applied the deletion.
- **R-APL-41** WHILE the target is the serving cluster, WHEN applying a batch with an update of an entity for which the target's outbox holds its own obligation of that entity that is not confirmed and not a dead letter, THE target SPI SHALL refuse the batch as `R-APL-40` does.
  The cluster that is not serving never refuses because of its own updates.
  Why the drain target wins during a drain: when both clusters change the same user or session at the same moment while draining, each applied the other's state over its own, so they ended with each other's and disagreed until the next change (`L-37`); with the drain target winning, both end with its state, which it serves after the switch, and the drained cluster's change is lost, as a change of the cluster that is not serving is outside a drain (`L-41`), so one rule holds at all times (user decision).
  Rejected: neither cluster refusing during a drain (earlier draft), which keeps the silent disagreement of `L-37`.
  A switch's entry waits until each update that the cluster that is not serving committed before the entry is applied or settled, not only accepted by a queue, and a group that this refusal parked counts as neither (`R-PRX-156`), so the entry waits until the serving cluster's change reached the other cluster and settled it there, and a switch whose entry times out is refused.
  Why the refusal holds during the entry: a parked group sent again once the entry began would overwrite the serving cluster's newer change on both clusters, and the serving cluster's own update would then be refused as listed (`R-APL-43`); an update of the cluster that is not serving that a queue accepted before the entry but delivered only during the drain, when the drain target wins, would replace the newer change of the cluster that served before on both clusters, although both changes came before the drain (review).
  Rejected: carrying the generation of the decision under which an item was recorded, so the cluster that served keeps refusing crossing updates recorded before the drain, which needs another field in every item for a backlog that is small, as the cluster that is not serving has no traffic (user decision).
  Why: the other cluster read its change before it applied the serving cluster's newer one, for example while it is behind its spill, so applying it would overwrite the newer state on the serving cluster; as only one cluster refuses, its own updates always go through, so the refusals cannot deadlock, and the rule holds on both routes.
  Why a dead letter does not refuse: it holds back nothing of its entity (`R-SPI-83`).
  Rejected: the controller's refusal of a cluster behind its spill (`R-PRX-164`), which covers only the proxy route and the time behind the spill, needs its own retry rule (`R-SPI-120`), and leaves the controller a rule about what an item means; refusing on both clusters, which deadlocks when each holds an unconfirmed change that the other refuses.
- **R-APL-42** WHEN applying an item from the other cluster, THE target SPI SHALL, in the transaction of the apply and under its locks of `Guard`, settle its own obligations that the item replaces and that have no open send, and mark those that it replaces and that have an open send to be settled when their outcome arrives, unless it is a confirmation, or when it turns out unknown, instead of being sent again.
  THE SPI SHALL list in the item's confirmation the attempts with an open send of its own obligations of updates of the item's entity and of what the item covers, store the list with the item's receipt, and repeat it in every answer to a copy of the item, on both routes.
  Why: the applied item already overwrote on the target what those obligations would send, so sending them would send the other cluster's state back to it (user input); an attempt with an open send cannot be recalled, so the other cluster refuses it (`R-APL-43`); a confirmation can be lost, and the source then gets the list from the answer to the copy it sends again.
  The target's own ends are never settled by an apply, so an end wins on both clusters.
- **R-APL-43** WHEN the confirmation of an item reaches its source with a list of the target's attempts, THE source SPI SHALL store the list under the locks of `Guard` of the item's entity, in the transaction that retires the item, keep it until the other cluster releases their obligations (`R-APL-44`), and refuse every copy of a listed attempt that arrives, as `R-APL-40` does, naming the confirmed item.
  Why: a listed attempt was read before its cluster applied the item, so it carries the state that the item replaced, and once the confirmation arrived, the refusals of `R-APL-40` and `R-APL-41` no longer stop it; its cluster settles it or sends it again as a new attempt, read after the apply, which goes through (`R-SPI-122`).
  It also covers a user deleted on one cluster and created again under the same ID on the other: the other cluster's change, read after it applied the deletion, waits for the deletion's confirmation (`R-APL-40`, `R-SPI-122`), and one read before is refused, so the user created again replicates and the deleted one does not come back.
  Rejected: refusing a listed obligation once, by its ID, which lets a second copy of a stale attempt through after a fresh attempt used up the refusal; a fence on creating a user under the ID of a deleted one, which covers the realm and partial imports but not a federated user whose ID the provider builds from its external ID and that appears without a creation in Keycloak; blocking every change of a deleted user's ID while a tombstone stays, which loses a user created again under the same ID (user decision: no such limitation).
- **R-APL-44** WHEN the target receives a release from a source, THE target SPI SHALL delete the receipts of the released obligations, with the lists stored with them, and drop the attempts of these obligations from its lists of `R-APL-43`, in bounded passes, and acknowledge the release after commit.
  Why: the receipts of 031 grow with every protected item until Switchyard sleeps, about 30 million rows and 7–8 GB on PostgreSQL for a week at 50 items per second (user input).
  Rejected: a watermark per source, before which the source holds nothing unconfirmed (earlier draft): it needed a recording time in every item, slots that each recording transaction claims so a commit held in the database holds the watermark back, and a database clock that never goes back (user decision); a horizon set by the target, which refuses items older than it, as an item can wait in the controller's spill for as long as a target is unavailable; a watermark from obligation IDs, which are random and give no order.

### [Capture](../../capabilities/capture.md)

- **R-SPI-122** WHEN a batch comes back refused with `CROSSING_CHANGE`, on either route, THE SPI SHALL, under the locks of `Guard` of the batch's entities:
  - settle the batch's obligations that `R-APL-42` or `R-SPI-123` marked, whether the refusal names them or not;
  - send again, in groups of their own, the batch's obligations that the refusal does not name, its ends among them: at once the first time, and with the backoff of `R-SPI-80` after a further refusal;
  - send again, with the backoff of `R-SPI-80`, a refused update whose attempt `R-APL-42` listed without replacing it, or for which it holds the receipts of all the items that refused it, as it then reads the update after its cluster applied them;
  - and park the other refused updates.
  WHEN the SPI applies an item from the other cluster, it SHALL make its parked groups of the item's entity and of what the item covers due again, after `R-APL-42` settled what the item replaces.
  THE SPI SHALL send a parked group again at most once per capture refresh interval otherwise.
  Why this pace: the timer only covers the rare case of a waking change that never arrives, so one refused batch per parked group and interval costs little, and a minute's delay in that case is acceptable (user decision).
  Neither the wait of a parked group nor a refusal counts towards `outbox-max-retry-time` (`R-SPI-81`), and a parked group never becomes a dead letter.
  A parked group holds back no later send of its entities (`R-SPI-76`), except a later group with an item of the same single-use key (`R-SPI-121`), and does not count as outstanding when `R-SPI-74` decides whether to send a user's state with a session.
  Why: a parked group waits for a change of the other cluster that is on its way and that settles it, so sending it sooner only adds load (user input); the retry once per refresh interval covers a change that never arrives, such as one that an administrator removed from the dead letters, and a receipt that its release deleted before the refusal came back; the ends go at once, so an end never waits for an update; a parked user group that made `R-SPI-74` attach the user's state to each resend of a session would have the serving cluster refuse each attached copy, park another obligation and send the session again at once, round after round, until the serving cluster's change arrived, which can take hours behind a spill; the backoff after the first resend bounds any other such loop.
  Rejected: retrying a refused batch in the controller's lane (`R-DLV-5`), which deadlocks when both clusters delete a user while each holds an earlier unconfirmed update of it: each refuses the other's update, and each deletion waits in the lane behind its own refused update; refusing only the crossing updates and applying the rest of the batch, which gives up applying a transaction's batch as a whole; waking parked groups when the other cluster's confirmation arrives, which the source does not see.
- **R-SPI-123** WHEN a transaction records an end or a `SINGLE_USE_PUT`, THE SPI SHALL settle, in that transaction, its own obligations that the item replaces and that have no open send, and mark those that it replaces and that have an open send to be settled when their outcome arrives, unless it is a confirmation, or when it turns out unknown, instead of being sent again.
  Why: the end removes what they would send, and a later put overwrites an earlier one; two clusters that each hold a single-use put parked ahead of their own removal of the same key (`R-SPI-121`) would otherwise wait for each other; an earlier put that comes back refused would otherwise be sent again after a later put of the same key that went on in the lane (`R-DLV-34`).
- **R-SPI-124** WHILE an end's obligation is not confirmed, also as a dead letter, THE SPI SHALL not send a later obligation of an update of what the end covers.
  Why: a user or session created again under the ID of one that ended reaches the other cluster only after the end, which there removes the ended user's sessions too; a sign-out or deletion that became a dead letter holds that user or session on both clusters (`R-APL-40`) until an administrator sends it again or removes it.
  Keycloak creates an offline session under the ID of the online session it comes from, and creates it again under the same ID when a later request of that online session asks for offline access after the offline session ended (`PersistentUserSessionProvider.createOfflineUserSession`, `UserSessionManager`, verified on Keycloak's main branch at `46fcf1233b8`).
  Rejected: settling a stored end whose user or session exists again (earlier draft), which leaves the deleted user's sessions on the other cluster, attached to the user created again.
- **R-SPI-125** WHEN the SPI has retired an obligation, sent or not, by a confirmation, settling or an administrator's removal, and has no open send of it, and the other cluster released every item whose stored list of `R-APL-42` names one of its attempts, THE SPI SHALL release it to the other cluster, in batches, by the route its batches take, authenticated with the shared secret, and send the release again until the other cluster acknowledges it.
  A dead letter is not retired, and the other cluster acknowledges a release of an obligation it holds no receipt of.
  WHEN the SPI cannot tell whether a copy can still be applied, such as an attempt with an unknown outcome or one in the queue or spill of a controller that stays unreachable, THE SPI SHALL count it as an open send and keep the release back until it can, or until the recording epoch ends.
  Why: keeping the receipts and lists of such edge cases is safe and rare, as long as releases remove most of them (user decision).
  Why: the target deletes a receipt only when no copy of its obligation can still be applied (`A-103`), and only the source knows that; an unsent obligation may have a receipt on a clone (`R-SPI-105`); a release that overtook the confirmation listing its attempt would leave the list's entry at the other cluster until Switchyard sleeps, and the other cluster releases its item only after that confirmation arrived (`R-APL-43`).
- **R-SPI-126** WHILE the route is direct, THE SPI SHALL send a batch or a release to the other cluster, live after a commit or by the relay, only while its last check of the other cluster succeeded and found it eligible (`R-SPI-92`, `R-CAP-27`); WHEN a send gets no answer from the other cluster's extension, THE SPI SHALL count the other cluster as not ready and check it again with the backoff of `R-SPI-80`, sending again only after a check succeeds.
  Why: a send into an outage ends as a timeout or an intermediate proxy's error, whose unknown outcome keeps its attempt open, with its receipts and lists, until the recording epoch ends (`A-103`), so a check that sends nothing to apply keeps them few (user input); `R-SPI-80` already sends nothing while the destination is not ready, but on the direct route the code uses the check only for the retry time (`Dispatcher.readySince`), which the plan fixes.

### [Ingestion and nodes](../../capabilities/ingestion-and-nodes.md)

- **R-PRX-165** WHEN the controller receives a release from a cluster on the proxy route, THE controller SHALL pass it to the other cluster's extension, authenticated with the shared secret, without storing it, and answer the source only after the other cluster acknowledged it.
  Why: the source keeps a release until it is acknowledged (`R-SPI-125`), so the controller needs no state for it.

### [Queue and delivery](../../capabilities/queue-and-delivery.md)

- **R-DLV-34** WHEN the target refuses a delivered batch with `CROSSING_CHANGE`, THE controller SHALL remove the batch from its queue without retrying it, report the outcome `returned` with what the refusal names to the source as `R-DLV-32` reports a negative outcome, and continue with the next batch of the lane.
  Why: a refused batch that waited in the lane would hold back the end that settles it (`R-SPI-122`).

### [Wire format](../../capabilities/wire-format.md)

- **R-WIRE-19** THE SYSTEM SHALL carry an attempt ID with every send; carry the refused updates and the items that refuse them, which a `CROSSING_CHANGE` names, in the answer of the direct route and in the outcome `returned`; carry the list of `R-APL-42` in the confirmation and in the answer to a copy, on both routes; carry the obligation IDs, source, realm and epoch in a release; and raise the `schemaVersion`.

### [State and status](../../capabilities/state-and-status.md)

- **R-STA-49** THE status and its page SHALL show per cluster the number of parked groups and the age of the oldest, and the number of receipts and listed attempts that its extension holds, and SHALL no longer show `echoedLogouts`.
  Why: while the other cluster is unavailable, parked groups wait and receipts grow, and an operator needs to see why.

### [Observability](../../capabilities/observability.md)

- **R-MET-36** THE extension SHALL report gauges of its parked groups, its receipts and its listed attempts, and counters of the batches it refused by reason (`end`, `serving`, `listed`) and item type, of the obligations it settled by cause (`apply`, `local`), and of the obligations it released.

### [Docs](../../capabilities/docs.md)

- **R-DOC-69** THE operations guide SHALL say that a sign-out, a deleted user and a used single-use record stay final on both clusters, also when the controller restarts; that a change of the serving cluster, and during a drain of the cluster that traffic drains to, wins over a crossing change of the other cluster, which is lost; that a change waits, parked, until the change that crossed it arrives; that a sign-out or deletion that became a dead letter holds the changes of that session or user on both clusters until an administrator sends it again or removes it; that a user deleted and created again under the same ID replicates on both clusters; and how receipts shrink by releases and grow while the other cluster is unavailable.
  THE architecture guide SHALL describe the refusals, settling, the lists of attempts and the releases.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- **R-TST-50** THE end-to-end tests SHALL show on both routes that a sign-out on one cluster crossing a refresh of the same session on the other stays final on both clusters, also when the controller restarts between them; that a deleted user crossing an update of the user stays deleted; that a user deleted and created again under the same ID on either cluster, also as a federated user without import, replicates, also after the deletion was a dead letter that an administrator sent again; that both clusters deleting the same user, each with an earlier unconfirmed update of it, finish, also behind the spill; and that a single-use record removed on one cluster while the other puts it stays removed on both.
- **R-TST-51** THE tests SHALL show that a sign-out of all of a user's sessions crossing a new login on the other cluster leaves both clusters with the same sessions; that a refused batch with an end and an update applies the end at once; that a change of the cluster that is not serving crossing a change of the same user on the serving cluster, also behind its spill, ends with the serving cluster's state on both; that a cluster sends nothing back for a change it applied; that a stale attempt is refused after the confirmation that listed it was lost; that a parked group is sent again at most once per capture refresh interval while the change it waits for does not arrive; and that a switch's entry waits for an update of the cluster that is not serving that a queue accepted but did not deliver, so a crossing change of the serving cluster wins on both clusters across the drain; and that a change of the drained cluster crossing a change of the same user on the drain target during the drain ends with the drain target's state on both.
- **R-TST-52** THE tests SHALL show that a sign-out that became a dead letter holds the changes of the session on both clusters until an administrator sends it again or removes it, and that the target deletes receipts once their source released them; and that on the direct route a node sends nothing to the other cluster while its check of it fails, and sends again once a check succeeds (`R-SPI-126`).

## Restated and withdrawn from earlier specs

- **R-APL-39** (withdrawn) `R-APL-40` refuses the update instead of answering it as applied, for every end and not only a session's sign-out, as long as the end is not confirmed, so the sync still queued when the confirmation arrived is settled by the end's apply (`R-APL-42`) or returned (`R-APL-43`).
- **R-PRX-24** (withdrawn) The controller drops no item for a logout or a delete; the target's refusal makes a stale update harmless wherever it comes from, also from the spill, which the rule never reached.
- **R-PRX-25** (withdrawn) As `R-PRX-24`.
- **R-PRX-27** (withdrawn) The controller echoes no end; the cluster where the end happened refuses the crossing update (`R-APL-40`).
- **R-PRX-83** (withdrawn) As `R-PRX-27`, for a cluster behind its spill.
- **R-PRX-164** (withdrawn) The serving cluster refuses a crossing update itself, on both routes (`R-APL-41`).
- **R-SPI-120** (withdrawn) No controller answers `BEHIND_SPILL`; a refused group parks (`R-SPI-122`).
- **R-MET-24** (withdrawn) The extension counts the refused batches (`R-MET-36`).
- **R-MET-26** (restated) THE rules file of `R-MET-22` SHALL page on a spill that cannot be read, warn on batches that the serving cluster refuses, which point to a workflow or a client calling the other cluster directly, and warn when the maximum write time shows a disk that stalls; the alert on a queue near its limit already covers a target that cannot spill, as its limit in force is `switchyard.queue.memory-size` (`R-MET-10`).
  (The 031 text warned on the items of a cluster behind its spill and a forwarded `USER_DELETE` among them.)
- **R-DLV-5** (restated) IF the delivery fails in any way other than those of `R-DLV-4` and `R-DLV-34`, THEN THE proxy SHALL retry it as in 031.
- **R-DLV-26** (restated) WHEN recovering or retrying work, THE SYSTEM SHALL preserve the existing per-key ordering, user-before-session dependencies and apply deadlines without relying on a surviving controller `seqId` or in-memory hold.
  (The 031 text also preserved the logout and deletion suppression and echoes.)
- **R-SPI-85** (restated) WHILE the capture state is `SLEEPING`, THE extension SHALL send nothing to the other cluster; WHEN a recording epoch is known to have ended, THE SPI SHALL automatically remove its obligations, parked groups, dead letters, receipts, lists of `R-APL-43` and releases, including rows committed after the initial cleanup, without removing the persisted routing decision or requiring another wake.
  (The 031 text had no parked groups, lists and releases.)
- **R-DOC-53** (restated) THE operations guide SHALL say what happens to the writes of the cluster that is not serving: its ends reach the serving cluster at once, and a change of a user, session or single-use record that the serving cluster changed too waits until the serving cluster's change reached it and then gives way to it (`R-APL-41`); and that operators pause Keycloak's workflows on that cluster during the window, as before.
  (The 031 text described the refusal with `BEHIND_SPILL` and the sign-outs and deletes sent back to the cluster behind its spill.)
- **R-DOC-55** (restated) as in 031, without the code `BEHIND_SPILL` and the counter of `R-MET-24`.
- **R-TST-32** (restated) as in 031, with the refusals of 040 instead of the refusal behind a spill, the echo and the suppression.
- **R-SPI-76** (restated) as in 031, with a parked group not in flight (`R-SPI-122`), and with an unconfirmed end holding back later sends of what it covers, as its key may be reused (`R-SPI-124`).
- **R-PRX-156** (restated, [Routing and cutover](../../capabilities/routing-and-cutover.md)) as in 031, except that an update obligation of the cluster that is not serving counts only when applied or deliberately superseded, not when accepted by the current target queue, and a parked group counts as neither (`R-APL-41`).
- **R-SPI-83** (restated) as in 031, except that a dead letter of an end holds back later sends of what it covers (`R-SPI-124`), and a dead letter of an update is settled when an apply or a later transaction replaces it (`R-APL-42`, `R-SPI-123`).
- **R-SPI-103** (restated) as in 031, except that settling retires an obligation, as the change that replaced it carries its state.
- **R-APL-38** (restated) as in 031, except that the receipt also stores the list of `R-APL-42`, which names only attempt IDs, and is deleted on release (`R-APL-44`), not kept until the epoch ends.
- Closed `L-56`: the unconfirmed end in the outbox of the cluster where it happened refuses the crossing update.
- Restated `L-41`: the serving cluster's change wins on both routes and at any time, not only behind the spill; the ends of the cluster that is not serving still win.
- A logout stays final by its unconfirmed obligation in the outbox of its cluster, not by its place in the controller's queue, which revises `D-37`.
- An end may have its key reused, which revises `D-366`, and holds back later sends of what it covers (`R-SPI-124`).
- `D-55`, `D-381` and the echo of `D-46` and `D-221` superseded.

## Assumptions

- **A-103** An apply deadline bounds when a copy can still start to apply, not when it commits, and that is enough: the target checks the deadline after it took the locks of `Guard` of the batch's users and sessions and before its first write, the receipt (`R-DLV-18`, `ReceiptGate`), so after the deadline a copy is either refused, or holds those locks until it commits or rolls back, and every later change of those users and sessions, a later attempt of its obligation included, waits for it and then finds its receipt.
  A release that deletes the receipts while such a copy commits leaves at most an orphan receipt, which the end of the epoch removes, and no wrong state; a source that retires an item stores its list under the same locks, so a copy cannot pass the check of `R-APL-40` or `R-APL-41` and commit after the list that would refuse it.
  Why not keep every unknown outcome open until the epoch ends (earlier revision): each restart of the controller or purge of its queue would then keep the receipts and lists of every batch it held, up to the whole spill, until Switchyard sleeps (user decision).
  Still open: the plan checks the clock margin of `R-DLV-18` for the deadline set by one clock and checked by another, that the direct route sends the deadline too, and that the source tells an answer of the target's extension from an intermediate proxy's.
- **A-104** Both clusters consider themselves the serving cluster only while a decision is copied after its commit, and a refusal in that time resolves when the parked groups are sent again after the decision reached both clusters (`R-SPI-122`).
  Still open: the plan maps every kind of stored decision, and the start and end of a switch's drain, to serving or not.

## Ideas for the plan

- The refusals of `R-APL-40` and `R-APL-41` and the settling of `R-APL-42` find the target's obligations by owner key through `SWITCHYARD_OWNER`, with the lock and the join of `R-APL-39`.
- A table for the lists of `R-APL-43`, keyed by source, epoch and obligation ID, and a parked state in `DispatchStore`'s groups; in the extension's changelog, with no `oid` columns.
- Settling some obligations of a parked group leaves its other obligations due again; a group split by `R-SPI-122` keeps the order of `R-SPI-74` within each part.
- On the proxy route, the outcome `returned` travels like the negative outcomes of `R-DLV-32`; on the direct route, the answer carries it.
- Releases can travel with the node report, or in a call per capture refresh interval.
