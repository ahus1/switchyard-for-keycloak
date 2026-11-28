# 018 Queue spill: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [011 plan](../011-metrics/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-222` and go into [decisions.md](../../decisions.md) once accepted.
Facts marked "to verify" are checked in the investigations of the first tasks.

## Spec changes

None yet.

## Versions

Unchanged: `BLUE` 26.6.4, `GREEN` 26.8.2, the extension compiled against 26.6.4, Quarkus 3.40 with Vert.x 4.5.35 and Netty 4.1.
No new dependency: AES-GCM comes from the JDK's `javax.crypto`, the files from `java.nio.channels.FileChannel`.
The wire format does not change; the extension gains one endpoint (`R-RSY-8`).

## Investigations first

Each is a task of its own that ends with a short note in this plan and, where a result differs from the spec, a proposed spec change:

1. An empty `switchyard.queue.spill-directory` (`R-PRX-75`): whether SmallRye Config 3.40's mapping can tell an option set to an empty value, in `application.properties`, a system property and the environment variable `SWITCHYARD_QUEUE_SPILL_DIRECTORY=`, from one that is not set, with `@WithDefault("spill")`; SmallRye treats an empty value as missing, to verify.
   If it cannot, the spec changes to a value such as `none`, or to an option of its own, `switchyard.queue.spill=false`.
2. The write time of a record (`R-PRX-86`, `A-77`): a single-file Java program, outside the build, that appends 30,000 encrypted records of 2 KB, 4 KB and 16 KB through one `FileChannel.write` each, on the developer's machine and on a CI runner, and reports the mean, the 99th percentile and the maximum, with and without a concurrent reader; it confirms that the 10,000 batches waiting for the writer are not reached at the ingest rates of 011's sizing, and gives the threshold of the alert of `R-MET-26`.
   The program is kept in `dev/` for 019's benchmark, which can reuse its harness.

## Investigation notes

Investigation 1, an empty option value (T-215):

- Probed with SmallRye Config of Quarkus 3.40 and a mapping like the proxy's, with sources for `application.properties`, system properties and the environment.
- `Optional<String>` with `@WithDefault("spill")` yields `spill` when the option is not set, and `Optional.empty()` when it is set to an empty value in any of the three sources, also when a source of lower ordinal sets another value; so `SWITCHYARD_QUEUE_SPILL_DIRECTORY=` turns the spill off.
- A plain `String` with a default fails at start with `SRCFG00040`, the empty string converted to null; the option is therefore `Optional<String>`.
- No spec change.

Investigation 2, the write time of a record (T-216):

- `dev/SpillWriteBench.java` appends 30,000 or 150,000 AES-GCM records of 2, 4 and 16 KB with one `FileChannel.write` each, without `force`, with and without a reader that follows the writer, and reports the time of each write call.
- On the developer's machine, a laptop with an NVMe SSD under btrfs and 58 GB of memory, both with 30,000 and with 150,000 records of 16 KB, 2.4 GB: a mean of 5 to 14 µs, a 99th percentile up to 23 µs, a maximum up to 0.6 ms, and 200 to 990 MB/s; the dirty pages never reach the kernel's limits there.
- In a container with a memory limit, whose page cache counts against it, the same machine and 150,000 records, twice each:
  - 512 MiB: a mean up to 31 µs and a 99th percentile up to 73 µs, but single writes of up to 215 ms, in most runs, while the kernel writes back the cache that hit the limit;
  - 2 GiB: a maximum up to 27 ms.
- So the disk keeps up by two orders of magnitude over the ingest of 011's sizing, a few MB/s, which holds `A-77`, and the 10,000 batches waiting for the writer are not reached even during a stall of 215 ms below 40,000 batches per second.
- The spikes come from the container's memory limit, not the disk; they stay below the default dispatch timeout of 300 ms, but not by much, which confirms the advice of `R-DOC-51` to leave room in the limit for the cache.
  Before the amendment of `R-PRX-86`, such a spike would have made the extension log a resync body for a batch the proxy delivers; the proxy now answers at the hand-off, so the spikes stay inside the proxy.
  The alert of `R-MET-26` warns at a maximum of 150 ms, which a proxy with too little room for the cache reaches.
