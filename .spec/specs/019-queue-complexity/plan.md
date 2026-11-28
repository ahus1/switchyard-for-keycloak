# 019 Queue complexity: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [018 plan](../018-queue-spill/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-256`; they are in [decisions.md](../../decisions.md).
The change is inside `switchyard-proxy`: the store's seam (`SwitchyardEventStore`, `C-12`) keeps its operations, apart from the hold's one (`D-257`), the wire format and the options do not change.

## Spec changes

Made in the spec with this plan, for the review:

- `R-PRX-95` names the hold key and the latest queued batch with it, not a map of futures with a compare-and-set.
  Why: the hold's keys are the ordering keys and `r:<realm>` of a batch with single-use keys (`holdKeys` of the store), a superset; the chain of a hold key already ends in its latest batch, and its removal of a batch that is not the last leaves the last as it is, which is what the compare-and-set was for.
- `R-PRX-93` costs O(items × the queued batches that name the same user or session), not O(items).
  Why: `R-PRX-24` drops the snapshots that a logout removes from the batches that name its user or session, which are the batches of its chain; they are few, but not a constant.
- `R-PRX-92` defines when a batch waits (`D-263`), which restates `R-MET-11`.

## Today

The code is `InMemoryEventStore` (1,289 lines): per target a `Queue` with `open`, a `ConcurrentSkipListMap` of `Entry` by `seqId`, under one `lock` for both targets and the spill's writer and reader threads.
Each `Entry` has its ordering `keys` (`u:`, `s:`, `k:`), its `holdKeys`, `claimed`, `notBefore` for the backoff and `countedUntil` and `failedFor` for the expiry.
`DeliveryWorker` ticks every `delivery.poll-interval`, calls `expire` and `claimNext`; `Deliverer` sets a timer of the backoff plus 5 ms after a failed attempt and calls `notifyFinished`; `Ingestion` calls `claim(target, seqId)` for the delivery before the answer; `RequestHold` polls `hasOpen` every 25 ms.
Spilled batches are no `Entry`: they are in `Spill.spilled` until the reader puts them in `open` (018).

## Investigations first

Each ends with a short note in this plan:

1. Where the readiness of the target gates a claim: `DeliveryWorker` or `Deliverer`, and what a tick does while the target is not ready, to confirm that the worker's tick is the event that `R-PRX-96` names and that no claim happens for a target that is not ready.
2. That a hold meets no spilled batch: draining starts only with an empty spill (`R-PRX-12`, 018) and spills nothing, so `hasOpen`'s check of `Spill.spilled` can go; and that `acceptedAt` never decreases with `seqId` in `open`, so the oldest accepted time is the head's.
3. Which callers hold the store's lock while calling out, so that no future's callback runs under it (`R-PRX-97`).

### Results of the investigations

1. Readiness gates every claim outside the store.
   `DeliveryWorker.pump` reads `readiness.isReady(target)`, calls `expire(target, ready)` and returns before `claimNext` when the target is not ready; `Ingestion` claims a synchronous batch only when `readiness.isReady(target)` holds.
   So the store never claims for a target that is not ready, and the worker's tick, the target turning ready, a read-back and a finished attempt are the events that wake a claim; the store needs no readiness of its own, and `claimNext` is the one place that promotes the batches whose backoff has passed (`D-260`).
2. A hold meets no spilled batch.
   `Limits.maySpill` is true only in a stable mode and for the unserved cluster, so nothing spills while draining; a cutover into draining waits for `spilledBatches == 0`, no parked keys and no resync (`CutoverCheck.backlogSpilled`, `R-PRX-12`).
   `hasOpen`'s check of `Spill.spilled` can go.
   `acceptedAt` is taken with `clock.instant()` and `seqId` with `sequencer.next()` under the same lock, in `storeLocked` and in `echo`, and a spilled batch keeps its time while it is read back in `seqId` order before any later batch enters memory, as a target that spills keeps spilling until the spill is read back; so the first entry's time is the oldest, except when the clock steps back (`D-259`).
