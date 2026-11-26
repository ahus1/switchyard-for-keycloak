# 019 Queue complexity

Status: draft, a collection of ideas; not reviewed.

## Goal

The proxy's queue costs the same per batch whether it holds ten batches or the tens of thousands that `switchyard.queue.memory-size` admits, so a long backlog drains in linear time and the hold of a draining switch does not stall the event loop.
Each operation on the queue and each check of a hold costs O(1), or O(log n) in the batches or O(log k) in a batch's keys, never a scan of the queue (user input).
Waiting batches and held requests wake on events from the batches they wait for, not by polling.
This is Milestone 2l, after the spill of [018](../018-queue-spill/spec.md), which bounds the batches in memory but not the cost of each operation on them.

Personas: the on-call SRE, who drains a switch with a backlog, and the application owner, whose users should not wait on the proxy.

## Scope

In scope: the in-memory store's ingest, claim, completion, expiry and statistics, and the hold's check (`R-PRX-19`), with a benchmark of them.

Out of scope:

- Changes to the rules of ordering (`D-25`), holds or logouts (`R-PRX-24`, `R-PRX-25`); only their cost changes.
- The spill files of 018.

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

## Ideas

- THE proxy SHALL keep per target a count of the queued batches per ordering key, so the hold's check costs O(k), and SHALL release a held request when the counts of its keys drop to zero, instead of checking every 25 ms.
- THE proxy SHALL keep per ordering key the queued batches in `seqId` order and a set of the batches that head every chain of their keys and are not in backoff, ordered by `seqId`, so a claim costs O(log n) and a completion O(k log n).
- THE proxy SHALL keep running counts of the pending, in-flight and failing batches, take the oldest batch from the head of the queue, and expire only the batches that failed, so statistics cost O(1) and an expiry costs O(failing).
- THE proxy SHALL index the logouts queued for each target by user and session, so the rules of `R-PRX-24` and `R-PRX-25` cost O(items) per batch.
- THE tests SHALL include a benchmark that fills a queue with 30,000 batches, measures ingest, claim, completion and the hold's check before and after, and fails when an operation's cost grows with n.
- WHEN the proxy holds a public request, THE proxy SHALL record the hold as a child span `switchyard hold` of the request's server span, from the start of the hold to its release, with the target, the number of ordering keys and the outcome `released`, `timeout` or `overflow` as attributes, so a trace shows where a request waited and how the wait ended.
  A hold that ends in `timeout` or `overflow` SHALL set the span's status to `ERROR` with the outcome as its description, while the request goes on to the cluster; OpenTelemetry knows no warning status, and only `ERROR` makes the trace stand out in a search (user input).
  Today the hold adds only the attributes `switchyard.hold.millis` and `switchyard.hold.outcome` to the server span (`R-TRC-5`), which shows no wait in the trace's timeline; the span replaces these attributes, without keeping them for existing dashboards, as Switchyard is still in milestone 2; with an event-driven release, the span also shows when the last batch of the request's keys was delivered.
  The span SHALL carry a span link to the ingest span of each batch it waits for, up to 10 links, as these spans exist when the hold starts; a trace then leads from the held request to the batch that held it, its delivery, and the change on the other cluster that caused it.
- THE proxy SHALL keep per target a map from each ordering key to the future of the latest queued batch with that key, which the ingest replaces and the batch's end completes, with a compare-and-set, so the batch does not clear a newer batch's entry (user input).
  A held request, or a batch whose key a batch before it still holds, waits on one future only, of a batch that blocks it; when that completes, it checks its keys again and waits on the next blocking batch, or goes on.
  A batch read back from the spill joins the map as it enters memory and waits only on the entries there, never on a batch still on disk: memory holds the lowest `seqId`s of the target (018), so a batch on disk never comes before one in memory (user input).
  Whether the map replaces the store's one lock for both targets or only the polling is for the plan, from what the implementation needs (user input).
  Why one: waiting on all keys at once needs a join that costs O(k) per wake and can wait on futures that a later ingest replaced; one future at a time stays simple and still ends, as each wake follows the completion of one batch.
- THE proxy SHALL always make progress: each future completes on every end of its batch, delivered, failed, expired, purged, lost with the spill or dropped as superseded; nothing waits while holding the queue's lock or on a batch after itself in `seqId` order, so no cycle of waits forms; and a hold keeps its timeout and its bound of 1,000 held requests, so a missed event costs a timeout, not a stuck request.
  The futures complete on the Vert.x context of their waiter, so no callback runs on the writer's or the reader's thread of the spill or blocks the event loop.
- The hold by requests in flight of [017](../017-in-flight-hold/spec.md) adds checks to the same path, so it benefits from the event-driven release.

## Prior art

The queue is a case of ordered execution with known conflicts: one sequencer orders the batches, each batch names its keys, and only batches that share a key keep their order.
The plan takes its design from these, not from scratch (user input):

- Calvin (Thomson et al., "Calvin: fast distributed transactions for partitioned database systems", SIGMOD 2012): a sequencer orders transactions whose keys are known, and a lock manager grants each key's lock in that order; locks requested in one global order form no cycle, the argument for `D-25`'s ordering staying free of deadlocks with event-driven waits.
- CBASE (Kotla and Dahlin, "High throughput Byzantine fault tolerance", DSN 2004) and P-SMR (Marandi, Bezerra and Pedone, "Rethinking state-machine replication for parallelism", ICDCS 2014): parallel execution of an ordered log, where a command waits only for the earlier commands it depends on; CBASE's parallelizer keeps a graph of these dependencies, which the map of futures replaces by the latest batch per key.
- MySQL's dependency tracking by write set for its parallel replica (`binlog_transaction_dependency_tracking=WRITESET`, MySQL 8.0): a hash map from each key to the last transaction that wrote it gives each transaction its predecessor in O(k), the shape of the map of futures.
- Kahn's topological sort, with a count of open predecessors per batch that makes it ready at zero: the alternative to waiting on one future at a time, at O(k) per completion instead of a wake per blocking batch; the plan keeps the wait on one future unless the benchmark shows the wakes cost more.
- Per-key serial executors and actor mailboxes: one chain per key, which a batch with several keys joins in each, so it runs when it heads all of them, as the set of ready batches in the ideas above.
- Session guarantees (Terry et al., "Session guarantees for weakly consistent replicated data", PDIS 1994) and COPS (Lloyd et al., "Don't settle for eventual", SOSP 2011): the hold gives a request read-your-writes across the two clusters, as COPS's dependency check waits until a write's dependencies are visible.

## Open questions

- Whether the benchmark runs in the regular build or the extended profile, and which thresholds it asserts.
- Whether 2l moves ahead of 2j and 2k, as 017 builds on the hold.
