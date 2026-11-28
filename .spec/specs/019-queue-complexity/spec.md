# 019 Queue complexity

Status: accepted; frozen.

The requirements now live in the [observability](../../capabilities/observability.md), [queue and delivery](../../capabilities/queue-and-delivery.md) and [sandbox and tests](../../capabilities/sandbox-and-tests.md) capabilities; this spec is history, with the review's decisions.

## Goal

The proxy's queue costs the same per batch whether it holds ten batches or the tens of thousands that `switchyard.queue.memory-size` admits, so a long backlog drains in linear time and the hold of a draining switch does not stall the event loop.
Each operation on the queue and each check of a hold costs O(1), or O(log n) in the batches or O(log k) in a batch's keys, never a scan of the queue (user input).
Waiting batches and held requests wake on events from the batches they wait for, not by polling.
This is part of Milestone 2, after the spill of [018](../018-queue-spill/spec.md) (`D-235`), which bounds the batches in memory but not the cost of each operation on them.

Personas: the on-call SRE, who drains a switch with a backlog, and the application owner, whose users should not wait on the proxy.

## Scope

In scope: the in-memory store's ingest, claim, completion, expiry and statistics, and the hold's check (`R-PRX-19`), with tests of their results and of their cost.

Out of scope:

- Changes to the rules of ordering (`D-25`), holds or logouts (`R-PRX-24`, `R-PRX-25`); only their cost changes.
- The spill files of 018.
- Operations that run rarely and touch the whole queue by nature, such as a purge, the cutover into draining and the reset of the indexes after them; these may cost O(n).

## Terms

- **Ordering key**: a user or a session that a batch names; batches that share a key keep their order (`D-25`); a batch with no key shares nothing and is ready as soon as it is queued.
- **Hold key**: an ordering key, or `r:<realm>` of a batch with single-use keys, which a CIBA request awaits (`R-PRX-65`); a hold waits on the batches that name its hold keys.
- **Chain**: the queued batches of one hold key, in `seqId` order; a batch is ready when it heads the chain of each of its ordering keys.
- **Ready set**: the queued batches in memory that head the chain of each of their keys and are neither claimed nor in backoff, ordered by `seqId`.
- **End of a batch**: its delivery, its failure after the maximum retry time (`R-DLV-5`), its expiry, a purge, its loss with the spill (`R-PRX-80`), or its drop as superseded or emptied (`R-PRX-24`, `R-PRX-25`); an attempt that failed and awaits its backoff is no end.

## Today

With n batches in memory for a target, about 16,000 to 32,000 at the default `64M` of 2 to 4 KB each, and k keys per batch, every operation scans the queue under one lock for both targets:

| Operation | Cost | How often |
|---|---|---|
| Ingest: whether a batch waits, for the replication lag (`R-MET-11`) | O(n) | each batch |
| Logout rules (`R-PRX-24`, `R-PRX-25`) | O(n × items) over the source cluster's queue | each logout, each `SESSION_SYNC` |
| Claim for delivery | O(n): the keys of all claimed batches, then a scan that reaches the end when the head is blocked | each poll and completion |
| Expiry of failing batches | O(n) and a copy of the queue | each poll |
| Statistics: pending, in flight, oldest | O(n) | each status, scrape and advice |
| Hold of a request while draining | O(n × k) | every 25 ms per held request, up to 1,000 held |

Draining a backlog thus costs O(n²), and the hold's polling can reach 40,000 scans per second on the event loop.
The limit of batches in delivery does not change this: it bounds the claimed batches, not the waiting ones, and a head that is blocked makes each claim walk every batch behind it that shares a key.

## Requirements

### Indexes

- **R-PRX-91** THE proxy SHALL index every batch queued in memory per target by its ordering keys: a chain per key and a ready set, so a claim takes the lowest `seqId` of the ready set in O(log n) up to the limit of batches in delivery, and the end of a batch removes it from its k chains and adds each successor that now heads all its chains to the ready set in O(k log n).
  The indexes cover the waiting batches too, not only those in delivery, as a completion would otherwise scan to find the next batch to release; they cover the batches in memory only, so their size follows `switchyard.queue.memory-size` and not `switchyard.queue.max-size` (`A-79`).
  A batch that a batch before it blocks is not looked at until that batch ends; a batch that shares no key with it is in the ready set from the start and passes the waiting ones.
- **R-PRX-92** THE proxy SHALL keep per target running counts of the pending, in-flight and failing batches and their bytes, take the oldest batch from the head of the queue, and expire only the failing batches, so the status, the metrics (011) and the advice cost O(1), the expiry O(failing), and the ingest's check whether a batch of the target waits for delivery (`R-MET-11`) O(1).
  A batch waits when the ready set holds one or a batch is in backoff; today a batch also counts that waits behind one that a batch in delivery holds back, which no one distinguishes, and which this definition leaves out (`D-263`).
