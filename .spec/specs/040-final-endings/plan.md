# 040 Final endings: technical plan

Status: accepted; frozen.

This plan implements the [accepted specification](spec.md) within the rules of the [constitution](../../constitution.md).
The extensions decide what is final from their own outboxes; the controller only stores, orders and delivers, and passes releases through.

## Spec changes

The maintainer approved these changes while the plan was written; the last task moves them into the capability files with the spec's own.

Withdrawn, as the controller keeps no rule about what an item means and drops nothing:

- **R-PRX-84** (withdrawn) The controller drops no item, so a batch is never superseded as a whole, and the ingest answers only `202` with the outcome `queued`; the answer `applied` with `seqId` 0 goes.
- **R-PRX-26** (withdrawn) The status counts no dropped items.
- **R-PRX-93** (withdrawn) The queue keeps no index of logouts.
- **R-PRX-94** (withdrawn) No batch loses its last item in the queue.
- **R-LOG-9** (withdrawn) A `USER_DELETE` of the cluster that is not serving is an end like any other, which wins on both clusters (`R-APL-40`); the line warned of a deletion that rests on stale state, which depends on who deletes, not on the spill.
- The class `ItemKind` in `switchyard-common` goes with the rules that used it; `ClearFields` stays for `BatchSummary`, tracing and the encryption's authenticated data.

Restated:

- **R-DLV-30** (restated) as in 031, without the batches that the queue dropped.
- **R-PRX-41** (restated) as in 031, with the verbs store, order and deliver, without drop.
- **R-MET-10** (restated) as in 031, with the outcomes `accepted` and `rejected` of a received batch, without `superseded` and `refused`.
- **R-MET-25** (restated) as in 031, without the items of a cluster behind its spill, whose counter `R-MET-24` withdrew.
- **R-STA-13** (restated) as in 031, without the dropped items.
- **R-STA-23** (restated) as in 031, without whether a cluster is behind its spill: no rule acts on it any more, and the spilled batches already show what `BACKLOG_SPILLED` waits for.
- **R-PRX-156** (restated in the spec) the controller reads the cut of the cluster that is not serving without its incarnation and without matching in-flight attempts, so an update counts only once applied or settled; the serving cluster's cut keeps both.
- The state "behind its spill" goes, which supersedes `D-226` (`D-394`).

The apply's answer of success changes from `204` to `200` with a body, as `R-APL-42` lists attempts in it (`D-389`); `R-WIRE-19` covers it.

## Versions

Keycloak 26.6, 26.7 and 26.8 as in 031; no new dependency.
The schema change goes into `switchyard-changelog-1.xml`, which no release contains yet (0.6.0 is unreleased), as new change sets after the existing ones; the existing change sets stay unchanged.
`SwitchyardBatch.SCHEMA_VERSION` rises from 4 to 5, without compatibility for version 4 (no mixed versions within a recording epoch).

## Design

### Which cluster serves (resolves `A-104`)

The extension reads the serving cluster from the decision it stores (`CaptureSwitch.view()`): it serves when the decision's `destination` is its own cluster and the decision's epoch is the current one.
That holds for every kind of decision, as the controller builds every decision with the cluster that traffic goes to as its `destination`:

| Stored decision | `destination` | Serving |
|---|---|---|
| Initial, wake, sleep | the active cluster | the active cluster; while sleeping nothing replicates |
| Drain (`drainPhase` `DRAIN`) | the drain target | the drain target |
| Closing (`drainPhase` `CLOSING`) | the drain target | the drain target |
| Finished switch | the new cluster | the new cluster |
| Cancelled drain | the cluster traffic returns to | that cluster |

A switch's entry stores no decision, so it does not change the serving cluster, as the spec requires.
While a decision is copied to the second cluster after its commit at the first, both may consider themselves serving for that short time; their refusals then park updates on both sides, and the parked groups go again within a capture refresh interval once both store the decision (`R-SPI-122`); ends are never refused for that reason.

### Open sends and unknown outcomes (resolves `A-103`)