- Open: the run on a CI runner, which needs a push to `main`; it is done when the maintainer agrees to the next push.

## switchyard-common

- `ItemKind`, an enum of `STATE_SNAPSHOT`, `TERMINAL` and `APPEND_ONLY`, with `of(String type)` mapping each item type as the architecture guide's table does (`D-221`), so the proxy's rules name kinds and not lists of types; an unknown type maps to `STATE_SNAPSHOT`, which parks it, the safe side (`D-229`).
- `ParkedKey`, a record of the realm, the user ID and an optional session ID, and its JSON form for the key file.

## switchyard-spi

- `ApplyResource` gains `POST /realms/{realm}/switchyard/resync`, authorized with the shared secret as `apply`, with the same body and checks as the administrator's endpoint: it parses a `ResyncRequest`, validates it against `resync-max-entries` and calls `Resync.send`, which reads the current state under the race guard and dispatches the batches with the `resync` flag (`R-RSY-8`).
  The two endpoints share one method; only the authorization differs.
- A request over the maximum answers `400` with the code `too_many` and the extension's maximum in the body, so the proxy adapts its request size (`D-228`).
- The proxy's public routing already refuses every path under `/realms/{realm}/switchyard/` (`R-PRX-40`); `PublicBlockIT` gains the new path.

## switchyard-proxy

### Options

- `switchyard.queue.memory-size`, a `MemorySize` with default `64M` and a minimum of `1K`, checked at start (`R-CFG-16`).
- `switchyard.queue.spill-directory`, an `Optional<String>` with default `spill`, resolved against the working directory; empty turns the spill off (investigation 1).
- `switchyard.queue.max-size` defaults to `2G`.
- The start logs one `INFO` line with the limits in force: the memory size and either the maximum and the spill directory, or that the spill is off (`R-PRX-75`).
- The `Dockerfile` creates `/home/build/spill`, owned by the image's user as `data/` is, and sets `SWITCHYARD_QUEUE_SPILL_DIRECTORY` to it (`R-PRX-72`).

### Where the spill lives

The spill is part of `InMemoryEventStore`, as a `Spill` per target, with a `SegmentFiles`, a `SpillWriter` and a `SpillReader` (`D-222`).
Every rule of the queue, the claims and the accounting stay in the store and see only batches in memory; the spill is a source that refills memory in `seqId` order.

- `store` takes a `Limits` record of the memory size, the maximum and whether the target may spill, which `Ingestion` computes per batch: the target may spill while the mode is `BLUE` or `GREEN`, the target is the unserved cluster and the spill is on (`D-223`).
- `store` returns a `Stored` result: the `seqId`, or a rejection with its reason, a full queue or a writer that is behind (`R-PRX-86`); `Ingestion` answers at once, as for a batch in memory.
- Per target, the store keeps `memoryBytes`, the second running sum next to `openBytes`, and `spilledBytes`, the ingested bytes of the batches handed to the writer or written and not yet read back; the limit in force (`R-DLV-10`) compares the bytes that the queue takes, the batches in memory, each spilled batch as its record with the 44 bytes it adds, the records read back from segments not yet deleted, the files of ended episodes not yet deleted and the key file, plus the incoming batch, with the maximum for a target that may spill, and the bytes in memory plus the batch with the memory size otherwise; `openBytes` reports the same sum.
- The writer, after serialising a record and before writing it, checks the queue's memory, the files of its spill and the record against the maximum, and fails the write when they would pass it (`D-233`).
- A batch goes to the spill when the target may spill and either it already spills, or `memoryBytes` plus the batch's size passes the memory size; once a target spills, every new batch for it goes to the spill until the reader has read every record back, so memory always holds the lowest `seqId`s and no batch passes another (`R-PRX-78`).
- The `seqId` is taken, and the batch handed to the writer, under the store's lock; the writer's queue holds at most 10,000 hand-offs, batch records and parked keys together, counted under the lock (`R-PRX-86`).

### Writer, reader and segments

