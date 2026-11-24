# 011 Metrics and queue spill

Status: draft, a conversation starter; not reviewed.

## Goal

Operators measure how much Switchyard sends and how far each target lags behind, on the metrics endpoints they already scrape, so they can size the queue before they wake Switchyard and see during an upgrade when the target falls behind.
This is Milestone 2g (`D-125`), widened from the extension's capture metrics to the proxy's queue and delivery, because once the proxy answers the extension when a batch is queued ([009](../009-hardening/spec.md), `D-67`), Keycloak's log no longer shows a slow or failing target.

It also takes the spill of each target's queue to local files from the former Milestone 3 (`D-131`, `D-206`): the metrics size the queue, and the spill lets a long outage of one cluster cost disk instead of heap.
The spill only saves memory: the heap a target's queue takes stays below a fixed number of bytes, so operators size the heap from one option and the disk from the queue's maximum; it is scratch space, not persistence.

Personas: the administrator new to Switchyard, who sizes the queue before the first wake, and the on-call SRE, who watches an upgrade and its alerts.

## Scope

In scope: Micrometer metrics of the extension on Keycloak's metrics endpoint and of the proxy on its management interface, their names and tags, and the operations guide's section on them, with the queue sizing and example alerts; the spill of a target's queue to local files in modes `BLUE` and `GREEN` (`D-131`, `D-206`); dashboards in the distribution, which the sandbox shows with Prometheus.

Out of scope:

- The counters on the status page and in the status JSON ([009](../009-hardening/spec.md)), which need no metrics stack.
- Tracing, which 2c added.
- Prometheus and dashboards in the Compose and Kubernetes examples, which show mainly the TLS setup.
- A spill while draining (`D-131`).
- A queue that survives a restart, graceful or not: the proxy empties the spill files when it starts, and a restart loses the queue as before (`L-4`, `D-206`).

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- THE extension and the proxy SHALL name their metrics as Keycloak names its own, as Micrometer meters with the prefix `switchyard.`, which Prometheus shows as `switchyard_`, such as `switchyard_capture_items_total`.
- THE metrics SHALL carry only tags with a small, fixed set of values, such as the target cluster, the item type, the capture state, the outcome and whether a switch drains, and no tag for the realm.
  Why: a deployment can have many realms, and each would multiply the series of every metric; a realm tag waits until someone shows the need.

### Extension

- THE extension SHALL count the items each node sends, per type and capture state, such as `switchyard_capture_items_total{type="USER_UPSERT",state="recording"}`, also while asleep, where it counts the items it would send without reading snapshots or encrypting (`D-125`).
  While asleep, each capture hook knows its item type before it reads anything: the events, the wrapped user provider, the listener on session rows and the single-use records; the count keeps the merge of a transaction's items by user, session and key, which needs only the keys, so it counts what recording would send.
  The sizes are known only while recording, since they need the snapshot and its JSON; the operations guide turns the counts into bytes with its sizes per type.
- WHILE recording, THE extension SHALL measure the JSON size of the batches it sends as a sum and a count, such as `switchyard_capture_batch_bytes_sum` and `_count`, without a maximum or a histogram (`D-125`).
  Why: the queue's size is the sum of the batches, and the sum's rate gives the bytes per second that sizing needs; one large batch does not change the sizing, so a maximum tells nothing.
- THE extension SHALL measure how long each send to the proxy takes, and count the sends that time out, fail or are rejected, so the dispatch timeout can be set from measured values.
  THE extension SHALL report the send time and the wait for the race guard's lock as histograms with fixed buckets around the dispatch timeout, `300ms` by default: 10, 25, 50, 100, 200, 300, 500 and 1,000 milliseconds.
  Why: the timeout caps both, so these buckets show how close the sends come to it and whether a raised timeout would help, as service level objectives that alerts can name; Micrometer's automatic buckets add about 70 series per histogram.
