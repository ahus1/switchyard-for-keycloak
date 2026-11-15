# 003 Correct with many nodes and every flow: tasks

Status: implemented; awaiting milestone review.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
Where a task says so, `./mvnw -B verify -Pextended` must be green as well (`C-15`, `D-50`).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
`FlowsIT` grows step by step: each task adds the steps of `R-E2E-6` it makes pass.

## Phase A: risk

- [x] **T-39 Spike: providers, locks and session close.**
  Under the `spike` profile, prove the facts the plan marks "spike":
  the three wrapper factories as default providers on 26.6.4 and 26.8.2, and on 26.8.2 also with `stateless` (`D-39`);
  a NOWAIT pessimistic lock through JPQL that fails at once while another transaction writes the row, and a session-row delete that waits for it, on PostgreSQL (`A-34`, `D-38`);
  the listener provider's `close()` after the 26.8.2 after-rollback detach of a reused refresh token (`D-44`);
  26.8.2 with `stateless` starting on a clone of a 26.6.4 database with only `cache-embedded-cluster-name` added (`SC-3`);
  and `GREEN`'s apply waiting on a row lock held from the test (`D-49`).
  The wrappers may only delegate and log at this point.
  Done when: each fact holds on both versions where it applies, and the plan marks it "verified"; if one fails, stop and report.

## Phase B: wire contract and proxy

- [x] **T-40 Wire contract.**
  `singleUseKeys` and `unguarded` in the envelope, the items `SINGLE_USE_PUT` (with an optional expiry), `SINGLE_USE_REMOVE` and `TOKEN_REVOKE`, the key hash, `revokedTokens` in the resync request, and the single-use items in `BatchSummary` (`R-WIRE-1`, `R-WIRE-2`, `R-WIRE-10`, `R-WIRE-11`, `R-CFG-4`).
  Done when: `WireContractTest` covers a round trip of each new item and field, a 2a batch without them, and the hash of a revoked token matching that of its `.revoked` key; `ShutdownReportTest` shows hashes and token IDs but no keys or notes.

- [x] **T-41 Ordering by single-use key.**
  The event store's key `k:<hash>`, and ingestion's rejection of a `singleUseKeys` list with `null` (`R-DLV-2`, `R-DLV-5`).
  Done when: `InMemoryEventStoreTest` and `DeliveryTest` cover two batches that share only a key hash, and `IngestionTest` covers the validation.

- [x] **T-42 Logout ordering.**
  Superseding and the logout echo in the event store, and the status counters (`R-PRX-24` … `R-PRX-27`, `D-46`).
  Done when: `InMemoryEventStoreTest` covers each matching rule of `R-PRX-24`, a claimed batch in the other queue (`R-PRX-25`), an emptied batch (`R-PRX-26`) and the echo with its `seqId` while draining and its absence in steady modes (`R-PRX-27`); `FlowsIT` has step 6, disabled until T-45.
  Step 6 needs the guard's session-row lock: without it, a snapshot read on `GREEN` before the logout's apply can reach the proxy after that logout was delivered, so `R-PRX-25` finds nothing to match.

- [x] **T-43 Per-request hold.**
  The hold in the public routes, its options and status counters (`R-PRX-19` … `R-PRX-22`, `R-CFG-1`, `D-47`).
  Done when: `HoldTest` covers the cookie and each token parameter, a malformed token, release on completion, the timeout, the request limit and no hold in steady modes; `SwitchyardConfigTest` covers the options; `FlowsIT` passes step 5.

- [x] **T-44 Routing table.**
  Done when: `RoutingTest` has one case per row of the spec's routing table, and every row passes without new routing code (`R-PRX-23`); a row that fails means stop and report.

## Phase C: SPI

