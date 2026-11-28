# 024 Findings of the security review: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-279` and go into [decisions.md](../../decisions.md) once accepted.

## Spec changes

- `R-DLV-9`, `R-DLV-10` and `R-PRX-52`, restated after the plan's first draft: the shutdown's report counts the batches it discards per target instead of listing them (user input, `D-286`).
- `R-PRX-106`: the proxy keeps one summary per spill of a target, not one per spill file, as the reader needs no more (`D-279`); the requirement reads "a summary of the spill" instead of "a summary per spill file".
- `R-PRX-108`, `R-STA-26` and `R-DOC-52` restated, added after the plan's first draft from the maintainer's follow-up check of the proxy's other structures in memory (user input, `D-287` to `D-289`).

## Versions

Unchanged; no new dependency.
The record format of the spill changes (`D-280`); a restart discards the spill (`A-81`), so no proxy reads the records of another version.

## switchyard-common and switchyard-spi

Unchanged.

## switchyard-proxy

- **The spill's summary** (`R-PRX-106`, `D-279`), in `InMemoryEventStore`:
  - The record `Spilled` and the map `Spill.spilled` go; the hold keys in them were never read, as the hold uses the entry's keys and the read-back computes them from the batch.
  - `Spill` keeps `spilledCount` and `spilledBytes` for the batches handed to the writer and not yet read back, and `lastWrittenSeqId`.
  - `Spill` keeps the metadata of the first written record that is not read back, `head`, as `seqId`, size and time of acceptance, and of the record after it, `next`, only when the writer wrote it as the second unread record.
    The writer sets `head` when it writes a record while none is unread, and `next` when it writes one while exactly one is unread.
    The reader, after it read a record and before it takes the lock, peeks at the header of the record that follows; under the lock it sets `head` to what it peeked, or, when that record was written after the peek, to `next`, which the writer then set, and clears `next`.
  - `BatchWork` gains the time of acceptance; the batches handed to the writer and not yet written are in memory already and bounded by `MAX_HANDOFFS`.
  - The spill's first batch is `head` while a record is unread, otherwise the first `BatchWork` among the hand-offs; its last is the last `BatchWork`, otherwise `lastWrittenSeqId`.
    The stats' oldest batch and its age, the purge's range, the shutdown's report (`R-DLV-9`) and `readBackFits` take them from there, and the counts from the counters.
  - The read-back checks that the record it read is `head`, instead of looking it up in the map, and loses the spill (`R-PRX-80`) otherwise.
  - `pendingSeqIds` and `inFlightSeqIds` go from `SwitchyardEventStore` and `InMemoryEventStore` (`D-281`), as the shutdown's report no longer lists batches.
- **The record's header** (`D-280`), in `SpillCipher` and `SegmentFiles`: the header holds the `seqId`, the batch's size, its time of acceptance as seconds and nanoseconds, and the length of the rest; the header is the associated data of the encryption, so a changed header fails the authentication.
  The records of the key file carry size `0` and the epoch.
  `SegmentFiles.Reader.peek()` returns the next record's header without moving on, or nothing while that record is not completely written, across a segment's end as `next()` does.
- **Failed batches** (`R-STA-25`, `D-282`, `D-283`):
  - `Queue.failed` becomes a deque of at most 100 `FailedBatch` in the order they failed; adding one to a full deque drops the oldest and counts it in `failedOmitted`; `failedTotal` counts every failed batch since the start.
    The three places that fail a batch, `complete` with `FAILED`, `expire` and `writeFailed`, use one method for this.
  - `TargetStats` gains `failedOmitted`; `failed` is `failedTotal`.
  - `StatusResponse` gains `failedBatchesOmitted`.
    The verdict `FAILED_BATCHES` (`ManagementRoutes`), the advice (`Advice`, both uses) and the status page's problem note use the open count, the list's size plus `failedOmitted`; the status page's column `failed`, the timeline's counters and the metrics keep the total.
- **Clearing** (`R-PRX-107`, `D-285`): `SwitchyardEventStore.clearFailed(target)` empties the list and `failedOmitted` and returns the number cleared, the list's size plus `failedOmitted`.
  `ManagementRoutes` serves `POST /q/switchyard/queue/failed/clear` behind the bearer token, with the purge's body `{"target":…}`, the purge's refusals of a missing or unknown target, and the answer `200` `{"target":…,"cleared":…}`.
  It logs `INFO` `Clearing of failed batches by %s: target %s, %d failed batches cleared`, with the caller, the cluster and the number.