3. No caller holds the store's own lock while calling out.
   `Ingestion` and `DeliveryWorker` hold `Deliverer.claimLock` around `store.store`, `claim` and `claimNext`, and `Deliverer.complete` and `release` call without it; the store already runs its listeners after it leaves its lock (`behindItemListeners`).
   The futures are completed after the store's lock and, where it applies, inside `claimLock`, which nothing under it blocks (`Deliverer.claimLock`); the hold hands the completion to the request's context, so no hold's code runs under either lock.
   No change to the plan or the spec.

## switchyard-proxy

### Indexes of a `Queue`

All under the store's lock, built when an `Entry` enters `open` and torn down where it leaves (`D-256`):

- `chains`: per hold key an insertion-ordered set of the entries that name it; the insertion order is the `seqId` order, as entries enter `open` in `seqId` order, at ingest, at an echo and at a read-back (018); the head and the last entry cost O(1), a removal O(1).
- `ready`: a `TreeSet` of the unclaimed entries that head the chain of each of their ordering keys and are not in backoff, by `seqId`; an entry with no ordering key is in it from the start.
- `backoff`: a `TreeMap` of the entries after a failed attempt by `notBefore`, which `claimNext` promotes to `ready` when they are due and head their chains, so the store needs no timer: the deliverer's timer of the backoff plus 5 ms and the worker's tick call `claimNext`.
- `failing`: the entries with `countedUntil` set, which `expire` walks, in place of `open`.
- Counts: `claimedCount`, and the bytes already kept (`memoryBytes`, `openBytes`), so `stats` reads them; `oldest` is `open.firstKey()` as today, the oldest accepted time the first entry's (`D-259`).
- `logouts`: per user and per session the queued entries with a logout or a deletion, for `R-PRX-25`.

An entry's end (`D-258`) is one method, `end(entry, how)`, which every path calls: `complete`, `expire`, `purge`, the loss of the spill, the supersede and the emptied batch.
It removes the entry from `open`, its chains, `ready`, `backoff`, `failing` and `logouts`, moves the next entries of its chains to `ready` when they now head all their chains, and collects its future, to complete after the lock is released.

### Operations

| Operation | Now | Change |
|---|---|---|
| `claimNext(target, limit)` | scan of `open` with a set of blocked keys | promote due entries of `backoff`; pop up to `limit` from `ready`, mark claimed |
| `claim(target, seqId)` | scans before and after | the entry is claimable when it is in `ready` and due |
| `complete`, `release`, `expire` | scan; `release` sets `notBefore` | `end` (`D-258`); `release` moves the entry from `ready` to `backoff` and sets `countedUntil`; `expire` walks `failing` |
| `store` | `anyWaiting` scan; `supersede` scans the origin's `open`; `dropSuperseded` scans its logouts | `fresh` from `ready` or `backoff` not empty (`D-263`); `supersede` walks the chains of the logout's user and session; `dropSuperseded` reads `logouts` |
| `stats` | streams over `open` | the counts |
| `hasOpen` | scan | `blocking(target, keys)` (`D-257`) |
| `purge`, the loss of the spill, `close` | O(n) | O(n); the indexes are cleared in the same pass |

`supersede` that empties a batch ends it with `end`, and the batch is not delivered (`R-PRX-94`); one that only drops items leaves the entry in its chains.
An echo (`R-PRX-27`, `R-PRX-83`) and a batch read back join the chains as a batch at ingest does; a parked key is no entry and joins nothing.

### The hold

`SwitchyardEventStore.hasOpen` becomes `Optional<CompletionStage<Void>> blocking(ClusterName target, Set<String> keys)` (`D-257`): empty when no queued batch of the target names any hold key, otherwise the future of the latest such batch, which completes with its end.
`RequestHold.await` calls it, adapts the stage to a Vert.x `Future` on the request's context, and on completion asks again; the 25 ms timer goes, and the deadline stays a timer.
A held request that times out or whose request is cancelled marks its waiter cancelled; the future skips it (`R-PRX-98`).
The futures are `CompletableFuture<Void>`, completed after the lock is released, so no callback runs under it; the Vert.x adaptation moves it to the waiter's context (`R-PRX-97`).
The hold's span becomes a child span with links (`R-TRC-8`), in `RequestHold` and `Tracing`; the store gives each queued batch's ingest span context, which it keeps already as `Context`, up to 10 for a hold.