An attempt is an open send while its group is `IN_FLIGHT` or `QUEUED`, or while its retry fence lies in the future.
The retry fence of 031 already ends an unknown outcome: the attempt's `Switchyard-Apply-By` or `Switchyard-Accept-By` plus the clock-skew margin (`R-SPI-90`, `GroupDispatch.Settings.skewMillis`), so the deadline set by the source's clock and checked by the target's has the margin that preflight's `CLOCK_DIFFERS` bounds.
The direct route already sends `Switchyard-Apply-By` (`GroupDispatch`, `ReceiptGate` requires it), so nothing changes there.
When `QueueRecovery` sees a new incarnation of the controller, it gives each group that the old incarnation queued a retry fence of the time it saw the new incarnation plus `switchyard.delivery.request-timeout`, so the group stays an open send until then.

The source treats an answer as one of the target's extension only when it carries the header `Switchyard-Version` (which `ApplyResource.versioned` sets on every answer of the apply) and a JSON body with a code the source knows; on the proxy route the controller sets the same header on its own answers.
Anything else, such as a `502` or `504` of a load balancer, an HTML page, a timeout or a broken connection, is an unknown outcome.
An answer `409` with the code `apply_retry` (lock contention) stays a certain failure that retries, and only `409` with `CROSSING_CHANGE` is a refusal of 040: the source reads the code, never the status alone.

A group whose batch has only single-use items and an unknown outcome is marked so that its obligations are never released; their receipts stay until the epoch ends (`L-43`).

### Schema

New change sets in `switchyard-changelog-1.xml`, with `NCLOB` and no `BLOB` or `oid` columns:

- `SWITCHYARD_OUTBOX.SETTLE_ON_OUTCOME` (boolean, default false): `R-APL-42` and `R-SPI-123` mark an obligation with an open send that its outcome settles instead of retrying, unless it is a confirmation.
- `SWITCHYARD_DISPATCH.STATE` gains `PARKED`, with `DUE_AT` at the next send of `R-SPI-122`, and `SWITCHYARD_DISPATCH.NO_RELEASE` (boolean) for the single-use-only group with an unknown outcome.
- `SWITCHYARD_RECEIPT_LIST` (target side, `R-APL-42`): `EPOCH`, `SOURCE_CLUSTER`, `REALM_ID`, `OBLIGATION_ID` of the applied item, `ATTEMPT_ID` and `LISTED_OBLIGATION_ID` of the target's own attempt; primary key on all six, deleted with the receipt.
- `SWITCHYARD_LISTED_ATTEMPT` (source side, `R-APL-43`): `EPOCH`, `REALM_ID`, `ATTEMPT_ID`, `OBLIGATION_ID` of the other cluster's attempt, `SOURCE_CLUSTER` of the cluster that holds the row, `CONFIRMED_OBLIGATION_ID` of the own item it names, `OWNER_KEY`; primary key on `EPOCH`, `REALM_ID`, `ATTEMPT_ID`, `OBLIGATION_ID`, an index on `OBLIGATION_ID` for the release.
- `SWITCHYARD_RELEASE` (source side, `R-SPI-125`): `OBLIGATION_ID` (primary key), `SOURCE_CLUSTER` of the cluster that holds the row, `EPOCH`, `REALM_ID`, `RETIRED_AT`, `DUE_AT`, with an index on `SOURCE_CLUSTER`, `EPOCH`, `REALM_ID`, `DUE_AT` for the claim.
  `SOURCE_CLUSTER` on both lets the isolation of a clone (`R-SPI-105`) drop the rows of the original.
- `SWITCHYARD_KEY_STRIPE`: 256 rows that lock single-use keys (`D-390`).

`R-SPI-85` purges the new tables with the others when an epoch ends; `R-PRX-156`'s cut reads no new table.

### Refusals in the apply (`R-APL-40`, `R-APL-41`, `R-APL-43`)

`BatchApplier` checks the refusals after `Guard` took its locks and before `ReceiptGate` writes a receipt, and replaces `loggingOut()` (`R-APL-39`).
For each update of the batch it reads, in one query per batch, the target's own obligations through `SWITCHYARD_OWNER` joined with `SWITCHYARD_OUTBOX` and `SWITCHYARD_DISPATCH`:

- an end (`KIND` `SESSION_LOGOUT`, `USER_DELETE` or `SINGLE_USE_REMOVE`) that covers the update's entity, in any state, a dead letter included, refuses it (`end`);
- while the target serves, an update of the same entity that is not a dead letter refuses it (`serving`).