- **The shutdown's report** (`R-DLV-9`, `R-PRX-52`, `D-286`): `SwitchyardEventStore.spillReport` becomes `discardReport`, a record per target with the batches in memory, in delivery and spilled, their bytes, their `seqId` range, the time the oldest was queued and the parked keys, read under the lock from the counters, the queue's first and last entries and the spill's summary.
  `ShutdownReport` logs one `WARN` line per target from it and no line per batch; the line `Shutdown discarded %d batches; resync them through the cluster that sent them` goes, and so does its use of `BatchSummary` and the mapper.
- **The purge** (`R-PRX-37` restated): `purgeLocked` also clears the failed batches; `Purged` and `PurgeResponse` gain `failedBatches`, the number cleared, and the purge's log line names it.
- **The failed attempts** (`R-PRX-108`, `D-287`): the store's `Entry` counts the failed attempts of its batch; `release` adds one, and `QueuedBatch` carries the count, `failedAttempts`, so `Deliverer` computes the backoff from `failedAttempts + 1` and its map `attempts` goes.
  The count leaves with the entry on every way out, and a batch read back from the spill starts at zero, as a spilled batch was never sent.
- **The node reports** (`R-STA-26`, `D-288`): `NodeReports.put` runs the removal that `summary` runs now, for the reporting node's cluster, with the same rules: a silent node without a cache cluster while another node of its cluster reports; the silent nodes of a cache cluster that no reporting node's database lists; and a silent node that no reporting member's view of its cache cluster names.
  `summary` computes the same groups and skips the nodes those rules remove, without changing the map, so a status read between two reports shows what the next report would leave; the log line of a removal stays in `put`.
- **Test-only state** (`D-290`): `Ingestion` counts the batches under synchronous delivery per target instead of keeping their `seqId`s in a map, as `backlog` needs only the count; `synchronousSeqIds` goes.
  The count rises where the map gained an entry and falls once where it lost it, on the claim that did not happen or at the end of the attempt.
  `SwitchyardEventStore.hasOpen` goes, as only tests call it; they call `blocking(target, keys).isPresent()`.
- `InMemoryEventStoreReference`, the oracle of `EventStoreEquivalenceTest`, takes the failed list's bound, the clearing and the purge's clearing (`D-284`).

## switchyard-e2e and tests

No end-to-end test changes; the unit and component tests below cover the store and the endpoints.

- `SegmentFilesTest`: `peek()` returns the header of the next record, across a segment's end, and nothing for a record that is partly written; a changed size or time in a header fails the authentication.
- `SpillTest` (`R-PRX-106`):
  - while a target spills and reads back, the stats' counts, the oldest batch's `seqId` and age, and the purge's count and range equal those computed from the batches ingested and delivered;
  - the race of the peek: with a writer that a latch holds, the reader peeks before the next record is written and the writer writes it before the reader takes the lock, and `head` is that record;
  - the discard report shows the same count, range and age.
- `InMemoryEventStoreTest` (`R-STA-25`): 105 failed batches keep the latest 100 in the order they failed, with `failedOmitted` 5 and `failed` 105, from each of the three sources; `clearFailed` empties the list and the omitted count and keeps `failed`.
- `PurgeTest` (`R-PRX-37`): a purge clears the failed batches and reports their number.
- `ManagementLogTest` or a new `FailedClearTest` (`R-PRX-107`, `R-LOG-1`): the endpoint needs the token, refuses a missing or unknown target, answers the number cleared, logs the caller and the number; the verdict leaves `FAILED_BATCHES` after the clearing while `failed` stays.
- `AdviceTest`: cleared failed batches no longer advise a resync.
- `StatusTest`: `failedBatchesOmitted` appears and the verdict holds while only omitted batches are open.
- `ShutdownReportTest` (`R-DLV-9`, `R-PRX-52`): one line per target that counts the batches in memory, in delivery and spilled with their range, age and parked keys, and no line that names a batch, a user or a resync body.
- `FederatedUsersIT`: the restart's test checks that the shutdown line of `GREEN` counts the queued and the in-flight batch, and resyncs the user by its ID, as the remedy says.
- The tests that called `pendingSeqIds` or `inFlightSeqIds` (`D-281`): `PurgeTest`, `InMemoryEventStoreTest` and `DeliveryTest` check `open(target)` and `stats(target)` instead; `IngestionTest` counts the backlog from the stats; `EventStoreEquivalenceTest` tracks the `seqId`s it claimed, drops them on complete and release, and picks a batch in flight from them and a pending one from the rest of the oracle's `open`, both within `open`, as a purge, a logout or a sleep removes batches; it compares `open` and the stats, as it does already.
- `EventStoreEquivalenceTest`: its random steps include more than 100 failures and the clearing.
- The tests that called `synchronousSeqIds` or `hasOpen` (`D-290`): `IngestionTest`, `DeliveryTest` and `SpillTest` check `backlog` and `blocking` instead; `EventStoreEquivalenceTest` compares `blocking(…).isPresent()` and the oracle keeps its `hasOpen` as a method of its own.
- `DeliveryTest` (`R-PRX-108`): the backoff doubles with each failed attempt of a batch, from the count the claimed batch carries, and a new batch starts at the initial backoff; the review of `Deliverer`, which holds no map per batch.
- `InMemoryEventStoreTest` (`R-PRX-108`): `release` counts the failed attempts in the claimed batch, and a purge, a logout that empties the batch and a sleep leave no entry behind.
- `NodeReportsTest` (`R-STA-26`): a node that restarted under a new name and went silent is removed by the next report of its cluster without a call of `summary`; `summary` called twice in a row changes no report and returns the same.