- Each target has one writer thread and one reader thread, platform threads named `switchyard-spill-writer-BLUE` and so on, created when the spill is on and started at the first spill (`R-PRX-69`, `D-224`).
- The writer takes hand-offs in order, encrypts each into one `ByteBuffer` and writes it with `FileChannel.write` until the buffer is empty, without `force`; then it publishes the end of the last complete record, as a segment number and an offset in a `volatile` field.
- A failed write truncates the segment to the last complete record, frees the batch's accounting under the lock, counts it as `failed` and logs its resync body as `Deliverer` does for a batch it gives up (`R-PRX-79`).
- Segments are `spill-<target>-<n>.seg`, of 64 MiB; the writer opens segment `n+1` when segment `n` passes half, and moves to it when a record would pass the end, so no write waits for a file's creation (`R-PRX-71`).
- The reader is woken under the lock when `memoryBytes` falls below half the memory size while the target spills; it reads records from the current offset up to the published end, decrypts and parses each, and adds them to memory under the lock until `memoryBytes` reaches the memory size (`R-PRX-70`).
  It deletes a segment once it has read past its end.
- When the reader reaches the published end and no hand-off waits, it switches the target back to memory under the lock, which a new hand-off cannot pass, and deletes the last segment.
- A spilled batch read back is a regular entry: its retry time counts from its first attempt (`R-DLV-17`); its trace context comes from its record, which keeps the `traceparent` and `tracestate` of its ingest span ahead of the batch's JSON inside the encrypted part, each with a length of two bytes, empty when tracing is off (`R-TRC-7`, `D-232`).

### Records and encryption

- A record is the `seqId` and the length of the rest as two big-endian `long` values, the 12-byte nonce, the ciphertext of the batch's JSON, and the 16-byte tag (`R-PRX-68`).
- The key is AES-256, generated with `SecureRandom` when the spill starts, kept only in a field (`R-PRX-76`).
- The nonce is 4 random bytes chosen at start and an 8-byte counter from one `AtomicLong` that both targets' writers and the key file share, so no nonce repeats under the key (`D-225`).
- The associated data is the record's `seqId`; for a parked key, the key's sequence number in its file.
- Each writer and reader thread holds its own `Cipher`.
- Files and the directory's new entries are created with `PosixFilePermissions` `rw-------` where the filesystem supports it (`R-PRX-77`).
- A record that cannot be read, decrypted or parsed fails the spill of its target as `R-PRX-80` says: the reader deletes the target's segments under the lock, adds the unread batches to a `lostBatches` count, logs one `ERROR` line, and the status shows the target as needing a new clone until a purge or a sleep clears it.

### A cluster behind its spill

- The store records per target the `seqId` of the last batch it spilled, `lastSpilledSeqId`; a cluster is behind its spill while its queue spills, or while its first open batch in memory has a `seqId` at or below that, which `open.firstKey()` answers in constant time (`D-226`).
- `Ingestion` asks the store, before it stores a batch, whether the batch's source cluster is behind its spill and unserved; if so, it splits the batch by `ItemKind` (`R-PRX-82`):
  - terminal and append-only items stay in the batch for the other cluster;
  - each state snapshot's key, the realm, the user ID and for a `SESSION_SYNC` the session ID, is parked, and each `SINGLE_USE_PUT` dropped;
  - each `SESSION_LOGOUT`, `USER_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_REMOVE` and `USER_DELETE` is also queued for the source cluster as an echo, behind its spill, through the store's existing echo, which now spills like any batch (`R-PRX-83`).
- A batch left without items is answered `204` without a `seqId` and counted as `parked` (`R-PRX-84`).
- Parked keys go to the key file `keys-<cluster>.dat` through the same writer, as records encrypted like the batches; the batch's answer does not wait for them; a key that finds the writer's queue full, or whose write fails, counts as lost (`R-PRX-85`).
- `USER_DELETE` joins the logouts of `R-PRX-24` and `R-PRX-25` in `supersede` and `dropSuperseded`, removing the user's snapshots of every kind.
- The `WARN` lines of `R-LOG-9` use the existing `RateLimitedLog` for the dropped `SINGLE_USE_PUT`s; each forwarded `USER_DELETE` has its own line.

### Resync of the parked keys