The owner keys of 031 suffice: a session's obligation also owns its user (`OwnerKeys`, container key), so a `USER_DELETE` is found through the user's key for a `SESSION_SYNC` of its sessions, and a `SINGLE_USE_REMOVE` through its key.
For a copy of a listed attempt, the apply reads `SWITCHYARD_LISTED_ATTEMPT` by the batch's attempt ID and obligation IDs (`listed`).
A refusal answers `409` with the code `CROSSING_CHANGE` and a body naming each refused update by obligation ID and, per update, the obligations or the confirmed item that refuse it; the batch changes nothing and stores no receipt.
A batch is never refused because of its ends.

### Settling and lists in the apply (`R-APL-42`)

After the batch's effects and in the same transaction, for each applied item the apply reads its own obligations of what the item replaces (the same join), then:

- deletes those without an open send, as settled, with their owner rows, and inserts their `SWITCHYARD_RELEASE` rows;
- sets `SETTLE_ON_OUTCOME` on those with an open send;
- makes the parked groups of the item's entity and of what it covers due at once (`R-SPI-122`);
- writes `SWITCHYARD_RECEIPT_LIST` rows for the attempts with an open send of its own updates of the item's entity and of what the item covers, under the item's receipt.

Ends of the target are never settled.
The answer of success becomes `200` with a JSON body listing, per item, its attempts (attempt ID and obligation ID); a copy that finds its receipt answers `200` with the stored list (`ReceiptGate.admit`).

### Single-use keys under the lock (`D-390`)

`Guard` does not lock single-use keys (`L-43`), so an apply could pass the check of `R-APL-40` while a local `SINGLE_USE_REMOVE` of the same key commits.
Both the apply's `Guard` and the writer that records a single-use item lock the row of `SWITCHYARD_KEY_STRIPE` chosen by a hash of the key, with `PESSIMISTIC_WRITE`; the writer takes it in Keycloak's transaction, the apply without waiting and with `Guard`'s retries.
With 256 stripes, unrelated keys rarely share a row.

### Settling at recording and holding back (`R-SPI-123`, `R-SPI-124`)

`WriterCapture` settles or marks, in the recording transaction, the transaction's own earlier obligations that an end or a `SINGLE_USE_PUT` replaces, with the same query as the apply.
`DispatchStore.blockedOwners` holds back a later update group while an obligation of an end that covers it is in the outbox, also as a dead letter, and no longer counts a parked group as blocking, except for a later group with the same single-use key (`R-SPI-76`, `R-SPI-121`); `outstanding` (`R-SPI-74`) skips parked groups.

### Returned batches at the source (`R-SPI-122`)

`GroupDispatch.outcome` gains the rank `returned`, for the direct answer `409 CROSSING_CHANGE` and for the outcome `returned` that `OutcomeResource` receives on the proxy route; both run one method under `Guard`'s locks of the batch's entities:

1. delete the batch's obligations marked `SETTLE_ON_OUTCOME`, as settled, and insert their releases;
2. move the obligations that the refusal does not name into a new group per part, keeping their group positions and so the order of `R-SPI-74`, due at once the first time and with the backoff of `R-SPI-80` after a further refusal (a counter on the group);
3. for each refused update that a stored list names without replacing it, or whose refusing items all have receipts here, make its group due with the backoff;
4. park the rest: state `PARKED`, `DUE_AT` now plus the capture refresh interval, `FAILED_SINCE` cleared so neither counts towards `outbox-max-retry-time`.

A parked group that comes due is claimed like any other, reads its snapshot again and goes as a new attempt.
A marked obligation whose outcome turns out unknown is settled when its fence passes, instead of being retried.

### Lists at the source (`R-APL-43`)

The confirmation's list reaches the source in the direct answer or, on the proxy route, in the outcome `confirmed` of `R-DLV-32`, which carries it from the target's answer through `OutcomeLedger`.
The source stores it in `SWITCHYARD_LISTED_ATTEMPT` under `Guard`'s locks of the item's entity, in the transaction that retires the item; `OutcomeResource` gains that lock.

### Releases (`R-SPI-125`, `R-APL-44`, `R-PRX-165`)