- THE extension SHALL measure the wait for the race guard's lock, since it adds to the delay of a request (`CA-12`).
- THE extension SHALL turn the failure counter of each send (`R-SPI-12`), today a number it logs only at `DEBUG`, into the metric of the sends that time out, fail or are rejected, so one count serves the log and the metric.
- THE extension SHALL count the batches it applies and the ones it rejects, next to the existing `switchyard_apply_skipped_events_total`.

### Proxy

- THE proxy SHALL expose its metrics on its management interface.
- THE proxy SHALL report per target the number of pending batches and the age of the oldest one, and count the batches it accepts, delivers, fails and retries, and the items it drops because a logout overtook them.
- THE proxy SHALL measure per target the replication lag, the time from accepting a batch to its apply at the target, only for batches that found no batch of that target waiting for delivery when the proxy accepted them, with a tag whether a switch drains.
  Batches in delivery, and batches that the claim rules hold back only behind one of the same user or session in delivery (`D-25`), do not count as waiting, as they are no backlog.
  THE proxy SHALL report it as a histogram with fixed buckets around the forward timeout, `200ms` by default: 10, 25, 50, 100, 200, 300, 500 and 1,000 milliseconds.
  Why only these batches: with no queue, the lag shows how fresh the other cluster is, the main signal once the proxy answers the extension when a batch is queued (`D-67`); while a switch drains, the proxy applies before it answers, so the lag adds to Keycloak's requests and the forward timeout caps it.
  A batch behind a backlog measures only the backlog, which the number of pending batches and the age of the oldest one already show, and would push the percentiles to hours.
  Why a histogram: an alert asks how many batches took longer than a threshold, and percentiles need buckets, which a sum and a count cannot give; fixed buckets act as objectives that alerts can name.
  Why from accepting the batch and not from the source's commit: the proxy measures with its own clock only, so the batch needs no timestamp of the source and the lag does not depend on the clocks agreeing; the time before, the extension's send, has its own metric.
- THE proxy SHALL count per target the seconds that delivery slots are in use, summed over all slots, such as `switchyard_delivery_slot_seconds_total{target="GREEN"}`, next to the configured concurrency as a gauge, and the time batches wait for a free slot.
  Why: the rate of this counter is the average number of deliveries in flight; when it reaches `switchyard.delivery.concurrency`, 8 by default, delivery is saturated, and a raised concurrency or a faster target shortens the drain.
  A counter instead of a gauge of the deliveries in flight: a scrape every 15 or 30 seconds samples a gauge and misses the short peaks between scrapes, while the counter's rate covers every moment of the interval.
  The proxy adds the time in use when a delivery ends, and for deliveries still running at a scrape, so a long delivery does not show as one jump.
- THE proxy SHALL count the requests it holds and the holds that time out, per target (`R-PRX-19`).
- THE proxy SHALL report its mode, the desired capture state, and each cluster's readiness and capture state as gauges, so an alert can tell an expected state from an unexpected one.
- THE proxy SHALL count the writes it refuses during the freeze ([015](../015-security-gaps/spec.md)), tagged with the status code, the name of the rule that refused it, or the key of an unknown write (`R-LOG-4`), and its reference (`R-LOG-8`), so an alert shows that the freeze is hit and by which rule, and a reference that a caller quotes leads to its series.
- THE proxy SHALL count the unknown writes it forwards while Switchyard sleeps (`R-PRX-57`), tagged with their key and reference, so an alert finds a custom endpoint before Switchyard wakes and refuses it.
  The keys share the bound of the status JSON, 1,000 and `other` (`R-LOG-4`), so writes to made-up paths cannot add series without limit; a key names its method and provider segment with placeholders, never a realm.
  Why both the name and the reference: the name tells the operator the rule at a glance, the reference matches the caller's message and the log lines.