- [x] **T-45 Race guard.**
  The guarded send after the commit, the unguarded fallback with its `WARN` line, the batches without rows and those with only single-use items, and the guarded resync (`R-SPI-28` … `R-SPI-32`, `R-SPI-43`, `R-RSY-2`, `D-38`).
  Remove the prepare hook, `UserLocks` and its test, and the system property `switchyard.spike.guard`.
  Done when: `GuardIT` holds a user's row lock from the test and shows the retries, the release before the timeout, and the unguarded send with its `WARN` line after it; `ResyncIT` covers a resync that fails on a held lock; `FlowsIT` passes step 6, enabled again.

- [x] **T-46 Multi-node test.**
  The `extended` profile and `MultiNodeIT`, promoted from `MultiNodeRaceSpike`, which is removed with any spike code of T-39 no later task needs (`R-E2E-5`, `D-50`).
  Done when: `./mvnw -B verify -Pextended` shows no difference in any scenario over 20 runs each, and the default build does not run it.

- [x] **T-47 Single-use records.**
  The single-use wrapper's capture, the batch realm of `D-43`, apply with `put`, `replace` and `remove`, the PAR key translation and the immediate writes of a rolled-back transaction (`R-SPI-34`, `R-SPI-35`, `R-SPI-44`, `R-APL-17`, `D-42`, `D-51`, `D-52`).
  Done when: `CaptureContextTest` covers the key mapping, the PAR key, the skipped prefixes, the last write per key and a rollback; `ApplyIT` covers each item kind, an expired put, a replace of an absent record and the PAR key on both versions; `FlowsIT` passes step 2.

- [x] **T-48 Revoked tokens.**
  The stub interfaces, the revoked-token wrapper, the `.revoked` mapping with one item per token ID, apply with its fallback, and the resync of revoked tokens (`R-SPI-41`, `R-APL-17`, `R-RSY-4`, `R-RSY-5`, `R-SPI-25`, `R-DLV-9`, `D-40`, `D-41`).
  Done when: `FlowsIT` passes step 3 with `BLUE` on 26.6.4 as the source; `ApplyIT` applies a `TOKEN_REVOKE` on both versions; `ResyncIT` heals a lost revocation; `DispatcherTest` shows the token IDs in the `WARN` line's resync body.

- [x] **T-49 Detached client sessions.**
  The deferred capture of `R-SPI-33` and the removal of unlisted client sessions on every `SESSION_SYNC` (`R-APL-16`, `D-44`).
  Done when: `FlowsIT` passes step 1, and `ApplyIT` shows a `SESSION_SYNC` removing an unlisted client session.

- [x] **T-50 User changes without events.**
  The cluster wrapper, the realm-wide `WARN` line, the disabled-cache detection and the refresh capture (`R-SPI-37` … `R-SPI-40`, `R-SPI-42`, `D-45`), and recovery codes for the test user (`D-49`).
  Done when: `FlowsIT` passes step 4, and `CaptureIT` shows the `WARN` line for a realm-wide invalidation.

## Phase D: end to end, documentation and closing

- [x] **T-51 Stateless.**
  `StatelessIT` in the `extended` profile (`R-E2E-7`, `D-48`).
  Done when: `./mvnw -B verify -Pextended` passes it.

- [x] **T-52 Documentation.**
  `docs/operations.md` as the plan describes (`R-DOC-2`), the known limitations, `CA-8` and `CA-9` in the constitution, and the threat model's entries of the plan.
  Done when: the user has reviewed it.

- [x] **T-54 Echo all logouts.**
  The echo of `USER_LOGOUT` and `GRANT_REVOKE` while draining (`R-PRX-27`, `D-55`), and `L-22` in the documentation.
  Done when: `InMemoryEventStoreTest` shows the echo of both while draining.

- [ ] **T-53 Close the milestone.**
  As T-33: check the requirement → test mapping, remove redundant tests, run `./mvnw -B verify -Pextended`, report the duration of both builds, set the statuses to implemented, and update `docs/prfaq.md` and `AGENTS.md` where needed.
  Done when: the user has reviewed the milestone.