Every retirement inserts a `SWITCHYARD_RELEASE` row: a confirmation, settling or an administrator's removal.
The row's `DUE_AT` starts at the later of now and the group's `RETRY_FENCE`, as retiring deletes the dispatch row and with it the fence of an attempt whose outcome is unknown; a group with `NO_RELEASE` inserts no release rows.
One fence per group suffices: a group starts a new attempt only after the previous one's outcome is certain or its fence passed, which `failed`, `cancel`, `requeue` and `deadLettered` keep, so only the current attempt can be an open send.
Once per capture refresh interval a node claims the due rows of a realm, up to 100, that have no open send, no `NO_RELEASE` and no `SWITCHYARD_RECEIPT_LIST` row here naming an attempt of them, and sends them as one release by the route of the batches.
The claim reads the rows with `PESSIMISTIC_WRITE` and Hibernate's lock timeout `-2` (`SKIP LOCKED`), as `DispatchStore`'s claim of groups does, so nodes that claim at once skip each other's rows instead of waiting.
In the same short transaction it moves their `DUE_AT` forward by the request timeout and commits before the send, so no transaction stays open across the call, and the moved `DUE_AT` keeps another node from sending them meanwhile; a node that dies after the claim leaves rows that come due again after the timeout.
While a release was acknowledged and more rows are due, the node sends the next release at once, so releases keep pace with retirements; a failure ends the loop until the next interval.
On the direct route it calls `POST /realms/{realm}/switchyard/releases` of the other cluster; on the proxy route `POST /q/switchyard/releases` of the controller, which passes the body to the other cluster with the shared secret and answers with the other cluster's answer, storing nothing.
The target deletes the receipts, their lists and the `SWITCHYARD_LISTED_ATTEMPT` rows of the released obligations in one transaction, which 100 obligations keep short, and acknowledges after its commit; the source then deletes the release rows, or sets `DUE_AT` with the backoff of `R-SPI-80` on a failure.
A release in a node report was rejected (`D-391`).

### Readiness on the direct route (`R-SPI-126`)

A class `PeerReadiness` takes over the readiness that `Dispatcher` still gives `GroupDispatch` (`peerReached`, `peerProbed`, `readySince`) and gates every send of a batch or a release on the direct route: a node sends only while its last check of the other cluster succeeded and found it eligible.
A send that gets no answer of the other cluster's extension marks it not ready and schedules a check with the backoff of `R-SPI-80`.
`Dispatcher` stays the node's sender on both routes; its peer readiness and its `BEHIND_SPILL` handling go, with `R-SPI-120`.

### Controller

Removed from `InMemoryEventStore`: the behind-spill refusal, superseding and dropping, echoes, the logout index and their counters, `End.SUPERSEDED`, `Stored.supersededAll`, `Limits.sourceUnserved` and `behindSpill`; from `Ingestion` the `503 BEHIND_SPILL` path and the answer `applied` with `seqId` 0; `StatusCode.BEHIND_SPILL`, `Rejection.BEHIND_SPILL`; `TargetStats.echoedLogouts`, `behindSpill` and `behindSpillItems`; `QueueMetrics.BEHIND_SPILL_ITEMS` and the outcome `superseded`; `OutcomeLedger`'s `Disposition.SUPERSEDED` and the echo's exemption from slots; `ItemKind`.
`Deliverer` treats `409 CROSSING_CHANGE` from the target's extension as the outcome `returned` (`R-DLV-34`): the batch leaves the queue without a retry and its outcome travels as `R-DLV-32`'s negative outcomes do, with the names of the refusal; a `200` carries the list into the outcome `confirmed`.
`SwitchEntry` calls `SourceCut.page` without an incarnation and without matching in-flight attempts for the cluster that is not serving (`R-PRX-156`).
The status and its page show per cluster the parked groups, the age of the oldest, the receipts and the listed attempts from the node reports (`R-STA-49`), and drop `echoedLogouts` and `behindSpill`.

### Wire (`R-WIRE-19`)

- `SwitchyardBatch` already carries `attemptId`; `SCHEMA_VERSION` 5.
- A new `CrossingChange` (refused obligation ID, refusing obligation IDs, refusing confirmed item, reason `end`, `serving` or `listed`) in the `409` body and in `ObligationOutcomes.Failure`.
- A new `ApplyAnswer` with `listed` per item in the `200` body; `ObligationOutcomes.Attempt` gains `listed`.
- A new `Release` (source, realm, epoch, obligation IDs).

