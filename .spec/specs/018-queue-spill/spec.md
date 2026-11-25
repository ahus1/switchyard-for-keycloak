# 018 Queue spill

Status: draft, a conversation starter; not reviewed.

## Goal

A long outage of one cluster costs disk instead of heap: the proxy spills each target's queue to local files from the former Milestone 3 (`D-131`, `D-206`).
The spill only saves memory: the heap a target's queue takes stays below a fixed number of bytes, so operators size the heap from one option and the disk from the queue's maximum; it is scratch space, not persistence.
This is Milestone 2i (`D-209`), split from [011](../011-metrics/spec.md), whose metrics size the queue first.

Personas: the administrator new to Switchyard, who sizes the heap and the disk, and the on-call SRE, who rides out a long outage of one cluster.

## Scope

In scope: the spill of a target's queue to local files in modes `BLUE` and `GREEN` (`D-131`, `D-206`), its metrics, and the operations guide's and the threat model's sections on it.

Out of scope:

- A spill while draining (`D-131`).
- A queue that survives a restart, graceful or not: the proxy empties the spill files when it starts, and a restart loses the queue as before (`L-4`, `D-206`).

## Draft requirements

From `D-131`, simplified to an overflow of memory by `D-206`; to be turned into EARS requirements once reviewed.

- WHILE the mode is `BLUE` or `GREEN`, WHEN the batches in memory for a target pass `switchyard.queue.memory-size`, as their JSON bytes, THE proxy SHALL append each further batch for that target as one line of JSON to the target's file, buffered, without flushing it or forcing it to disk, until it has read the file back to the end; then it SHALL delete the file and queue in memory again.
- THE proxy SHALL flush the spill file's buffer only when its reader has reached the end of what is on disk.
- THE proxy SHALL read and write the spill files off the event loop: a writer per target appends the batches in `seqId` order, and the proxy answers the extension once the line is written, so a failed write still rejects the batch.
  Why: a write or read can block on the disk, and a blocked event loop stalls all public traffic (user input).
- THE proxy SHALL read lines back into memory only once the batches in memory for the target fall below half of `switchyard.queue.memory-size`, and then up to it, and SHALL switch back to memory only under the queue's lock, after it flushed the buffer and read every line written, so no batch passes another.
  Why half: refilling after each delivered batch would read one line at a time; a fixed low-water mark needs no option (user input).
  Why: a crash loses the queue anyway, so neither a flush per line nor a forced write protects anything; the reader still needs the lines that wait in the buffer.
- THE queue's maximum, `switchyard.queue.max-size`, SHALL bound the batches in memory and the whole spill file together, including the lines already read back, so it sets the disk a target's queue may take; its default rises from `64M` to `2G`, and `switchyard.queue.memory-size` takes the former `64M`, so the heap a queue needs stays as today.
  Why: a target has one file, which grows while the proxy appends and is deleted only once read to the end, so the lines already read still take disk; counting them keeps the disk strictly bounded by one option.
  A catch-up under steady traffic can then fill the queue while few batches are unread; delivery in parallel normally outpaces capture, and the metrics show the file's size against its unread bytes.
  Alternative: segment files, each deleted once read, which free the disk during a catch-up; revisit if measurements show such a full queue.
- THE proxy SHALL write the spill files to a directory of their own, `switchyard.queue.spill-directory`, apart from the state file's (`switchyard.state.directory`, `R-PRX-28`), and the container image SHALL set it to a directory of its own as it does for the state file.
  Why: operators can give it a volume of its own, sized from `switchyard.queue.max-size`; it needs no persistence, as the proxy empties it when it starts, so a Kubernetes `emptyDir` with a size limit suffices, while the state file needs a persistent volume.