- `ParkedKeyResync` watches each cluster: once it is no longer behind its spill and its key file holds keys, it reads the keys in order on the cluster's reader thread, groups them per realm into requests of at most 100 entries, the extension's default, skipping keys already in the request, and sends one request at a time to `/realms/{realm}/switchyard/resync` with the shared secret (`R-RSY-7`, `D-227`).
- An answer `2xx` removes the request's keys; `400 too_many` lowers the request size to the extension's maximum and resends; any other answer or a network error retries with the delivery's backoff, counting time only while the cluster is ready, and after the maximum retry time logs the request's body and drops its keys (`R-RSY-9`).
- While it runs, the ingest accepts batches with the `resync` flag from that cluster outside its mode (`R-RSY-3`); these are ordinary batches for the other cluster.
- If the cluster's queue spills again meanwhile, the run pauses; its remaining keys and the newly parked ones resync once the cluster has caught up again.
- When every key is answered, it deletes the key file.

### Cutover, status, purge, start and shutdown

- `CutoverCheck` adds `BACKLOG_SPILLED`, a refusal, when a cutover starts while a target spills, has parked keys or a resync of them runs, with the target, its spilled batches and its keys (`R-PRX-12`); `Advice` and the reference page name the code.
- `TargetStats` gains `spilling`, `spilledBatches`, `spilledBytes`, `diskBytes`, `memoryBytes`, `behindSpill`, `parkedKeys`, `resyncRunning` and `lostBatches`; the status JSON and the status page show them per target (`R-STA-23`).
- The purge removes the spill and the key file of its target under the lock, and stops a resync of its keys (`R-PRX-37`).
- At start, before the HTTP server opens, the proxy creates the directory or refuses to start (`R-PRX-73`), counts the key file's records by their length fields without decrypting, deletes every file in it and logs the `WARN` line (`R-PRX-81`), and checks the free space against `switchyard.queue.max-size` with `FileStore.getUsableSpace` (`R-PRX-74`).
- `SpillDirectory.space()` reads the usable space and the sizes of the spill files in the directory each time it is called; `Preflight` passes it in its `Inputs` and the check `SPILL_SPACE_LOW` compares their sum with `switchyard.queue.max-size`, a `WARN` without a cluster, as the directory serves both (`R-PRE-16`, `D-234`).
- `ShutdownReport` writes one `WARN` line per target with a spill or parked keys, then deletes the files (`R-DLV-9`).

### Metrics

`ProxyMetrics` adds, per target (`R-MET-23`, `R-MET-24`):

- gauges `switchyard_queue_memory_bytes`, `switchyard_queue_memory_limit_bytes`, `switchyard_spill_disk_bytes`, `switchyard_spill_unread_bytes` and `switchyard_parked_keys`;
- a timer `switchyard_spill_write_seconds`, without buckets as 011's timers;
- counters `switchyard_spill_lost_batches_total`, `switchyard_behind_spill_items_total` with `source`, `type` and `action`, `switchyard_parked_resync_total` with `outcome`, and `switchyard_parked_keys_lost_total`;
- the `outcome` `parked` on the received counter (`R-MET-10`).

The names follow 011's scheme and are final in the task that adds them; the reference lists them.

## Dashboards and alerts

- `examples/metrics/grafana/switchyard.json` gains a row "Spill" with the panels of `R-MET-25`, and the top row a stat whether the selected target spills; the estimate of the catch-up is the unread bytes divided by their rate of decrease over 5 minutes, shown only while that rate is positive.
- `examples/metrics/prometheus/switchyard-rules.yaml` gains the alerts of `R-MET-26`; the write-time warning fires when the maximum passes 150 ms (investigation 2).
- `MetricsIT` checks that each new query returns a series.

## Sandbox

- `dev/sandbox.sh` and `SandboxMain` start the proxy with `switchyard.queue.memory-size=256K` and print it with the other settings (`R-SBX-26`); `docs/sandbox.md` says how to see a spill: stop the unserved cluster, sign in a few dozen times, watch the dashboard, start it again.
- The compose example keeps the image's directory; the Kubernetes example mounts an `emptyDir` with a `sizeLimit` of `2Gi`, the default `switchyard.queue.max-size`, at `/home/build/spill` (`R-DOC-51`).

## switchyard-e2e