### Metrics (`R-MET-36`)

The extension's gauges `switchyard_parked_groups`, `switchyard_receipts`, `switchyard_listed_attempts`, read with the bounded counts of T-434, and counters `switchyard_crossing_refused_total` by `reason` and `type`, `switchyard_settled_total` by `cause` (`apply`, `local`) and `switchyard_released_total`.
The rules file warns on `switchyard_crossing_refused_total{reason="serving"}` (`R-MET-26`) and drops the alerts on items behind the spill; the dashboard drops that panel and shows the new gauges.

## Decisions

- **D-386** The serving cluster is the `destination` of the decision the extension stores, for every kind of decision.
  Why: the controller already builds every decision with the cluster traffic goes to, the drain target during a drain, so no new field is needed, and the entry stores no decision (resolves `A-104`).
  Alternatives rejected: a serving flag in the decision, which repeats the destination; asking the controller at apply time, which needs the controller on the direct route.
  Revisit: if a decision kind appears whose destination is not the cluster traffic goes to.
- **D-387** An unknown outcome ends at the retry fence of `R-SPI-90`; a controller's lost queue ends at its new incarnation seen plus the request timeout; a single-use-only batch is never released.
  Why: the fence already includes the clock-skew margin, so no second margin is needed; the source tells the target extension's answer by `Switchyard-Version` and a known code (resolves `A-103`).
  Alternatives rejected: a new margin of its own; trusting the status code alone, which a load balancer also sends.
  Revisit: if a proxy in front of Keycloak copies response headers into its own error pages.
- **D-388** Refusals, settling and lists live in `BatchApplier` and `ReceiptGate` under `Guard`, with one owner-key join per batch.
  Why: the locks already order the apply against local writers, and `SWITCHYARD_OWNER` already indexes obligations by entity.
  Alternatives rejected: a tombstone table of its own (rejected by the spec); a query per item, which multiplies round trips.
  Revisit: if the join shows in the apply's latency on PostgreSQL with 10 million obligations.
- **D-389** The apply answers `200` with a body for success instead of `204`.
  Why: the list of `R-APL-42` needs a body, and the source needs it in every answer to a copy.
  Alternatives rejected: a header with the list, which is bounded in size.
  Revisit: none.
- **D-390** Single-use keys lock one of 256 stripe rows in the apply and in the local writer.
  Why: without a lock an apply may miss a `SINGLE_USE_REMOVE` that commits meanwhile (`L-43`), and a stripe table bounds the rows.
  Alternatives rejected: locking the single-use row itself, which Keycloak stores in a cache, not a table; the epoch-guard stripes, which every recording transaction contends on already.
  Revisit: if contention on the stripes shows under load.
- **D-391** Releases go in calls of their own of up to 100 obligations, by the route of the batches, through the controller without storing them; each capture refresh interval starts a loop that sends the next call at once while more are due.
  Why: the node report reaches only the controller, not the other cluster on the direct route, and the controller needs no state for a release that its source repeats until acknowledged; at 50 items per second about 3,000 obligations retire per minute, so one call per interval would fall behind, while 100 per call keeps each of the target's transactions short (user input).
  Alternatives rejected: releases in the node report; releases piggy-backed on batches, which stop when no traffic flows; one larger call per interval, which falls behind at a high rate and holds long transactions on the target.
  Revisit: if releases lag behind retirements during long recordings.
- **D-392** A parked group is a state of `SWITCHYARD_DISPATCH`, due at the next refresh interval, and a split moves the unnamed obligations into new groups that keep their positions.
  Why: the claim already selects due groups, so the timer costs nothing extra.
  Alternatives rejected: a table of parked groups; retrying in the controller's lane (rejected by the spec).
  Revisit: none.
- **D-393** `Dispatcher`'s readiness moves to `PeerReadiness`, which gates every direct send on the last successful check.
  Why: `R-SPI-126`; one place decides whether a direct send of a batch or a release may go.
  Revisit: none.