## Documentation

- `docs/release-notes/0.3.0.md`: under Highlights, the endpoint that clears failed batches; under Fixes, the spill's memory per batch and the unbounded list of failed batches; under Upgrading, that the status lists at most 100 failed batches and adds `failedBatchesOmitted`, and that a shutdown logs one line per cluster with counts instead of a line with a resync body per batch.
- `docs/operations.md`: the heap's sizing from about 1.6 times `switchyard.queue.memory-size` per cluster plus 40 MB, about 290 MB for the queues with the defaults (`R-DOC-52` restated), and no longer growing with spilled batches; failed batches, their clearing and the purge's clearing in the section on failed dispatches and resync and in the runbook (`R-DOC-26`); the reset of the counters after a restart still holds; the resync after a proxy's shutdown follows the remedy of a crash, a new clone or a resync of the users who changed since the oldest batch, and the procedure no longer collects shutdown lines.
- `docs/reference.md`: the endpoint in the table of management endpoints; `failed`, `failedBatches` and `failedBatchesOmitted` in the status fields; the purge's answer with `failedBatches`; the shutdown's log line in the table of log lines.
- `docs/architecture.md`: the spill's summary, the header and the peek, in the section on the spill.
- `docs/threat-model.md`: `TM-6`, the proxy's memory, gains the bounds of the fixes, including the failed attempts and the node reports; the new endpoint is behind the same token as the purge, so no trust path changes.
- `.spec/known-limitations.md`: `L-4`, a graceful stop counts the lost batches per cluster instead of listing them.
- `docs/development/code-map.md`: unchanged, as no class is added, unless the test `FailedClearTest` is.
- `docs/release-notes/0.3.0.md` also names, under Fixes, the failed attempts and the node reports kept after their batch or node had gone, and under Upgrading the larger heap the guide now names.
- `.spec/capabilities/`: the closing task folds `R-PRX-37`, `R-PRX-106`, `R-PRX-107`, `R-PRX-108`, `R-DLV-9` and `R-DLV-10` into `queue-and-delivery.md`, `R-STA-25`, `R-STA-26` and `R-PRX-52` into `state-and-status.md`, `R-LOG-1` into `preflight-and-hardening.md` and `R-DOC-52` into `docs.md`, with the decisions that shaped them.

## Decisions

- **D-279** The spill keeps counters, the metadata of its first unread record and of the record after it when the writer wrote it second, and the reader peeks at the next record's header.
  Why: the counts, the oldest batch, the purge's range and the read-back's bound need only the first unread record and the totals; the record after it covers the one race, a record written between the reader's peek and its lock.
  Alternatives: a summary per segment, rejected as it still needs the first unread record within its segment and adds state; reading the next record ahead whole, rejected as it holds a batch of up to 16 MiB outside the queue's accounting; peeking under the lock, rejected as a slow disk would then block the ingestion; a bound on the number of spilled batches, rejected by the maintainer as a second limit to size.
- **D-280** A spill record's header carries the batch's size and its time of acceptance next to its `seqId`, in plain text and authenticated as the encryption's associated data.
  Why: the reader reads them without decrypting the record; they tell no more than the record's length and the file's times already do.
  Alternative: in the encrypted payload, rejected as the peek would then read and decrypt the whole record.
- **D-281** The store drops `pendingSeqIds` and `inFlightSeqIds`; so does the oracle `InMemoryEventStoreReference`, as the equivalence test tracks its claims itself.
  Why: no main code calls `pendingSeqIds`, and the shutdown's report, the only caller of `inFlightSeqIds`, no longer lists batches (`D-286`); the tests can check `open` and the stats instead, and listing the spilled batches needs the per-batch data that `R-PRX-106` removes or a read of the files (user input).
  Alternative: listing only the batches in memory and those handed to the writer, rejected as a partial list misleads its next caller.
- **D-282** The list of failed batches keeps the order in which they failed and drops the earliest failure when it is full.
  Why: "the latest" in `R-STA-25` are the latest to fail, and the proxy's log shows them in that order; the list was in `seqId` order before.