- **R-PRX-93** THE proxy SHALL find the batches that `R-PRX-24` and `R-PRX-25` compare through the chains of the user and the session and an index of the queued logouts and deletions by user and session, so the rules cost O(items of the batch × the queued batches that name the same user or session) and no longer scan the source cluster's queue.
- **R-PRX-94** WHEN `R-PRX-24` drops items from a queued batch that is not in delivery, THE proxy SHALL leave the batch in the chains of its original keys, and SHALL end the batch at once, completing its futures, when no item is left.
  Why: a batch that keeps its keys delivers a smaller body and ends sooner, and its successors wait a short time for a key it no longer needs, which is rare and costs less than rebuilding the chains (user input); a batch with no item has nothing to deliver, and a wait on it would end only at its next poll.

### Waiting without polling

- **R-PRX-95** THE proxy SHALL give each queued batch in memory a future that completes with its end, and find for each hold key the latest queued batch with that key, which the ingest replaces and whose end does not clear a newer batch's entry (user input).
  A held request (`R-PRX-19`), or a batch whose key a batch before it still holds, waits on one future only, of a batch that blocks it; when that completes, it checks its keys again and waits on the next blocking batch, or goes on.
  Why one: waiting on all keys at once needs a join that costs O(k) per wake and can wait on futures that a later ingest replaced; one future at a time stays simple and still ends, as each wake follows the end of one batch.
- **R-PRX-96** THE future of a batch SHALL complete only with the end of the batch, not with a failed attempt: while a batch retries, its successors that share a key stay blocked, and the order holds (`D-25`).
  A batch whose attempt failed leaves the ready set until its backoff has passed, and a timer then rechecks whether its target is ready: if it is, the batch rejoins the ready set; if not, it waits for the target's ready event, not for another timer, so a long outage costs no wake.
  THE proxy SHALL count the time that a batch has failed only while its target is ready (`R-DLV-5`) from the start of the batch's current ready stretch, without a scan of the queue.
- **R-PRX-97** THE proxy SHALL always make progress: each future completes on every end of its batch; nothing waits while holding the queue's lock or on a batch after itself in `seqId` order, so no cycle of waits forms; and a hold keeps its timeout and its bound of 1,000 held requests, so a missed event costs a timeout, not a stuck request.
  The futures complete on the Vert.x context of their waiter, so no callback runs on the writer's or the reader's thread of the spill or blocks the event loop.
  Every attempt of a delivery ends within `switchyard.delivery.request-timeout` with `complete` or `release` (`Deliverer`), and the store has no lease of its own, so a claim never outlives its attempt and needs no further end event.
- **R-PRX-98** WHEN a hold times out or its request is cancelled, THE proxy SHALL mark its waiter as cancelled, which the future skips when it completes, and SHALL NOT remove it from the future at once.
  Why: the waiters that a future holds are bounded by the 1,000 held requests, each waiting on one future, and vanish when the future completes, so the lazy cleanup does not leak; removing a cancelled waiter at once is an optimization for later, with its own list per batch (user input).

### Spilled batches and later items

- **R-PRX-99** A batch read back from the spill SHALL join the chains, the ready set and the map as it enters memory, and wait only on the entries there, never on a batch still on disk: memory holds the lowest `seqId`s of the target (018), so a batch on disk never comes before one in memory (user input).
  The echoes of `R-PRX-27` and `R-PRX-83` and the batches for a cluster behind its spill (`R-PRX-82`) take their place in the chains as any batch queued after the batches already there, and the parked keys of `R-PRX-82` are not batches and join no chain.
  Whether the map replaces the store's one lock for both targets or only the polling is for the plan, from what the first measurement needs (user input).

### Tracing

- **R-TRC-8** WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request, THE proxy SHALL record the hold as a child span `switchyard hold` of the request's server span, from the start of the hold to its release, with the target, the number of ordering keys and the outcome `released`, `timeout` or `overflow` as attributes, so a trace shows where a request waited and how the wait ended.
  A hold that ends in `timeout` or `overflow` SHALL set the span's status to `ERROR` with the outcome as its description, while the request goes on to the cluster; OpenTelemetry knows no warning status, and only `ERROR` makes the trace stand out in a search (user input).
  The span SHALL carry a span link to the ingest span of each batch it waits for, up to 10 links, as these spans exist when the hold starts; a trace then leads from the held request to the batch that held it, its delivery, and the change on the other cluster that caused it.
  Today the hold adds only the attributes `switchyard.hold.millis` and `switchyard.hold.outcome` to the server span (`R-TRC-5`), which shows no wait in the trace's timeline; the span replaces these attributes, without keeping them for existing dashboards, as Switchyard is still in milestone 2; with an event-driven release, the span also shows when the last batch of the request's keys was delivered.