`SpillIT`, in the extended profile (`R-TST-8`, `D-50`), with the proxy at a `memory-size` of `16K`:

1. In mode `BLUE`, cut the proxy off from `GREEN`, which keeps running, with a relay on its URL (`D-231`), and sign in until the status shows `GREEN` spilling.
2. Write on `GREEN` past the proxy: update a user, sign a session out, and delete a user that `BLUE` also knows.
3. Request a cutover to `GREEN` and expect `409` `BACKLOG_SPILLED`.
4. Restore the relay, wait until the status shows no spill, no parked keys and no resync running.
5. Check that both clusters agree on the users and sessions of steps 1 and 2: the logout and the delete on both, the update on `BLUE` after the resync.

## Documentation

In the task that changes the behaviour, or the feature's last task for the living documents:

- The operations guide: sizing the disk and the heap, where the files go, the volume, the writes of a cluster behind its spill, and pausing workflows (`R-DOC-51` … `R-DOC-53`).
- The architecture guide: the spill inside the store, the threads, the records, behind its spill and the resync of parked keys.
- The reference: the options, the code, the metrics, the endpoint (`R-DOC-55`).
- The threat model: the spill files, the endpoint and a flooded queue (`R-DOC-56`), with new threats where needed.
- The release notes, the README's `L-4`, the PRFAQ and the feedback page (`R-DOC-54`, `R-DOC-57`); `L-40` and `L-41` into `.spec/known-limitations.md`; `D-221` and this plan's decisions into `.spec/decisions.md`; the roadmap's 2i marked done.

## Decisions

- `D-222` The spill lives inside `InMemoryEventStore` as a source that refills memory, not as a second `SwitchyardEventStore`.
  Why: the claims, the logout rules and the accounting all work on entries in memory, and the spill only defers when a batch becomes one.
  Rejected: a separate store that wraps the memory store, which would need the rules to look through it; a `JdbcSwitchyardEventStore`, which the spec rules out (`D-206`).
- `D-223` `Ingestion` decides per batch whether its target may spill and passes it with the limits to `store`, and answers once `store` has handed the batch to the writer.
  Why: the mode lives in `Ingestion`, the queue's state in the store; answering at the hand-off keeps the disk out of the extension's request path (`R-PRX-86`).
- `D-224` One writer and one reader thread per target, not one for both targets and not an executor shared with other work.
  Why: only the unserved cluster spills, but either can be it; a reader that reads a segment does not delay a write, so the batches waiting for the writer stay below their bound (`R-PRX-69`, `R-PRX-86`).
- `D-225` One AES-256-GCM key per process and a nonce of a random prefix and a shared counter.
  Why: a counter never repeats under one key, while random 96-bit nonces would need a bound on the number of records; the random prefix keeps two processes on a copied volume apart, though the key differs anyway.
- `D-226` A cluster's state of behind its spill is derived from the last spilled `seqId` and the first open one, not tracked per batch.
  Why: batches are delivered in `seqId` order per key, not globally, but the first open `seqId` passing the last spilled one means every spilled batch is acknowledged or failed.
- `D-227` The proxy's resync of parked keys sends one request at a time per cluster, of at most 100 keys, and adapts to a lower maximum from the extension's answer.
  Why: one request at a time keeps the order of the keys and the load on the cluster low, and the proxy does not need to know the extension's option in advance.
  Rejected: reporting the maximum in the extension's capture report, which adds a field to the wire for one value.
- `D-228` An extension asked for more entries than its maximum answers `400` with the code `too_many` and its maximum, on the proxy's endpoint only; the administrator's endpoint keeps its answer.
- `D-229` An item type that `ItemKind` does not know counts as a state snapshot, so a cluster behind its spill parks it rather than forwarding it.
  Why: a new type of a later version that the proxy does not know could grant access when forwarded late.
- `D-232` A batch read back from the spill is delivered as a child of its ingest span, from the trace context its record keeps, not with a link to it.
  Why: its trace then reads as that of a batch in memory, from the change on one cluster to its apply on the other; the trace may last hours, which Jaeger shows.
  Rejected: a link from a trace of its own, which splits the path in two; the root context, which loses it (user input).