### The lock

The first step keeps the one lock; the scaling test (`R-TST-10`) and a measurement under the spill's threads show whether a lock per target pays off, and only then does the plan change (`D-264`).

## Tests

- `InMemoryEventStoreReference` in the test sources: a copy of the store before this change, kept unchanged, for `R-TST-9` (`D-261`).
- `EventStoreEquivalenceTest`: the same random sequence on both stores with a fixed seed and a fake clock, of ingests with users, sessions and single-use keys, logouts, claims with a limit, completions, failed attempts with a backoff, expiries with the target ready and not, purges and the spill's reads; it compares the claims in order, the drops, the ends and the holds that release; it leaves out the empty batch that the reference delivers and the new store ends (`R-PRX-94`) and the waits that `D-263` defines differently, which the test lists.
  With a larger number of sequences in the extended profile.
- `EventStoreScalingTest` (`R-TST-10`): 3,000 and 30,000 batches, a fixed number of each operation, a ratio of 5 per call (`D-262`).
- `InMemoryEventStoreTest` gains the cases of the rules: a future that completes with the end only, a retry that keeps the successors blocked, a given-up batch that releases them, a keyless batch, an emptied batch, a cancelled waiter, a batch read back that joins the chains, and the echoes.
- `RequestHoldTest`: the hold releases on the event, times out, overflows, and records the span with its links.

## Decisions

- `D-256` The indexes are chains per hold key, a ready set, a backoff map, a set of the failing entries and running counts, all in the store under its lock.
  Why: they are the least that gives each operation of the spec its cost, with no structure that a second thread must keep consistent; the entries enter `open` in `seqId` order, so a chain needs no sorting.
  Rejected: a map of futures with a compare-and-set, which a chain's last entry replaces (`R-PRX-95`); a graph of dependencies as CBASE's, which stores more than the latest batch per key; Kahn's counts of open predecessors, which cost O(k) at each end but add a field to maintain; kept as the fallback if the scaling test shows the wakes cost more.
  Revisit: when the scaling test or a profile shows the lock as the limit.
- `D-257` The hold asks the store for the future of the latest batch that names its keys, and the store completes it outside its lock.
  Why: the store knows the batches and the ends, the hold only the request; a future per entry costs one object per queued batch, about 16,000 to 32,000, which the heap holds.
  Rejected: a callback registered with the store, which would run under its lock; a future created only when a hold asks, which needs the end to find the waiters and gains one object per batch.
- `D-258` Every end of an entry goes through one method.
  Why: the indexes stay consistent only if no path forgets one; the spec lists the ends (`R-PRX-97`).
- `D-259` The oldest accepted time is the first entry's in `open`, and the oldest `seqId` its key, as now.
  Why: entries are accepted in `seqId` order; the first entry is the oldest unless the clock stepped back, and then the gauge shows a smaller age than the real one for a moment.
  Rejected: a second ordered index by accepted time, for a clock that steps.
- `D-260` Backoff promotion happens in `claimNext`, with no timer in the store.
  Why: the deliverer sets a timer after each failed attempt already and the worker ticks, so a due entry is claimed within one tick; a timer in the store would need a scheduler and a thread.
  Rejected: a `ScheduledExecutorService` per target.
- `D-261` The old store stays in the test sources as the reference of the equivalence test.
  Why: its rules are the ones of `D-25`, `R-PRX-24` and `R-PRX-25`, proven by the tests of the previous milestones; comparing against it checks the new indexes against the old scans with no second description of the rules.
  Rejected: a model written for the test, which restates the rules and can differ from the old store in the same way as the new one.
  Revisit: once the new store has run for a release, the reference may go.
