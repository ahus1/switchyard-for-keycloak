# 019 Queue complexity: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the investigations first, then the reference and the equivalence test, which guard every later change, then the indexes, the counts, the logout rules, the hold, its span, the scaling test and the closing.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
All tasks change `InMemoryEventStore` or its callers, so none runs in parallel with another; each goes to a Sonnet sub-agent with fast tests, and the coordinator reviews and commits.
A change that users or operators notice adds its line to the release notes in the same commit (T-254).

## Handover

All tasks are done, and the feature is accepted.
Open: the spill's writer and reader threads are not in the scaling test's threaded run; `D-264` is revisited if a soak test shows a cost.
T-250 keeps the chains as a `TreeSet` by `seqId` per hold key, not a linked list, since a successor in a linked set is not found in O(1); the plan's chains of `D-256` mean this.
T-249 reads the number of sequences from `-Dswitchyard.equivalence.sequences`, as the proxy module has no extended profile; the default is 60 sequences of 400 steps.

## Phase A: investigations

- [x] **T-248 Readiness, spilled holds and accepted times.**
  The three investigations of the plan: where the target's readiness gates a claim and what a tick does while it is not ready; that a hold meets no spilled batch and `hasOpen`'s check of the spill can go; that `acceptedAt` never decreases with `seqId` in `open`; and which callers hold the store's lock while calling out.
  Done when: the plan's investigation notes state each result with the code that shows it; a result that differs from the plan is a proposed change to the plan or the spec.

## Phase B: guards

- [x] **T-249 The reference and the equivalence test.**
  A copy of `InMemoryEventStore` in the test sources, unchanged, and `EventStoreEquivalenceTest`, which applies the same seeded random sequence to the reference and to the store, and compares the claims in order, the drops, the ends and the holds that release (`R-TST-9`, `D-261`).
  The sequences mix ingests with users, sessions and single-use keys, logouts, claims with a limit, completions, failed attempts with a backoff, expiries with the target ready and not, purges and the spill's reads, on a fake clock; the extended profile runs more sequences.
  Prerequisites: T-248.
  Done when: the test passes with the store as it is, a deliberately broken rule in the store makes it fail, and the test lists where it will accept a difference (`R-PRX-94`, `D-263`).

## Phase C: the store

- [x] **T-250 Chains, the ready set and the claim.**
  Per `Queue` the chains per hold key, the `ready` set and the `backoff` map; one `end` method that every end of an entry calls, `claimNext` and `claim(target, seqId)` through the ready set, and the entries of an echo and of a read-back joining the chains (`R-PRX-91`, `R-PRX-96`, `R-PRX-97`, `R-PRX-99`, `D-256`, `D-258`, `D-260`).
  Prerequisites: T-249.
  Done when: `InMemoryEventStoreTest` covers a retry that keeps the successors blocked, a batch given up that releases them, a keyless batch, a batch read back and the echoes; the equivalence test passes.

- [x] **T-251 Counts, expiry and the lag's mark.**
  The running counts of the pending, in-flight and failing batches and their bytes, `stats` from them, the oldest batch and accepted time from the head, `expire` over the failing entries, and `fresh` from the ready set and the backoff map (`R-PRX-92`, `D-259`, `D-263`).
  Prerequisites: T-250.
  Done when: `InMemoryEventStoreTest` covers the counts through every end, the expiry that counts only the time while the target is ready, and the mark; the equivalence test passes, with the difference of `D-263` listed.

- [x] **T-252 The logout rules and the emptied batch.**
  `R-PRX-24` through the chains of the logout's user and session, `R-PRX-25` through the index of the queued logouts, and a batch that loses its last item ending at once, with its futures completed (`R-PRX-93`, `R-PRX-94`).
  Prerequisites: T-251.
  Done when: the equivalence test covers the logouts of every kind and passes, the emptied batch is not delivered and counts as dropped as the ingest's drops do (`R-PRX-26`), and `InMemoryEventStoreTest` covers a batch that only shrinks and keeps its place.

## Phase D: the hold

- [x] **T-253 The event-driven hold.**
  A future per queued batch, completed after the store's lock is released; `blocking(target, keys)` in place of `hasOpen`; `RequestHold` waiting on one future at a time on the request's context, asking again on each completion, and marking a cancelled waiter, which the future skips (`R-PRX-95`, `R-PRX-97`, `R-PRX-98`, `D-257`).
  Prerequisites: T-252.
  Done when: `RequestHoldTest` covers the release on the event, the timeout, the overflow and the cancelled waiter; no callback runs under the lock; the end-to-end tests of the hold stay green.

- [x] **T-254 The hold's span.**
  The child span `switchyard hold` with the target, the number of keys and the outcome, its `ERROR` status for `timeout` and `overflow`, and up to 10 links to the ingest spans of the batches it waits for, in place of the two attributes of the server span (`R-TRC-8`); a line in the release notes' Upgrading section for the attributes that go.
  Prerequisites: T-253.
  Done when: `RequestHoldTest` and `TracingTest` cover the span, its status and its links, and the end-to-end test that reads Jaeger finds the span in a held request's trace.

## Phase E: cost and closing

- [x] **T-255 The scaling test and the lock.**
  `EventStoreScalingTest`: 3,000 and 30,000 batches, a fixed number of ingests, claims, completions and checks of a hold, a ratio of 5 per call (`R-TST-10`, `D-262`); and a run with the spill's threads on, whose result decides `D-264` in the plan's notes.
  First, a peer review of the feature's diff against `main` (the store's indexes, the futures and the hold) by a second agent of another model family (user decision), asking for bugs in the chains, the lock and the completion of futures; each finding is fixed, or noted in the plan with the reason it is not.
  Prerequisites: T-254.
  Done when: the peer review's findings are handled, the test passes and fails against the reference store, it takes no more than a few seconds or runs in the extended profile, and the plan's notes record the measurement and the decision on the lock.

- [x] **T-256 Guides and closing.**
  The operations guide's section on the hold (an event releases it, the span shows the wait), the architecture guide's queue, the testing guide's reference store and scaling test, the code map, the threat model if a flooded queue's cost changes, the roadmap and the release notes, each reviewed against the feature's commits.
  Prerequisites: T-255.
  Done when: markdownlint, lychee and `CheckIds.java` pass, the extended tests are green, and the spec, plan and tasks are accepted with all tasks done.