- WHERE the operator sets `switchyard.freeze.reference-secret`, of at least 32 bytes like the shared secret, THE proxy SHALL key the references of `R-LOG-8` with it instead of a key drawn at each start, so a reference stays the same across restarts and differs between deployments (`D-207`).
  Why a secret of its own: the shared secret authenticates the extension and the operator, and is not reused for another purpose; why optional: Switchyard stays secure by default, as the key drawn at each start is one no caller can know, and simple to start with, as an operator sets the secret only once stable references matter.
- THE proxy SHALL expose the JVM's metrics, such as heap, garbage collection and threads, so operators check the heap they gave it against `switchyard.queue.memory-size`.
  THE proxy SHALL NOT expose metrics per HTTP path of the public traffic, or SHALL bound their path tag to a fixed set, as the paths carry realm names and IDs.
  Why: the JVM's metrics come with Quarkus' Micrometer extension at no cost, while its HTTP server metrics would tag every distinct path and multiply the series as a realm tag would.

### Queue spill

From `D-131`, simplified to an overflow of memory by `D-206`:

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
- THE proxy SHALL report per target whether it spills, the file's size, the batches and bytes in it not yet read back, and the failed writes, besides the metrics above.

### Dashboards

- THE distribution SHALL ship dashboards for the extension and the proxy as Grafana JSON in a folder of their own.
  Why Grafana's format: Keycloak's documentation ships its dashboards as Grafana JSON, so operators add Switchyard's next to Keycloak's, and Perses imports them with `percli migrate`, while Grafana cannot show a Perses dashboard.
  Why JSON files and not dashboards as code with an SDK: a few dashboards need no build step, and the sandbox and the tests read the same files.
- THE sandbox SHALL run Prometheus, scraping Keycloak's nodes and the proxy, and Grafana, which loads the distribution's dashboards by provisioning; Prometheus comes from `quay.io/prometheus/prometheus` and Grafana from `mirror.gcr.io/grafana/grafana` (`D-137`).
- THE sandbox's test without interaction (`R-SBX-9`) SHALL smoke-test Prometheus and Grafana only: both answer as ready, and Grafana lists the distribution's dashboards; the end-to-end tests SHALL NOT start them, though they share the sandbox's environment (`R-SBX-1`).
  Why: they serve operators exploring Switchyard, not its correctness, and an integration test of panels and scrapes would cost CI time for little.
- THE tests SHALL check that every query of the dashboards names only metrics that the extension or the proxy exposes.

### Documentation

- THE extension SHALL count per node, as each node's metrics endpoint reports only its own, like any Prometheus metric.
  THE operations guide SHALL say in one or two sentences, with a query, how to sum the nodes of a cluster.
- THE operations guide SHALL say how to derive the queue limit from the capture metrics before the first wake, and give example alerts: a target that falls behind, failed deliveries, sends from Keycloak that time out, and a mode that stays draining.
- THE operations guide SHALL say how to size the disk for the spill and where the files go, with an estimate per GB of the logins, refreshes, logouts and user changes the queue holds, from the sizes per MB it gives today: about 250,000 logins or 500,000 refreshes per GB, so the default `2G` bridges about 2 hours at 10 logins and 100 refreshes per second, or 1 hour with its margin, and the Kubernetes example SHALL give them a volume of their own.
- THE operations guide SHALL say how to size the proxy's heap from `switchyard.queue.memory-size` per target, replacing the advice to keep the heap well above the queue's maximum, and how to check it with the JVM's metrics.
- THE threat model SHALL say that a flooded queue now fills the spill's disk up to `switchyard.queue.max-size` per target instead of the heap, and that the metrics give the alert threshold that its residual lacks today.
- THE reference, the operations guide and the threat model SHALL describe `switchyard.freeze.reference-secret`: a reference stable across restarts with it, one that changes at each start without it, and that a new secret changes every reference.
- THE threat model SHALL cover the spill files: the bodies stay encrypted end to end (`D-97`), and the clear fields, such as user and session IDs (`D-179`), are encrypted under the proxy's key in memory.

## Open questions

None.