- **D-283** The verdict, the advice and the status page's problem note use the open failed batches, the list plus the omitted count; `failed`, the timeline's counters and the metrics keep counting every failed batch since the start.
  Why: once cleared, the batches are handled and should not keep the verdict, while the totals stay for the record.
- **D-284** The oracle of `EventStoreEquivalenceTest` takes the failed list's bound and its clearing.
  Why: they change what the store returns, not how it indexes, and the oracle compares behaviour (`D-261`).
- **D-285** The clearing of failed batches is not refused in any mode and answers `200` with `0` when nothing is open.
  Why: it changes no queue, delivery or route, only what the status reports.
- **D-286** The shutdown's report counts the batches it discards per target, those in memory as the spilled ones, and lists none.
  Why: a list needs the per-batch data that `R-PRX-106` removes for the spill, a full queue in memory would write tens of thousands of lines, and a crash loses the same batches without a line, so operators need the remedy of a crash anyway (user input).
  Alternative: a line with the resync body per batch in memory, as before, rejected by the maintainer; it gave an exact resync after a graceful stop only.
  Revisit if operators cannot find the users to resync after a graceful stop while `GREEN` serves.
- **D-287** The store's entry counts the failed attempts of its batch, and the claimed batch carries the count to the delivery.
  Why: the entry already leaves the queue on every way out, so the count needs no removal of its own; the delivery keeps the backoff's policy.
  Alternative: removing the delivery's map entry on the purge, the logout, the sleep and the lost spill, rejected as each new way out would need one more removal.
- **D-288** The node reports drop the reports of gone nodes when a report arrives, and the summary only reads.
  Why: nodes report at each capture refresh interval, so the removal runs often without a timer of its own, and a read that changes state surprises.
  Alternative: a timer that sweeps the reports, rejected as the reports already arrive at that pace; a cap on the reports, rejected as it could drop a live node's report.
- **D-289** The heap's sizing counts about 1.6 times `switchyard.queue.memory-size`, and the limit keeps counting the batches' JSON.
  Why: the JSON's size is known at ingestion and spilling, while the heap of the objects is an estimate that changes with the JVM and the batch's shape; measured with 20,000 refresh batches each, 1.31 times for batches of 2.5 KB and 1.57 times for 0.8 KB.
  Alternative: counting an estimate of the heap against the limit, rejected as it changes what operators sized as the queue's limit.
- **D-290** The proxy drops the state and the methods that only tests read: the map of batches under synchronous delivery becomes a count per target, and the store's `hasOpen` goes.
  Why: the same rule as `D-281`, found by a scan for main methods that only tests call (user input); the map was bounded by the batches in flight, so this simplifies, it fixes no growth.
  Kept: the extension's counters of failed dispatches and guard timeouts, which its debug log reads, and accessors and hooks of a line each.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-PRX-106` | `SpillTest`: exact counts, oldest batch and purge range while spilling and reading back, and the peek's race; `SegmentFilesTest`: the peek and the authenticated header; the review of `Spill`, which holds no collection that grows with spilled batches |
| `R-STA-25` | `InMemoryEventStoreTest`: the bound, the order, the omitted count and the total from each source; `StatusTest`: the field and the verdict; `AdviceTest`; `EventStoreEquivalenceTest` |
| `R-PRX-107` | `FailedClearTest`: the token, the refusals, the answer, the log line and the verdict after the clearing |
| `R-PRX-37` (restated) | `PurgeTest`: the purge clears and reports the failed batches; `ManagementLogTest`: the log line |
| `R-DLV-9`, `R-DLV-10`, `R-PRX-52` (restated) | `ShutdownReportTest`: the counts per target and no line per batch; `FederatedUsersIT`: the line counts the discarded batches and the resync by the user's ID restores the password on `GREEN` |
| `R-LOG-1` (restated) | `FailedClearTest`: the caller's address in the log line |
| `R-PRX-108` | `DeliveryTest`: the backoff from the carried count; `InMemoryEventStoreTest`: the count and no entry left after a purge, a logout or a sleep; the review of `Deliverer` |
| `R-STA-26` | `NodeReportsTest`: removal on a report, and a summary that changes nothing |
| `R-DOC-52` (restated) | The review of `docs/operations.md` against `D-289` |

## Risks

- The peek's race is subtle: a wrong `head` makes the read-back lose the spill at once (`R-PRX-80`), which is loud, but costs a new clone; the latch test in `SpillTest` forces the race, and the read-back's check of `head` catches any other mismatch.
- The header grows by 20 bytes per record, which the queue's maximum counts (`SpillCipher.OVERHEAD`); for refresh batches of 2 KB that is 1%.
- Operators who scripted the status's `failedBatches` as a complete list now find at most 100 there; the release notes and the reference say so, and the proxy's log keeps every failure with its resync body.