- The hold by requests in flight of [017](../017-in-flight-hold/spec.md) adds checks to the same path, so it benefits from the event-driven release.

### Tests

- **R-TST-9** THE tests SHALL include an equivalence test that applies the same random sequence of ingests, logouts, claims, completions, failed attempts, expiries and holds to the store before this change, kept as a reference in the tests only, and to the new one, and requires the same claims in the same order, the same drops, the same ends and the same holds released, so the rules of `D-25`, `R-PRX-24` and `R-PRX-25` stay as they are.
  It has no timing and runs in the regular build, with a fixed seed and a larger number of random sequences in the extended profile.
- **R-TST-10** THE tests SHALL include a scaling test, an ordinary unit test and no benchmark harness: it fills a queue with 3,000 and then with 30,000 batches, runs a fixed number of ingests, claims, completions and checks of a hold on each, and fails when an operation's cost per call on the larger queue exceeds a generous multiple of its cost on the smaller one, such as 5, so a scan that grows with n fails and the noise of a machine does not.
  It asserts a ratio and no absolute time, and runs in the regular build if it takes no more than a few seconds, otherwise in the extended profile.

### Restated and withdrawn from earlier specs

- **R-TRC-5** (restated) `R-TRC-8` replaces the attributes of the hold on the server span with a child span.
- **R-MET-11** (restated) `R-PRX-92` defines when a batch waits for the replication lag: when one can be claimed now or is in backoff.

## Assumptions

- **A-79** The indexes' memory, a few hundred bytes per batch and per key, is not counted in `switchyard.queue.memory-size`, which counts the batches' JSON bytes; it follows the number of batches in memory, so it stays small beside the batches at the default and is no concern at the small values that tests set.

## Open questions

None.

## Known limitations

None.

## Prior art

The queue is a case of ordered execution with known conflicts: one sequencer orders the batches, each batch names its keys, and only batches that share a key keep their order.
The plan takes its design from these, not from scratch (user input):

- Calvin (Thomson et al., "Calvin: fast distributed transactions for partitioned database systems", SIGMOD 2012): a sequencer orders transactions whose keys are known, and a lock manager grants each key's lock in that order; locks requested in one global order form no cycle, the argument for `D-25`'s ordering staying free of deadlocks with event-driven waits.
- CBASE (Kotla and Dahlin, "High throughput Byzantine fault tolerance", DSN 2004) and P-SMR (Marandi, Bezerra and Pedone, "Rethinking state-machine replication for parallelism", ICDCS 2014): parallel execution of an ordered log, where a command waits only for the earlier commands it depends on; CBASE's parallelizer keeps a graph of these dependencies, which the map of futures replaces by the latest batch per key.
- MySQL's dependency tracking by write set for its parallel replica (`binlog_transaction_dependency_tracking=WRITESET`, MySQL 8.0): a hash map from each key to the last transaction that wrote it gives each transaction its predecessor in O(k), the shape of the map of futures.
- Kahn's topological sort, with a count of open predecessors per batch that makes it ready at zero: the alternative to waiting on one future at a time, at O(k) per completion instead of a wake per blocking batch; the plan keeps the wait on one future unless the scaling test shows the wakes cost more.
- Per-key serial executors and actor mailboxes: one chain per key, which a batch with several keys joins in each, so it runs when it heads all of them, as the ready set.
- Session guarantees (Terry et al., "Session guarantees for weakly consistent replicated data", PDIS 1994) and COPS (Lloyd et al., "Don't settle for eventual", SOSP 2011): the hold gives a request read-your-writes across the two clusters, as COPS's dependency check waits until a write's dependencies are visible.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-8` | `R-PRX-91`, `R-PRX-92`, `R-PRX-94`, `R-PRX-95` … `R-PRX-97`, `R-PRX-99`, `R-TST-9` |
| `C-9` | `R-PRX-93` |
| `C-15` | `R-TST-9`, `R-TST-10` |

## Sources

- The roadmap's Milestone 2 and the queue's code, `InMemoryEventStore`, `Deliverer` and `Ingestion`.
- [018](../018-queue-spill/spec.md), whose spill bounds the batches in memory, and [011](../011-metrics/spec.md), whose queue metrics the running counts serve.