- `D-233` `switchyard.queue.max-size` bounds the bytes of the queue's memory and of its spill files: admission counts each spilled batch as its record and the bytes on disk not yet freed, and the writer refuses a record that would pass the maximum, as the record it serialises can be larger than the ingested batch and an echo or a parked key takes no reservation.
  Why: operators size the volume from the option alone, and the proxy never writes more than it; a batch rejected early or a write refused is a resync, as at a full queue (user input).
  Rejected: counting the ingested bytes only, which needed a margin of two segments and about 2% on the volume.
- `D-234` The preflight check warns when the spill directory's free space plus its spill files is below `switchyard.queue.max-size`, with the space read at each run.
  Why: operators see a shrinking disk at the steps where it matters, on the status page, not only in the log at the start (user input).
  Rejected: a gauge of the free space, which an alert would need to know the option for; refusing a wake or a cutover, as other files may share the volume and its space can still free up.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-PRX-68`, `R-PRX-70`, `R-PRX-71`, `R-PRX-76`, `R-PRX-77`, `R-PRX-79`, `R-PRX-80`, `R-TST-7` | `SegmentFilesTest` (record layout, segments of a small size, read up to the published end, delete after read, next segment created ahead, truncate after a failed write, tampered and swapped records, file modes), `SpillTest` (store with a memory size of a few batches) |
| `R-PRX-69`, `R-PRX-86` | `SpillTest` (the writer's thread, the answer at the hand-off, a failed write counted as failed with its resync body, the 10,000 bound with a blocked writer), `IngestionTest` (the answer at the hand-off) |
| `R-PRX-78`, `R-DLV-17`, `R-DLV-10` | `SpillTest` (order across memory, spill and back; claims; limits in force per target; the writer's bound on the files), `InMemoryEventStoreTest` (a batch that would pass the limit), `DeliveryTest` (retry time of a read-back batch) |
| `R-PRX-72` … `R-PRX-75`, `R-PRX-81`, `R-CFG-16` | `ConfigTest`, `SpillStartTest` (Quarkus tests: unwritable directory refuses start, leftover files deleted with the line, free-space warning, spill off), investigation 1 |
| `R-PRX-82` … `R-PRX-85`, `R-LOG-9`, `R-PRX-24`, `R-PRX-25` | `BehindSpillTest` (split by kind, parking, dropping, echo into the spill, empty batch answered, key file and lost keys, log lines), `InMemoryEventStoreTest` (`USER_DELETE` rules), `ItemKindTest` |
| `R-RSY-7` … `R-RSY-9`, `R-RSY-3` | `ParkedKeyResyncTest` (proxy, against `FakeCluster`: grouping, order, `too_many`, retry, give-up, pause on a new spill), `ResyncIT` (the extension's endpoint and its secret) |
| `R-PRX-12`, `R-STA-23`, `R-PRX-37`, `R-DLV-9` | `CutoverTest`, `StatusTest`, `StatusPageTest`, `PurgeTest`, `ShutdownReportTest` |
| `R-MET-23` … `R-MET-26`, `R-MET-10` | `ProxyMetricsTest`, `MetricsIT`, review in the sandbox |
| `R-SBX-26` | `SandboxIT` |
| `R-TRC-7` | `SpillTest` (the trace context of a batch read back), `SegmentFilesTest` unchanged, as the context is part of the payload |
| `R-PRE-16` | `PreflightTest` (`SPILL_SPACE_LOW`: below, enough, the files counted as space, an unreadable free space, the spill off), `SpillStartTest` (`space()` reads the files' sizes) |
| `R-TST-8`, `A-76` | `SpillIT` |
| `A-77` | investigation 2 |
| `R-DOC-51` … `R-DOC-57` | review, markdownlint, lychee, CheckIds |

## Risks

- The store's work under its lock stays linear in the batches in memory (019); the spill bounds them by the memory size, so the sandbox's and the tests' small sizes keep it fast, and the default `64M` matches today's maximum.
- A cluster that keeps writing while it catches up keeps parking keys and stays behind its spill longer; `A-76` expects few such writes, and the counter and its alert show them.
- The resync of parked keys reads the cluster's current state, which a concurrent change can make newer than the key's change; this sends the newer state, which converges as for an administrator's resync.