- **D-394** The state "behind its spill" goes with its refusal, echoes, counter, alerts, log line and status flag.
  Why: no rule acts on it after 040; the spilled batches show what a switch waits for.
  Supersedes `D-226`.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-APL-40`, `R-APL-41`, `R-APL-43` | `CrossingRefusalTest`: each reason, dead letters, the serving rule on and off, never an end refused, no receipt on refusal; `CrossingRefusalIT` on PostgreSQL and H2: the owner join, the lock against a local end in progress, the single-use stripe |
| `R-APL-42`, `R-SPI-123` | `SettleTest`: settled without an open send, marked with one, ends kept, lists stored and repeated for a copy; `WriterCaptureTest` for settling at recording |
| `R-APL-44`, `R-SPI-125`, `R-PRX-165` | `ReleaseTest`: eligibility (open send, the fence carried into the release row after retirement, `NO_RELEASE`, receipt lists), batches of 100 and the loop while more are due, the claim across nodes with `SKIP LOCKED` and the moved due time, acknowledgement, unknown receipts; `ManagementRoutesTest` for the pass-through; `ReleaseIT` on PostgreSQL |
| `R-SPI-122`, `R-SPI-124`, `R-SPI-76`, `R-SPI-83` | `GroupDispatchTest`: settle, split, resend with backoff, park, wake by apply, refresh pace, no dead letter, no retry time; `DispatchStoreTest` for `blockedOwners` and `outstanding` |
| `R-SPI-126` | `PeerReadinessTest`: no send while the check fails, backoff, resume |
| `A-103`, `A-104` | `GroupDispatchTest` for unknown outcomes by header and code and the fence after a new incarnation; `ServingTest` for each decision kind |
| `R-DLV-34`, `R-DLV-5`, `R-DLV-26` | `DelivererTest`, `OutcomeLedgerTest`: `returned` leaves the lane, next batch goes |
| `R-PRX-156` | `SwitchEntryTest`, `SourceCutIT`: the cut of the cluster that is not serving without incarnation |
| Withdrawn controller rules | `InMemoryEventStoreTest`, `IngestionTest`: no drop, no echo, no `503`, only `queued` |
| `R-WIRE-19` | `WireContractTest` round trips of the new records |
| `R-STA-49`, `R-STA-23`, `R-STA-13` | `StatusResponseTest`, `StatusPageTest` |
| `R-MET-36`, `R-MET-10`, `R-MET-25`, `R-MET-26` | `ExtensionMetricsTest`, `QueueMetricsTest`, the dashboard and rules test of `R-TST-5` |
| `R-SPI-85` | `EpochCleanupTest` for the new tables |
| `R-TST-50`, `R-TST-51`, `R-TST-52` | `FinalEndingsIT` on both routes, with a controller restart, the spill, a drain and dead letters |
| `R-DOC-69`, `R-DOC-53`, `R-DOC-55` | review against the operations and architecture guides; `dev/ci.sh docs` |

## Documents to update

- `docs/operations.md`: what stays final, who wins, parked changes, dead letters of ends, receipts and releases; fold "While a cluster is behind its spill" into the writes of the cluster that is not serving.
- `docs/architecture.md`: refusals, settling, lists, releases, parked groups.
- `docs/reference.md`: `CROSSING_CHANGE`, the apply's `200` answer, the releases endpoints, the status fields, the metrics; remove `BEHIND_SPILL`, `behindSpill`, the dropped and echoed counters and the forwarded-delete log line.
- `docs/release-notes/0.6.0.md`, `docs/threat-model.md` (the release endpoints and their authentication), `examples/metrics/` (alerts and panel).
- `.spec/capabilities/` for every requirement above, `.spec/known-limitations.md` (close `L-56`, restate `L-41`, close `L-37`), `.spec/decisions.md` (revise `D-37`, `D-366`; supersede `D-55`, `D-381`, `D-226` and the echo of `D-46` and `D-221`), `.spec/roadmap.md`.

## Risks

- The owner join in every apply adds latency; `CrossingRefusalIT` measures it on PostgreSQL with a large outbox before the controller rules go.
- A copied decision leaves a short window in which both clusters serve; parked groups resolve it within a refresh interval, which `FinalEndingsIT` covers with a drain.
- Receipts grow while the other cluster is unavailable or a controller stays unreachable; the status and gauges show it, and the epoch's end removes them.
- The schema change edits an unreleased changelog; a database built from a snapshot of `main` needs a fresh epoch, as for any 0.6.0 snapshot.