- THE proxy SHALL encrypt and authenticate each line of a spill file with AES-GCM under a random key it generates when it starts and keeps only in memory, never written or configured.
  Why: the bodies are already encrypted end to end (`D-97`), but the clear fields of a spill of gigabytes are a bulk record of which users signed in to which clients and when, which can reach volume snapshots, backups or a reused disk; as the proxy empties the files when it starts, a key that lives as long as the process suffices, so there is nothing to configure, rotate or store, and a copied volume or the files left by a crash stay unreadable.
  Alternative: encrypting only the clear fields, as the bodies are encrypted already; encrypting the whole line is simpler, as it needs no knowledge of the batch's fields.
- THE proxy SHALL keep the order of each user's and session's batches across the change from memory to file and back, and claim spilled batches under the same rules as the others (`D-25`).
- WHILE draining, THE proxy SHALL NOT spill, and SHALL refuse a cutover into draining while either target has a spill file (`R-PRX-12`).
- WHEN the proxy starts, and WHEN it purges a target's queue, it SHALL delete the spill files concerned.
- WHEN the proxy shuts down gracefully, it SHALL log the batches in memory and in delivery one line each, as before (`R-DLV-9`), and for each target with a spill file one `WARN` line with the number of spilled batches, their bytes, the range of their `seqId` values, the time the oldest was queued, and the remedy: a new clone of the cluster's database or a resync of the users who changed since then (`L-4`); it SHALL NOT read the file for it.
  Why: `switchyard.queue.memory-size` bounds the batches in memory, so their lines stay few, while a spill holds thousands of batches whose lines the rate limit would cut and nobody would replay one by one.
- WHEN a write to a spill file fails, for example because the disk is full, THE proxy SHALL cut the file back to the end of its last complete line and treat the batch like one beyond the queue's maximum.
- THE reader SHALL treat an incomplete last line as not yet written, as the buffer may reach the disk in the middle of a line.
- WHEN a line cannot be read, decrypted or parsed, THE proxy SHALL delete the target's spill file, count its unread batches as lost, log one `ERROR` line with their number, and show in the status that the target lost batches and needs a new clone, until the operator purges its queue or Switchyard sleeps.
  Why the whole file: with the two rules above and the files emptied at each start, only a bug, a faulty disk or tampering leaves such a line, so the simplest handling suffices, and the remedy, a new clone, is the same whether one batch or all are lost (user input).
  Alternative: skipping the line and continuing, as AES-GCM authenticates every other line; revisit if such lines occur.
- THE status, the retry limit, the failed batches and the resync SHALL count and act on spilled batches as on those in memory.
- THE proxy SHALL report per target as gauges the spill file's size and the bytes in it not yet read back, and `switchyard.queue.memory-size` as the limit of the memory, and count the batches it loses to an unreadable line, besides the metrics of [011](../011-metrics/spec.md), which already count the whole queue, memory and file, against `switchyard.queue.max-size`.
  Why so few: a file size above zero says that the target spills; the file's size against the unread bytes shows a catch-up that fills the queue; a failed write counts as a rejected batch in 011's counter, with its `WARN` line; and the lost batches are the one count that the status shows and an alert needs.

### Documentation

- THE operations guide SHALL say how to size the disk for the spill and where the files go, with an estimate per GB of the logins, refreshes, logouts and user changes the queue holds, from the sizes per MB it gives today: about 250,000 logins or 500,000 refreshes per GB, so the default `2G` bridges about 2 hours at 10 logins and 100 refreshes per second, or 1 hour with its margin, and the Kubernetes example SHALL give them a volume of their own.
- THE operations guide SHALL say how to size the proxy's heap from `switchyard.queue.memory-size` per target, replacing the advice to keep the heap well above the queue's maximum, and how to check it with the JVM's metrics.
- THE threat model SHALL cover the spill files: the bodies stay encrypted end to end (`D-97`), and the clear fields, such as user and session IDs (`D-179`), are encrypted under the proxy's key in memory.
- THE threat model SHALL say that a flooded queue fills the spill's disk up to `switchyard.queue.max-size` per target instead of the heap.

## Open questions

None.
