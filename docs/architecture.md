# Architecture guide

This guide is for contributors who change Switchyard and for Keycloak maintainers who judge what it depends on: it gives a mental model of Switchyard and explains how it works inside Keycloak and the proxy.
Keycloak maintainers find the [Keycloak internals](#keycloak-internals) that Switchyard uses, each with its guard, at the end.
Operators find the reasons behind the steps of the [operations guide](operations.md) here, which describes how to deploy, configure and run Switchyard; the [constitution](../.spec/constitution.md) and the [specifications](../.spec/specs/) are the source of truth.

## Overview

```mermaid
flowchart LR
    users["Browsers and applications"] --> public
    operator["Operator"] -- "status, cutover,<br/>wake, sleep, purge" --> management
    public["Public proxies<br/>route by mode and marker"]

    subgraph controller["Switchyard controller"]
        management["Sequencer<br/>ingests batches,<br/>assigns the seqId"]
        queueBlue[("Queue for BLUE")]
        queueGreen[("Queue for GREEN")]
        management --> queueBlue
        management --> queueGreen
    end
    public <-- "state and holds" --> management

    subgraph blue["BLUE: current version"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    subgraph green["GREEN: new version, on a clone"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database")]
        greenNodes --- greenDb
    end

    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    blueNodes -- "batch after each commit" --> management
    greenNodes -- "batch after each commit" --> management
    queueBlue -- "apply while ready" --> blueNodes
    queueGreen -- "apply while ready" --> greenNodes
    blueNodes -. "direct route" .-> greenNodes
    greenNodes -. "direct route" .-> blueNodes
```

Two independent Keycloak clusters run side by side, each with its own database and its own Infinispan.
They share no cluster traffic; public traffic goes through the proxies, while the controller coordinates them and handles batches except on the direct route:

- **Traffic**: users and applications reach Keycloak only through the proxy's public port.
  The mode decides which cluster gets the traffic, and while draining, a login finishes on the cluster where it started.
  While draining, each router asks the controller about the queue of the drained-to cluster and [holds](#the-hold) a request whose user or session still has a batch queued there.
- **Replication**: the Switchyard extension, a Keycloak provider JAR built from `switchyard-spi`, on each node captures every change to users, sessions and single-use records, and sends it to the controller after the change has committed, with each change's content [encrypted](#encrypted-items) for the other cluster.
  The controller puts it in order and applies it on the other cluster, usually before the user's request completes.
  With the [direct route](#the-direct-route), which the operator chooses, the nodes send their batches to the other cluster's apply endpoint themselves while the mode is steady, and the controller carries them only during a switch.
  Each change waits in its cluster's [outbox](#the-outbox), written in the same transaction as the change, until the other cluster has applied it, so a failed send or a restart of a node or of the controller delays it but does not lose it.
- **Control**: the operator switches the mode, wakes Switchyard or puts it to sleep, and purges the queue of a stopped cluster through the controller's regular API; the controller switches only to a cluster that is ready and has caught up.

The controller persists membership before it gives a proxy its first configuration.
A proxy stays unready until it applies that configuration; an established proxy that loses the controller keeps its last state and enforces a local drain deadline.
The controller waits for required acknowledgements from every known proxy, including isolated proxies, until they return, depart gracefully or an operator confirms external fencing.
During isolation a proxy bypasses holds, so a request may reach its target before a needed change; if the controller loses its state, the operator must check or fence proxies it no longer remembers.

Both clusters keep the same state for users and sessions, so a session, a token or a cookie from one works on the other, in both directions.
Realm configuration is not replicated, which is why it is frozen during the migration window.

## How a change travels

While Switchyard sleeps, the extension captures nothing, and none of this happens; see [Sleeping and recording](#sleeping-and-recording).
While it records:

1. A Keycloak request changes a user or a session, for example a login, and Keycloak writes it through a wrapped provider or a wrapped user model, or emits an event.
2. Inside the Keycloak transaction, the extension records which users, sessions and single-use records changed, and just before the commit writes them as one group of obligations to its cluster's [outbox](#the-outbox), so they commit or roll back with the change. <!-- R-SPI-101 -->
3. On the proxy route, after the transaction has committed, the extension makes a live attempt: it takes the [race guard's](#the-race-guard) lock, reads the current state of these users and sessions, encrypts each item's content, and sends them as one batch to the controller. <!-- R-SPI-102 -->
   The user's request waits for this at most about twice the dispatch timeout, once for the lock and once for the answer, and succeeds even if the controller cannot be reached; what the live attempt does not send, the outbox sends later.
   With the [direct route](#the-direct-route), the request waits for nothing: the node's background delivery sends the batch to the other cluster, which then applies it as in step 6. <!-- R-SPI-118 -->
4. The controller gives the batch the next `seqId`, the only batch sequence number in the system, and stores it in the queue of the other cluster.
5. Outside a switch the controller answers the extension at once with `QUEUED`, and a background worker delivers the batch as soon as the other cluster is ready and nothing earlier for the same user, session or single-use record is queued; the cluster's capture report answers `200` only after startup and migration.
   While a switch drains, in its closing step and in its entry step toward that cluster, the controller delivers the batch first and answers `APPLIED`, or `QUEUED` once the forward timeout has passed.
   <!-- R-DLV-8, CA-22, D-67 -->
6. The other cluster decrypts every item and then applies the batch in one transaction through its extension's apply endpoint.
   It marks the Keycloak session as applying a batch, so it captures nothing of it and sends nothing back.
7. The source keeps the obligations until it learns that the other cluster applied them: from an `APPLIED` answer, from the other cluster's answer on the direct route, or, after `QUEUED`, from the outcome that the controller reports once the delivery has ended, see [Outcomes and queue incarnations](#outcomes-and-queue-incarnations). <!-- R-SPI-103 -->

Outside a switch only one cluster serves traffic, so no request can need the change before its batch is applied, and answering after queueing keeps the extension's wait short: the dispatch timeout covers only the way to the controller, not the other cluster's database, its JVM and the batches queued before.
While a switch drains, both clusters serve traffic, and a fresh login after a password change, a bearer-token or admin REST call and a single-use record must find the change on the other cluster, so the controller delivers before it answers.

A batch carries the state, not the change: the current user and session as the source read them.
Applying an older state after a newer one would lose a change, so the order matters.

## Ordering

The controller delivers the batches of one target in `seqId` order whenever they share a user, a session or a single-use record, and delivers unrelated batches concurrently.
A failed delivery is retried with backoff and blocks only the later batches that share something with it, until it has failed for the maximum retry time while the target was ready; the controller then drops it as failed, frees them, and reports the failure to the source, whose outbox keeps the change as a [dead letter](#dead-letters).

Before a batch leaves its cluster, the outbox keeps the order of its source: it starts no attempt on a user or session while an earlier attempt on it is in flight, or accepted by a queue other than the one the new attempt goes to, as only one queue keeps their order. <!-- R-SPI-76 -->
A dead letter of an update does not hold back later changes of its user or session, which may repair it.
A deletion, sign-out or removal of a single-use record that the other cluster has not confirmed, also as a dead letter, holds back the later changes of what it covers, so a user or session created again under the same ID reaches the other cluster only after the end, which there also removes the ended user's sessions. <!-- R-SPI-124 -->
A deletion covers the user and its sessions, a sign-out the syncs of its session in its form, online or offline, and the removal of a single-use record the puts of its key; "later" means recorded later, by the time the obligation was recorded.
A parked group holds back nothing, except a later group of the same single-use record.

### The race guard

The `seqId` reflects the order in which the batches reach the controller.
On one node, Keycloak serializes changes to the same rows; across the nodes of one cluster, two transactions can commit in one order and reach the controller in the other.
The race guard makes the order in which batches reach the controller, or the other cluster on the direct route, match the order of the snapshots they carry:

1. After the commit, the extension starts a new transaction and locks the stored rows of the batch's users in ID order: first their rows in Keycloak's user table, then, for users of a user federation without import, the row that Keycloak's federated storage keeps for each, and then the rows of its online and offline sessions.
2. Under the lock, it checks again that no earlier attempt on a user or session of the batch, or on the user of a session of it, is in flight or queued elsewhere, and marks its own attempt in flight in the [outbox](#the-outbox), so a later sender sees it.
3. It reads the users and sessions under the lock, sends the batch, and releases the lock once the destination has answered or the send's time has passed.

A change on another node waits for the lock, so it reads its snapshot only after the earlier batch has its place in the controller's queue.
The lock is a pessimistic row lock that doesn't wait, which Hibernate renders for each database; the extension retries it with a short random backoff until its deadline, so it never blocks a Keycloak thread.
The live attempt has the dispatch timeout since the commit for the lock, and the outbox's background sends have `outbox-send-timeout` for the lock and the send together.

If the lock cannot be taken in time, the attempt sends nothing, and its group is due again 100 milliseconds later for the outbox's background delivery, which sends it under the lock; no batch that needs the lock is sent without it. <!-- C-3 -->
A batch whose users and sessions have no stored rows, for example for a user without import who has no local data and sessions kept only in memory, has nothing to lock and is sent without the lock.
A batch that holds only single-use records or revoked tokens carries only what its transaction wrote and needs no lock.

### The apply's fence

The controller retries a delivery whose request timed out, and then delivers the later batches of the same user, while the first request may still run in Keycloak, for example after it waited for a worker thread.
If the first request applied last, it would overwrite the newer state.
The extension fences each apply against that:

1. The controller sends with each attempt the header `Switchyard-Apply-By`: the time of the send plus the request timeout, less 5 seconds for the clocks and the commit.
2. The extension applies the batch in a transaction of its own and first locks the rows of the batch's users and sessions, as the race guard does, with a lock that doesn't wait and a retry with backoff until that time.
3. With the rows locked, it checks the time once more; past it, or without the lock in time, it rolls back and answers `503` with `apply_too_late`, and the controller retries.

A later batch of the same user waits for the lock until an earlier apply that started in time has committed, and an earlier apply that gets the rows only after a later one is past its time and changes nothing.

A direct send carries the same header, the time of the send plus `direct-apply-window`, `5s` by default, while the user's request does not wait for it outside a switch. <!-- R-SPI-118 -->
When a direct send gets no answer, it may still run in the other cluster until that time, so the outbox keeps the attempt's fence, that time plus 5 seconds, and starts no other attempt on the same users or sessions, nor the same group again, before it. <!-- R-SPI-90 -->
An answer is the other cluster's, or the controller's, only with the header `Switchyard-Version` and a `2xx` or a code the sender knows; any other answer, such as a load balancer's `502`, leaves the outcome unknown, and the attempt keeps its fence as without an answer. <!-- D-387 -->
A queue that the controller replaced, at a restart or a purge, may still deliver what it held until its request timed out, so a node makes the groups it accepted due again only when the controller's request timeout has passed since a report named the new queue, with that time as their fence.
A group of only single-use records whose outcome is unknown is marked never to be released, as no row lock holds back its late apply.
The time is the sender's clock, and the target compares it with its own, so the preflight check refuses a wake and a switch on the direct route while the clocks of two live nodes differ by more than half the smallest window.
The extension answers only after its transaction has committed.
Users and sessions without stored rows, such as new users or users without import, are protected only by the time.

### Kinds of items

The controller's rules treat the item types of a batch in three kinds:

| Kind | Item types | What applying it does |
|---|---|---|
| State snapshots | `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `SESSION_SYNC`, `USER_SESSIONS`, `SINGLE_USE_PUT` | Replaces the object with the state read on the source cluster, or creates it; a later snapshot of the same object supersedes an earlier one and repairs what it missed. |
| Terminal items | `SESSION_LOGOUT`, `USER_LOGOUT`, `GRANT_REVOKE`, `TOKEN_REVOKE`, `SINGLE_USE_REMOVE`, `USER_DELETE` | Ends an object: a session, the user's sessions, a grant, a token, a single-use record or the user; applied late or twice, it never grants access. |
| Append-only items | `STORED_EVENT`, `STORED_ADMIN_EVENT` | Adds a record to the event store and changes nothing else. |

A terminal item is undone only by a snapshot of the same object that was read before the end reached the cluster it came from, which is what the rules on [sign-outs and session updates](#sign-outs-and-session-updates) prevent.
An offline session takes the ID of the online session it comes from, so a grant given again after a revoke reuses the ID; a late sign-out of it removes the new grant too, which errs on the side of security.

### Sign-outs and session updates

A sign-out on one cluster can race with a session update that the other cluster read just before the sign-out reached it.
When the controller ingests a sign-out, it drops the queued updates of the signed-out sessions for the cluster the sign-out goes to, and drops later updates of them that the other cluster read before the sign-out arrived there.
A batch whose items were all dropped stays in the queue, empty, so the order of the remaining batches is unchanged.

While draining, both clusters serve the user, so the controller also sends each sign-out and revoked grant back to the cluster it came from, after every batch for that cluster that names the session or the user.
This errs on the side of signing out: a session that the user started there at the same moment is removed as well, as a sign-out a moment later would.

## Consistency and availability

Switchyard never lets a user's request wait without a bound for the other cluster: each wait has a limit, and when it runs out, Switchyard lets the request go on and gives up consistency with the other cluster for the changes concerned.
Each such case is logged or counted, so it is visible, and is healed either by a later change or by the operator, as the table says.
Only edits that nothing could heal later fail closed: structural edits and unknown writes, which the [freeze](#the-freeze-at-the-proxy) refuses.

The extension sends a batch only after Keycloak has committed its change, so a change stands on its own cluster whether or not it reaches the other one: neither the controller nor the other cluster ever rolls back, delays or refuses a commit, and the cluster that serves the users is the source of the truth that a resync copies. <!-- C-3, C-5 -->
Only a failure to write the change's obligations to its own database rolls the change back, so no change commits without them. <!-- R-SPI-108 -->
Sending before the commit, or committing on both clusters together, would make every login depend on the proxy and the other cluster, and would turn their outage into one of Keycloak's.

A batch carries the state, not the change, so a later batch of the same user or session from the same cluster repairs whatever an earlier one missed; this is the automatic healing that most rows rely on.
The other side of it is that the last write wins: the apply replaces the user or session with the batch's state, without comparing versions, so the order of delivery decides, which the [ordering](#ordering) and the [race guard](#the-race-guard) keep for the batches of one cluster.
While draining, both clusters serve, and nothing orders a change on one against a change of the same user on the other at the same moment: each applies the other's state over its own, so they can end with each other's. <!-- L-37 -->
The [holds](#the-hold) narrow this to changes in flight and to logins: a request that names a user in a bearer token or an admin path waits for the batches of that user already queued for its cluster, while the steps of a login name no user that the proxy can read.
What the operator does by hand is to handle a [dead letter](#dead-letters) of the outbox, or a [resync](operations.md#failed-dispatches-and-resync) of what a forced switch passed.

| Where | Component | Limit | When it runs out | Accepted consequence | Healed |
|---|---|---|---|---|---|
| The live send from Keycloak to the proxy | Extension | The dispatch timeout, `300ms` by default, once for the lock and once for the answer; on the direct route the request waits for no send | The request completes, and the change stays in the [outbox](#the-outbox). | The change arrives late. | Automatically, by the outbox. |
| The [race guard's](#the-race-guard) lock | Extension | The dispatch timeout since the commit for the live send, `outbox-send-timeout`, `5s` by default, for a background send | The attempt sends nothing, and the outbox tries again 100 milliseconds later. | The change arrives late. | Automatically, by the outbox. |
| A Keycloak node that dies after the commit | Extension | None | The change stays in the outbox, and another node sends it once the dead node's send could no longer arrive, `direct-apply-window` plus 5 seconds after it started. <!-- R-SPI-72 --> | The change arrives late. | Automatically, by the outbox. |
| The outbox's retries | Extension | `outbox-max-retry-time`, `1h` by default, while the destination is ready; at once for a `422` | The group becomes a dead letter, logged at `ERROR`; the status shows it and a switch that leaves its cluster waits for it. | The other cluster misses the change until the dead letter is requeued, or a later change repairs it. | By the next change of the same user or session, or by the operator, who requeues or removes the dead letter. |
| Delivery to the other cluster before the controller answers the extension, while a switch runs | Controller | `switchyard.forward-timeout`, `200ms` by default | The controller answers `QUEUED` and delivers the batch in the background. | A request that the [hold](#the-hold) does not recognise, such as an admin API read or a login with a changed password, may find the old state on the drained-to cluster. | Automatically, once the batch is delivered, usually within seconds. |
| The [hold](#the-hold) | Proxy | `switchyard.hold.timeout`, `2s` by default, and a limit on held requests | The proxy forwards the request. | The request may find the old state, for example a refresh that fails or a session that still works once after its sign-out. | Automatically, once the batch is delivered; a user whose refresh failed signs in again. |
| Delivery retries | Controller | `switchyard.delivery.max-retry-time`, `5m` by default, while the cluster is ready | The controller marks the batch failed, lists it in the status, delivers the later batches of the same users, and reports the failure to the source, whose outbox keeps the change as a dead letter. | The other cluster misses the change until the dead letter is requeued; a switch that leaves the source waits for it. | By the operator, who fixes the cause and requeues the dead letter, or by the next change of the same user or session. |
| The queue | Controller | `switchyard.queue.max-size` per cluster, and a window of attempts per source whose outcome the controller has not reported yet | The controller answers `503`, and the source's outbox sends the batch again with backoff. | The change arrives late. | Automatically, by the outbox. |
| The controller's restart | Controller | None: the queue is in memory and scratch files | The queue is lost. The sources learn the new incarnation of the queue from their nodes' reports and send every change that it held again. | The changes queued for the other cluster arrive late, an administrator's resync included. <!-- R-DLV-30 --> | Automatically, by the outboxes, see [After a controller restart](operations.md#after-a-controller-restart). |
| The entry step of a switch | Controller | 10 seconds for the queue of the drained-to cluster, for the nodes' handover to the proxy route on the direct route, and for the controller's queue to accept each source's [cut](#the-cut-of-a-switch); `switchyard.drain.max-backlog` for the size of an outbox | The controller refuses the switch and keeps its mode and the route. | The switch waits; no user notices. | By the operator, who requests the switch again. |
| The closing step's check of the drained-from cluster | Controller | None: neither `force` nor the drain's deadline ends it | The switch waits in its closing step until the controller's queue has accepted the drained-from cluster's [cut](#the-cut-of-a-switch). | The switch takes longer; users are served by the drained-to cluster. | By the operator, who fixes a failing delivery and requeues its dead letters, or returns to the mode the switch came from. |
| A sign-out while draining | Controller | None | The controller sends the sign-out back to the cluster it came from, after the batches queued there. | A session that the user started on that cluster at the same moment is removed too. | By the user, who signs in again; this errs on the side of security. |
| Structural edits and unknown writes while recording | Proxy | None | The proxy refuses the write. | The administrator or client cannot make the change until Switchyard sleeps, unless an operator's rule opens it. | Nothing to heal: the clusters stay consistent. |

## The outbox

While Switchyard records, each cluster keeps every change it captures in its outbox, tables that the extension owns in the cluster's own database, until the other cluster has applied it. <!-- R-SPI-101, R-SPI-103, R-SPI-112 -->
It works the same on every supported Keycloak version, so a failed send, a full queue and a restart of a node or of the controller delay a change but do not lose it.

### The tables

The extension brings a Liquibase changelog, which Keycloak applies at startup with its own and records in `DATABASECHANGELOG_SWITCHYARD`, and maps its entities through a `JpaEntityProvider`.
The entities are in a package outside `org.keycloak`, because Keycloak 26.6 and 26.7 map a provider's entities only there. <!-- D-367 -->

| Table | Holds |
|---|---|
| `SWITCHYARD_STATE` | One row with the cluster's stored decision: its generation, capture mode, route, recording epoch, active source, clone-ready marker and drain, see [Recording epochs and decisions](#recording-epochs-and-decisions). |
| `SWITCHYARD_DECISION_FENCE` | One row with the highest generation that the controller fenced; the cluster refuses a decision at or below it. |
| `SWITCHYARD_EPOCH_GUARD` | 64 stripes: an apply locks those of its groups, and a decision that starts or ends an epoch locks all of them. |
| `SWITCHYARD_OUTBOX` | The obligations: one row per user, session or other item of a change, with its source cluster, recording epoch, realm, group and position in the group. |
| `SWITCHYARD_OWNER` | The users and sessions that each obligation concerns, which order the sends. |
| `SWITCHYARD_DISPATCH` | One row per group: its state, its current attempt, when it is due and its fence. |
| `SWITCHYARD_RECEIPT` | The obligations that the cluster applied, by recording epoch, source cluster, realm and obligation ID, until their source releases them. |
| `SWITCHYARD_RECEIPT_LIST` | The attempts of the cluster's own updates that an applied item replaced, stored with the item's receipt, so every answer to a copy repeats them. |
| `SWITCHYARD_LISTED_ATTEMPT` | The other cluster's attempts that a confirmation listed; the apply refuses their copies until the other cluster releases the obligation. |
| `SWITCHYARD_RELEASE` | The cluster's retired obligations whose receipts the other cluster may delete, each with the time it is due. |
| `SWITCHYARD_KEY_STRIPE` | 256 stripes that serialize the apply and the local writer of a single-use record. |
| `SWITCHYARD_CUT` and `SWITCHYARD_CUT_MEMBER` | The fixed [cuts](#the-cut-of-a-switch) that a switch takes of an outbox. |

### Obligations and groups

The extension registers a Hibernate before-completion callback on the writer's session when a transaction first captures a change, and in it, after Keycloak's last flush, inserts the transaction's obligations through the same connection, so they commit or roll back with the change. <!-- R-SPI-101, D-369 -->
If it cannot insert them, it fails the commit, and Keycloak rolls the change back. <!-- R-SPI-108 -->
A Hibernate listener on every insert, update and delete of the stored user and client session rows adds the sessions that Keycloak writes while it commits, including a change of a timestamp alone.
A single-use write that Keycloak applies at once and does not roll back is recorded in a transaction of its own when its transaction rolls back. <!-- R-SPI-44 -->
While Switchyard records, the extension refuses a transaction that removes every session of a realm in one statement, as no obligation could name them; the administrator signs the users out after the switch instead. <!-- R-SPI-119 -->

The obligations of one transaction and realm form a group, which the outbox sends, retries and settles as a whole, as the target applies a batch in one transaction. <!-- D-376 -->
The group belongs to the recording epoch that the transaction read when it first captured.
An obligation of a user or a session names it and holds no state: a send reads its current state, so a later send carries the latest state, not the one of the failed send, and a user or session that no longer exists is sent as a removal or a sign-out.
Any other item, such as a sign-out, a removed user, a revoked token, a used single-use record or a stored event, cannot be read again, so the obligation keeps it, sealed under the [item key](#encrypted-items) before it is stored, with the header fields that its authenticated data binds. <!-- R-SPI-114 -->

A group's state in `SWITCHYARD_DISPATCH` is one of these:

| State | Meaning |
|---|---|
| `PENDING` | Due at its time: new, failed and waiting for its retry, or made due again. |
| `RESERVED` | Claimed by an attempt that has not sent yet. |
| `IN_FLIGHT` | Sent, or being sent, by an attempt. |
| `QUEUED` | Accepted by an incarnation of the controller's queue, waiting for the outcome. |
| `DEAD_LETTER` | Given up, kept for the administrator. |

A group that the other cluster applied is deleted with its obligations.

### Sending

A send claims a due group together with the other due groups that share a user or session with it, skipping rows that another node holds, and commits the reservation with a fence before it sends anything.
Then, under the [race guard's](#the-race-guard) lock, it checks the reservation again, marks it in flight, reads the snapshots, and sends one batch per realm: users first, then the sealed items, then sessions.

- **Proxy route**: the live attempt runs after the commit, on the request's thread, from an after-completion hook. <!-- R-SPI-102 -->
  What it leaves becomes due `direct-apply-window`, `5s` by default, after the commit, and the node's background delivery takes it over.
- **Direct route**: the commit only wakes the background delivery, see [the direct route](#the-direct-route). <!-- R-SPI-118 -->
- **Retries**: a failed attempt is due again after 100 milliseconds, doubling the wait up to one minute; an attempt whose outcome is uncertain keeps its fence, as the destination may still apply it.
  The background delivery sends nothing while its destination is not ready.
- **Headers**: a direct send carries `Switchyard-Apply-By`, see [the apply's fence](#the-applys-fence); a send to the controller carries `Switchyard-Accept-By` and `Switchyard-Queue-Id`, the incarnation of the queue it expects.
  The batch carries the recording epoch, the attempt's ID, and the ID of each item's obligation and group.

### Outcomes and queue incarnations

On the proxy route, the controller answers an accepted batch with `202`, its `seqId`, the ID of the queue's incarnation and an outcome: `APPLIED` when it delivered the batch before answering, otherwise `QUEUED`. <!-- R-SPI-77, R-SPI-106 -->
`APPLIED`, or a `2xx` from the other cluster on the direct route, retires the groups.
`QUEUED` marks them as accepted by that incarnation; they stay in the outbox, and the outbox does not send them again while it waits for their outcome.

When a delivery ends, the controller reports each attempt's outcome to its source, at the extension's `/realms/{realm}/switchyard/outcomes`, one call at a time per source, realm and epoch, retried with backoff. <!-- R-DLV-30, R-DLV-31 -->
The extension settles the groups in one transaction before it answers `204`.
An applied or superseded item retires its group, a delivery that expired or that the target refused makes it a [dead letter](#dead-letters), and a failure of the controller itself, such as a failed write to its spill, makes it due again.
The controller tracks, per source, a window of attempts whose outcome it has not reported; while the window is full, it pauses the delivery in that direction and answers new batches `503`, which the source retries. <!-- D-361 -->

The controller refuses a batch with `409` and `QUEUE_CHANGED` when it names another incarnation of the queue, `EPOCH_MISMATCH` when its recording epoch is not the current one, and `ACCEPT_BY_PASSED` when its `Switchyard-Accept-By` has passed; the source sends it again later. <!-- R-SPI-115 -->
A node learns the current incarnation from the answers to its node reports, and sends nothing to the controller before it knows one.
When the incarnation changes, for example after a controller restart, the extension makes every group that an earlier incarnation accepted due again, page by page, so the source sends again what the lost queue held, without a user's request or an operator. <!-- R-SPI-107 -->
When an answer says that the other cluster is ready and its direction is idle, the groups that the current incarnation accepted are due again as well, as their outcome may be lost. <!-- R-SPI-117 -->
Each group is rescheduled only if nothing changed it since it was read, and keeps its obligation IDs, so the target recognises what it applied.

### Receipts at the target

The target inserts a receipt for each obligation in the transaction that applies it, and skips the items whose receipt exists already, so a group that arrives twice, for example after a lost answer, is applied once. <!-- R-APL-38 -->
An administrator's resync records ordinary obligations, which get receipts as any other. <!-- D-383 -->

### Crossing changes

A cluster refuses an update from the other cluster that crosses a change of its own, so the newer change is not overwritten on either cluster.
After `Guard` locked the batch's users and sessions and before any receipt, the apply reads, in one query per batch, its own obligations of the batch's users, sessions and single-use keys through their owner keys in `SWITCHYARD_OWNER`, joined with the outbox and the groups. <!-- D-388 -->

- **End**: its own sign-out, user deletion or used single-use record that is not confirmed, also as a dead letter, refuses each update it covers: a deletion covers the user's sessions, and a sign-out only the session in its form, online or offline. <!-- R-APL-40 -->
- **Serving**: while the cluster serves users, its own unconfirmed update of the same user, session or single-use record refuses the other cluster's update, unless it is a dead letter. <!-- R-APL-41 -->
- **Listed**: a copy of an attempt that the confirmation of one of its own items listed is refused. <!-- R-APL-43 -->

The apply then answers `409` with `CROSSING_CHANGE` and names each refused update with the obligations or the confirmed item that refuse it; the batch changes nothing and stores no receipt.
It never refuses an end.

The source settles a returned batch under `Guard`'s locks of the batch's users and sessions, on the direct answer and on the controller's outcome alike. <!-- R-SPI-122 -->
It settles the obligations marked to settle on the outcome, and moves the obligations that the refusal does not name into a new group of their own, with their positions, due at once the first time and after the backoff when the group comes back again.
A refused update whose refusing obligations all have receipts at the source, or that a confirmation listed, goes again after the backoff, as its next read follows what refused it; the others park until the capture's refresh interval has passed, or until an apply of the other cluster's change of the same user, session or single-use record wakes them.
A parked group never becomes a dead letter, and neither the wait nor the refusal counts towards `outbox-max-retry-time`: the retry time starts again at the latest return, which `SWITCHYARD_DISPATCH.RETURNED_AT` keeps.
The confirmation of a batch stores the attempts that its items listed under `Guard`'s locks in the transaction that retires the batch's groups, so a copy that the other cluster sends later is refused as listed. <!-- R-APL-43 -->

### Settling and lists

An applied item replaces on the target what the target's own updates of the same user, session or single-use record would send, so after the batch's effects and in the same transaction the apply settles them instead of sending them back. <!-- R-APL-42 -->
It reads, per batch, its own updates of what the applied items replace through the same join as for crossing changes, and locks their groups in order:

- an update whose group has no open send is settled: the apply deletes it with its owner rows, inserts its release row, and removes its group once empty, or makes a parked group due at once;
- an update whose group has an open send is marked to be settled when its outcome arrives, and its attempt is listed under the item's receipt.

A transaction that records an end or a single-use put settles, in the same way and before it records its own items, the cluster's earlier updates that the item replaces, also those of other transactions. <!-- R-SPI-123 -->
A group has an open send while it is reserved, in flight or accepted by a queue, before its retry fence passes, or while it must not be released; a reserved group counts as open because its sender may already have read its members.
A deletion replaces the user's upserts and sessions, a sign-out the syncs of its session in its form, and the removal of a single-use record its puts; the target's own ends are never settled, so an end wins on both clusters.
The apply answers `200` with the list of attempts per item, and a copy of the batch that finds its receipts answers with the stored list, so a lost answer does not lose the list.
Keycloak keeps single-use records in a cache, not in rows that `Guard` could lock, so the writer of a single-use record and the apply both lock one of 256 rows of `SWITCHYARD_KEY_STRIPE`, chosen by the hash of the key: the writer waits for it before it changes the cache, and the apply takes it without waiting and retries as for `Guard`'s rows. <!-- D-390 -->

### Releases

The target keeps a receipt only until the source releases its obligation, so receipts do not grow for the whole recording cycle. <!-- R-SPI-125, R-APL-44, D-391 -->
Every retirement of an obligation, by a confirmation, by settling or by an administrator's removal, inserts a release row in the same transaction, due no earlier than the retry fence of the group's last attempt, so a copy still on its way finds its receipt; a group that must not be released inserts none.
Each node, every capture refresh interval, claims up to 100 due release rows of a realm with `SKIP LOCKED` and moves their due time past the send's timeout before it commits, so the other nodes skip them, and the rows of a node that stops after its claim come due again.
The claim holds back an obligation that a receipt list of the cluster names, until the other cluster has released the item whose receipt holds the list, so a copy of that item is still answered with the list.
The node sends the claimed obligations in one release by the route of the batches: to `POST /realms/<realm>/switchyard/releases` of the other cluster on the direct route, or to the controller, which passes it on without storing it.
It sends the next release at once while the last one was full and acknowledged; a failure ends the run, and the rows come due again after the backoff of a failed send.
The target deletes, in one transaction, the receipts of the named obligations, their lists and the listed attempts that name them, and answers `204`, also for obligations without a receipt; the source then deletes the release rows.

### Dead letters

A group becomes a dead letter when it keeps failing for `outbox-max-retry-time`, `1h` by default, counting only the time while its destination is ready, when the destination refuses it as not applicable with `422`, when the controller reports that its delivery expired or was refused, or when the extension cannot read it. <!-- R-SPI-81, R-SPI-113 -->
The extension logs it at `ERROR` with the group and the reason.
It stays until an administrator requeues or removes it through the extension's admin endpoint.
A dead letter of an update does not hold back later sends of its users and sessions, which may repair it, and is settled when a change that replaces it is applied or recorded; a dead letter of an end holds back the later sends of what it covers, see [Ordering](#ordering). <!-- R-SPI-83 -->
Removing a dead letter invalidates every open [cut](#the-cut-of-a-switch). <!-- D-359 -->

### Counts

The capture report counts the cluster's pending obligations and dead letters of the current epoch in the database on each call, and answers `503` when the count fails, so the controller's status, its readiness and its switch see current counts. <!-- R-SPI-116 -->

## The direct route

The operator chooses the route of replication on the controller: `proxy`, the default, or `direct`. <!-- R-PRX-110 -->
The controller stores it in its state file and in the decision it commits on the clusters, see [Recording epochs and decisions](#recording-epochs-and-decisions), and each node reads it there, as it reads the capture state.
While the route is `direct` and Switchyard records, each node sends its batches with the shared secret to the other cluster's apply endpoint at the extension option `peer-url`, instead of to the controller, and the controller's queue stays empty.

- **Choosing it**: the controller accepts `direct` only when both clusters are ready and every node of both reports that it reaches the other cluster's capture report with the shared secret, which each node checks when the route changes and while it records.
- **Switching**: the apply has no version check, so a batch that waits in the controller's queue must not arrive after a newer direct send of the same object. <!-- R-PRX-114 -->
  The extension keeps that order: a node sends no later change of a user or session while an earlier group of it is accepted by a queue and not yet confirmed, on either route, and a group that a restarted controller lost is due again and goes by the route in use. <!-- R-SPI-76, R-SPI-107 -->
  So the controller neither waits for its queues nor delivers before answering when the route changes.
  `CutoverRun` keeps the switch as a phase in memory: `CONFIRMING` commits `direct` in the clusters' decisions until every live node reports `direct`, and the way back to `proxy` takes effect at once.
  The ticker advances the phase, so the drain's end and a restart take the same way; the route endpoint waits for it within 10 seconds and writes `proxy` back otherwise.
- **The fence**: a direct send carries `Switchyard-Apply-By` as the controller's sends do, see [the apply's fence](#the-applys-fence).
- **Delivery**: the commit only wakes the node's background delivery, which sends due groups with a few workers in parallel, keeps the groups of one user or session off parallel workers, and scans the outbox regularly for groups that another node left. <!-- R-SPI-118 -->
- **Failures**: a direct send that fails stays in the outbox and is retried directly, never sent to the controller, whose queue could hold an older snapshot of the same object that would then overtake it.
- **The switch**: the entry step hands the nodes over to the controller, and the closing step hands them back, see [the steps of a switch](#the-steps-of-a-switch), so the [hold](#the-hold) sees every change in flight from the controller's queue alone.
  A node holds the fence of each direct send in the outbox before it leaves the direct route, so the [cut](#the-cut-of-a-switch) of the entry step sees every direct send that may still arrive. <!-- R-PRX-111 -->

## What the extension captures

The extension captures through Keycloak's own extension points, so Keycloak runs unchanged:

| Source | Captures |
|---|---|
| Wrapped user provider and its user models | every change to a user with a stored row: profile, attributes, credentials, required actions, role and group mappings, identity provider links, consents, the not-before time, verifiable credentials, and adding and removing the user |
| Wrapped federated storage | the same for users of a user federation without import, which Keycloak keeps in its federated storage |
| User events and admin events | logins, refreshes, sign-outs, revoked grants, an administrator's removal of a session and sign-out of all of a user's sessions |
| Wrapped single-use store | device and CIBA requests, pushed authorization requests, SAML artifacts, used action tokens, OTP codes, client assertions and DPoP proofs |
| Wrapped revoked token store | revoked tokens with Keycloak 26.7 and later, also with the `stateless` feature |
| Wrapped event store | the user and admin events that Keycloak stores, as written |
| Listener on the stored session rows | a user session's state and notes and a client session's logout action, which change without an event, such as when a SAML single logout starts |

The wrappers delegate to the provider that Keycloak would otherwise select, so its options keep working; the delegate is the provider of the SPI with the highest order after the wrapper, which can be a custom user provider, federated storage or event store.
Selecting a provider by option bypasses the wrapper, and the extension logs an `ERROR` at startup.

### User changes

Keycloak changes a user only through its user provider, the user models that the provider returns, and, for users of a user federation without import, its federated storage.
The extension wraps all three, so it sees every change when Keycloak writes it, whether or not an event fires and whether or not the user cache is enabled, for example a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a changed credential label, a periodic user federation sync, or an extension that changes users through Keycloak's API.
Each write adds the user to the transaction's batch, which carries the user's state read after the commit, or a removal if the user no longer exists.
Writes while applying a batch capture nothing, so applying never echoes back.

Because the wrappers see every change, events add no user to a batch: a login or a refresh sends only its session, and an administrator's sign-out of all sessions sends a sign-out, while the new not-before time reaches the batch through the user provider.
Bulk writes that bypass the per-user methods, such as Keycloak's removal of all users of a realm or of a federation, run only in database migrations and frozen edits.
Writes that bypass Keycloak's user API, for example directly in the database, are not captured, so the preconditions rule them out. <!-- D-214 -->

### The user provider and its user models

Each wrapper is a dynamic proxy, not a class:

- `UserProvider` is a set of interfaces that changes between Keycloak versions, and the delegate implements more of them, which Keycloak casts to; the proxy implements every interface of the delegate and forwards each call, including methods that a later version adds.
- It recognizes a write by the method's name and parameters, from a list per Keycloak version, so it also captures the compare-and-swap `updateCredential` of later Keycloak versions, which counts only when it succeeds, without a reference to it at compile time.
  A provider method that is in neither list of reads and writes logs an `ERROR` at startup.
- Every `UserModel` that the provider returns, alone or in a stream or collection, gets a user model proxy of its own, which implements every interface of the model and forwards each call.
  Every method of the model that the extension does not list as a read counts as a write, so a setter that a later Keycloak version adds is captured as well.
  Equality, hash code and casts to interfaces behave as without the proxy; Keycloak casts the user models that the provider returns only to interfaces.

### Users without import

A user of a user federation without import, such as LDAP with import off, has no row in Keycloak's user table, and an ID of the form `f:<component ID>:<external ID>`, which names the same user on both clusters because the clone keeps the component IDs and both clusters reach the same federation.
Keycloak keeps what the federation does not store for the user, such as credentials, required actions, role and group mappings, identity provider links, consents and attributes that it stores locally, in its federated storage, which the extension wraps like the user provider.

The extension sends such a user as an item of its own, read from the federated storage only, so building it never calls the federation.
The other cluster writes the item to its own federated storage, through a detached user model that knows only the user's ID and federation link, so the apply never calls the federation either and creates no user row.
A removal of such a user removes the user's local data and sessions on the other cluster, and publishes Keycloak's removal events so its caches and listeners follow.

### Verifiable credentials

From Keycloak 26.7, the OID4VC feature stores, for each user, the verifiable credentials the user can get, one per credential scope, and a record of each issuance to a client, such as a wallet, with its expiry.
The extension sends them with the user and writes them on the other cluster with the same IDs, through Keycloak's entity manager, because Keycloak's own writes generate new IDs.
It reaches them by reflection, because it compiles against the oldest supported Keycloak version, which lacks them.
A cluster whose version does not store them applies the rest of the user and logs a `WARN`. <!-- L-25 -->

### Stored events

The wrapped event store writes each user and admin event first, then captures a copy as Keycloak stored it, with the admin event's representation only if the realm includes it.
The copies travel as values in the batch of the transaction that stored them, like single-use records; an error event, which Keycloak stores in a transaction of its own, gets a batch of its own.
A stored event never changes once written, so a batch that holds only stored events, single-use records and revoked tokens is sent without the race guard's lock.

On the other cluster, the apply writes each event directly to the event store, not through Keycloak's event builder, so the realm's event settings do not filter it and no event listener runs.
It skips an event whose ID is already stored at that time, so a repeated batch or a resync adds no duplicate, and an event whose type it does not know, which it counts.

For Keycloak's JPA event store, the wrapper is a subclass of the JPA store, because Keycloak's expiry of admin events casts the store to that class; <!-- KF-14 --> any other event store gets a plain delegating wrapper.

### Single-use records

Single-use records live outside the user and session data, in Keycloak's single-use store.
The extension replicates them so that a step started on one cluster can finish on the other, and a record used up on one cluster cannot be used again on the other.

- Some single-use writes take effect at once, before the transaction commits, so the extension sends them even when the Keycloak transaction that wrote them rolls back.
- Keycloak 26.6 and 26.8 name pushed authorization requests differently, so the apply side translates their keys.
- Keycloak 26.6 keys a used client assertion or JWT authorization grant by its bare token ID, 26.7 and later by the validator's class name in lower case and the token ID, such as `jwtclientvalidator:<jti>`.
  Neither the key nor the record tells a bare token ID from the other records without notes, so a cluster on 26.7 or later stores each record without notes from a source before 26.7 also under the five prefixes of Keycloak's validators, and a cluster on 26.6 stores a key with one of these prefixes also without it.
  An extra key blocks only a token ID that equals another record's key, until the record expires; a validator of another vendor keeps its own prefix, which the extension does not translate.
- A key can be a bearer secret, so the proxy orders the batches of one record by the hash of its key, and the logs show only that hash.
- Authorization codes and Keycloak's internal refresh locks are not replicated: the proxy routes a code's redemption to the cluster that issued it, and a refresh lock lasts seconds.

### Sessions in the database

Keycloak 26 stores online user sessions in its database by default.
When an administrator removes a single session, Keycloak's event names only the session ID, and the extension reads the session's user from the database, so the proxy can order the removal after that user's other changes.
The race guard also locks the stored session rows.
The apply sets the protocol of each client session that it creates to its client's protocol, because Keycloak sets it only at a login, and a logout skips the client sessions without one: their applications would get no front-channel or back-channel logout.

A SAML single logout changes the user session's state to `LOGGING_OUT`, keeps the application that started it in the user session's notes, and marks each client session it reaches, all without an event. <!-- R-SML-3, D-184 -->
The extension registers a Hibernate listener on every insert, update and delete of the stored rows of user and client sessions, which records the session as an obligation of the transaction that writes the row. <!-- D-369 -->
Keycloak writes the rows while it commits, so the obligation commits with them, and the batch is sent after the commit.
The item carries the session's state, and the apply writes the state and replaces the notes of the user session and its client sessions with the item's, so the other cluster continues an open logout from where the first one stopped and asks the applications not yet reached once more.
Online sessions that Keycloak keeps only in memory have no rows, so their state stays on the cluster that changed it. <!-- L-34 -->

## Encrypted items

Each item of a batch travels as its type, a few clear fields, a nonce and an encrypted body.
The body holds all of the item's fields, encrypted with AES-256-GCM under a key that both clusters share and the proxy never holds; the key ID in the batch header names it.

The clear fields are what the proxy needs: the user ID, a session's ID, its offline flag and its clients, a revoked grant's client, the hash and expiry of a single-use key, the ID and expiry of a revoked token, and the ID, type and time of a stored event.
With them, the proxy orders, holds and drops items, and logs each batch it discards with its outbox entries on the cluster that recorded it, without reading a body.

The authenticated data of each body is the batch's schema version, key ID, realm, source version and recording epoch, with the item's type, obligation ID, group ID and clear fields.
So the other cluster rejects an item whose body or clear fields were changed, or that was moved to a batch of another realm or key, and it compares the decrypted fields with the clear ones.
It leaves out the batch ID, the source cluster, the time and the item's position, because the proxy rebuilds batches by design, when it drops superseded items or sends a sign-out back to the cluster it came from, and it is trusted with the order.

The other cluster decrypts every item before it applies any, so a batch with one bad item applies nothing, and is rejected with the key ID and the item's index.
The key ID is a one-way function of the key, an HMAC with a fixed label, so it names the key without revealing it.

## Sleeping and recording

The operator sets one capture state, `SLEEPING` or `RECORDING`, for both clusters through the controller, which commits it as a decision in the database of the cluster that serves users before it applies it.

```mermaid
sequenceDiagram
    participant Operator
    participant Controller
    participant Node1 as BLUE node 1
    participant Db as BLUE database
    participant Node2 as BLUE node 2
    Operator->>Controller: POST /q/switchyard/capture RECORDING
    Controller->>Controller: write the proposal to the state file
    Controller->>Node1: POST decision RECORDING
    Node1->>Db: commit the decision in SWITCHYARD_STATE
    Node1-->>Node2: cluster notification
    Node2->>Db: read the decision
    Node1-->>Controller: committed
    Controller->>Controller: write the state file and publish it to the proxies
    loop every capture refresh interval
        Node2->>Db: read the decision
    end
```

- **The stored decision**: the cluster keeps its capture state, its route and the drain in the one row of `SWITCHYARD_STATE`, which the controller writes through the extension's decision endpoint, `/realms/master/switchyard/decision`, with the shared secret, see [Recording epochs and decisions](#recording-epochs-and-decisions).
  Without a committed decision, a node sleeps, so a new installation sleeps until the operator wakes it.
- **The notification and the refresh**: the node that commits a decision tells the other nodes of its cluster with a cluster event, and each reads the row again in a transaction of its own.
  Each node also reads the row at startup, before Keycloak serves requests, and every capture refresh interval, because a node that starts during a change can read the old row and join after the notification, and a cluster event can be lost in a network split.
- **The gate**: each node keeps its state in one field, and every capture entry point, the event listener, the wrapped user provider, user models and federated storage, the single-use and revoked-token stores, the listener on the session rows and the resync endpoint, returns at once while it sleeps.
  A sleeping node takes no lock, reads nothing and sends no batches, but still applies the batches it receives.
  With Keycloak's metrics on, the entry points of a sleeping node instead record the key of each change in the request's context, as while recording, but read no snapshot, row or user; the commit merges the keys and counts the items per type, without the race guard, the cipher or a send, see [Metrics](#metrics).
- **The node report**: each node also reports to the proxy on its own thread, also while it sleeps: at startup, after each change of its capture state, after each change of its Infinispan view and after each refresh, coalescing requests that arrive while one is sent.
  The report carries the node's name from Keycloak's node info, the view and cluster name of its Infinispan transport, and the cache clusters whose nodes announce themselves in the `JGROUPS_PING` table of the node's database within the last minute, the staleness timeout of `KEYCLOAK_JDBC_PING2`.
  Keycloak before 26.7 records no time in that table and a node without a transport has no view, so such a node reports only its own cache cluster or none.
  It also carries the facts a preflight checks: the versions, the encryption key's ID, the dispatch timeout, the providers of each SPI that Switchyard wraps and those whose default is not Switchyard's wrapper.
  Within one process incarnation, the controller orders reports by the sequence of the reports that process sent, so clock adjustments do not prevent fresh reports from replacing older state; duplicates and lower sequences do not refresh liveness.
  Across incarnations or without incarnation metadata, it retains timestamp ordering and never compares the sequences of different processes.
  At orderly shutdown the extension stops new reporter and relay work, waits up to one second for both workers together, and attempts a marked departure from its cached report, using the same five-second timeout as a report.
  The proxy removes only the report of that process, identified by its incarnation; a missing departure or an earlier report arriving later leaves the existing silent-node rules as the fallback.
  This is a best-effort status signal, not a barrier for Keycloak requests or a guarantee that every earlier report has finished.
  The controller's answer names the current incarnation of the queue toward the other cluster, and whether that cluster is ready and its direction idle, which the [outbox](#outcomes-and-queue-incarnations) acts on.
- **The preflight endpoint**: the facts that the cluster's database holds come from the extension's preflight endpoint on request, in a transaction that it rolls back, rather than in every report.
  Per realm, it reads whether user-managed access is allowed and, through Keycloak's workflow provider bound to that realm, the enabled workflows with a step whose `after` is a positive duration, a `schedule.after`, or rows in `WORKFLOW_STATE`; the vendor and version come from the JDBC metadata.
- **The controller**: it reads each cluster's capture report on every readiness check, and refuses a request that starts a switch unless both clusters record.

### Recording epochs and decisions

A wake starts a recording epoch, a fresh ID that names one recording cycle; every obligation, group, receipt and batch carries it, and a sleep ends it. <!-- R-CAP-27, R-CAP-28 -->
The controller decides the capture state and the routing, and the clusters store each decision, so a restarted controller finds out from them which cluster serves and which epoch runs. <!-- R-PRX-157, R-PRX-158 -->

- **Committing a decision**: before the controller publishes a change of the mode, the capture state, the route or the drain, it writes the proposal to its state file, commits the decision at its site, writes the state file again and publishes it to the proxies, and then copies the decision to the other cluster on a best-effort basis. <!-- D-360, R-PRX-161 -->
  The site is the serving cluster for a wake and a sleep, the drained-to cluster for a drain, and the cluster it returns to for a cancel.
  Each decision has a generation that only grows, and a cluster refuses one whose generation is lower than the one it stores.
  When the controller cannot tell whether a commit took effect, it changes nothing more until it has fenced that generation on the cluster and read it in the same transaction, through `/realms/master/switchyard/decision/fence`. <!-- R-PRX-163 -->
  The fence makes the cluster refuse the commit should it still arrive, so a commit delayed in the network cannot take effect after the controller gave it up.
- **The epoch**: only the serving cluster adopts the epoch of a wake; a copy stores the generation, the route and the drain, but never starts an epoch, and a wake is never copied.
  The other cluster records the epoch only by starting on a clone of the serving cluster's database, which carries the row.
  A sleep clears the epoch, the active source and the clone-ready marker, and ends a running epoch only when it names that epoch, so a delayed sleep of an earlier cycle changes nothing. <!-- R-CAP-32 -->
  A decision that starts or ends an epoch locks every stripe of `SWITCHYARD_EPOCH_GUARD`, so no apply that checked the old epoch still runs.
- **Ended cycles**: after a decision changes the epoch, at startup and regularly, the nodes delete the groups, cuts and receipts of ended epochs, dead letters included, so the next wake starts with an empty outbox. <!-- R-SPI-85 -->
- **The controller's start**: it decides the route from its state file and fresh reads of both clusters' decisions, never from the configured colour or a queue, and until then publishes only the freeze, so an established proxy keeps its last route and a new one stays unready. <!-- R-PRX-158, R-PRX-100 -->
  A cluster that still records an epoch that has ended, for example one that was down during the sleep, gets a sleep for that epoch, which it stores only while it records that epoch. <!-- R-CAP-32 -->
- **Recording on a node**: a node confirms an epoch in its node report only once no transaction is left that started before it learned the epoch and might not record, and its startup has completed. <!-- R-CAP-31 -->

### The clone-ready marker

A clone must hold every change that its source recorded no obligation for, so the controller marks the source's database ready to clone only once no such change can still commit. <!-- R-CAP-26, R-CAP-31 -->

1. Every known node of the serving cluster confirms the epoch in its node report.
2. The controller asks the extension's clone barrier, `/realms/master/switchyard/clone-barrier`: on PostgreSQL it stores the current transaction ID, and opens once no older transaction is in progress, so every transaction that started before the nodes recorded has ended; on other databases it does not wait, and the marker is unverified. <!-- R-DOC-66 -->
3. The controller checks the nodes' confirmations again, and writes a fresh marker for the epoch to `SWITCHYARD_STATE` through `/realms/master/switchyard/clone-marker`.

A clone taken after the marker carries it, and a standby never creates a marker of its own.
The controller delivers to a cluster only once it records the epoch with its source's marker, and the apply answers `409` with `epoch_not_active` otherwise, so a clone taken too early receives nothing and the operator clones again. <!-- R-ING-6 -->

A clone also carries its source's outbox.
At startup, before the apply accepts a batch, each node turns every obligation of another source, dead letters included, into a receipt, and deletes it with its group, owners and cuts, in one transaction. <!-- R-SPI-105 -->
So the clone neither sends the original's work nor applies it a second time when the original delivers it.

## The controller's state

The controller keeps its mode, the desired capture state, the chosen route and known proxy membership in a state file in a directory of its own, which an operator mounts from a persistent volume, and its decisions also in the clusters' databases, see [Recording epochs and decisions](#recording-epochs-and-decisions).
It writes a temporary file in that directory, syncs it to disk and renames it over the old file before it acts on a change, so a restarted controller retains the mode the operator last chose.
The queue and the `seqId` counter stay in memory, and a graceful stop logs the batches it discards.
The [spill](#the-spill-of-the-queue) only saves memory: the controller empties its files when it starts, so a restart still loses the queue, but no change, as the clusters send its changes again.
Each start begins a new incarnation of the queues, and the sources send again every change that the lost queue held, as their outboxes keep it until its outcome, see [Outcomes and queue incarnations](#outcomes-and-queue-incarnations), an administrator's resync included. <!-- R-DLV-30 -->
With the [direct route](#the-direct-route) in a steady mode, the nodes send nothing to the controller, so its queue stays empty, and a restart loses no change.

## The indexes of the queue

The queue keeps its batches in memory in indexes, so each operation costs O(1) or O(log n) with tens of thousands of batches queued. <!-- R-PRX-91 -->
Every batch is in a chain, ordered by `seqId`, for each of its hold keys, and a batch is ready when it heads the chains of all its ordering keys; the claim takes the lowest ready `seqId` from a set of these.
A batch in its retry delay waits in a separate map until the delay passes, and the counts, the oldest batch and the sign-out rules read their own indexes, not the queue.
A batch leaves the queue in one place, which updates every index.
Each batch has a future that completes when it ends, and the [hold](#the-hold) waits on the future of the last batch that names its keys, so an end releases it and nothing polls.
One lock guards both queues, as each step under it is short.

## The spill of the queue

The queue of the cluster that serves no traffic can grow for hours, for example while an operator builds that cluster from a clone, so beyond `switchyard.queue.memory-size` the controller writes its batches to files in `switchyard.queue.spill-directory`, up to `switchyard.queue.max-size` for memory and files together.
The serving cluster's queue never spills, and neither queue spills while draining, so at most one cluster spills, and a cutover waits until the spill is read back.
The files are scratch space and not a store: the controller deletes them when it starts, so they need no format that survives a version and no recovery.

### Inside the store

The spill is part of the store, as a source that refills memory, not a second store. <!-- D-222 -->
The claims, the rules on sign-outs and the accounting work only on batches in memory, as before.
Once a batch for a target goes to the spill, every later batch for that target follows it until the spill is read back, so memory holds the lowest `seqId`s and no batch passes another.
The ingest decides per batch whether its target may spill, from the mode and the options, and the store assigns the `seqId` and hands the batch to the target's writer under its lock. <!-- D-223 -->
The controller answers the extension once the batch is handed over, without waiting for the write, so a slow disk stays out of the extension's request path; at most 10,000 batches wait for a writer, and the controller rejects further ones as for a full queue.

### Threads and files

Each target has a writer thread and a reader thread of its own, `switchyard-spill-writer-<cluster>` and `switchyard-spill-reader-<cluster>`, apart from Vert.x's event loop and its worker pool, because a write to a file can block on the disk. <!-- D-224 -->
The writer appends each batch as one record, in `seqId` order, without forcing it to disk; a failed write cuts the file back to its last complete record and fails that batch alone.
It writes segments `spill-<cluster>-<n>.seg` of 64 MiB, and opens the next one before the current one is full, so no write waits for a file's creation.
The limit counts what the spill takes on disk: each spilled batch as its record, the records read back from a segment not yet deleted, and the files not yet deleted of a spill that has ended.
A segment's bytes stay in the count until its file is deleted: when a delete fails, the writer retries it at each rollover and logs one `WARN` line per segment.
While a target may spill, the admission keeps room for one batch of the largest size, 16 MiB, and the reader refills memory only while the count plus the next record stays within `switchyard.queue.max-size`, so the read-back never passes the limit. <!-- D-273 -->
The writer checks the limit again with the record it has serialised, which can be larger than the batch the extension sent, and fails the write rather than pass it, so the files never take more than `switchyard.queue.max-size`. <!-- D-233 -->
The reader refills memory, in `seqId` order, once memory falls below half `switchyard.queue.memory-size`, deletes each segment it has read to its end, and switches the target back to memory when it has read everything written.

<!-- markdownlint-disable-next-line MD033 -->
<a id="what-the-proxy-keeps-of-the-spill"></a>

### What the controller keeps of the spill

The controller keeps a summary of a target's spill in memory, not data per spilled batch, so its heap does not grow with the number of spilled batches: the number and the bytes of the batches not yet read back, the `seqId`, size and time of acceptance of the first record not yet read back, and of the record after it while the writer has just written it. <!-- R-PRX-106 D-279 -->
The status, the oldest batch's age, a purge's count and `seqId` range and the shutdown's report, which logs one line per cluster, take their numbers from the summary, the queue's counters and ends, and the batches that wait for the writer, which are in memory already and counted.
After the reader has read a record, it reads the next record's header, outside the store's lock, and under the lock makes it the first record not yet read back; a record that the writer wrote after that read is the one the writer kept as the second unread record.
The reader checks that each record it reads is the first one not yet read back, and loses the spill as for an unreadable record otherwise.

A record is a header in clear, followed by a nonce, the batch's trace context and JSON encrypted with AES-256-GCM, and the tag, so it adds 64 bytes and the trace context to the JSON.
The header holds the batch's `seqId`, its size, the time the controller accepted it and the length of the rest. <!-- D-280 -->
The key is random, generated when the controller starts and kept only in its memory; the nonce is a random prefix and a counter that both targets share, so no nonce repeats under the key. <!-- D-225 -->
The whole header is the associated data, so a record cannot be swapped for another, and a changed size or time fails the authentication.
The items' bodies are encrypted end to end already; the second encryption covers the fields in clear, such as the user and session IDs.
A record that cannot be read, decrypted or parsed latches a fault on the target's queue: the controller stops delivering to that target, keeps its batches and its spill files, still accepts batches up to the queue's limit, and shows the fault in the status until it restarts. <!-- R-PRX-80 -->
A refused or failed write to the spill returns its attempts to the source for another send, while an expired or failed delivery makes them [dead letters](#dead-letters) at the source.

### Behind its spill

A cluster is behind its spill from its first spilled batch until it has taken the last one, which the store tells from the last spilled `seqId` and the first one still open. <!-- D-226 -->
Until then, the cluster's database lacks changes of the serving cluster, so a snapshot that it sends, read from that database, may undo a newer change waiting in its spill.
While the controller routes no traffic to such a cluster, it decides on each batch from it by the [kind of each item](#kinds-of-items): <!-- R-PRX-164 -->

- a batch of terminal and append-only items only goes to the serving cluster as usual, and its sign-outs, revoked grants, used single-use records and deleted users also go back to the cluster that sent them, behind its spill, as while draining;
- a batch that holds a state snapshot, a new or changed single-use record or an item type that the controller does not know is refused whole with `503` and the code `BEHIND_SPILL`, before anything changes.

The source's outbox keeps a refused batch and sends it again with the backoff of any failure. <!-- R-SPI-120 -->
Its nodes count the controller as not ready until it answers a batch without that code, so the wait does not count towards the outbox's retry time.
Once the cluster has caught up, the send reads the current state, which then holds the changes of both clusters, as for any recorded change.
A single-use record's put and removal are sealed, so the outbox keeps their order: it sends no group of a single-use key while an earlier group of the same key is pending, reserved or in flight, and never both in one request. <!-- R-SPI-121 -->
A cutover waits until no cluster spills.

## Routing

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The proxy marks the `AUTH_SESSION_ID` cookie and the authorization code with the cluster that issued them, and while draining routes a request with a marker to that cluster.
While Switchyard sleeps, it adds no markers but still strips them, so the cookies and codes that Keycloak sees and issues stay unchanged once the proxy is gone.
Every other request follows the mode, and works on either cluster because its state is replicated.

### The steps of a switch

An operator requests `GREEN` or `BLUE`, never a draining mode.
A request for the other cluster's mode starts with the entry step: the mode stays, and the controller delivers each new batch for the drained-to cluster before it answers.
With the [direct route](#the-direct-route), the entry step first hands the nodes over to the controller: it commits the route `proxy` on both clusters and waits until every capture record and live node reports that route, so that every later change of either cluster passes through the queue that the [hold](#the-hold) reads, or refuses with `ROUTE_NOT_PROXY`; the outboxes need not be empty.
Then each source takes a [cut](#the-cut-of-a-switch) of its outbox, and the request waits, without blocking, until the controller's queue has accepted both cuts, and then until the batches queued for the drained-to cluster are applied or failed.
Under load the queue is rarely empty, but once new batches are delivered before the answer it only shrinks, so the wait ends.
A batch accepted more than 10 seconds before the request, or a cut or queue not settled within 10 seconds, refuses the request and the mode stays; only the drain is a mode, so the entry step is not in the state file, and a restarted controller repeats its checks on the next request.
Then the request starts the drain: the controller writes the draining mode and the end of the drain, the drain's deadline, to its state file, and proxies apply it and route as the table says until the deadline.
A new request for the same mode moves the deadline to its own drain time, so a drain time of `0s` ends the drain at once, and a request for the mode the switch left returns to it at once.
A controller that restarts during a drain resumes it with the stored deadline, or goes on to the closing step when the deadline has passed.
A proxy learns the remaining time from the controller and keeps a local countdown if it loses contact.

When the deadline has passed, each proxy sends nothing more to the drained-from cluster, not even a request with a marker for it, and keeps the [hold](#the-hold).
The controller waits for every known proxy to acknowledge the closing state and report its in-flight count, or be safely gone, and for the drained-to cluster to be ready and, unless the switch is forced, its queue to empty.
Then it waits for the [cut](#the-cut-of-a-switch) of the drained-from cluster, which neither `force` nor the deadline skips.
It waits for nonzero reported counts only until `switchyard.hold.timeout` after the drain deadline, `2s` by default, and warns if it switches with a nonzero count.
The count is the proxy's last report and can include a request that has already finished.
An unchanged long poll ends after one second during draining or closing, and after 10 seconds in a stable mode, so the next poll brings fresh in-flight counts and status counters.
The controller then switches to the new mode and restores the chosen route.
For the direct route, it keeps delivery before the answer without a gap through the route handover, bounded by the forward timeout.
The controller commits the steady decision on the new cluster before it writes its state file.

Keycloak answers a request only after its change and obligations have committed, so the closing cut holds the changes of every request that has finished, and once the queue has accepted the cut and delivered its batches, they are applied.
With a drain long enough for ordinary requests to finish, requests to the old cluster near its end are mostly login-flow continuations, marked code exchanges and logout confirmations.
An unusually long request routed before the drain can still be running too.
Each proxy counts a request at the moment it routes it, but one still running after the bounded wait can write after the switch, and its batch can overwrite a newer change on the new cluster.
A disconnected request can also continue in Keycloak after it is no longer counted.

When the controller stops, Quarkus announces the shutdown delay before it waits for requests, and the controller answers every pending long poll at once and each new poll immediately.
Each answer carries the desired state as usual and `controllerShuttingDown: true`, which every answer of a running controller carries as `false`; a missing or non-boolean value is an invalid state.
The proxy applies the state first and acknowledges it in its next poll, which it sends about five seconds later with the usual jitter, so a stopping controller holds no poll and the controller's public requests are not affected.
A poll that arrives while the controller wakes the others is either woken or answered at once, never held.

A public proxy that stops uses one monotonic deadline for Quarkus's request wait and its departure.
When Quarkus announces the shutdown delay, the proxy records the time and adds the effective delay and timeout; it does not wait or call the controller in that callback, and it keeps polling and applying state while Quarkus waits for requests.
Quarkus fires the shutdown event after the delay and the wait for requests, and the proxy then gives the departure the time left of the deadline, at most 20 seconds, with saturating arithmetic.
Without a recorded time (the callback is unavailable), with the timeout disabled or nonpositive, or with the deadline passed, it sends no departure and does not wait; a disabled or nonpositive delay counts as no delay.
The proxy fixes that capped deadline once when it starts the stop, and logging, creating the client, cancelling, every attempt and the proxy's own wait for the result all calculate the time left against it, so none of them restarts the budget; the departure call is assumed not to block.
A confirmation that is processed after the deadline counts as unconfirmed.
A late success or a late settlement of the cancelled call, after the deadline passed, does not confirm and starts no attempt, also when the deadline timer has not run yet.
The departure cancels a scheduled retry of a poll and the poll in flight, waits for that cancellation to settle, and then retries the call about every second, so it does not wait for the poll's retry delay.
Cancelling is local: the transport settles it at once and the controller may still process the request that was sent.
Everything inside the budget counts, including the wait for a cancellation that does not settle, each call's timeouts and the pauses, and a call that completes after the budget is ignored.
The retries keep the incarnation and registration checks, so a departure of a replaced incarnation is refused and does not close its replacement, and a permanent refusal ends the wait at once.
A timed-out call may have reached the controller, so an unconfirmed departure does not prove that the controller did not record it.

### The cut of a switch

A change of the drained-from cluster delivered after the switch would carry its state over newer changes of the new one, so a switch waits until the controller's queue has accepted what each source's outbox held when the switch began.
Waiting for empty outboxes would never end under load, so each source takes a fixed cut instead, through the extension's `/realms/master/switchyard/cut`: one statement copies the IDs of the source's outstanding obligations of the epoch into `SWITCHYARD_CUT_MEMBER`, and changes recorded after it do not hold the switch.
The controller reads the serving cluster's cut page by page against the current incarnation of the queue that the source sends to.
A member blocks while its obligation still exists and its group is not accepted by that incarnation: a pending or parked group, a dead letter, a group accepted by an earlier incarnation, or an attempt in flight that the queue has not admitted.
The cluster that is not serving is the one the switch goes to, and its changes must not cross the switch, so the controller reads its cut without an incarnation: a member blocks until its obligation is applied or superseded, even when the queue has accepted it. <!-- R-PRX-156 -->

- **At the entry step**, both sources take a cut in parallel, and the controller waits for them within the entry step's 10 seconds. <!-- R-PRX-162 -->
  It refuses the switch with `BACKLOG_TOO_LARGE` when a source holds more outstanding obligations, dead letters included, than `switchyard.drain.max-backlog`, which it checks from the capture reports before any node leaves the direct route and again with the cut, `FAILURE_NOT_ACKNOWLEDGED` while a source has not settled a failure that the controller reported, `OUTBOX_NOT_ACCEPTED` when a member still blocks after 10 seconds, `QUEUE_CHANGED` when the queue's incarnation changes, and `CLUSTER_NOT_RECORDING` or `CLUSTER_NOT_READY` when a source does not record the epoch or does not answer.
  A forced switch skips the backlog limit and the wait for blockers, and keeps the blockers it passed in the status's `forcedCutover`, but never the checks of the epoch, the answers and the failures.
- **At the closing step**, after every proxy acknowledged it and the requests to the drained-from cluster ended, the controller takes one more cut of the drained-from cluster, without the backlog limit, and waits until the target's queue has accepted it.
  The status shows `OUTBOX_UNSETTLED` and what it waits for under `cutover.closingCheck`; neither `force` nor the drain's deadline ends the wait, and returning to the mode the switch came from does.
  A delivery that keeps failing returns to its source as a dead letter, which holds the closing step until it is requeued and accepted.

The controller closes each cut as completed or invalidated when the step ends, and removing a dead letter invalidates every open cut, so the next check takes a new one. <!-- D-359 -->

### Protocol steps while draining

While draining, each protocol step goes to the cluster where it works:

| Step | Routed by | Works on the drained-to cluster because |
|---|---|---|
| Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker | routed to where it started |
| Authorization code redemption | code marker | routed to where it started |
| Refresh, revocation, introspection, user info, logout | mode | sessions are replicated |
| Device authorization: verification and polling | mode | the device and user code records are replicated |
| CIBA: callback and polling | mode | the request and result records are replicated |
| Pushed authorization request, then authorization | mode | the request record is replicated; the authorization request starts a browser flow on the drained-to cluster |
| SAML artifact resolution | mode | the artifact record and the client session note that holds the response are replicated |
| OIDC logout confirmation, shown for a logout without an ID token hint | `AUTH_SESSION_ID` marker | routed to where the logout started, which alone has the logout's authentication session <!-- D-183 --> |
| SAML single logout: the `LogoutResponse` of each application to the realm's SAML endpoint, with a `SAMLResponse` in the query or the form | `AUTH_SESSION_ID` marker | routed to where the logout started, which alone keeps the logout's authentication session; after the drain, the other cluster continues from the replicated state `LOGGING_OUT` of the user session, which with sessions only in memory stays where the logout started, and a front-channel logout that outlasts the drain then fails at its next application <!-- L-34, D-182, D-184 --> |
| Action token link from an email | `AUTH_SESSION_ID` marker if the browser has one, otherwise mode | routed to where it started, or the token is signed with the shared keys and its single-use record is replicated; a token bound to a login that only the other cluster has starts a new flow, or fails for an identity provider account link <!-- L-16 --> |

### The hold

While draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy reads keys from the request, each as the extension names it in a batch's ordering or hold keys:

| Request | Keys it holds by |
|---|---|
| Any request with the `KEYCLOAK_IDENTITY` cookie | The user (`sub`) and the session (`sid`) of the cookie. |
| The token, revocation, introspection and logout endpoints | The user and the session of the `refresh_token`, `token` or `id_token_hint` parameter. |
| A request with `Authorization: Bearer` and a JWT of three parts | The user and the session of the token, so user info, the Account Console and custom REST endpoints are held. <!-- R-PRX-67 --> |
| A path below `/admin/realms/{realm}/`, `/admin/api/{realm}/` or `/realms/{realm}/scim/v2/` | The user of each pair of segments `users/{id}` or `Users/{id}`, and the session of `sessions/{id}`, so the admin API, the Admin Console's `ui-ext`, the admin API v2, SCIM and an extension's own endpoints are held without a list per endpoint. <!-- R-PRX-66, D-212 --> |
| A token request with a `device_code` | The hash of the device code's single-use record, as the extension names the record in a batch. <!-- R-PRX-64 --> |
| A token request with the CIBA grant | The realm: the store adds it to a batch's hold keys when the batch has a single-use record, as the poll's `auth_req_id` does not name the record that the extension captures. <!-- R-PRX-65, D-210 --> |

It reads them without checking signatures, because they only delay the request.
The proxy sends the keys to the controller, which waits for queued batches for that cluster and returns within the hold timeout.
The controller's hold waits for the end of the last such batch and asks again when it ends, as batches can end in any order, so it wakes on the event and not on a timer that checks the queue. <!-- R-PRX-91 -->
If the call times out or the proxy knows the controller is unreachable, the proxy forwards the request without waiting further.

## The freeze at the proxy

Switchyard replicates users, sessions and a few short-lived records, not the realm configuration, so while it records, the proxy refuses the writes it does not replicate. <!-- C-14, D-126 -->
The check runs first in the interceptor of the public listener, before the cutover's admission and [the hold](#the-hold), so a refused write never counts as a request in flight and never waits for a batch. <!-- D-193 -->
It looks only at `POST`, `PUT`, `PATCH` and `DELETE` under `/admin/` and `/realms/{realm}/`, which HTTP does not define as safe.

The proxy splits the path into segments in every form that Keycloak resolves, decoded before and after the split, without matrix parameters, empty and `.` segments, and with `..` resolved, as it does for the extension's paths.
It matches each form against the operator's rules and then the built-in rules, segment by segment, the first matching rule deciding; a write is frozen when any form is frozen, and unknown when any form is unknown and none is frozen. <!-- R-PRX-58, D-195 -->
The built-in rules are a YAML resource in the format of the operator's file, one set for every supported Keycloak version, because the proxy serves two versions at once. <!-- D-197 -->
Only SCIM's group membership needs the body: the proxy reads up to 1 MiB of a `PATCH` of a SCIM group, opens it when it changes only `members`, and sets the body back for Keycloak. <!-- D-198 -->

Without a state file, the controller does not know yet whether a cluster records, so it tells proxies to freeze as if Switchyard recorded until each cluster has answered or failed its first capture report, about one readiness interval, and then follows the capture state it adopted. <!-- R-PRX-100, D-270 -->
It waits for the first report and not for the adoption, which never ends before `GREEN` exists.
The controller's state readiness includes this initial freeze decision; a public proxy needs only its first applied controller configuration, not a separate freeze-readiness check.

A refusal answers from the interceptor without contacting a cluster, and keeps the connection open, so the admin console keeps its connection. <!-- D-204 -->
Its body holds a message and a reference: the first bytes of an HMAC of the rule's name or the unknown key, under a key the proxy draws at each start, so the log names the rule for the reference while the caller learns nothing about it. <!-- D-205 -->

The proxy enforces the freeze at its edge and not inside Keycloak, by wrapping the client, realm, role and group providers, for two reasons.
Keycloak writes structural data itself at runtime, such as a client's registered nodes, `notBefore`, a client secret's rotation and default roles, so a wrapper that rejects writes inside Keycloak's transactions would break logins and token requests.
And the proxy sees every request at one place, independent of Keycloak's internals, which change between versions; a provider wrapper would see only the writes of the providers it wraps, while an unknown endpoint at the proxy fails closed. <!-- D-126 -->
The price is that traffic which bypasses the proxy is not refused, so the preconditions send all traffic through it, and the operator makes each write that their rules open on both clusters.

## Tracing

With tracing enabled, each hop of a batch records an OpenTelemetry span and passes its context on in the W3C `traceparent` header:

```mermaid
flowchart LR
    request["Keycloak request<br/>(BLUE)"] --> dispatch["switchyard dispatch<br/>(extension on BLUE)"]
    dispatch -- "traceparent" --> ingest["switchyard ingest<br/>(controller)"]
    ingest --> deliver["switchyard deliver<br/>(controller, per attempt)"]
    deliver -- "traceparent" --> apply["switchyard apply<br/>(extension on GREEN)"]
```

The extension uses Keycloak's `TracingProvider`, so it follows Keycloak's `tracing-enabled` option and sampler: the dispatch span is a child of the request that committed the change, and the apply span a child of the span that Keycloak's HTTP server continued from the delivery.
The controller uses Quarkus' OpenTelemetry extension, keeps the ingest span's context with the queued batch, and starts each delivery attempt as a child of it, so a batch delivered minutes later still joins its trace.
A batch read back from the [spill](#the-spill-of-the-queue) takes that context from its record, so its delivery attempts join the trace of its ingest, even hours later. <!-- R-TRC-7 D-232 -->
The spans name the batch, never the users, sessions or single-use keys in it.

## Metrics

The extension registers its meters in Keycloak's Micrometer registry, which serves them with Keycloak's own on `:9000/metrics`.
One holder creates every meter once when the extension's factory starts, for the fixed sets of its tags, such as each item type in both capture states, so a capture hook only increments a meter it holds and looks up nothing by name.
When Keycloak's metrics are off, the holder is a no-op whose methods return at once, and a sleeping node returns at once from every capture entry point as before.
While recording, the commit counts the items of each batch, records the length of the JSON body it sends, which is what the controller counts against its queue's limit, and times the send; the race guard times the wait for its lock over all retries.

The controller exposes its state, cluster and queue meters, and each public proxy exposes its applied state, hold and write meters.
Quarkus' Micrometer extension serves each role's metrics on its management interface at `/q/metrics`, with the JVM's metrics but without those of the HTTP server, HTTP client and Vert.x, whose tags would carry the paths of the public traffic.

The replication lag is the time from the controller accepting a batch to its apply at the target, measured only for a fresh batch: one that found no batch of the same target waiting when the controller accepted it, that is, no queued batch that is neither in delivery nor sharing a key with one in delivery.
A batch that queues behind others, for example while the target is down, would measure the outage rather than the replication, so it counts in the queue's age instead.
The controller marks the batch when it stores it, and records the lag when the target answers its delivery, also when the ingestion waits for that apply while draining; the tag `draining` tells the two apart.

## Keycloak internals

This section is for Keycloak maintainers who judge which changes in Keycloak could break Switchyard, and for contributors who add a Keycloak version.
Switchyard uses Keycloak's provider interfaces where they suffice, and the internals below where they do not; each entry names the guard that catches a change across Keycloak versions. <!-- C-2 -->
The [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) propose the changes in Keycloak that would remove the need for an internal.

The guards are:

- **Build**: the extension compiles against the oldest supported Keycloak version, so a class or a signature that changes there fails the build.
- **Tests**: the end-to-end tests run every supported upgrade path every night, so a change in a newer version fails them; a daily workflow also runs them against Keycloak's nightly build; passing them does not make Keycloak 27 supported.
- **Probe**: the extension detects at runtime whether a class or a method exists, and falls back to what the older version does.
- **Startup line**: the extension logs an `ERROR` line at startup for unsupported or bypassed capture methods.
- **Fail open**: an error after the commit, on the way to the other cluster, is logged, and Keycloak's request completes; only a failure to store an obligation fails the commit, so no change commits unrecorded. <!-- C-5, R-SPI-108 -->

Inside Keycloak, the extension uses:

| Internal | What for | Guard |
|---|---|---|
| The JPA entities `UserEntity`, `FederatedUser` and `PersistentUserSessionEntity`, with pessimistic row locks that do not wait | The [race guard](#the-race-guard) locks the rows of a batch's users, of users without import and of sessions; Keycloak 26.6 reports a busy lock as `LockTimeoutException`, 26.8 as `PessimisticLockException`, and the extension accepts both. | Build; tests; a batch whose lock the extension cannot take in time stays in the outbox, which tries again. |
| The JPA entities of verifiable credentials, `UserVerifiableCredentialEntity`, `IssuedVerifiableCredentialEntity` and their federated forms, through Keycloak's entity manager and by reflection | The apply writes [verifiable credentials](#verifiable-credentials) with the source's IDs, which Keycloak's own methods would replace; the classes exist only from Keycloak 26.7. | Probe: older versions without this data need no repair; if the API exists but a class or method is missing or changed, the extension logs an `ERROR` line and neither sends nor applies verifiable credentials; tests. |
| `ParEndpoint.buildCacheKey(String, String)`, by reflection | Whether this version keeps pushed authorization requests under a key with the realm ID, as 26.8 does, so the apply translates the key. | Probe, which also detects a backport; tests on the path from 26.6 to 26.8. |
| The class `DefaultJWTAuthorizationGrantValidator`, by name, and the prefixes of the five JWT validators | Whether this version keys used client assertions and JWT authorization grants with the validator's prefix, as 26.7 does, so the apply translates the key. | Probe, which also detects a backport; tests on the path from 26.6 to 26.8. |
| The keys of the single-use store: the prefixes `code:` and `refreshLock:`, and the suffix `.revoked` | The extension skips authorization codes and refresh locks, and keeps revoked tokens in the single-use store on versions without `RevokedTokenProvider`. | Tests. |
| `RevokedTokenProvider`, compiled against a copy of the interface that the JAR leaves out | The wrapped revoked token store of Keycloak 26.7 and later. | Probe for the interface; tests. |
| The message `Maximum allowed refresh token reuse exceeded` of the `REFRESH_TOKEN` error event | Keycloak detaches the client session on a reused refresh token and reports it only with this error. <!-- KF-12 --> | Tests. |
| The built-in `EventType` constants and the public `name()` and `valueOf(String)` methods | Event capture compares built-in constants by identity, and stored-event capture and apply call the methods through cached reflection, so the extension can run with either an enum or an interface. | Probe and tests on both API shapes; an unknown type is skipped on apply, while an unexpected failure is reported. |
| The resource paths of admin events, such as `users/{id}/logout`, `users/{id}/consents/{client}` and `sessions/{id}`, and the `offline` field of a removed session's representation | The sign-outs, revoked grants and removed sessions that an administrator causes. <!-- KF-1, KF-5 --> | Tests. |
| `UserSessionPersisterProvider`, and the session provider loading a session from the database | The apply writes sessions with the source's start times through the persister and lets the session provider load them, which needs Keycloak's persistent sessions; the removal of a session reads its user from the stored row. | Tests; the operations guide asks to [keep online sessions in the database](operations.md#keep-online-sessions-in-the-database). |
| Hibernate's listener registry, `PostInsertEventListener`, `PostUpdateEventListener` and `PostDeleteEventListener`, and the entities `PersistentUserSessionEntity` and `PersistentClientSessionEntity` | The [listener on the session rows](#sessions-in-the-database) records every session that Keycloak writes, such as a logout's state, which raises no event. <!-- KF-17 --> | Tests on all versions; a failure fails the writer's flush, so the row never commits without its obligation. |
| Hibernate's `TransactionCompletionCallbacks` of the writer's session, with a before-completion and an after-completion callback | The [outbox](#obligations-and-groups) inserts the obligations after Keycloak's last flush on the writer's connection, and the live attempt starts after the commit. <!-- D-369 --> | Build; tests on all versions; a failed insert fails the commit. |
| `UserSessionModel` and `AuthenticatedClientSessionModel` implemented by detached models | The persister reads the replicated session from them. | Build; tests. |
| `UserSessionManager` | The apply revokes offline tokens and removes a client from an offline session as Keycloak does. | Build; tests. |
| `UserStoragePrivateUtil.userLocalStorage` and `UserManager.removeUser` | The apply and the snapshot read and write the user's local copy, past the user cache and the federation, and remove it with Keycloak's events. | Build; tests. |
| `UserCache.evict` with a detached user model | The apply evicts users without import, which have no stored model, from the user cache. <!-- KF-15 --> | Tests. |
| The Infinispan cache classes `UserCacheSession` and `InfinispanOrganizationProvider` | The apply invalidates the cached organization memberships of a user without import, with the cache keys of `InfinispanOrganizationProvider.registerMemberInvalidation`, which is not public; the keys are the same in 26.6 and 26.8. | Build; tests; skipped when the user cache is another class. |
| `JpaEntityProvider` with a Liquibase changelog, and Keycloak's own changelog run at startup | The extension's [tables](#the-tables), which Keycloak creates and upgrades with its own; the entities are outside the package `org.keycloak`, which Keycloak 26.6 and 26.7 do not scan for a provider's entities. <!-- D-367 --> | Build; tests on all versions. |
| Row locks that skip locked rows, `FOR NO KEY UPDATE SKIP LOCKED` on PostgreSQL, through Hibernate's lock timeout | The [outbox](#sending) claims due groups without waiting for rows that another node holds. | Tests on all versions. |
| PostgreSQL's `pg_current_xact_id()`, `pg_current_snapshot()` and `pg_stat_activity` | The [clone barrier](#the-clone-ready-marker) waits until every transaction older than the wake has ended. | Tests on PostgreSQL; on other databases the marker is stored unverified. <!-- R-DOC-66 --> |
| `ClearCacheEvent`, sent through `ClusterProvider` under the task key `switchyard-capture` | The notification of a capture change to the other nodes; Keycloak marshals cluster events with ProtoStream and offers no way to register a schema, and reuses `ClearCacheEvent` the same way. | Build; tests; a lost notification only delays the change until the capture refresh interval. |
| The Infinispan `Transport` of Keycloak's embedded cache manager, its view listener, and the `JGROUPS_PING` table with its `last_update` column of Keycloak 26.7 and later | The [node report](#sleeping-and-recording): the node's view and the cache clusters on its database. | Build; tests on both versions; without a transport or the column, the node reports only its own cache cluster, and a failed read logs at `DEBUG`. |
| A subclass of `JpaEventStoreProvider` | The wrapped event store, when the delegate is Keycloak's JPA store, because `JpaEventStoreProviderFactory` casts the store to that class to clear expired admin events. <!-- KF-14 --> | Build; tests. |
| The interfaces of `UserProvider`, `UserFederatedStorageProvider` and `UserModel`, and which of their methods write | The [dynamic proxies](#the-user-provider-and-its-user-models) implement every interface of the delegate, because Keycloak casts to interfaces such as `UserCredentialStore`, and rely on no Keycloak code casting a user model to a class. <!-- KF-16 --> | Startup line for a provider method in no list, which the tests check on both versions; every unlisted method of a user model counts as a write. |
| The order of provider factories | The wrappers have the order `100`, above Keycloak's highest, `1`, and delegate to the factory with the next highest order. | Startup line when Keycloak selects another provider, or finds none to wrap. |
| Provider factory dependencies and the `TimerProvider` | The listener closes before its dependencies, including the timer, so it can cancel its scheduled work and attempt a node departure. | Tests on both versions; the bounded wait does not assume that requests or workers have stopped. |
| `AdminRealmResourceProvider` and `AdminPermissionEvaluator` | The resync endpoint under the admin REST API, with Keycloak's check for `manage-users`. | Build; tests. |

The proxy uses no Keycloak class, but it relies on how Keycloak behaves on the wire:

| Behaviour | What for | Guard |
|---|---|---|
| The `AUTH_SESSION_ID` cookie and the `code` parameter of an authorization response | The proxy appends its cluster marker to them and strips it before it forwards a request. | Tests. |
| The paths of login flows, `/realms/{realm}/login-actions/` and `/realms/{realm}/broker/`, and of the token endpoints | The proxy routes a continued login by its marker, and holds token requests while draining. | Tests. |
| The `KEYCLOAK_IDENTITY` cookie and the tokens, with the claims `sub` and `sid` | The [hold](#the-hold) reads the user and the session from them, without checking signatures. | Tests; a payload it cannot read holds nothing. |
| The admin paths that name a user as `users/{id}` and a session as `sessions/{id}`, and the key of a device code's single-use record | The [hold](#the-hold) reads the user, the session and the record from them. | Tests; the recipe for a new Keycloak minor checks the admin API v2's paths. |
| The `X-Forwarded-*` headers in the form that Keycloak's Quarkus reads, with the address bare in `X-Forwarded-For` and the port within `X-Forwarded-Host` | The proxy sends them with `switchyard.proxy-headers=xforwarded`. | `XForwardedIT` in the extended tests. |
| How Keycloak resolves a path, with percent-encoded characters, dot segments, repeated slashes and path parameters | The proxy answers `404` to the extension's paths in every form that Keycloak resolves to them. | Tests. |
