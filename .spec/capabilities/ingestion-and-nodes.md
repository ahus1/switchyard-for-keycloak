# Ingestion and nodes

Status: living; moved from the specs 001, 002, 003, 006, 008 and 018 (`D-278`), with the controller of [027](../specs/027-proxy-high-availability/spec.md), the recoverable recording of [031](../specs/031-recoverable-recording-and-replication/spec.md) and the final endings of [040](../specs/040-final-endings/spec.md) folded in.

This is the current contract of how the controller takes a batch from the Switchyard extension and of how it sees the clusters: the ingestion endpoint and the `seqId`, the admission of a batch to the recording epoch and the target's queue, the pass-through of a release of retired obligations, the use of the items' clear fields only, the readiness of a cluster with the answer to a node's report, and the multi-node spike.
Since 040 the controller only stores, orders and delivers a batch: the logout and delete rules, the echoes and the refusal of a cluster behind its spill, which it applied at ingestion until then, stay below as withdrawn, as the extensions keep an end final and let the serving cluster's change win from their own outboxes ([Apply and resync](apply-and-resync.md), `R-APL-40`, `R-APL-41`).
It collects the requirements `R-ING-*` of [001](../specs/001-walking-skeleton/spec.md), `R-SPK-*` of [002](../specs/002-single-upgrade/spec.md), and the `R-PRX-*` and `R-DLV-*` of [003](../specs/003-multi-node/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md) and [018](../specs/018-queue-spill/spec.md) that rule at ingestion or about a cluster's readiness, the extension's send to the controller of [027](../specs/027-proxy-high-availability/spec.md), the admission and node report answers of [031](../specs/031-recoverable-recording-and-replication/spec.md), and the pass-through of releases of [040](../specs/040-final-endings/spec.md), as they hold now.
Where an older requirement below says the proxy, the controller role now does it (`R-PRX-115` in [Routing and cutover](routing-and-cutover.md#the-proxy-and-the-controller)).
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-ING-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.ingestion`: `Ingestion`, which takes a validated batch and answers it, `InMemorySequencer`, which hands out the `seqId`s, `EpochGate` and `AdmissionFence`, which admit a batch only for the established recording epoch and the target queue's incarnation, `NodeReports` and `NodeReplies`, which answer a node's report, `ReleaseRelay` in `….proxy.queue`, which passes a release to the other cluster, and `CaptureMonitor`, which reads the capture report that makes a cluster ready, tells the state store when the first round of reports is done, and is shared with the [capture](capture.md) capability; the interface `Sequencer` and `ReadinessMonitor`, which keeps a ready flag per cluster, sit in `….proxy.common`, and `ManagementRoutes`, which hosts the endpoints of the batches and the releases on the controller's regular port, in the root package ([code map](../../docs/development/code-map.md)).
The admission runs inside `InMemoryEventStore`, under its lock, in the same step that stores the batch; the store's queue, its indexes, its spill and its delivery are the [queue and delivery](queue-and-delivery.md) capability, so the two files meet in that class.

## Goal

Every batch that an extension sends reaches the queue of the other cluster with a `seqId` that orders it behind everything accepted before it, or the extension learns at once that it did not, and keeps the change in its outbox to send it again, so a refused batch loses no change (`C-4`, `C-5`).
The controller only stores, orders and delivers: it decides nothing from what an item means, drops no item and sends nothing back to the cluster it came from, so no restart of the controller, lost queue or spill can undo a sign-out or a deletion; the extensions keep a sign-out, a deleted user or a used single-use record final, and let the serving cluster's change win, from their own outboxes (`C-3`, `R-APL-40`, `R-APL-41`).
It passes a cluster's release of retired obligations to the other cluster without storing it, and never needs to read an item's body.

Personas: the [on-call SRE](../personas.md#on-call-sre), who reads the answers and counters of ingestion, the [administrator](../personas.md#administrator-new-to-switchyard), who keeps workflows and clients off the cluster being built, and the [security reviewer](../personas.md#security-reviewer), who checks that the controller holds no rule whose loss could undo a sign-out and sees no item's body.

## Scope

In scope: the extension's send of a batch to the controller; the ingestion endpoint `POST /q/switchyard/events`, its answers and the `seqId`; the admission of a batch to the recording epoch and the target's queue, with its deadline; the pass-through of a release, `POST /q/switchyard/releases`; the answer to a node's report; the proxy's use of clear fields only; the readiness of a cluster as the proxy observes it; and the multi-node spike of 002.
The logout and delete rules, the echoes and the refusal of a cluster behind its spill, which 040 withdrew, stay below with their notes.

Out of scope:

- The envelope, the item types and their clear fields as they travel (the [wire format](wire-format.md), `R-WIRE-*`).
- The queue that stores an ingested batch, its order and limits, its incarnation, its spill, the delivery with its answer timing, the batches a target returns, and the outcomes to the source (the [queue and delivery](queue-and-delivery.md) capability: `R-DLV-*`, `R-PRX-86`).
- The refusals of a batch from an extension of another Switchyard version (`R-STA-10`) and the status (the [state and status](state-and-status.md) capability).
- The source's outbox, which keeps a refused batch and sends it again, parks a returned one and sends the releases (the [capture](capture.md) capability, `R-SPI-104`, `R-SPI-109`, `R-SPI-122`, `R-SPI-125`).
- The refusals of a crossing update, the settling of what an applied item replaces and the receipts a release deletes (the [apply and resync](apply-and-resync.md) capability, `R-APL-40` … `R-APL-44`).
- The capture state and the per-node reports that the same request to a cluster reads (the [capture](capture.md) capability, `R-CAP-*`).
- The metrics of ingestion (the [observability](observability.md) capability, `R-MET-10`).
- The race guard, which the spike led to (the [capture](capture.md) capability, `R-SPI-28`).

## Requirements

### The ingestion endpoint

- **R-SPI-96** (027) WHEN a Keycloak node sends a batch to Switchyard, THE extension SHALL send it to the controller using `controller-url` instead of `proxy-url`.
  The option is `R-CFG-3`, and the removed `proxy-url` `R-SPI-97`, in [Configuration](configuration.md#extension-options).
- **R-ING-1** (restated, 027, 031, 040) WHEN the controller receives `POST /q/switchyard/events` on its regular interface with a valid secret and a well-formed envelope, THE controller SHALL assign the next `seqId`, store the batch for the peer of `sourceCluster`, and respond `202` with the assigned `seqId` and the delivery outcome (`applied`, `queued` or `failed`) known at that time.
  A batch delivered before the answer that the target returns (`R-DLV-34`), or whose answer lists attempts (`R-APL-42`), is answered `queued`, as its outcome reaches the source by the callback of `R-DLV-32`.
  (040 removed the answer `503` with the code `BEHIND_SPILL` of `R-PRX-164` and the answer `applied` with no `seqId` of `R-PRX-84`, as the controller refuses no cluster behind its spill and drops no item.)
  When the answer comes, before or after the delivery, is the queue's rule (`R-DLV-8`); a batch that spills is answered once it is handed to the target's writer, without waiting for the write (`R-PRX-86`).
- **R-ING-2** (restated, 027, 040) THE controller SHALL assign `seqId` values that strictly increase across all accepted batches, in the order it accepts them (`C-4`).
  The store takes the next `seqId` under its lock, in the step that stores the batch, so `seqId` order equals acceptance order (`A-8`); a batch that is refused takes none.
  (040 removed the echoes of `R-PRX-27` and `R-PRX-83`, which took a `seqId` of their own, and the batch whose items were all dropped, `R-PRX-84`.)
  The `seqId`s start at 1 in each controller process, as it keeps no queue across a restart (`L-4`).
- **R-ING-3** IF the request has a missing or wrong secret, THEN THE PROXY SHALL respond `401` and store nothing.
- **R-ING-4** IF the envelope is malformed or names an unknown source cluster, THEN THE PROXY SHALL respond `400` and store nothing.
  Malformed includes JSON that does not parse, a `schemaVersion` other than the proxy's, a missing `batchId`, `sourceCluster`, `sourceVersion`, `keyId` or `realm`, a `null` in `userIds`, `sessionIds` or `singleUseKeys`, and missing items or an item without a type; the answer is plain text with the reason, logged at `DEBUG`.
  A body larger than 16 MiB is answered `413` before it is parsed.
- **R-ING-5** (restated, 040) THE PROXY SHALL accept batches from both clusters in every cutover mode.
  The refusals that remain are not by mode: a full queue (`503`, `R-DLV-10`), an extension of another Switchyard version (`409`, `R-STA-10`), and a batch of another recording epoch, queue incarnation or past its admission deadline (`R-ING-7`, `R-ING-9`, `R-ING-10`); a resync batch is refused no more, as no batch carries the `resync` flag since 031 (`R-RSY-3`), and a batch of snapshots from a cluster behind its spill no more since 040 (`R-PRX-164`).

### Admission to the recording epoch and the queue

- **R-ING-7** (031) IF the controller has not yet established its active recording epoch or the batch epoch is absent or differs from it, THEN THE controller SHALL reject the batch before sequencing, queueing or changing other queued work.
  While the controller recovers, the source retains the rejected obligation and retries it under its original epoch (`R-SPI-104`, `R-SPI-109`).
- **R-ING-10** (031) IF an authenticated dispatch lacks the expected target queue incarnation ID or it differs from the current ID, THEN THE controller SHALL reject the dispatch before sequencing or modifying any queue and return the current target queue ID.
  Check the ID atomically with admission so a concurrent purge cannot admit work checked against the previous queue into its replacement.
- **R-ING-9** (031) IF `Switchyard-Accept-By` is missing, malformed or expired at admission, THEN THE controller SHALL reject the batch before sequencing it or changing any queue, even if the request arrived before the deadline.
  A batch already accepted may be delivered after that deadline under the existing apply rules.

### Releases

- **R-PRX-165** (040) WHEN the controller receives a release from a cluster on the proxy route, THE controller SHALL pass it to the other cluster's extension, authenticated with the shared secret, without storing it, and answer the source only after the other cluster acknowledged it.
  The endpoint is `POST /q/switchyard/releases` on the controller's regular interface, under the shared secret, and passes the body to `POST /realms/{realm}/switchyard/releases` of the other cluster; the controller answers `204` once that cluster answered with success, and `502` when it answered otherwise or not within `switchyard.delivery.request-timeout`, so the source sends the release again; each answer carries `Switchyard-Version`, which tells the source that the controller answered (`D-387`).
  Why: the source keeps a release until it is acknowledged (`R-SPI-125`), so the controller needs no state for it.
  Why calls of their own, by the route of the batches (`D-391`): a node's report reaches only the controller, not the other cluster on the direct route, and the controller needs no state for a release that its source repeats until acknowledged; each call carries up to 100 obligations, which keeps each of the target's transactions short.
  Rejected: releases in the node report; releases piggy-backed on batches, which stop when no traffic flows; one larger call per capture refresh interval, which falls behind at a high rate and holds long transactions on the target.

### Logouts and deletions at ingestion (withdrawn)

The controller applied these rules at ingestion until 040, which withdrew them: the cluster where an end happened refuses an update that its unconfirmed end covers (`R-APL-40`), and the serving cluster an update that crosses its own unconfirmed change (`R-APL-41`), so a stale update is harmless wherever it comes from, also from the spill, which the rules never reached.
A logout stays final by its unconfirmed obligation in the outbox of its cluster, not by its place in the controller's queue, which revises `D-37`; the echo that `D-55` widened, and that `D-56` defended, went with `R-PRX-27`.
The texts below are as they held before 040.

- **R-PRX-24** (withdrawn, 040) The controller drops no item for a logout or a delete; the target's refusal makes a stale update harmless wherever it comes from, also from the spill, which the rule never reached (`R-APL-40`, `R-APL-41`).
  The 018 text was: WHEN the proxy ingests a batch from one cluster with a `SESSION_LOGOUT`, a `USER_LOGOUT`, a `GRANT_REVOKE` or a `USER_DELETE`, THE PROXY SHALL drop from the batches of the other cluster that are queued for this cluster, and not yet in delivery, every `SESSION_SYNC` that the logout removes: the same session in the same form, the user's online sessions, or the user's offline sessions that list the client (`D-37`); for a `USER_DELETE`, also every `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_SESSIONS` and `SESSION_SYNC` of that user.
  (The 003 text had no `USER_DELETE`.)
  Why: a logout stays final through ordering, without tombstones: the race guard orders one cluster's snapshots before its logout (`A-34`, `R-SPI-28`), and across clusters the only stale snapshots are those read before the logout reached the other cluster, which the proxy sees while the logout is still queued (`D-37`).
  The rules reach only batches in memory; a spilled batch is out of their reach, which is why the controller refuses the snapshots of a cluster behind its spill (`R-PRX-164`, `D-221`).
  The queue finds the batches to compare through the chains of the user and the session, and ends a batch that lost its last item at once ([queue and delivery](queue-and-delivery.md): `R-PRX-93`, `R-PRX-94`, `R-PRX-26`).
- **R-PRX-25** (withdrawn, 040) As `R-PRX-24`; a batch is never superseded as a whole any more (`R-PRX-84`).
  The 018 text, restated in 031, was: WHEN the proxy ingests a batch from one cluster with a `SESSION_SYNC` while a batch from the other cluster with a logout of `R-PRX-24` that removes that session is queued or in delivery for this cluster, or with a `USER_DELETE`, `USER_UPSERT`, `FEDERATED_USER_UPSERT` or `USER_SESSIONS` while a batch from the other cluster with a `USER_DELETE` of that user is, THE PROXY SHALL drop that item, because it was read before the logout or the delete reached this cluster (`A-34`, `D-37`).
  (The 003 text covered only the `SESSION_SYNC`.)
  Why the delete: without it, a snapshot of the user that the other cluster read before the delete reached it lands after the echo of `R-PRX-83` and re-creates the user on the cluster that deleted it; the race guard locks the user's row from the read until the dispatch, and the delete waits for that lock, so a snapshot that arrives while the delete is pending was read before it, as for sessions (`R-SPI-28`, `A-34`).
  An ingested batch that this rule leaves without items is not queued: it takes no `seqId`, is answered `202` with the outcome `applied` as in `R-PRX-84` and is counted as `superseded` (`R-MET-10`), and its dropped items count as `droppedItems` (`R-PRX-26`); the user chose this over delivering an empty batch (023 review, user input; restated in 031).
- **R-PRX-27** (withdrawn, 040) The controller echoes no end; the cluster where the end happened refuses the crossing update (`R-APL-40`), also after a restart of the controller, a dead letter or the end of a drain, which lost the echo (`L-56`); `D-55` is superseded.
  The 003 text was: WHILE the mode is draining, WHEN the proxy ingests a batch from one cluster with a `SESSION_LOGOUT`, a `USER_LOGOUT` or a `GRANT_REVOKE`, THE PROXY SHALL also queue these items for the cluster they came from, ordered after every batch for that cluster that names the session or the user, so a `SESSION_SYNC` that this cluster applied while the logout ran cannot keep a session alive; a `SESSION_LOGOUT` removes nothing else, because Keycloak never reuses a session ID, while a `USER_LOGOUT` or `GRANT_REVOKE` also removes sessions that started on that cluster before the echo was applied (`A-34`, `D-37`, `D-55`, `L-22`).
  The echo is a new batch with a new `batchId`, the logout's realm and `sourceVersion`, the time of the echo and the other cluster as its source, holding the items left after `R-PRX-25`, with a `seqId` later than every batch queued there (`D-46`); the status counts its items as `echoedLogouts`.
  Why the echo: an apply of a concurrent `SESSION_SYNC` can bring a session back on the cluster the logout came from, which only a second apply of the logout there removes (`D-37`).
  Why also `USER_LOGOUT` and `GRANT_REVOKE`: otherwise an apply of a concurrent `SESSION_SYNC` brings a session back there after a sign-out of all of a user's sessions or a revoked grant; removing a session that the user started there after the logout, so that the user logs in again, is the safer error (`D-55`, amending `D-37`).
  Rejected: keeping the session that came back and healing it with a resync, the former `L-22`.
  Why that is not a limitation: an administrator or the user acts at the same moment as the user's login, and nobody can tell the result from a sign-out a moment later, on the other cluster (`L-5`) or, through the echo, on the same one (`L-22`) (`D-56`).

### Clear fields only

- **R-PRX-41** (restated, 040) THE PROXY SHALL store, order, hold, deliver, report and log items using only the batch's header and the items' types and clear fields, and pass each `nonce` and `body` on unchanged.
  This covers the spill, which serialises a batch again and whose second encryption wraps each item unchanged (`R-PRX-76`).
  (The 006 text also dropped items, and covered the rules of this file and the echo, which copied each item as received; 040 withdrew them.)
  Why: a type the proxy cannot read cannot leak, and the authenticated data of each item leaves out the batch ID, the source cluster, the time and the position, so a batch that the proxy serialises again carries its items intact (`D-106`, `D-107`).

### A cluster behind its spill (withdrawn)

040 withdrew the state of a cluster behind its spill with its refusal, its echoes, its counter, its alerts, its log line and its status flag (`D-394`, superseding `D-226`): no rule acts on it any more, as the serving cluster refuses a crossing update itself on both routes (`R-APL-41`), and the spilled batches already show what a switch waits for.
The texts below are as they held before 040; until then a cluster was behind its spill from its first spilled batch until it had taken the last one, or while its spill had a fault (`R-PRX-80`), until the controller restarted, and the rules applied while the spill was on, the mode was `BLUE` or `GREEN`, and the batch came from the unserved cluster that was behind its spill.

- **R-PRX-164** (withdrawn, 040) The serving cluster refuses a crossing update itself, on both routes and at any time (`R-APL-41`), and the source parks the refused group until the serving cluster's change arrives (`R-SPI-122`); the controller refuses no batch for the spill, and knows no kind of item.
  The 031 text was: WHILE a cluster is behind its spill and the controller routes no traffic to it, WHEN the controller ingests from that cluster a batch that holds a state snapshot (`USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_SESSIONS`, `SESSION_SYNC`), a `SINGLE_USE_PUT` or an item type that it does not know, THE controller SHALL refuse the whole batch with `503` and the code `BEHIND_SPILL` before it changes anything, and SHALL queue the cluster's other batches, of terminal and append-only items only, as any batch, with the echo of `R-PRX-83`.
  Why: that cluster's state is as old as its spill, up to hours, so a snapshot read there now would bring back what the spill ends, or overwrite newer state on the cluster that serves; the source's outbox keeps the refused batch and sends it again once the cluster has caught up (`R-SPI-120`), when its send reads the current state, which then holds both clusters' changes (`R-SPI-76`); a single-use put waits too, as a replace can change a record's notes, such as the approval of a device code, and the extension keeps it ahead of its removal (`R-SPI-121`); an unknown type counts as a snapshot, as a new type of a later version could grant access when forwarded late (user decision).
  Terminal items go on at once, so a sign-out, a revoke or a deletion on that cluster still reaches the serving cluster without waiting for the catch-up.
  Rejected: parking the keys of the snapshots in a key file and asking the cluster to resync them after the catch-up, and dropping single-use puts (`R-PRX-82`, `R-PRX-85`, `R-RSY-7` of 018), which were needed while the controller's queue held the only copy of a change, and which lost the single-use puts (`L-40`); refusing every batch of that cluster, which would hold back its sign-outs and leave without their echo the sessions that the spill brings back.
- **R-PRX-82** (withdrawn, 031) Replaced by the refusal of `R-PRX-164`: the controller neither parks the keys of the snapshots of a cluster behind its spill, nor drops its single-use puts, nor keeps a key file; its rule that an unknown type counts as a snapshot (`D-229`) lived on in `R-PRX-164` until 040 withdrew that too.
- **R-PRX-83** (withdrawn, 040) As `R-PRX-27`, for a cluster behind its spill: the cluster an end came from refuses a stale update of what it ended, also one the spill delivers (`R-APL-40`).
  The 018 text was: WHILE a cluster is behind its spill and the proxy routes no traffic to it, WHEN the proxy ingests from that cluster a `SESSION_LOGOUT`, `USER_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_REMOVE` or `USER_DELETE`, THE proxy SHALL also queue these items for the cluster they came from, after every batch already queued for it, in memory or spilled, as the echo of `R-PRX-27` does while draining.
  Why: the spill may hold a snapshot from the other cluster of the session, grant, record or user that the item ended, which `R-PRX-24` cannot drop from the disk and which would bring it back on the cluster the item came from once delivered; a `TOKEN_REVOKE` is not echoed, as nothing undoes it.
  An echoed `USER_LOGOUT` or `GRANT_REVOKE` also removes on that cluster the sessions and grants that the spill brings ahead of it, which the other cluster removes as well when it applies the item, so both agree (`L-22`).
  The echo takes a hand-off to that cluster's writer when it spills; when the writer is behind (`R-PRX-86`), the proxy refuses the whole batch with `503` before it changes anything.
- **R-PRX-84** (withdrawn, 040) The controller drops no item, so a batch is never superseded as a whole, and the ingest answers a stored batch only `202` with its `seqId` (`R-ING-1`); the answer `applied` with `seqId` 0 goes.
  The 031 text was: WHEN the rules of `R-PRX-25` drop every item of a batch, THE controller SHALL queue nothing, take no `seqId`, answer `202` with the outcome `applied`, so the source retires the batch's superseded obligations, and count the batch as `superseded` (`R-MET-10`).
  A batch with items left is queued and answered as any batch (`R-ING-1`); `R-PRX-26` stays for the drops of `R-PRX-24`.
  Why: the controller no longer parks items (`R-PRX-164`), so the only batch left without items is one whose items a logout or a delete superseded; the `204` answer without an outcome served a batch without obligations, which every recorded change now has.

### Readiness of a cluster and the answer to a node's report

- **R-DLV-11** THE proxy SHALL consider a cluster ready while the last authenticated request to the extension's capture report on the cluster's URL answered `200` with a report that names a capture state, within the readiness timeout, and SHALL need no management URL of the cluster; the capture report keeps answering from memory (`D-78`).
  The request is the one the proxy already sends on each readiness tick (`R-CAP-9`): a `GET`, or the `POST` that pushes the desired capture state (`R-CAP-7`, `R-CAP-8`); its interval and timeout are `switchyard.readiness.interval`, `1s`, and `switchyard.readiness.timeout`, `2s`.
  A cluster counts as not ready until its first such answer; the proxy logs one `INFO` line when a cluster turns ready or not ready, and delivers its queue again when it turns ready (`R-DLV-1`).
  Why: a deployment may keep Keycloak's management port to a management network or inside its Kubernetes cluster, where the proxy cannot reach `/health/ready`, while the proxy has to reach the cluster's URL anyway; each port fewer is one URL fewer to configure, one network path fewer to open, above all on Kubernetes, and fewer boxes on the diagrams; one request then answers both questions (`D-158`, `CA-21`).
  The checks of `/health/ready`, such as the database connection, already belong to the load balancer in front of each cluster's nodes (`R-DOC-20`), which sends no traffic to a node that is not ready, so the proxy's request reaches only ready nodes; a batch that a node cannot apply fails, and the proxy delivers it again.
  Keycloak answers on a realm endpoint only after its startup and database migration (`A-60`).
  It replaced `/health/ready` in `R-DLV-1` and `R-PRX-38`; the option `management-url` is gone, and the proxy refuses to start with it (`R-CFG-1`, `R-CFG-9`).
  Rejected: `/health/ready` unless no management URL is set, which gives two ways to check, to document and to test; a separate readiness endpoint in the extension, a second request per tick for the same answer; a database read for each capture report, a read per tick and cluster for what the load balancer already checks.
  Revisit: if a load balancer in front of a cluster cannot exclude unready nodes.
- **R-ING-6** (031) WHEN the controller accepts work for a standby that has not joined the current epoch, THE controller SHALL buffer it under the existing queue bounds and withhold delivery until the standby proves it belongs to that epoch.
- **R-ING-8** (031) WHEN answering a node report, THE controller SHALL return the current incarnation ID of the reporting source's target queue; WHEN acknowledging a queued batch, it SHALL return the ID under which that batch was accepted.
- **R-ING-11** (031) WHEN answering a node report, THE controller SHALL indicate whether the target is ready for the same active, clone-ready epoch and the corresponding queue incarnation has no unresolved work for that direction.
  The queue must be healthy and have no accepted work in memory, in transit to disk, on disk, in delivery or waiting for retry.
  No positive or negative callbacks for that direction may be pending or in flight.
  Assess these conditions together without a gap between delivery and callback tracking.
  Unknown state or a spill fault must not signal idle; work in the opposite direction alone must not suppress the signal.

### The multi-node spike

The spike measured how often the multi-node race, the last rule of `C-3`, changed the target's state, so Milestone 2b could be sized.
It was a measurement, not a feature, and ran outside the regular build; it is done, its code was removed in 003's T-46, and its conclusion is the race guard (`D-29`, `D-31`, `R-SPI-28`).
These requirements stay as the record of what it measured.

- **R-SPK-1** THE SYSTEM SHALL provide an opt-in test setup with two `BLUE` nodes that share one database and form one Keycloak cluster, the proxy, and `GREEN` on a clone.
  The setup lives on as `MultiNodeIT` in the Maven profile `extended` (`R-E2E-5`, `D-50`).
- **R-SPK-2** WHEN the spike runs, THE SYSTEM SHALL drive concurrent changes to the same user and session on both `BLUE` nodes, at least: profile updates on both nodes, a password change on one node with a profile update on the other, refreshes of one session on both nodes, and a logout on one node with a refresh on the other.
- **R-SPK-3** WHEN the queue has drained after a run, THE SYSTEM SHALL compare each touched user and session on `BLUE` and `GREEN`, and report per scenario the number of runs, the number of differences, and their kinds.
- **R-SPK-4** THE SYSTEM SHALL record the results, the setup and the conclusion for Milestone 2b in a report under `docs/`, and, after the user's review, the conclusion as a decision in `.spec/decisions.md`.
  The report is [`docs/spike-multi-node-race.md`](../../docs/spike-multi-node-race.md), and the decision `D-29`.
- **R-SPK-5** THE SYSTEM SHALL evaluate in the report whether the candidate guard removes the measured differences, by running the scenarios of `R-SPK-2` with a prototype of it.
  The candidate was a best-effort lock on the user's row, or on its session rows for a user without a local copy, taken after the commit in a transaction that writes nothing, with `NOWAIT` and retries within the dispatch timeout, held while the batch is sent, and an `updateOnly` flag on items sent without it ([002](../specs/002-single-upgrade/spec.md#spike-multi-node-race)).
  The prototype, behind the system property `switchyard.spike.guard`, removed every difference and was replaced by the race guard (`R-SPI-28`).

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-46` (superseded by 040, `R-APL-40`, `R-APL-41`) The proxy's event store applied the logout and delete rules and the echo under its lock when it stores a batch (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-83`): it replaces stored batches with copies without the dropped items, keeping their ordering keys and size, which only orders more conservatively, and queues the echo as a new batch with a new `seqId`.
  `R-PRX-25` checks the open entries of the other queue, claimed ones included; `Ingestion` passes the draining flag from the mode.
  Why: superseding and queuing in one step leaves no window.
  Superseded by 040: the store drops nothing and queues no echo, as the withdrawn rules and echoes are gone.
- `D-221` (superseded by 040, `D-394`) While a cluster is behind its spill and the proxy routes no traffic to it, the proxy treats its items by kind (architecture guide, kinds of items): it forwards terminal items (`SESSION_LOGOUT`, `USER_LOGOUT`, `GRANT_REVOKE`, `TOKEN_REVOKE`, `SINGLE_USE_REMOVE`, `USER_DELETE`) and append-only items (the stored events) to the other cluster, and echoes the terminal ones but `TOKEN_REVOKE` to the tail of the cluster's own queue, spilled or not; it parks the keys of its state snapshots (`USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_SESSIONS`, `SESSION_SYNC`) and, once the cluster has acknowledged every spilled batch, asks its extension to resync them, with the administrator's resync exposed on the extension's realm resource under the shared secret, as Keycloak's admin API admits only a user's token, so the current state reaches the other cluster as ordinary batches under the ordering keys and holds; it drops `SINGLE_USE_PUT` only because it cannot be resynced today (`D-179`); once it can, it is parked like the others.
  The parked keys go to an encrypted key file in the spill directory, bounded with the spill.
  `R-PRX-24` and `R-PRX-25` treat a `USER_DELETE` as an end of the user and the user's sessions.
  The proxy counts the items by type and action, logs only what is lost or cannot be undone, each forwarded `USER_DELETE` always and each dropped `SINGLE_USE_PUT` rate-limited (`R-LOG-9`), and refuses draining while keys are parked (`R-PRX-12`).
  Why: that cluster's state is as old as its spill, up to hours, and its queue holds the other cluster's changes in the spill, where `R-PRX-24` and `R-PRX-25` cannot see them; a stale snapshot would bring back a logged-out session or overwrite a user on the serving cluster, while a terminal item never grants access and an append-only item overwrites nothing; the echo applies the end after every stale snapshot in the spill; once caught up, the cluster's state holds both clusters' changes, so the resync converges both and keeps the cluster's own changes where the spill carried no later one, and a resync of an ended object sends its end (`R-RSY-1`); without traffic through the proxy, only Keycloak's workflows (`L-28`) and direct access past the proxy write there, so the log names the cause (`A-76`).
  Rejected: dropping the snapshots, which loses the cluster's own changes; parking the stale snapshots themselves; parking a `USER_DELETE` for the resync, which undoes the delete whenever the spill carried a change of the user; a lane in memory for logouts, delivered after the spill; a Bloom filter of the spilled logouts' keys per segment; an index of spilled keys in memory or on disk; a high-water mark per user; tombstones in Keycloak (`D-37`); a flag for inserts so a target skips an update of a missing session, which loses healing.
  Revisit: with canary routing ([012](../specs/012-canary/spec.md)), which must refuse or pause a canary on a cluster that spills, or if Keycloak writes sessions or users on a cluster without traffic.
  Amends `D-131`, which assumed that the cluster with a spill sends no session updates, and `R-RSY-3`, which accepted a resync only from the cluster the mode names.
  Amended by 031: the controller refuses a batch with a snapshot, a single-use put or an unknown type instead of parking its keys, dropping its puts and resyncing, as the source's outbox keeps the batch (`R-PRX-164`); the split by kind, the forwarding of terminal and append-only items and the echo stay.
  Superseded by 040: the controller treats no item by its kind, refuses nothing and echoes nothing for a cluster behind its spill (`R-PRX-164`, `R-PRX-83` withdrawn), as the serving cluster refuses a crossing update itself (`R-APL-41`); the state of behind its spill went too (`D-394`).
- `D-223` (revised by 040) `Ingestion` decides per batch whether its target may spill, while the mode is `BLUE` or `GREEN`, the target is the unserved cluster and the spill is on, and passes it with the limits to the store; it answers once the store has handed the batch to the writer.
  (Until 040 it also passed whether the batch's source was that cluster, for the refusal of `R-PRX-164`.)
  Why: the mode lives in `Ingestion`, the queue's state in the store; answering at the hand-off keeps the disk out of the extension's request path (`R-PRX-86`).
  Rejected: answering once the record is written, which 018's spec rules out.
- `D-226` (superseded by `D-394` in 040) A cluster's state of behind its spill was derived from the last spilled `seqId` and the first open one, not tracked per batch: the cluster is behind its spill while its queue spills, holds spilled batches, or its first open batch in memory has a `seqId` at or below the last spilled one, and also while its spill has a fault (`R-PRX-80`) until the controller restarts (031), as the status shows in `targets.<cluster>.spill.behindSpill`.
  Why: batches are delivered in `seqId` order per key, not globally, but the first open `seqId` passing the last spilled one means every spilled batch is acknowledged or failed, which the store answers in constant time.
  Rejected: a set of the spilled batches still open.
  Superseded by `D-394`: the state went with its refusal and echoes, and the status no longer shows `behindSpill`.

## Assumptions

- **A-8** The proxy assigns and stores a batch's `seqId` before it starts synchronous delivery (`R-ING-1`, `R-DLV-8`).
- **A-60** Keycloak answers on a realm endpoint, such as the extension's capture report, only after its startup and database migration have finished, on every supported version, as `/health/ready` does; the full verify checks it, as its clusters start without a management URL.
- **A-76** (restated, 040) Without traffic through the proxy, only Keycloak's workflows (`L-28`) and direct access past the proxy (`C-14`, `D-213`) write on the unserved cluster, so its batches are few, and few of its changes give way to the serving cluster's (`L-41`).
  (The 018 text spoke of its batches while it is behind its spill, which 040 no longer treats apart.)

## Limitations

The [known limitations](../known-limitations.md) hold these in full; the operations guide states them for operators.

- `L-40` (removed by 031): no single-use put of a cluster behind its spill is dropped any more (`R-PRX-164`).
- `L-41` (restated by 040): while one cluster is not serving, its changes of users, sessions and single-use records that the serving cluster changed too, before the serving cluster's change reached it, give way to the serving cluster's change on both clusters, on both routes and at any time, not only behind the spill; its ends still win (`R-APL-41`).
- `L-56` (removed by 040): a refresh crossing a sign-out while draining no longer brings the session back when the controller loses the echo, as the controller echoes nothing and the cluster of the sign-out refuses the refresh (`R-APL-40`).
- `L-22` (removed): the echo of a sign-out of all of a user's sessions or a revoked grant that also removes a session the user started at the same moment is not a limitation (`R-PRX-27`, `D-56`).

## Verification

| Requirements | Verified by |
|---|---|
| `R-ING-1` … `R-ING-5` | `IngestionTest` (the controller's listener, the sequence and the outcomes); `RoleRoutesTest` (the secret and the listener's isolation) |
| `R-ING-6`, `R-ING-7` | `IngestionTest`, `InMemoryEventStoreTest`, `WriterBoundaryIT`, `SwitchRecoveryIT` |
| `R-ING-8`, `R-ING-10` | `IngestionTest`, `InMemoryEventStoreTest`, `PurgeTest`, `NodeRepliesTest` |
| `R-ING-9` | `IngestionTest`, `GroupDispatchTest`, `DispatcherTest` |
| `R-ING-11` | `NodeRepliesTest`, `OutcomeLedgerTest`, `SpillTest`, `GroupDispatchTest` |
| `R-SPI-96` | `SwitchyardConfigTest` (extension: the controller URL), `CaptureIT`, `ApplyIT` and `NodeDepartureIT` (batches through the controller) |
| `R-PRX-165` | `ReleaseRouteTest` (the pass-through with the secret, the answer after the acknowledgement, an error while the other cluster does not acknowledge, the refusals), `ReleaseIT` and `FinalEndingsIT` (releases end to end) |
| The withdrawn `R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-83`, `R-PRX-84`, `R-PRX-164` | `InMemoryEventStoreTest`, `IngestionTest` (no drop, no echo, no `503` for a cluster behind its spill, a batch behind a queued deletion of its user queued as any other) |
| `R-PRX-41` | `InMemoryEventStoreTest` (opaque bodies queued and delivered), `ItemCipherTest` (the sealed item's JSON), `FederatedUsersIT` step 10 (the proxy's log) |
| `R-DLV-11`, `A-60` | `ReadinessTest`, the full verify, whose clusters start without a management URL |
| `R-SPK-1` … `R-SPK-5` | The report [`docs/spike-multi-node-race.md`](../../docs/spike-multi-node-race.md); its scenarios run on in `MultiNodeIT` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the ingestion endpoint and the `seqId` (`R-ING-1` to `R-ING-5`), with `A-8`.
- [002](../specs/002-single-upgrade/spec.md) added the multi-node spike (`R-SPK-1` to `R-SPK-5`), which led to `D-29` and `D-31` in 003.
- [003](../specs/003-multi-node/spec.md) added the logout rules and the echo while draining (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`), with `D-37`, `D-46`, `D-55` and `D-56`.
- [006](../specs/006-federated-users/spec.md) added the use of clear fields only (`R-PRX-41`).
- [008](../specs/008-adoption/spec.md) added the readiness from the capture report (`R-DLV-11`), with `D-158`, `CA-21` and `A-60`.
- [018](../specs/018-queue-spill/spec.md) added the writes of a cluster behind its spill (`R-PRX-82` to `R-PRX-84`) and restated `R-PRX-24` and `R-PRX-25` for `USER_DELETE`, with `D-221`, `D-223`, `D-226`, `D-229` and `A-76`.
- [027](../specs/027-proxy-high-availability/spec.md) moved ingestion to the controller's regular interface (`R-ING-1`, `R-ING-2`, without `D-60`) and added the extension's send to `controller-url` (`R-SPI-96`).
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the admission to the recording epoch, the queue's incarnation and the admission deadline (`R-ING-7`, `R-ING-9`, `R-ING-10`), the hold for a standby outside the epoch (`R-ING-6`), the answers to a node's report (`R-ING-8`, `R-ING-11`) and the refusal of a behind-spill cluster's snapshots (`R-PRX-164`), restated `R-ING-1`, `R-ING-2`, `R-ING-5`, `R-PRX-25` and `R-PRX-84` for the `applied` answer of a superseded batch, withdrew `R-PRX-82`, removed `L-40` and narrowed `L-41`.
- [040](../specs/040-final-endings/spec.md) added the pass-through of releases (`R-PRX-165`), with `D-391`; withdrew the logout and delete rules, the echoes and the refusal behind the spill with its state (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`, `R-PRX-83`, `R-PRX-84`, `R-PRX-164`), as the extensions refuse a crossing update themselves; restated `R-ING-1`, `R-ING-2`, `R-ING-5`, `R-PRX-41` and `A-76` without them; superseded `D-46`, `D-221` and `D-226` (`D-394`), revised `D-37` and `D-223`, removed `L-56` and restated `L-41`.
