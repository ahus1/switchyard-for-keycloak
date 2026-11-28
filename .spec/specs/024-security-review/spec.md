# 024 Findings of the security review

Status: accepted.

## Goal

The security review that 023 deferred reported two findings, both of the proxy's memory; the maintainer checked each against the code and chose the fixes before this spec (user input).
This feature bounds the proxy's heap while it spills for hours, and lets an operator clear failed batches once they are handled, without a restart.

Personas: the operator, who sizes the proxy's heap from the operations guide and expects it to hold for a build of several hours, and the on-call SRE, who resyncs failed batches and needs the status to show what is still open.

## Findings, ranked

| Rank | Finding | Severity | Breaks | Requirements |
|---|---|---|---|---|
| 1 | The proxy keeps about 313 bytes on the heap for each spilled batch: its size, its time of acceptance and its hold keys, in an entry of a map. No limit counts them, and the heap sizing of the operations guide leaves them out, so a full spill of small batches can exhaust the heap; the hold keys are never read | High | `R-DLV-10`, `D-233` | `R-PRX-106` |
| 2 | The list of failed batches per cluster has no bound and only a restart empties it, also after the operator resynced them; every status request copies all of it, and the verdict stays `FAILED_BATCHES` | Medium | `R-STA-1` | `R-STA-25`, `R-PRX-107`, `R-PRX-37` restated |

Finding 1 needs no attacker: 10 logins and 100 refreshes per second, the example of the operations guide, fill the default `2G` spill with about a million batches, which take about 310 MB of heap beyond the 210 MB the guide names for the queues.
Finding 2 needs a target that reports ready while its applies fail, or a spill whose writes fail, for example on a full disk.

Checked and not findings, from the same review:

- The bearer token of every management, ingestion and apply route, compared in constant time; the authenticated encryption of each item before any applies; the freeze's handling of encoded paths, dot segments, repeated slashes and case; the spill's encryption and nonces; the trust of forwarding headers; and credentials in logs, metrics, traces and error bodies.
- A held request that disconnects keeps a few dozen bytes until its batch ends, as `L-42` accepts.

## Scope

In scope:

- The fixes of the findings ranked 1 and 2.
- The requirements that the fixes make stale, restated below.
- The shutdown's report from counters instead of a line per batch, as the store keeps no list of the spilled batches, and the batches in memory are reported the same way (user input).

Out of scope:

- A resync that clears the failed batches it covers: whether a resync covers a batch, and whether the target applied it, is not reliable to tell, so the operator clears them (user input).
- Keeping the failed batches across a restart of the proxy, as its queue is not kept either (`L-4`).
- The memory of the batches in memory, which `switchyard.queue.memory-size` bounds already.

## Requirements

### Queue

- **R-PRX-106** WHILE a target's queue spills, THE proxy SHALL keep in memory a summary of the spill, not data per spilled batch, and keep in each batch's record what the read-back and the accounting need, such as its size and its time of acceptance, so the heap that the spill takes does not grow with the number of spilled batches.
  The status's counts of `R-STA-23`, the oldest batch's age, and the purge's number of batches and `seqId` range (`R-PRX-37`) SHALL stay exact.
  Why not a bound on the number of spilled batches: a second limit that operators would size, while the data in memory is not needed (user input).

### Failed batches

- **R-STA-25** THE proxy SHALL keep per target cluster the 100 latest failed batches since the list was last cleared, list them in the status JSON's `failedBatches`, and count the failed batches it left out of the list since then in `failedBatchesOmitted`; `failed` SHALL keep counting every failed batch since the proxy started, and the verdict `FAILED_BATCHES` SHALL hold while the list or the omitted count is not empty.
  Why 100: enough examples for the operator to find the cause, as for the timeline's 100 entries; the log holds a `WARN` line with the resync body of each failed batch (user input).