- `D-262` The scaling test compares the cost per call at two sizes and asserts a generous ratio, as a unit test in the regular build.
  Why: a scan that grows with n fails and a slow machine does not; the number of operations is fixed, so the test takes a few seconds.
  Rejected: a harness such as JMH, which needs its own build and its own noise rules; an absolute time, which a shared runner breaks.
- `D-263` A batch waits for the lag (`R-MET-11`) when `ready` holds an entry or `backoff` is not empty.
  Why: the O(1) check; today's definition counts also an entry behind one that a batch in delivery holds back, through another key, which the lag's purpose, to sample batches that found the proxy idle, does not need.
  Rejected: a count per entry of the claimed batches that block it, which a claim updates in the chain of each of its keys.
- `D-264` The store keeps its one lock for both targets until a measurement shows a cost.
  Why: with the indexes, each critical section is short; a lock per target changes the cross-queue operations, the echo and the logout rules, which reach the other target's queue.
  Revisit: after the scaling test and a run with the spill's threads on.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-PRX-91`, `R-PRX-92`, `R-PRX-94`, `R-PRX-99` | `InMemoryEventStoreTest`, `EventStoreEquivalenceTest` |
| `R-PRX-93` | `EventStoreEquivalenceTest` (logouts), `InMemoryEventStoreTest` |
| `R-PRX-95`, `R-PRX-96`, `R-PRX-97`, `R-PRX-98` | `InMemoryEventStoreTest`, `RequestHoldTest`, `DelivererTest` |
| `R-TRC-8` | `RequestHoldTest`, `TracingTest` |
| `R-TST-9` | `EventStoreEquivalenceTest` |
| `R-TST-10` | `EventStoreScalingTest` |
| `A-79` | review |

## Risks

- A path that removes an entry and not its indexes leaves a batch in a chain, which blocks its successors for good; `end` is the one path, and the equivalence test runs the ends of every kind.
- The oracle test passes where its sequences do not reach a state; the sequences mix every operation and the extended profile runs more.
- The futures add an object per queued batch, and a completed future with no waiters is cheap; at the default `64M` and the smallest batches, about 32,000 of them.
- A hold now wakes on an end and asks again; a batch that ends and is replaced by one with the same key in the same moment makes the hold ask again, which costs a lookup, and the hold's timeout bounds the loop.

## Results of the peer review

A review by another model family (`gpt-6.2-sol`) of the whole diff found seven points.

- Fixed: a timed-out hold kept its state alive through its registration on a pending batch; cancelling a waiter now drops its action.
- Fixed: a timeout that fires before the waiter is set, which only happens off the request's context, as in unit tests, no longer fails.
- Not fixed, as the old store behaved the same: a request that disconnects keeps its hold slot until the timeout, and the cutover's spill check is not atomic with an ingest that holds stale limits.
- Not fixed: concurrent `flush` calls may complete another operation's futures; the waiters only schedule work on a context and never block, so no progress depends on which thread completes them.
- Not fixed: a retry promoted from `backoff` is not checked again against a clock that moves backwards; retries use the wall clock, as before.
- To check in T-255: the logout prune finds snapshots by the envelope's keys, and the reference by the items' fields; the equivalence test's sequences use envelopes that name every key.

## Results of the scaling test and the lock

`EventStoreScalingTest` makes 200 calls of each operation on a queue of 3,000 and then of 30,000 batches, and allows 5 times the small queue's cost per call plus 2 µs.
The new store's ratios are 0.45 to 1.0; the reference store's are 6.7 to 13.9 for every operation but `complete` (1.14), so the test fails against it.
Four threads mixing the operations on both targets make 700,000 calls per second at 3,000 batches and 1.26 million at 30,000, in under 0.1 s; the reference needs 2.6 s for the smaller queue.
The test takes 0.6 s.
Decision `D-264` stands: one lock, as no measurement shows a cost.
The run does not include the spill's writer and reader threads, which wait for the store's lock only briefly; a cost with them would show in the soak tests, and `D-264` is revisited then.