- **R-PRX-107** WHEN the proxy receives an authenticated `POST /q/switchyard/queue/failed/clear` whose body names a target cluster, THE proxy SHALL empty that cluster's list of failed batches and its omitted count, keep `failed`, log an `INFO` line with the caller's address and the number of batches cleared, and respond with the same.
  Why: once the operator has resynced the failed batches or decided not to, the status and its verdict show what is still open, without a restart that loses the queue.

## Restated and withdrawn from earlier specs

The closing task folds these into the capability files: `R-PRX-37`, `R-PRX-106`, `R-PRX-107`, `R-DLV-9` and `R-DLV-10` into [queue and delivery](../../capabilities/queue-and-delivery.md), `R-STA-25` and `R-PRX-52` into [state and status](../../capabilities/state-and-status.md), and `R-LOG-1` into [preflight and hardening](../../capabilities/preflight-and-hardening.md).

- **R-PRX-37** (restated) WHEN the proxy receives an authenticated `POST /q/switchyard/queue/purge` that names a target cluster, THE PROXY SHALL remove every batch queued for that cluster that is not in delivery, delete its spill files and the key file, empty its list of failed batches and its omitted count (`R-STA-25`), log an `INFO` line with the number of batches, their `seqId` range, the number of parked keys and the number of failed batches cleared, and respond with the same.
  Why: a purge precedes a new clone of that cluster, which holds the changes of its failed batches, so they need no resync.
- **R-DLV-9** (restated) WHEN the proxy shuts down gracefully, THE PROXY SHALL log, for each target with batches in memory, in delivery or in the spill, or with parked keys, one `WARN` line with the number of batches in memory, of those in delivery and of those spilled, their bytes, the range of their `seqId` values, the time the oldest was queued, the number of parked keys, and the remedy: a new clone of the cluster's database or a resync of the users who changed since then (`L-4`), without reading the spill files; then it SHALL delete the spill files and the key file.
  Why counters only: a line per batch needs a list of the batches that `R-PRX-106` removes for the spill, a full queue in memory would write tens of thousands of lines, and a crash loses the same batches without any line, so the remedy is the same for both (user input).
  A batch in delivery may have arrived; the remedy covers it as well.
- **R-DLV-10** (restated, its rationale only) Each lost batch is logged with its resync body by exactly one side, the one that held it: the extension for a batch the proxy refused (`R-SPI-25`), the proxy for a batch it gave up (`R-DLV-5`); the batches a shutdown discards are counted per target (`R-DLV-9`).
  The rest of `R-DLV-10` stands.
- **R-PRX-52** (restated) THE proxy SHALL log a `WARN` line WHEN it shuts down while a cluster records or a queue is not empty, counting the batches it loses per target (`R-DLV-9`); WHEN it starts with a state file whose desired capture state is `RECORDING`, saying that this is expected only after a restart of the single instance; and WHEN the capture state that the nodes report after its start differs from its state file's, naming the cluster, the nodes and both states, until it has pushed its own state.
- **R-LOG-1** (restated) WHEN a cutover, sleep, wake, capture change, purge, clearing of the timeline or clearing of the failed batches succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state.

Checked and not stale:

- `R-STA-23` and `R-PRX-79`: a batch whose write to the spill fails still counts as failed, now within the list's bound.
- `R-DOC-26`: the counters and the list of failed batches still reset when the proxy restarts; the closing task adds the purge and the clearing to the runbook.

## Assumptions

- **A-81** The spill is scratch space that a restart of the proxy discards (`D-206`), so the format of its records may change without a migration.

## Traceability

| Source | Requirements |
|---|---|
| Security review, finding 1, and the maintainer's question why the spill keeps anything per batch in memory | `R-PRX-106` |
| The maintainer's choice that the shutdown's report relies on counters only | `R-DLV-9` restated, `R-DLV-10` restated, `R-PRX-52` restated |
| Security review, finding 2, and the maintainer's choice of a cap of 100 and of the operations that clear the list | `R-STA-25`, `R-PRX-107`, `R-PRX-37` restated, `R-LOG-1` restated |
