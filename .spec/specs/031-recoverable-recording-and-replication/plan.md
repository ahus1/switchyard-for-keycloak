# 031 Recoverable recording and replication: technical plan

Status: accepted; frozen.

This plan implements the [accepted specification](spec.md) for Switchyard for Keycloak under the [constitution](../../constitution.md).
The source database owns outstanding work, the destination database owns receipts and the single controller owns sequencing, not durability.
The [decision log](../../decisions.md) records the approved decisions.

## Spec changes

The maintainer approved asynchronous delivery on the steady direct route (`CA-36`, `R-SPI-118`).
Do not promise transactional protection on the strength of a successful login test.
The transaction and timeout checks below are prerequisites for proceeding with the design, not exceptions to the specification.
If they fail, return to specification review before building the dependent paths.

## Versions and feasibility

Keep Java 21, the existing Maven build and Quarkus line, and one shaded extension compiled against 26.6.4.
Exercise 26.6.4, 26.7.5 and 26.8.3 and the [configured paths](../../../.github/supported-versions.json), including the same-minor upgrade.
Use Keycloak's provided JPA, Hibernate and Liquibase, no new runtime or external service.
The nightly remains a compatibility check, not a supported version.

### Prove the commit boundary first

`A-99` is open.
The supported source JARs show why `CaptureContext`'s existing after-completion callback cannot be the durability boundary:

- On 26.6.4 `DefaultInfinispanTransactionProviderFactory` enlists after completion.
  `PersistentSessionsChangelogBasedTransaction` can also hand changes to `PersistentSessionsWorker`, which runs a batch or individual retries in new transactions.
- On 26.7.5 and 26.8.3 the factory also has a prepare path.
  `DefaultInfinispanTransactionProvider.prepareStep` can leave writes for `commitDatabaseUpdates` in another transaction when it cannot lock all rows.
  On 26.8.3 even the default main-transaction setting depends on read-committed isolation.
- `SessionRowListener` currently observes selected Hibernate updates and `CaptureContext` holds thread-local work until close.
  Neither an originating thread's mirror flag nor a receipt in the outer transaction proves anything about another writer's commit.
- On all three patches `EventBuilder.send` uses `KeycloakModelUtils.runJobInTransaction` with a separate session for immediate events.
  Errors default to immediate storage, successes to inline storage, but `storeImmediately` can override either default.
  The inner commit proves only what that transaction wrote, not that the enclosing request or a later session writer has committed.

Use a test-only provider in `switchyard-e2e-providers` and two nodes sharing a database.
Record transaction identity, thread, prepare, actual SQL flush, completion and externally visible rows without payloads.
Force both the normal and deferred paths, including a lock miss, worker retry, row-only changes, create, refresh, logout and offline sessions.
Inject failure before each commit and after the outer commit but before the deferred write.
Observe from a separate connection after restart, not from the cache.
Include mixed user/session batches, event storage, federated storage, revocations and immediate single-use operations.
For `R-SPI-33` pause after the immediate refresh-token reuse error commits but before Keycloak detaches the client session.
Run the relay on the other node while paused, then exercise outer rollback, successful detach and a deferred writer separately.
Repeat with an explicitly immediate success event.
Verify the independently stored event survives outer rollback, no premature snapshot or false logout is dispatched, and a committed model change survives loss of the request's close callback.

For source row changes, test writing through Hibernate's event session on the writer's enlisted connection, not opening a new transaction or recursively flushing.
Carry origin and suppression through the actual writer, proving no echo, loss or double capture when the event and row listeners both run.
For target apply, test the existing `SessionWriter` against the same matrix.
Where Keycloak defers persistence past the commit, keep its semantics: the source ships the deferred transaction as a batch of its own, and the target applies through Keycloak's session provider as a native write would (T-406).
If no supported hook can preserve the whole delivered batch, its receipts and cache semantics, or an irreversible provider effect survives a failed apply, stop and report the affected operations and versions.
`R-SPI-44` covers source rollback handling only; it is not a target atomicity waiver.

#### Source boundary evidence (T-405)

`WriterBoundaryIT` passes on 26.6.4 (13 cases), 26.7.5 and 26.8.3 (12 cases each; the 26.6 worker case does not apply).
Run it per minor with `./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WriterBoundaryIT -Dfailsafe.failIfNoSpecifiedTests=false -Dkeycloak.blue.version=V -Dkeycloak.green.version=V`.
Two nodes share PostgreSQL; on 26.6.4 the second node runs with `user-sessions-infinispan-use-batches` to exercise `PersistentSessionsWorker`.
The test-only probe records a marker row through the writer's own Hibernate session, registered as a before-completion callback, and an independent JDBC connection compares each marker's transaction with the row's `xmin`.
It hooks Hibernate row events, the user and federated storage providers, the user model and the session persister, so bulk JPQL writes that raise no row event are still recorded.
The probe's providers are supported only in images built with `PROBE_NODE`, so the other tests that share `switchyard-e2e-providers` run unwrapped.

| Path | 26.6.4 | 26.7.5 and 26.8.3 |
|---|---|---|
| User, credential, role mapping, federated storage, revocation | request transaction | request transaction |
| Session and offline session insert | after completion, `runJobInTransaction` | the same |
| Session refresh and logout update or delete | after completion | request transaction, persister calls in prepare |
| Batched worker (use-batches) | worker job, retried individually | not applicable |
| `R-SPI-33` detach after the immediate reuse error | after completion | request prepare on 26.7.5, after rollback in a job on 26.8.3 |
| Immediate event | own job, survives outer rollback | the same |
| Inline event | rolls back with the request | the same |
| Single-use `putIfAbsent` | cache only, survives rollback, no row | the same |

Observations, each on every minor where the path exists:

- Every marker commits in the same transaction as its row; after a rollback, a failing deferred write, a killed paused writer or a lasting failure there is neither row nor marker.
- A deferred write that fails once is retried by Keycloak on 26.6.4 and commits once with its marker.
  On 26.7.5 and 26.8.3 the refresh update runs in the request, so the same failure returns 500 and rolls back; the retried refresh token is then treated as reused and the client session removal commits with its markers.
- While a row lock forces the 26.7+ prepare step to fall back to deferred writes, and while a deferred writer or the `R-SPI-33` detach is paused, the observer node and the independent connection see no marker beyond the six-second grace; release commits row and marker together.
- The epoch is read inside the writer transaction on every path.
- The request's mirror flag is visible to writers in the request session only, not to deferred, worker or after-rollback sessions.
  The extension's thread-local apply guard (`D-184`) still covers deferred writes that run on the apply's thread; only the 26.6 use-batches worker runs outside it.
- Revocation through `revoked_token` is captured on the default path; the native-SQL bulk path of stateless revocation raises no row event and needs a provider hook if it must be protected.
- Single-use operations stay outside the database transaction, as `R-SPI-44` assumes.

Conclusion: a writer hook made of Hibernate row events plus the user, federated storage and session persister wrappers, enlisted before completion in the writer's own session, protects inserts, updates, removals and bulk writes on every supported minor without a thread-local close callback.
The source side of `A-99` holds.

#### Target application evidence (T-406)

`WriterBoundaryIT` passes on 26.6.4 (18 cases), 26.7.5 and 26.8.3 (17 cases each), with the same command as T-405.
Both nodes also load the extension, as a GREEN target whose controller and peer are unreachable, so `/switchyard/apply` runs as in production.
The probe records a test receipt once per apply session, in that session's transaction, and orders itself below the extension's wrappers.
A lasting failure is armed on each effect in turn; the receipt's before-completion write fails after every effect has flushed and before the commit.

| Existing apply | 26.6.4 | 26.7.5 and 26.8.3 |
|---|---|---|
| User insert or update, user session insert | receipt transaction | receipt transaction |
| Client session insert of a new session | Keycloak's deferred transaction after the receipt's commit | the same |
| Session update | Keycloak's deferred transaction | receipt transaction |
| Logout delete | Keycloak's deferred transaction | receipt transaction |
| Rejected later item (422) | nothing commits | the same |
| Failure on the user or user-session insert | 500, nothing commits | the same |
| Failure on the client-session insert | 500 after the receipt, user and user session committed | the same |

Observations:

- Everything the apply writes in its own transaction commits with the receipt, and a rejection or failure there leaves neither change nor receipt.
- Keycloak's online session provider persists some session writes after the commit, in a transaction of its own: a new session's client session on every minor, and on 26.6.4 also the session update and the logout.
  It does the same for a native login or refresh; if that deferred write fails, the cache holds the session while the database misses it.
- Deferred writes run on the apply's thread, so the extension's guard (`D-184`) suppresses their capture; the probe's own flag shows `suppressed=false` for them because it reads the session attribute only.
- A prototype that persisted sessions synchronously through `UserSessionPersisterProvider` and removed the cache entries after the commit was atomic on every minor (commit `398d9bb4`).
  It was rejected because it changes Keycloak's semantics between cache and database instead of reproducing them.

Conclusion: the target applies through Keycloak's providers and keeps their semantics between cache and database, including the deferred session writes.
The receipt covers the apply's transaction; a deferred write that fails after it behaves on the target as after a native write, and Switchyard does not reconcile the cache with the database.
On the source, the transaction that commits a deferred write records its own obligation (see the capture design below), so the target receives it as a batch of its own.
Cases 13 to 17 assert the measured deferral per minor; when a Keycloak version persists these writes in the request's transaction, as 27.0 plans to, they fail and this conclusion needs revisiting.
The target side of `A-99` holds on these terms.

`A-102` is a separate gate.
Trace the effective JTA timeout, overrides, delayed cancellation and writes queued before wake through the last possible database commit on each minor.
Hold an uncaptured write across wake and delay worker execution beyond the reported bound.
Check that a late write either cannot commit or commits with protection before relying on the timer.
If the configured timeout is not a bound, do not certify readiness by adding an arbitrary margin.
Bring the evidence back for a decision on an enforceable barrier or additional operating prerequisite.

#### Clone boundary evidence (T-407)

`CloneBoundaryIT` (extended profile) runs two nodes of one version on one PostgreSQL database with the test probe of T-405.
Node 1 keeps Keycloak's defaults and reports its timeouts; node 2 runs with an explicit `transaction-default-timeout` of 10 s, so that real expiry takes seconds, and holds a write 18 s.
A connection of the test's own polls when, if ever, the write becomes visible.
Command per minor: `./mvnw -B verify -Pextended -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=CloneBoundaryIT -Dfailsafe.failIfNoSpecifiedTests=false -Dkeycloak.blue.version=V -Dkeycloak.green.version=V`, about 2 minutes.

| Case | 26.6.4 | 26.7.5 | 26.8.3 |
|---|---|---|---|
| Unmodified node: Narayana default, request transaction | 300 s, 300 s | the same | the same |
| Unmodified node: `transaction-setup-timeout` | 30m | the same | the same |
| Write held in the transaction's body beyond the timeout | 500, rolled back | the same | the same |
| Write paused in before-completion, after the flush, beyond the timeout | 500, rolled back | the same | the same |
| Flush waiting for a row lock beyond the timeout | 500 before the lock is released, rolled back | the same | the same |
| Commit that the database delays beyond the timeout | 200, visible after 18 s | 500, visible after 18 s | 500, visible after 18 s |
| PostgreSQL snapshot barrier sampled after the node gave up on the delayed commit | open after 18.1 s, with the commit | the same | the same |

Observations:

- Narayana's reaper aborts a transaction that has not started its commit when the timeout expires, also while it runs before-completion or waits for a lock; on 26.6 without the query timeout of later minors too.
- Once the commit has started, the database completes it whatever the timeout; 26.7 and later set the connection's network timeout to the transaction timeout plus 1 s, so the client sees an error for a commit that still happens.
  A deferred constraint trigger delays the commit in the test; in production synchronous replication, a full disk or a slow fsync can do the same.
- Overrides that set a longer timeout for a thread (`KeycloakModelUtils.setTransactionLimit`):
  - bootstrap and export or import run with `transaction-setup-timeout`, 30m by default, and the extension's `postInit`, which starts the node reports, runs before bootstrap (`KeycloakApplication.runBootstrap`);
  - the database migration and on 26.8 the index check run with the setup timeout before `postInit`;
  - scheduled tasks with the timer SPI option `transactionTimeout`, default 0, which keeps the default;
  - on 26.7 and later the expiration tasks of authentication sessions, login failures, single-use records and revoked tokens with their own `expirationTaskTimeoutSeconds`, default 300 s, independent of `transaction-default-timeout`; each cluster runs them on its own and Switchyard captures nothing for them.
- Writes queued before wake for another writer, Keycloak's deferred session writes and the 26.6 worker, run in transactions of their own with their own timeout, and the capture decides in the transaction that writes the row (T-405), so they need no bound of their own.

Conclusion: the reported timeout bounds when an uncaptured transaction can start its commit, not when that commit becomes visible, and bootstrap can run a 30m transaction on a node that already reports.

The barrier's sample takes a new transaction ID; a first attempt with a snapshot's `xmax` opened 24 ms after sampling, 6.6 s before the commit was visible.
The delayed transaction appears in `pg_stat_activity` with its transaction ID and its start time throughout, which gives the status its age.

`A-102` as first stated, a bound by the timeout, does not hold; restated for the snapshot barrier, it holds on all three minors.
Decision: each node drains its own transactions that decided not to record and confirms only after bootstrap (`R-CAP-31`); PostgreSQL adds a snapshot barrier for commits that outlive their client, and other databases keep an operator check (`R-CAP-26`, `R-DOC-66`).

#### Ordering evidence (T-408)

`OrderingPrototypeIT` compares explicit owner chains with bounded claims re-read under the guard, on PostgreSQL 17 with synthetic tables and attempt states, not production code; it runs in the `extended` profile:

```shell
./mvnw -B verify -Pextended -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=OrderingPrototypeIT -Dfailsafe.failIfNoSpecifiedTests=false
```

Write cost, 8 writers with 400 transactions each, Switchyard rows per transaction and latency of the whole transaction, two runs:

| Scheme | Owners | Switchyard rows | Median | p99 | Deadlocks |
|---|---|---|---|---|---|
| Chains | 50 users | 5.58 | 800–890 µs | 2.1–3.2 ms | 0 |
| Claims | 50 users | 3.51 | 440–550 µs | 1.2–2.2 ms | 0 |
| Chains | one hot user | 5.50 | 880–970 µs | 13–16 ms | 0 |
| Claims | one hot user | 3.50 | 470–530 µs | 6.7–7.6 ms | 0 |

- Chains stay linear when 8 writers race on 40 owners, 20 of them first inserted by the race, but a tail appended before a later flush of the same transaction deadlocks with a second writer (40P01); appended after the last flush, both commit.
- Claims, 6 writers for 10 s and 4 relays: 82,000–89,000 obligations, 14,000–15,000 sealed values for logouts, deletions and revoked tokens, 2,500–2,700 uncertain attempts delivered late at random up to twice the fence, 2% of claims lost after reserving, claims of at most 16 obligations with a mean of 6; every obligation and sealed value reached the target, which holds each entity's current state, with no regression, resurrection or session before its user.
- Disabling the recheck under the guard produces regressions and resurrections, so the checks detect a crossed attempt.
- When every unexpired reservation defers other senders on a shared owner, overlapping reservations cancel each other: 4 or 5 obligations stayed outstanding for over 40 s without writers in both runs.
  Deferring only to an attempt marked in flight under the guard drains cleanly.
  A later send carries an unsent reservation's snapshots, as it re-reads current state under the guard, but not its sealed values; overtaking those is safe only because a terminal one shows as an absent entity in the current state and is safe to apply late, and an insert-only one changes no snapshot state, which the run confirms with no resurrection.
  Deferring to in-flight attempts and older reservations also passes, with twice the deferrals and a slower drain.
- An ordered scan must seek from a random key with a wrap to the lowest key: a random sort of the backlog spilled to disk and could not drain 75,000 obligations in a minute, and a wrap from the signed minimum UUID skipped the lower half of PostgreSQL's unsigned order.

Conclusion: bounded claims preserve every identity, dependency and sealed value under crash and interleaving tests and save two rows per transaction; terminal and insert-only sealed values need no order among themselves (`R-SPI-75`), and the only explicit ordering retained is between attempts on a shared owner, through the in-flight mark and the fence.
Decision: bounded guarded claims without owner tails or links (`D-366`), with `R-SPI-76` refined to defer while an earlier attempt is in flight.

### Schema on each minor (T-409)

`SchemaIT` in `-Pextended` starts Keycloak 26.6.4, 26.7.5 and 26.8.3 with PostgreSQL on a fresh database and on one that a Keycloak without the extension initialized, with `./mvnw -B verify -pl switchyard-e2e -am -Dit.test=SchemaIT -Pextended -Dkeycloak.blue.version=<version>`; `SwitchyardSchemaTest` validates the mapping against the changelog on H2.

| Minor | After `validate` refused | After `manual` refused | Export names the extension's tables |
|---|---|---|---|
| 26.6.4 | changelog table only | all 10 tables, changesets recorded | no |
| 26.7.5 | changelog table only | changelog table only | yes |
| 26.8.0 | changelog table only | changelog table only | yes |
| 26.8.3 | nothing | changelog table only | yes |

- On every minor the default `update` creates the 10 tables and changesets on both databases, Keycloak maps all 10 entities, the 64 epoch guards exist, and Keycloak's own columns, indexes and changesets are unchanged.
- No column is a PostgreSQL `oid`; the two serialized columns of `SWITCHYARD_OUTBOX` are `text` and round-trip 120,000 characters including ones outside the Basic Multilingual Plane (`D-368`).
- 26.6.4 applies a provider's outdated changelog under `manual` instead of exporting it, because it creates the export writer only when Keycloak's own changelog is outdated; keycloak/keycloak#49061 fixed it in 26.7 (`KF-19`).
- 26.6.4 and 26.7.5 create a provider's changelog table whenever they read the changelog at startup, without the database lock, whatever the strategy; keycloak/keycloak#54322 fixed it, and its backport keycloak/keycloak#54936 reached 26.8 only in 26.8.3, so 26.8.0 behaves the same (`KF-19`).
- Keycloak 26.6 and 26.7 skip entities in packages under `org.keycloak` when they build the persistence unit, so the entities live in `org.switchyardforkeycloak.spi.store` (`D-367`).

Conclusion: the schema installs additively on every supported minor; the two older minors and 26.8 before 26.8.3 change the database before refusing `manual` or `validate`, which the operations guide states (`L-53`) and `SchemaIT` asserts per version.

### Durable state through upgrades (T-410)

`SchemaIT` seeds one representative row into each of the 10 tables over JDBC after the first start creates the schema, including a state row with generation 7, destination `GREEN` and capture mode `SLEEPING`, then starts Keycloak again for each step on the same database.

| Step | Changesets | Seeded rows | Entities Keycloak loads |
|---|---|---|---|
| Restart on the blue version | unchanged | unchanged | 1 per entity, 64 epoch guards |
| Upgrade only Keycloak to the green version | unchanged | unchanged | 1 per entity, 64 epoch guards |
| Upgrade only the extension, with a test changeset that drops and recreates `SWITCHYARD_OUTBOX` | previous ones plus the new one, once | unchanged except the empty outbox | no obligations, 1 state row |
| Restart after the extension upgrade | unchanged | unchanged | as after the upgrade |

- The schema probe of the test provider now loads each entity with `SELECT e` instead of counting rows, so a column Keycloak can no longer map fails the step.
- Paths: 26.6.4 → 26.8.3 (the default, 3m15s for the class), 26.6.4 → 26.7.5 (2m41s), 26.7.5 → 26.8.3 (3m44s) and 26.8.0 → 26.8.3 (4m27s); all pass.
- Keycloak keeps only the per-provider changelog table `DATABASECHANGELOG_SWITCHYARD` and shares its own lock table, so retiring Switchyard leaves those 11 tables, which the operations guide lists for manual removal (`R-DOC-68`).

Conclusion: restarts and Keycloak upgrades preserve local obligations (`R-SPI-87`), and an extension upgrade while Switchyard sleeps may recreate the outbox without losing the generation and destination (`A-101`).

### Scheduling group claims (T-412)

`DispatchStore` in `switchyard-spi` records, scans, claims, reserves, marks in flight, fails and retires scheduling groups on the T-409 schema, alongside `JpaOutbox`; `DispatchStoreTest` covers it on H2.
`DispatchClaimIT` in `-Pextended` runs it on PostgreSQL 17 through two Hibernate session factories as two nodes, without Keycloak, and a second transaction stands in for the callback until T-422:

```shell
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DispatchClaimIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- 8 workers on two nodes claim 2,000 groups over 50 users with a limit of 16: 152 claims, 137 busy refusals, no group claimed twice, and every table empty after the last retirement; the slowest claim took 228 ms.
- A group sharing an owner with an attempt in flight is refused as blocked instead of leaving alone, while an unrelated group is claimed; a group locked by an open transaction is refused as busy at once, and the claim of another group returns in under 1 s.
- A relay that read the group before the callback retired it on the other node fails its update on the version, and a later failure with that version changes nothing.
- Recording a user and a session writes 6 rows: 2 obligations, 3 owner rows and 1 dispatch row.
  With 8 writers of 400 transactions each, the median transaction took 1.2–1.6 ms and the p99 4.2–5.3 ms over four runs; Hibernate JDBC batching saved about 15%.
  The T-408 prototype wrote 3.51 rows per transaction in 440–550 µs through batched plain JDBC, so the extra rows and Hibernate's per-entity work account for the difference.
- The due scan of one bucket is an index-only scan of `idx_switchyard_dispatch_due` in 0.05 ms, and the oldest obligation of one bucket an index-only scan of `idx_switchyard_outbox_oldest` in 0.02 ms; an empty backlog costs one such query per bucket, up to 64.
- A queued group blocks other groups on its owners until T-418 decides whether the same queue may proceed.

Conclusion: claims on the actual schema keep T-408's guarantees across nodes, and both timestamp indexes serve their scans; the write cost of about 1.5 ms per recorded transaction is acceptable beside a login, so the design stands.

### Group outcomes and administration (T-413)

`DispatchStore` settles, requeues, removes and lists whole groups; `StoreOutboxAdministration` offers these through `OutboxAdministration`, which `OutboxResource` now takes, and stays staged until T-432 replaces `JpaOutbox`.
`DispatchStoreTest` covers it on H2, and `SchemaIT` and `DispatchClaimIT` pass on PostgreSQL with the smaller schema:

```shell
./mvnw -B test -pl switchyard-spi -Dtest='DispatchStoreTest,SwitchyardSchemaTest,OutboxResourceTest,JpaOutboxTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SchemaIT,DispatchClaimIT' -Dfailsafe.failIfNoSpecifiedTests=false
```

- One dead-letter outcome makes the whole group a dead letter with its reason; retries make it pending at the latest due time; it retires only when every member is reported resolved, and an outcome of an older attempt changes nothing.
- A requeue by any member's ID makes the whole group pending after its retry fence and clears the attempt, so the earlier attempt's outcomes are stale; it leaves a group with an attempt in progress alone.
- A removal deletes the whole group without a receipt or confirmation; `all` takes only dead letters.
- The list shows each obligation with its group, its state and reason, in recording order, scoped to the source and the current epoch.

Conclusion: the target applies a batch in one transaction with one outcome, so an all-or-nothing group needs neither split membership nor outcome rows; the schema drops both tables and the original group column (`D-364`).

### Capture and routing decisions (T-414)

`StateStore` reads `SWITCHYARD_STATE` from the database and commits a routing and capture decision under a row lock; `RecordingDrain` tracks the open transactions and confirms an epoch; `CaptureSwitch.readState` reads the state in the session's transaction.
All three are staged until T-432 replaces the decision kept in `SERVER_CONFIG`, registers the drain's bootstrap listener and adds the recording confirmation and the protection evidence to the node report.
The table gains the route and the decision time, which `SchemaIT` seeds:

```shell
./mvnw -B test -pl switchyard-spi -Dtest='StateStoreTest,RecordingDrainTest,CaptureStateViewTest,CaptureSwitchTest,NodeReporterTest,DispatcherTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=SchemaIT -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw -B verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
```

- A lower generation is stale and changes nothing; the same generation is identical when it leads to the stored state, and a conflict otherwise.
- A sleeping decision clears the epoch, the active source, the clone marker and the drain, and keeps the generation and the destination.
- A recording decision with the stored epoch keeps the marker; one with another epoch is a conflict, as only a sleep ends a cycle; a node without an epoch adopts it only when it is the destination, as the active source and without a marker.
- At a copy, a decision with a foreign epoch updates the generation, destination, route and drain but keeps the local mode, epoch and marker; no decision ever sets the marker, so missing clone evidence stays missing.
- A transaction enters the drain before it reads the state and leaves once it decides; the node confirms an epoch only after bootstrap, with no transaction open and the state recording.
- Keycloak 26.6.10, 26.7.5 and 26.8.3 publish `PostMigrationEvent` at the end of `KeycloakApplication.runBootstrap`, which marks the end of bootstrap.

Results: the unit tests, `SchemaIT` (4 tests) and the module verify (3:06 min) pass.

Conclusion: a delayed sleep by an ended epoch is guarded by the generation here; T-415 adds the guard by epoch.

### Clones and ended cycles (T-415)

`CycleStore` turns a clone's copied work into receipts and removes ended cycles; `StateStore` guards a sleep by the epoch it ends and locks the epoch guard stripes when an epoch starts or ends.
Both stay staged until T-432 runs the isolation at startup before apply accepts batches, and the cleanup on sleep, at startup and periodically.
`CaptureIT` and `OutboxIT` keep covering the production paths until then; `CycleStoreTest` and `StateStoreTest` prove the behaviour on H2 and `DispatchClaimIT` the same statements on PostgreSQL:

```shell
./mvnw -B test -pl switchyard-spi -Dtest='CycleStoreTest,StateStoreTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DispatchClaimIT -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw -B verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
```

- Isolation turns every entry of another source, dead letters included, into a receipt for its epoch, source, realm and obligation ID, keeps an existing receipt once, and removes the entries with their scheduling rows, owner relations and cuts in one transaction; the inherited state and marker stay, and a restart finds nothing more.
- Cleanup removes groups, cuts and receipts of every epoch but the running one while recording, and of every epoch while sleeping, at most a limit of each per pass and each pass in its own transaction; a commit after the sleep is removed by the next pass.
- Without a stored state nothing is known to have ended, so nothing is removed; the stored decision is never touched.
- A pass holds the first epoch guard stripe while it reads the state and deletes, and a wake or sleep locks every stripe in order, so a new cycle's work committed after the wake is never taken for an ended cycle's.
- A sleep over a running epoch must name it in the new optional `endedEpoch` of `RoutingDecision`: without it the sleep conflicts, with another epoch it is stale whatever its generation, so a delayed sleep cannot end a later cycle; a returning cluster with an obsolete epoch sleeps when told to end exactly that epoch (`R-CAP-32`).
- An apply holding a stripe makes a wake wait, while a routing commit that keeps the epoch takes no stripe.
- `DispatchStore` already filters every due scan, claim, requeue, removal and list by source and epoch (`R-SPI-116`); after isolation a clone's due scan returns only its own work.

Results: `CycleStoreTest` (5 tests), `StateStoreTest` (11 tests), `DispatchClaimIT` (5 tests on PostgreSQL), the module verify (3:17 min) and the full `./mvnw -B verify` closing phase B (9:04 min, above the 7:30 budget; `ApplyIT` at 92 s and `SandboxIT` at 85 s are the longest classes, and T-415 adds nothing to it) pass.

Conclusion: the rejection of batches while sleeping (`R-CAP-3`) follows from the local epoch check of T-417, which also races sleep against a blocked apply on each database.

### Obligations in the writer (T-416)

`WriterCapture` records each obligation in the transaction that makes the change, staged until T-432 replaces the production capture:
`WriterRowListener` turns every write of a session row into a snapshot obligation (`D-369`), the probe's provider wrappers add user and federated user snapshots and sealed items, and a Hibernate before-completion step seals and inserts them after the last flush.
26.6's batched session writes are left to the preflight check of T-441 (`R-PRE-20`).

```shell
./mvnw -B test -pl switchyard-spi -Dtest='WriterCaptureTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WriterBoundaryIT -Dfailsafe.failIfNoSpecifiedTests=false -Dkeycloak.blue.version=V -Dkeycloak.green.version=V
```

- A user write and its `USER_UPSERT` obligation commit with the same transaction ID (`xmin`), and so do a federated attribute and its `FEDERATED_USER_UPSERT`; a rollback leaves no obligation.
- A sealing failure fails the commit with status 500 and leaves neither the attribute, the event nor an obligation (`R-SPI-108`).
- An immediate event commits its `STORED_EVENT` with the event row, and a single-use write survives a rollback as `SINGLE_USE_PUT` in a group of its own, owned by a hash of its key; neither the key nor the event's detail appears in the rows or the logs (`R-SPI-114`, `R-TST-44`).
- A login, two refreshes and a logout of an offline session record one `SESSION_SYNC` each, with the transaction ID of the session row's write.
- An applied batch records nothing, so an inbound apply does not echo.
- While recording, removing every session of a realm in one statement fails with status 500 and the sessions remain (`R-SPI-119`).
- The probe's persister wrapper needs a higher order than Keycloak's JPA persister (100) to be the default provider.

Results: `WriterCaptureTest` (5 tests) and `WriterBoundaryIT` on 26.6.4 (24 tests), 26.7.5 (24 tests, one skipped as before) and 26.8.3 (24 tests, one skipped as before) and the module verify (3:20 min) pass.

### Receipts in the apply (T-417)

`ReceiptGate` admits a protected batch in `ApplyResource`'s apply transaction, staged until T-432 selects it in production; until then the test-only `switchyard-staged` realm resource of `switchyard-e2e-providers` serves it in the probe's containers (`D-370`).
It locks the epoch guard stripes of the batch's groups without waiting, checks the local epoch and clone-ready marker under them, and inserts the missing receipts in sorted order before any effect, so a receipted item is skipped and every other item applies in wire order.
The tests seed `SWITCHYARD_STATE` directly until the marker barrier of T-428 commits it.

```shell
./mvnw -B test -pl switchyard-spi -Dtest='ReceiptGateTest,ApplyResourceTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WriterBoundaryIT -Dfailsafe.failIfNoSpecifiedTests=false -Dkeycloak.blue.version=V -Dkeycloak.green.version=V
```

- The receipts of an applied batch commit with the same transaction ID (`xmin`) as its user and session rows; Keycloak's deferred client-session insert still commits later, as T-406 measured.
- A later item that is rejected, or a change that fails before commit, leaves no receipt and no effect; a failed deferred client-session insert leaves the receipt, the user and the user session, as before.
- The same batch sent concurrently to two nodes answers 204 on both, with one receipt per obligation and every effect in one transaction.
- A batch of another epoch, without a clone-ready marker, or for a sleeping target answers 409 and changes nothing; a batch relabelled to the local epoch without resealing fails decryption with 422; a missing epoch, an own source or a missing `Switchyard-Apply-By` answers 400; a refused batch still applies on its retry.
- A sleep waits for the stripes of an apply that admitted the batch, which then commits 204, and the next apply answers 409; an apply that meets a sleep holding the stripes retries and answers 409 once the sleep commits.
- After a restart of the target node and a change of the same user on the target, a replay of the original obligations with a new batch and attempt ID answers 204 and keeps the target's value, while a distinct obligation for the same user still applies.

Results: `ReceiptGateTest` (5 tests) and `WriterBoundaryIT` on 26.6.4 (29 tests), 26.7.5 (29 tests, one skipped as before) and 26.8.3 (29 tests, one skipped as before) and the module verify (3:09 min) pass.

### Guarded dispatch (T-418)

`GroupDispatch` is the common attempt of the live dispatch and the relay, staged until T-432 selects it; `KeycloakDispatch` binds it to Keycloak's race guard and model and runs each of its steps in a job transaction of its own, which suspends a surrounding JTA transaction, and `Dispatcher.attempt` sends its batch (`D-374`).
An attempt claims and reserves its groups with a fence, marks them in flight under the guard after rechecking the claim, reads the current state, seals the batch per realm and sends it with its deadline before the guard ends (`D-371`).
The outcome retires, queues, reschedules or dead-letters the whole attempt (`D-372`).
Only an attempt in flight or unanswered before its fence, and an acceptance into another queue, hold back later work on a shared owner; a session goes with its user's current state while a group of that user is outstanding elsewhere (`D-373`).

```shell
./mvnw -B test -pl switchyard-spi -Dtest='GroupDispatchTest,DispatchStoreTest,OutboxRelayTest,CaptureContextTest,DispatcherTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=GuardedDispatchIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- `GroupDispatchTest` uses a fake clock and crash barriers at the reservation, the mark and the answer.
  It distinguishes a missing outcome from a failed one, keeps the prior attempt and fence on a cancellation before I/O, honours a non-default grace and a prior fence, charges only ready time to the retry budget and dead-letters only the groups that failed for all of it, and bounds the live lock and send apart from the relay's shared budget.
- A crash after the mark leaves the fence, and a later attempt on a shared owner is cancelled as blocked until it expires; a rejection drops the fence and holds back nothing, and the next session of its user carries the user's current state.
- `GuardedDispatchIT` repeats T-408's races on PostgreSQL with actual reservations.
  Six writers on two nodes record about 5,000 groups in 10 s over 30 users, their sessions, logouts and deletions, and dispatch 75 % of them live; four relays retry the rest.
  Row locks in user-then-session order stand in for the guard, and a controlled destination applies a batch only by its deadline.
  It rejects 6 % of the sends, fails 4 % before sending, leaves 10 % unanswered and applies them late at random, and loses 5 % of the answers; each barrier crashes 1 % of the attempts.
  After the writers stop, the faults stop and every group drains within the longest backoff.
- Three consecutive runs drain every group, end with the destination equal to the database's current state, and record no regression, no resurrection and no session before its user, with about 75 crashes, 240 unanswered sends of which about 120 applied late, 140 rejections and 500 sessions sent with their user in each.
- The first runs found two gaps, both fixed before the evidence: a session could overtake its user held in another group's failed attempt, and holding back every owner of a failed attempt until its retry let a hot user's groups, split by the claim limit, hold each other back for the longest backoff.

Results: the five unit suites (113 tests), `GuardedDispatchIT` and the module verify (3:21 min) pass.

### Direct delivery (T-419)

`DirectDelivery` schedules the staged `GroupDispatch` attempts of the direct route on parallel workers, staged with it until T-432 replaces the relay's direct sends (`D-362`, `D-375`).
A commit that recorded direct work signals it after commit; the signal is coalesced into one scan 250 ms later, and a 1 s periodic scan recovers lost signals and restarts.
A scan reads pages of due groups with their buckets and owner keys from a rotating bucket cursor, reserves a slot and every owner of a group locally, skips busy groups and submits each group to a worker that attempts it in job transactions of its own.
Direct work is due at its commit, so its first attempt waits for no grace.

```shell
./mvnw -B test -pl switchyard-spi -Dtest='DirectDeliveryTest,DispatchStoreTest,WriterCaptureTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -Pextended -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DirectDeliveryIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- The task named `OutboxRelayTest` and `DirectRouteIT`; as the scheduler is staged, `DirectDeliveryTest` and `DirectDeliveryIT` carry its evidence instead, and T-432 moves it to the production relay.
- `DirectDeliveryTest` drives a manual timer, manual workers and a virtual clock.
  It shows a coalesced wake, a lost signal recovered by the periodic scan, saturation bounded at the slots, a freed slot refilled while another attempt is still held, a busy owner's backlog that hides no unrelated work, a refused group deferred instead of retried hot, a failed attempt that releases its slot and owners, a held peer that blocks neither the signalling request nor a handover's pause, and a shutdown with every slot busy that returns after its bound.
- `DirectDeliveryIT` runs the probe's capture on the direct route and the scheduler in one Keycloak 26.6.4 node on PostgreSQL, sending to a receiver in the same node that the test holds and releases.
  - With the periodic scan off and the receiver holding, a write returns in 33 ms and its send starts on the commit's signal; a second write of the same user returns in 30 ms and waits in the database behind its owner's send.
  - Seven independent users hold four sends at once, never two for one user; releasing the second frees its slot, which refills while the first stays held.
  - Work written without a running scheduler is delivered by the periodic scan of a new one.
  - Closing with every slot held returns after the 5 s bound, keeps every group, and a new scheduler delivers them once their fences pass.
- `D-362`'s comparison sends 200 writes at 20 per second over 40 users to a receiver taking 100 ms per send:

  | Slots | Write p50 / p95 | Largest backlog | Backlog at the end | Drain | Peak sends |
  |---|---|---|---|---|---|
  | 1 | 9 / 11 ms | 60 groups | 54 groups | 3.7 s | 1 |
  | 2 | 7 / 9 ms | 24 groups | 21 groups | 1.2 s | 2 |
  | 4 | 7 / 8 ms | 6 groups | 3 groups | 0.1 s | 4 |

  One slot cannot keep up with 20 writes per second at 100 ms per send, two barely do, and four keep the backlog small; write latency does not depend on the slots, so four stays the default.
  The test measures neither database pool waits nor sends across several nodes; T-432 revisits these with the production relay.

### Admission fence (T-420)

`InMemoryEventStore` holds a fresh incarnation ID per target from its construction and replaces only the purged target's ID inside the purge's locked step (`R-DLV-29`, `R-PRX-37`).
A staged `Ingestion.admit` passes an admission check to the store, which runs it under the queue's lock before the behind-spill split, the bounds, sequencing, suppression or echo; production `ingest` still stores without it until T-432.
`AdmissionFence` builds the check from the controller's established epoch, `Switchyard-Accept-By` read against the clock at admission, and `Switchyard-Queue-Id` against the current ID (`R-ING-7`, `R-ING-9`, `R-ING-10`).
`EpochGate` replaces readiness alone in the staged `DeliveryWorker` and in delivery before the answer, so work for a ready standby outside the epoch stays queued until it joins (`R-ING-6`).

```shell
./mvnw -B test -pl switchyard-proxy -Dtest='InMemoryEventStoreTest,IngestionTest,PurgeTest' -Dsurefire.failIfNoSpecifiedTests=false
```

- `InMemoryEventStoreTest` shows a refusal for each reason that takes no `seqId`, drops no queued snapshot, echoes no logout while draining and counts no queue rejection, then the next batch takes the following `seqId` and carries the ID that accepted it.
  A purge started while an admission check runs waits for it, purges the batch admitted under the previous ID, and a later batch checked against that ID is refused with the new one.
  A new store has two IDs of its own; delivery does not change them, and every purge, also of an empty queue, replaces only its target's.
- `IngestionTest` refuses a missing or different epoch, a missing, malformed or past deadline and a missing or different queue ID, each with the current ID and without changing the queue; a batch at its exact deadline is admitted.
  A request that arrived in time but reached admission after its deadline is refused, while a batch admitted in time is delivered after its deadline, in `BLUE` and while draining, once its ready target joined the epoch and not while it proved another.
- `PurgeTest` shows that each refused purge, while draining, of a routed target and of a ready target, keeps both IDs, and a successful one replaces only its target's.
- A refusal at admission is no queue rejection: it leaves the `rejected` count and the full-queue warning alone and fails the ingestion with `AdmissionRefusedException`, which carries the reason and the current ID for the HTTP answer that T-432 wires.
- The node report answer with the current ID (`R-ING-8`) comes with the queue knowledge in `NodeReports` at T-424, from `queueId(target)`.
- `ParkedKeyResync` asks a cluster to resync its own parked keys and delivers no queued work, so it keeps readiness alone.

Results: the three suites and the module verify (3:27 min) pass.

### Original identity (T-421)

`OutcomeLedger` follows each item of a protected attempt, one whose batch has an attempt ID and whose items have obligation and group IDs, by source, realm, recording epoch and attempt, with each item's group (`R-DLV-26`, `R-DLV-27`, `D-376`).
The store resolves each item when it ends: applied, superseded by a logout or deletion, failed or expired as failed; a purge abandons the purged target's attempts without an outcome, as the source sends that work again under the new queue ID.
An attempt's outcome comes once no item is left unresolved and lists only the failed items, with their group and a short reason such as `expired` or `no resync`; an attempt without a failure is confirmed, so an empty delivery list never confirms pending work (`R-PRX-84`).
The store calls the ledger only once T-432 attaches it, so production behaviour stays the same until then; T-423 drains it into the bounded callbacks.

- Spill read-back keeps the identity, as the spilled batch JSON carries the attempt ID, the epoch and each item's obligation and group IDs.
- An echo is a new batch without an attempt ID, so its delivery never resolves the original items.
- A parked item keeps its obligation on its key, and `ParkedKeyResync` expects the key before each request; the resync batch the extension stores before it answers takes the obligations of the keys it carries, also of an administrator's resync, which carries current state too (`R-DLV-30`).
  A session is matched by its ID alone, so an ended session's logout answers it.
- A key that no resync batch took fails once the request is answered or given up, and only its obligations fail; a key lost with a failed write, an unreadable key file or full hand-offs fails too.
- A single-use put dropped behind the spill is superseded, a deliberate drop; a logout that supersedes a queued resync item supersedes the obligations it carries.
- An unreadable spill gives no outcome; T-424 latches it as a fault.
- The ledger's capacity bounds come with the callbacks in T-423.

```shell
./mvnw -B test -pl switchyard-proxy -Dtest='OutcomeLedgerTest,ParkedKeyResyncTest,InMemoryEventStoreTest,BehindSpillTest,SpillTest,IngestionTest' -Dsurefire.failIfNoSpecifiedTests=false
```

- `OutcomeLedgerTest` confirms an attempt whose items were applied or superseded, also one superseded entirely without delivery, and keeps a fully parked attempt pending.
  A parked item withholds its attempt while the logout forwarded with it is applied and its echo is delivered, until the resync batch for its key is applied; a failed resync fails only its key's obligation, leaves the attempt unconfirmed and another attempt's parked key pending.
  Spilled batches come back with their source, realm, epoch and attempt, a failed delivery is negative, a purge gives no outcome, and an unprotected batch is not tracked.
- `ParkedKeyResyncTest` shows the resync batch stored during the request carrying its key's obligation to `APPLIED`, and the key the answer left out failing, as the attempt's only failure once that batch is delivered.
- The existing queue, spill, resync and ingestion suites pass unchanged, so chains, holds and readiness still govern delivery.

Results: the suites and the module verify (3:18 min) pass.

### Authenticated outcomes (T-422)

`POST /realms/{realm}/switchyard/outcomes` on any source node takes the controller's `ObligationOutcomes` with the shared secret as a bearer token, and settles every attempt of the body in one transaction of its own that commits before the answer (`R-APL-37`, `D-376`).
`DispatchStore.settle` acts on the groups of the attempt in the realm, source and epoch: a group that a failure names becomes a dead letter, or pending again without a fence when every failure of it may still apply, and every other group retires without counting its members.
A dead letter stays one until the administrator acts, so a late confirmation of the attempt that dead-lettered it changes nothing (`R-SPI-113`).
A group that a requeue or a newer attempt holds has another attempt ID, so a stale or repeated outcome changes nothing and is still acknowledged with `204`; an outcome that arrives before the sender recorded `queued` settles the group, and the sender's later update finds nothing.
The path lies under `/realms/{realm}/switchyard/`, which `ExtensionPaths` already refuses on the public listener in every form.
A retryable failure is due after 100 ms; the controller reports none before T-424.

```shell
./mvnw -B test -pl switchyard-spi -Dtest='OutcomeResourceTest,DispatchStoreTest,GroupDispatchTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B test -pl switchyard-proxy -Dtest='KeycloakPathTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false '-Dit.test=OutboxIT#outcomesNeedTheSecretAndAStaleOneIsAcknowledged,PublicBlockIT' -Dfailsafe.failIfNoSpecifiedTests=false
```

- `OutcomeResourceTest` settles a confirmation and the failures of each group together, a dead letter over a retry; answers `503` when the commit fails, so the controller keeps the outcome; and refuses another source or realm, a missing epoch, attempt or group, and malformed JSON with `400`, storing nothing.
- `DispatchStoreTest` retires every group of the attempt in its realm before `queued`, after which the sender's `queued` finds nothing; leaves the groups alone for another attempt, realm, epoch or source and for a repeated confirmation; settles a failure only for its group while the others of the batch retire; keeps a dead letter for a late confirmation; and makes an old attempt's outcome stale once the administrator requeued its group.
- `OutboxIT` refuses a wrong secret with `401` on a real node, acknowledges a stale outcome twice with `204`, and refuses one for the other cluster's changes with `400`.
- `PublicBlockIT` and `KeycloakPathTest` refuse the outcomes path through the public proxy.

Deviation: duplicate delivery to another node is covered at the store, where each node settles under the row locks of the shared database and a repeated outcome is a no-op, as at T-412; the production outbox that `OutboxIT` covers records no groups before T-432.

Results: the tests and the module verify (3:07 min) pass.

### Bounded callbacks (T-423)

`OutcomeLedger` holds a window of 10,000 slots per direction, the controller's sending window: an attempt with unresolved obligations takes a slot when the delivery worker claims it, or at admission when the controller parks some of its items, and keeps it until the source acknowledges its outcome (`D-361`, `R-DLV-28`).
A full window skips the attempts of its direction at the claim, so only that direction pauses, and admission refuses a batch that would park with `OUTCOMES_FULL`, which ingestion answers with `503`; unprotected batches and the other direction go on (`R-DLV-5`, `R-DLV-16`).
Each settled outcome goes to the slot its attempt holds; else a failed spill write to a reserve outside the window, which the writer-behind limit counts among the hand-offs; else to a free slot; else it waits without a slot, charged at 256 bytes to the queue of the other direction until a slot is freed (`R-DLV-25`).
An attempt superseded while it waits thus needs no slot at admission, and a slot freed promotes the oldest waiting outcome and wakes the delivery to its target.
`OutcomeCallbacks` sends the outcomes of one realm and epoch per call, oldest first, to `POST /realms/{realm}/switchyard/outcomes` of the source while it is ready; `2xx` frees the slots, `400` and `404` are logged as errors and dropped, and anything else puts the outcomes back first and retries with backoff, never applying the batch again (`R-DLV-31`, `R-DLV-32`).
A protected batch whose items are all parked now answers `202` with `QUEUED`, or `APPLIED` when a queued deletion superseded it, instead of `204`, which the extension reads as no answer; a direct answer other than `QUEUED` discards the outcome the ledger would otherwise send.
`negativePending(source)` counts the failures still unacknowledged, for the switch entry to refuse on.

```shell
./mvnw -B test -pl switchyard-proxy -Dtest='OutcomeLedgerTest,OutcomeCallbacksTest,IngestionTest' -Dsurefire.failIfNoSpecifiedTests=false
```

- `OutcomeLedgerTest` pauses only the full direction until the source acknowledges; charges a superseded attempt that waits for a slot to its queue; takes the slot of a parking batch at admission or refuses it; keeps a failure pending until acknowledged; frees the slot of a direct answer; takes one realm per callback; and keeps a failed spill write outside the window within the hand-offs.
- `OutcomeCallbacksTest` reports per realm with the secret and frees the slots on `204`; retries a `503` with the same outcomes and calls only the outcomes endpoint; drops a `400`; and sends nothing while the source is not ready.
- `IngestionTest` answers `QUEUED` for a protected batch whose items are all parked and `APPLIED` for one a queued deletion superseded.

Deviations: the ledger and `OutcomeCallbacks` stay unwired until T-432, which attaches them, wakes the delivery on a freed slot, exposes the slots in status and metrics, and updates the ingest answers in the reference and the release notes; production batches carry no attempt before then.
The switch entry refuses on `negativePending` at T-430, and node reports count as idle at T-425.
Outcomes that wait for a slot stay in memory, charged to the queue's bytes, rather than in a spillable queued group, as their number is bounded by the queue.

Results: the tests and the module verify (3:18 min) pass.

### Spill faults (T-424)

A failed write to the spill frees the batch's accounting as before and now settles its parked obligations as retryable `spill write failed` failures, so the source sends their groups again within its retry budget (`R-PRX-79`, `R-SPI-113`).
A lost parked key, an unreadable key file and a refused parking settle retryable too; an expired or failed delivery and a missing resync stay final.
A record that cannot be read, decrypted or parsed latches a `SpillFault` with its cause, time and unread batches on the target's queue until the controller restarts (`R-PRX-80`).
The queue then delivers nothing, keeps its batches, spill files and incarnation, and still admits batches up to the queue's limit, so their sources keep their obligations instead of exhausting their retries; the other direction runs on.
A purge removes the batches but keeps the fault, and the status shows `spill.fault` instead of `lostBatches` and `needsClone`, the gauge `switchyard_spill_fault` replaces `switchyard_spill_lost_batches_total`, and a switch, forced or not, is refused with `SPILL_FAULT` before `BACKLOG_SPILLED`.
`ShutdownReport` counts the batches carrying an attempt, in memory and in the spill, apart from the unknown ones and the parked keys, and logs at `WARN` when all are recoverable (`R-DLV-9`, `R-STA-37`).
T-443 restates it: every batch in the queue is recoverable, so `ShutdownReport` logs at `INFO` and counts only the echoes apart (`D-383`).

```shell
./mvnw -B test -pl switchyard-proxy -Dtest='SpillTest,BehindSpillTest,EventStoreEquivalenceTest,OutcomeLedgerTest,OutcomeCallbacksTest,QueueMetricsTest,StatusTest,StatusPageTest,StatusPageViewTest,AdviceTest,CutoverCheckTest,CutoverTest,ShutdownReportTest,InMemoryEventStoreTest,ParkedKeyResyncTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B verify -pl switchyard-e2e -am -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false '-Dit.test=SpillIT' -Dfailsafe.failIfNoSpecifiedTests=false
```

- `SpillTest` latches the fault on a corrupted record, keeps the unread batches and files, admits further batches under the same queue ID, delivers nothing from the faulted queue, in memory included, while the other target delivers, and keeps the fault across a purge.
- `BehindSpillTest` keeps the cluster behind its faulted spill across a purge.
- `OutcomeLedgerTest` reports a failed spill write as retryable.
- `CutoverCheckTest` refuses a switch with `SPILL_FAULT` before `BACKLOG_SPILLED`.
- `ShutdownReportTest` logs a queue of protected batches as recoverable and separates them from an unprotected one.
- `QueueMetricsTest`, `StatusTest`, `StatusPageTest` and `StatusPageViewTest` show the fault gauge, the status field and the page's remedy; `EventStoreEquivalenceTest` keeps the reference store in step.
- `SpillIT` asserts no fault after GREEN catches up with its spill.

Deviations: idle suppression while faulted comes with T-425, which samples `NodeReports` idle per direction, and so does the node report's queue ID that T-422 left for this task.
The end-to-end recovery by a controlled restart (`R-TST-47`) is proved at T-437, after T-425 and T-432; corrupting the controller's spill inside the e2e environment would prove no more than `SpillTest`.
Production batches carry no attempt before T-432, so every discarded batch counts as unknown until then, and the operator guidance names the shutdown line rather than promising automatic recovery.
Removing resync bodies and the outbox flag from failure handling stays with T-433.

Results: the tests, `SpillIT`, the module verify (3:19 min), `dev/ci.sh lint docs` and CheckIds pass.

### Stranded queue acceptances (T-425)

The controller answers a node report with the target queue's current incarnation ID, whether the target is ready for the reporter's recording epoch, and whether the direction from the reporter to that target is idle (`R-ING-11`).
A direction is idle only when its target queue holds nothing pending, in flight or spilled and has no spill fault, the source's spill parks no key, and the `OutcomeLedger` keeps nothing of that source; the store reads the queue and then the ledger under its lock, so work moving from one to the other cannot slip between them.
On the extension, every proxy send and resync carries the queue its order was checked against in `Switchyard-Queue-Id`, and an attempt on the proxy route without a known queue claims nothing and asks for a node report (`R-SPI-115`).
A refusal naming another queue fails the attempt as certain, so its groups retry with backoff and recheck their order, and only asks for a node report; the named ID is never substituted.
A queued acceptance still records its queue (`R-SPI-106`).
`QueueRecovery` makes every group accepted into another queue due again when a reply names a new one, also the first one after a restart, page by page in key order (`R-SPI-107`); an acceptance committing after the new queue was published reschedules itself, so the sweep cannot pass it.
Before each report it reads a page of the groups queued in the known queue, rotating through them, and a fresh reply for that queue and the current epoch that finds the target ready and the direction idle makes them due again (`R-SPI-117`).
Every reschedule is a compare-and-set on the version read and the state `QUEUED`, so a group that an outcome settled, or that another node rescheduled, stays as it is; the group keeps its attempt, so a late outcome still settles it, and its obligation IDs, so the target recognises what it applied.

```shell
./mvnw -B test -pl switchyard-proxy -Dtest='NodeRepliesTest,OutcomeLedgerTest,SpillTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw -B test -pl switchyard-spi -Dtest='GroupDispatchTest,DispatcherTest,DispatchStoreTest,DirectDeliveryTest' -Dsurefire.failIfNoSpecifiedTests=false
```

- `NodeRepliesTest` reports the target ready only for the reporter's epoch, busy only in the direction with work, and a new queue ID after a purge.
- `OutcomeLedgerTest` keeps only its own direction from idle in each busy state: queued, in delivery, an outcome waiting, a callback sending or failed, an acknowledgement, and a parked key during spill catch-up.
- `SpillTest` keeps a faulted direction busy after a purge, and only that one.
- `GroupDispatchTest` sends the expected queue, claims nothing without one, retries a mismatch after a backoff with a refresh, reschedules an acceptance into a queue replaced meanwhile, sweeps the other queues' groups after a restart across pages, and retries stranded groups only on a fresh idle reply, keeping their attempt and obligations, without reviving a settled group, and once for two competing nodes.
- `DispatcherTest` sends the header on a proxy attempt and resync and reads the current queue from a refusal.

Deviations: the controller's node-report route still answers `204`, and `NodeReporter` neither sends the poll nor feeds the reply to `QueueRecovery` before T-432, which wires `NodeReplies`, `QueueRecovery` and the expected ID of `Resync`.
`NodeRepliesTest` and `GroupDispatchTest` stand in for the `NodeReportsTest` and `OutboxRelayTest` the mapping names, as the reply and the recovery live in these components.
That the recovery repeats no effect at the target end to end needs the receipts in production and is proved at T-437.

Results: the tests, the module verify (3:23 min), `dev/ci.sh lint docs` and CheckIds pass.

### Decisions committed before publication (T-426)

The staged `DecisionWriter` persists each proposal with a generation above every committed and attempted one in the controller's state file, commits it at its site, persists the settled decision, publishes it and only then copies it best-effort to the other cluster (`D-360`, `R-PRX-157`).
A wake stages the freeze and waits for its acknowledgements before it commits recording with a fresh epoch on the serving cluster, is never copied to the standby, restores the freeze policy after a definite abort and retains it while uncertain (`R-CAP-7`, `R-CAP-8`, `R-CAP-25`).
An uncertain commit blocks every later transition but a cancellation until a fresh read of its site settles it, a cancellation commits above even the uncertain generation on the return cluster, and an answer of a replaced proposal changes nothing (`R-PRX-161`, `R-TST-39`).
The first publication commits the route of a controller file from before decisions, or the configured destination only when both clusters answer that they store none, and a repeated one uses no generation (`R-TST-41`).
The extension serves `POST decision?site=commit|copy` and `GET decision` on the staged path only, answering `DecisionAnswer` from common.

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest='DecisionResourceTest,StateStoreTest,ApplyResourceTest'
./mvnw -B -o test -pl switchyard-proxy -Dtest='DecisionWriterTest,FileStateStoreTest'
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
```

- `DecisionWriterTest`: first installation after both clusters prove first use, once; a held or unknown decision is no first use; the sleeping upgrade restores the old file's route without probing; a file that records or drains restores none; a refused wake restores the freeze, an uncertain one retains it, blocks a sleep and resolves by a fresh read into one publication without a copy; an unacknowledged freeze proposes nothing; a cancellation outranks the unreachable target's attempt, whose late answer is superseded; a higher generation at the site refuses an uncertain proposal; a sleep names its ended epoch and is copied to the peer.
- `FileStateStoreTest`: decisions survive a restart and every other write in format version 4, a file without them keeps version 3, the retained version 3 controller file reads without decisions and restores its route, and malformed decisions refuse the start.
- `DecisionResourceTest`: a stored decision answers 200, a refused one 409 with the held state, and an unknown site, malformed body or invalid decision 400.

Deviations: the decisions are a top-level part of the state file beside `controller`, persisted with their own compare-and-set, so no membership or barrier transition can drop them; a file is written as version 4 only once it holds decisions, so the release before them still reads it.
The HTTP committer, the call of `initialize` at startup and the wiring of wake, drain, cancel and sleep into `CaptureOperations` and `CutoverRun` move to T-432, with the upgrade instruction that the controller is upgraded while Switchyard sleeps and no drain runs; `SchemaIT`'s initial publication against Keycloak follows with that wiring.
Restart recovery of a proposal and of a decision that a cluster holds but the controller does not know (`HELD`) stays with T-427.

Results: the targeted tests and the module verify (3:19 min) pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Authoritative route recovered (T-427)

The staged `RouteRecovery` decides at the controller's start which route stands, from the state file and fresh reads of the clusters' stored decisions, never from the configured colour or a queue (`R-PRX-28`, `R-PRX-29`, `R-PRX-158`, `R-PRX-160`).
An intact file restores its settled decision, resolves its proposal by a fresh read of its site, or initializes the route of a file from before decisions; without a file the highest committed generation stands, a sleeping cluster that names itself carries the route alone, and the original source's own wake before cloning stands alone.
Only the original source's empty database proves first use (`A-98`); an equal generation with different routing, or a cloned original without its peer, keeps new proxies unready while established ones keep their last route (`R-PRX-100`).
A committed drain resumes at its original deadline and is flagged once expired; a merely proposed one never resumes, as `DecisionWriter.resolve` now settles only a proposal that its site stores and otherwise abandons it without committing it again.
A returning cluster that still records an ended epoch gets a conditional sleep at the authoritative generation that names that epoch, and none while a drain runs (`R-CAP-32`).

```shell
./mvnw -B -o test -pl switchyard-proxy -Dtest='RouteRecoveryTest,DecisionWriterTest,ArchitectureTest'
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
```

- `RouteRecoveryTest`: an intact file restores its decision; a proposal is resolved before any new proxy serves; a file from before decisions initializes only while sleeping; first use needs the original source; a missing file before cloning adopts the original's wake and after cloning waits for both clusters; a committed drain resumes at its deadline and an expired one is flagged; after a rollback the highest generation wins; while both sleep either cluster carries the route; an equal-generation conflict keeps new proxies unready and established ones serving; a copy that left the standby sleeping is no conflict; an obsolete peer is put to sleep conditionally.
- `DecisionWriterTest`: resolution settles from the read without another commit; a proposal that its site does not store is abandoned and its generation never reused; an unreachable peer does not prevent first use, an unreachable original source does.

Deviations: the task names `ControllerStateTest`, but `ArchitectureTest` places a test beside the class it is named after and `state.ControllerState` already exists, so the tests are `RouteRecoveryTest`; uncertain cancellation stays covered by `DecisionWriterTest`.
First use now needs only the original source, not both clusters, as T-426 had it, because the replacement may not be installed yet (`R-PRX-29`).
Running the recovery at startup, executing its verdict through `DecisionWriter` and sending the conditional sleeps move to T-432 with the rest of the wiring; `RecoveryIT` follows with the end-to-end tests.

Results: the targeted tests and the module verify (3:18 min) pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Clone readiness after durable confirmation (T-428)

The staged controller `CloneBarrier` publishes clone readiness for an epoch only after every known member confirmed it after bootstrap and its local drain, the database barrier opened and a revalidation of the confirmations still holds; elapsed time replaces no missing, stale or conflicting report, and only the no-view fallback waits one capture refresh interval from wake (`R-CAP-18`, `R-CAP-26`, `R-CAP-31`).
Late joiners must confirm, departures recompute the members, a new epoch resets the barrier, and the marker is one UUID per epoch that every retry reuses.
The extension's staged routes `clone-barrier` and `clone-marker` sample `pg_current_xact_id()` once per epoch in a transaction of their own, store it in `SWITCHYARD_STATE` so a restart or another node resumes it, open once `pg_snapshot_xmin(pg_current_snapshot())` exceeds it, and report the age of the oldest older transaction from `pg_stat_activity`.
The marker is written under the row lock only while the barrier is open, as verified on PostgreSQL and unverified elsewhere, and only by the epoch's original active source, so a standby or a clone never creates one (`R-CAP-27`); `CloneEvidence.peerEligible` requires both clusters to record the same epoch with the same marker (`R-CAP-29`).

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest='CloneBarrierTest,StateStoreTest,DecisionResourceTest'
./mvnw -B -o test -pl switchyard-proxy -Dtest='CloneBarrierTest,NodeReportsTest,ArchitectureTest'
./mvnw -B -o test -pl switchyard-common -Dtest='CloneEvidenceTest'
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='CloneMarkerIT,DispatchClaimIT,GuardedDispatchIT' -Dfailsafe.failIfNoSpecifiedTests=false
```

- `CloneBarrierTest` (extension): one sample per epoch that a later poll keeps; the marker waits for the barrier, is stored as verified once, answers a retry with the same marker as stored and refuses another; a mark before any sample writes nothing; other databases store it unverified; only the epoch's active source stores one, never a clone, another epoch or a cluster without state, and a blank marker is rejected; a routing decision keeps the marker and sleep clears it.
- `CloneBarrierTest` (controller): complete views pass the barrier to ready; a drain, a node not bootstrapped, recording another epoch or not at all, a missing cache cluster, conflicting views, a missing or stale known member block, stale ones forever; late joiners must confirm, departures recompute and the membership is unknown without reports; the no-view fallback waits one refresh interval from wake or from the controller's restart, and a sleeping node blocks it; repeated reports keep the first confirmation; the database wait shows its time and the oldest transaction; the evidence is revalidated before the write, a waiting mark returns to the database wait, a failed write retries the same marker, a refusal is not retried; a stored marker is adopted; nothing is ready before the mark is stored; a new epoch resets the marker.
- `CloneEvidenceTest`: only a clone taken after the marker of the same epoch qualifies; a copy from before the marker, a standby of an earlier epoch, another marker, a sleeping or unknown peer do not.
- `CloneMarkerIT` on PostgreSQL: a transaction that wrote before the sample and commits later holds the barrier, and its age shows (93 ms in the run); a transaction that took its ID after the sample does not; a second node resumes the stored sample; after the delayed commit the marker is stored as verified.

Deviations: the task names `CaptureMonitor` and `NodeReports` and the mapping `CaptureMonitorTest` and `NodeReportsTest`; the confirmations, barrier and marker are the new `CloneBarrier` in the controller's ingestion package and in the extension's store, each with its `CloneBarrierTest`, and `NodeReports` only exposes its summary and members for it.
Calling `CloneBarrier.step` from the capture loop with an HTTP client for the routes, adopting a stored marker at startup, the status fields of `R-STA-42`, checking `peerEligible` on both routes and the operator checklist's text on the wait before cloning, its age in the status and the check on other databases move to T-432, which makes them visible; until then the checklist would describe a wait that operators cannot see.
The pre-wake transaction that decided not to record is drained by each node before it confirms (`RecordingDrain`), so `CloneMarkerIT` holds a writing transaction across the sample; the real Keycloak transaction across wake stays with `CloneBoundaryIT` and the end-to-end cases of T-437.
Fixing the compilation of the end-to-end tests after T-425 is a separate commit.

Results: the targeted tests, the module verify (3:22 min) and the three end-to-end tests pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Fixed source cuts (T-429)

The extension's `SourceCut` takes a cut under the stored state's row lock, only while the source records the epoch, with one `INSERT INTO SWITCHYARD_CUT_MEMBER ... SELECT` of the source's outstanding obligation IDs of the epoch, so the statement's visibility point defines the cut and its update count is the member count (`D-359`, `R-PRX-156`, `R-PRX-159`).
The check joins the members to the obligations that still exist and their dispatch rows, returns in obligation ID order every member not accepted by the pinned queue, at most 1000 per page with a keyset cursor, and reads the cut's state after the blockers, so a member that a removal hid shows as a closed cut.
`DispatchStore.remove` takes the same lock before it deletes and invalidates the source's open cuts when it removed anything; completion and invalidation succeed only on an open cut, and cleanup removes the members of closed or expired cuts in bounded passes and each cut once it is empty.
The staged routes `POST cut`, `GET cut/{id}` and `POST cut/{id}?outcome=` answer `503 outbox_unavailable` when the database cannot be read (`R-SPI-93`).
The controller's staged `SourceCutCheck` walks the pages: an attempt in flight joins the delivery wait only when the admission records match it exactly, and the walk continues past it; anything else blocks, and a closed cut, a failed read or a walk longer than its page limit is never clear; it reads no node report counts (`R-TST-38`, `R-TST-43`).

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest='SourceCutTest,CutResourceTest,DispatchStoreTest'
./mvnw -B -o test -pl switchyard-proxy -Dtest='SourceCutCheckTest'
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
./mvnw -B -o test-compile -DskipTests
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SourceCutIT' -Dfailsafe.failIfNoSpecifiedTests=false -Dswitchyard.cut.sizes=10000,100000,1000000
```

- `SourceCutTest`: a cut only while the source records the epoch; it holds the source's obligations of the epoch and none of another source or epoch, none committed later and none of a transaction open across the take; only a group queued in the pinned queue stops blocking, while another queue, a dead letter, an attempt in flight and a reservation block; a retired member stops blocking; pages follow the obligation order; a removal invalidates the source's open cuts and a removal of nothing does not; completion and invalidation happen once and an unknown cut is closed; cleanup keeps open cuts and removes closed and expired ones in bounded passes.
- `CutResourceTest`: every route answers `503 outbox_unavailable` when the outbox cannot be read, refuses invalid requests before reading and answers a refused take or a closed cut with `409`.
- `SourceCutCheckTest`: a lost `queued` reply joins the wait while an unsent blocker behind it still blocks; admitted attempts across pages are clear with their waits; a dead letter, another queue, a reservation, another attempt, an unadmitted obligation or an invalid attempt ID block; a closed cut, a failed or refused read and a walk beyond its page limit are never clear.
- `SourceCutIT` on PostgreSQL: four writers commit continuously while the cut is taken (3,119 commits, 1,674 members in the run): every obligation committed before the take is a member, none committed after it, the open transaction's is not, and later commits never extend it; a removal holding the state's lock makes the take wait and precedes the cut, and a removal after the take invalidates it.

Timing on PostgreSQL, with every group queued in the pinned queue and fresh statistics before the take:

| Outstanding | Take | First blocker, none | First blocker, one late | Cleanup of two cuts |
|---|---|---|---|---|
| 10,000 | 27 ms | 30 ms | 29 ms | 147 ms in 3 passes |
| 100,000 | 334 ms | 544 ms | 542 ms | 1.2 s in 21 passes |
| 1,000,000 | 4.1 s | 7.4 s | 3.7 s | 27 s in 201 passes |

Materialization alone stays within the 10 s entry budget, so the task's stop does not apply.
At 1,000,000 outstanding obligations the take and a check without a blocker together exceed it: the planner estimates the fresh cut from statistics older than the take, 670 members instead of 1,000,000, and probes both primary keys for each member, about 7.5 µs per member; filtering the dispatch and outbox rows by source and epoch as well did not change the plan.
Following the design, a switch with such a backlog refuses with `409` on expiry rather than weakening the check; T-430 measures the whole entry against the budget.

Deviations: the HTTP client for the cut routes, matching admissions against `OutcomeLedger` and replacing the count of `CutoverCheck` with `SourceCutCheck` move to T-430, which checks both source cuts at switch entry; scheduling the cleanup moves to T-432.
The plan's `CutoverTest` and `RecoveryIT` remain for T-430 and T-431; this task's tests are `SourceCutTest`, `CutResourceTest`, `SourceCutCheckTest` and `SourceCutIT`.
Statement consistency is verified on PostgreSQL and H2 only, the databases the tests run on; whether the other databases Keycloak supports need a transaction snapshot for the take, as the design requires where a statement alone is insufficient, is not verified, which `L-55` records.
The default run of `SourceCutIT` times 10,000 and 100,000 obligations; `-Dswitchyard.cut.sizes` adds larger ones.

Results: the targeted tests, the module verify (3:17 min), the reactor `test-compile` and `SourceCutIT` pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Switch entry (T-430)

The extension closes direct initiation with a read-write lock in `CaptureSwitch`: `GroupDispatch` claims a group under the read lock and sends after releasing it, a direct resync runs whole under it, and the update that leaves the direct route takes the write lock, so the route flips only once every claim begun on it is durably fenced as `RESERVED` or `IN_FLIGHT`, which the entry cut sees as a blocker the queue never admitted (`R-CAP-11`, `R-SPI-90`).
A cut's page now lists the blocking groups first, through the new index `IDX_SWITCHYARD_DISPATCH_CUT` on the source, epoch, state, incarnation and group, and then their members; the cursor is a group ID and the limit counts groups (`R-SPI-93`).
A take with a limit counts the source's outstanding obligations of the epoch exactly before it takes the lock, refuses above the limit with the count, and invalidates its own cut in the same transaction if the members it inserted exceed it (`R-PRX-162`).
The controller's staged `SwitchEntry` refuses on unacknowledged negative outcomes and on node reports above the limit, takes both cuts in parallel through `CutClient`, walks each with `SourceCutCheck` against the current incarnation of its peer's queue and `OutcomeLedger.admitted`, and walks again after a pause until both are clear, within one monotonic deadline that bounds each call and that a retake of an invalidated cut does not restart (`R-PRX-154`, `R-PRX-156`, `R-DLV-12`).
Before the switch commits, `recheck` refuses a replaced queue or a new negative outcome; a refusal invalidates the cuts, and a commit completes them.
With `force` the limit and the wait are skipped: the whole cut is walked once and its unadmitted blockers are kept, up to 1,000 per source, and logged by source, realm, epoch and outbox entry ID; the epoch, the sources' answers and negative outcomes are never skipped (`R-LOG-14`, `L-32`).

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest='GroupDispatchTest,DispatcherTest,DirectDeliveryTest,SourceCutTest,CutResourceTest'
./mvnw -B -o test -pl switchyard-proxy -Dtest='SwitchEntryTest,CutClientTest,SourceCutCheckTest,OutcomeLedgerTest'
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am -DskipITs
./mvnw -B -o test-compile -DskipTests
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SourceCutIT,GuardedDispatchIT' -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SourceCutIT' -Dfailsafe.failIfNoSpecifiedTests=false -Dswitchyard.cut.sizes=10000,100000,1000000
```

- `GroupDispatchTest`: a claim happens under the direct gate and the send after its release; `DispatcherTest`: leaving the direct route waits for a send begun on it, and a send begun afterwards takes the proxy route.
- `SourceCutTest`: pages by blocking group, continues past a blocking group written after the take that holds no member yet, refuses a backlog above the limit with its count and keeps no cut, and removes a cut whose members grew past the limit after the count; `CutResourceTest`: a negative limit is invalid and a refusal answers `409`.
- `OutcomeLedgerTest`: an attempt is admitted while queued and while its positive outcome waits for its callback, not for another attempt or epoch, a failed obligation, an acknowledged outcome or a purged queue.
- `SwitchEntryTest`, in place of the plan's `CutoverTest`: delayed positives enter at once and commit completes both cuts; a late admission joins while writes after the take do not hold the entry; a blocker past the deadline refuses with `409` after exactly the budget and invalidates both cuts; an invalidated cut is taken again without restarting the deadline; a replaced queue refuses at the recheck and its admissions no longer count; negative outcomes refuse before the take, after the wait and at the recheck, also with `force`; the backlog refuses on the reports and on the source's exact count, and `force` skips the limit and the wait; `force` lists the blockers of every page but never passes an unrecorded epoch or an unavailable source; a source that fails briefly is asked again.
- `CutClientTest`: the routes, query parameters and authorization, a `409` refusal of a take, and a failed call for `503` and a closed cut.

Timing on PostgreSQL, with every group queued in the pinned queue:

| Outstanding | Exact count | Take | First blocker, none | First blocker, one late | Cleanup of two cuts |
|---|---|---|---|---|---|
| 10,000 | 5 ms | 27 ms | 7 ms | 7 ms | 161 ms in 3 passes |
| 100,000 | 16 ms | 308 ms | 22 ms | 23 ms | 1.2 s in 21 passes |
| 1,000,000 | 38 ms | 4.4 s | 84 ms | 74 ms | 27 s in 201 passes |

At the default limit of 100,000 a source's count, take and check take about 350 ms of the 10 s budget, and both sources run in parallel; the blocker-first check no longer depends on the cut's statistics.

Deviations: wiring `SwitchEntry` and `CutClient` into `CutoverRun` and `ManagementRoutes` in place of the count of `CutoverCheck`, the option `switchyard.drain.max-backlog`, the status code `BACKLOG_TOO_LARGE`, keeping the forced identifiers in `forcedCutover` and pausing `DirectDelivery` at the handover move to T-432, which activates the protocol.
The entry cuts are taken after the sources acknowledge the handover from the direct route, so one cut per source holds both the backlog before entry and the direct work committed during the handover, instead of a separate fixed direct handover set.
A forced entry logs outbox entry IDs, not the users and sessions of `R-LOG-14`, which the blockers do not carry; it keeps at most 1,000 identifiers per source and counts the rest.
The legacy `Dispatcher.send` and `relay` paths, which T-432 retires, are not gated.

Results: the targeted tests, the module verify (3:23 min), the reactor `test-compile`, `SourceCutIT` and `GuardedDispatchIT` pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Closing check (T-431)

Both sources keep capturing through the drain and the closing step without new code: the extension's `WriterCapture` records by the recording state, not the mode, and `CutoverRun.routeInUse` keeps both clusters on the proxy route until the mode is stable again (`R-PRX-155`).
The controller's staged `ClosingCheck` checks the drained-from source before completion (`R-PRX-159`, `R-PRX-44`).
The closing step's tick polls it under the state-change boundary, so it never waits: a poll starts a take or a walk through `SwitchEntry.Sources`, bounded by a call timeout, and answers the latest verdict.
It takes the one cut only once `CutoverCoordination` no longer waits for requests in flight, which covers the proxies' acknowledgement of the closing step and the bounded in-flight wait, and it takes it without a backlog limit (`D-377`).
It walks the cut with `SourceCutCheck` against the current incarnation of the target's queue, after a pause when blocked or unanswered, and takes a new cut when the source invalidated it.
A clear walk counts only if it began while nothing else held the step, against the incarnation still current and with no unacknowledged failed attempt; otherwise it is repeated before completion, which revalidates the cut (`R-PRX-154`).
While blocked, unanswered, unrecorded or waiting for a failed attempt, it answers the source, the blocker and the next action and logs each change (`R-PRX-45`); neither `force` nor a deadline skips it.
`cancel` invalidates the cut, also one whose take answers after the cancellation, and a closing step of the other direction or epoch replaces it; `complete` completes the cut.

```shell
./mvnw -B -o test -pl switchyard-proxy -Dtest='ClosingCheckTest'
./mvnw -B -o verify -pl switchyard-proxy -DskipITs
```

`ClosingCheckTest`, in place of the plan's `CutoverTest` for this task:

- in both directions, a change committed by a request in flight holds closing until the target's queue admits it, while the cut waits for the requests in flight, has no limit, and neither a commit after the cut nor the destination's traffic holds it;
- in both directions, readiness lost after a clear walk makes it no longer count and stops further walks, and readiness regained repeats the walk before completion; a walk begun while not ready does not count;
- a replaced queue makes an admission of the lost one a blocker until the new incarnation admits it, with the same cut;
- a failed spill write, as an unacknowledged negative outcome, holds closing, and the walk after its acknowledgement finds the obligation the source must send again;
- a lost reply does not hide a second, unsent member, and an admitted attempt still waiting for its callback does not hold closing;
- cancellation invalidates the cut, also when its take answers afterwards;
- an unanswered source and a source that does not record the epoch keep closing, and the source is asked again after the pause;
- an invalidated cut is taken again.

Deviations: wiring `ClosingCheck` into `CutoverRun`'s closing tick and `finishIfReady`, its verdict into the status as the affected source, blocker and next action, and `cancel` into the cancellation and the return move to T-432 with `SwitchEntry`.
`R-TST-46`'s end-to-end closing in both directions, with a committed but undispatched change of a request in flight and an accepted drain-time batch lost on a controller restart, needs the activated protocol and runs in T-437.

Results: `ClosingCheckTest` (10 tests) and the controller's module verify (1,333 tests, 2:53 min) pass; `dev/ci.sh lint docs` and `CheckIds` pass.

### Activation (T-432)

The controller wires `SwitchEntry` and `CutClient` into the switch in place of the count of `CutoverCheck`, `ClosingCheck` into the closing tick, its status and the cancellation, `OutcomeLedger` and `OutcomeCallbacks` into the store, `NodeReplies` into the node-report route, `DecisionWriter` with an HTTP committer and `RouteRecovery` into startup and the transitions, and `CloneBarrier.step` into the capture loop.
It adds `switchyard.drain.max-backlog` with `BACKLOG_TOO_LARGE` (`R-PRX-162`, `R-STA-47`), keeps a forced entry's identifiers in `forcedCutover`, answers an ingest `202` with `QUEUED` or `APPLIED` and `503` for a full window, and removes the parked keys' outbox resync (`R-DLV-20`, `R-RSY-11` withdrawn).
The extension records through `WriterCapture` and `WriterRowListener` in production, dispatches through `DispatchStore`, `GroupDispatch`, `KeycloakDispatch` and `DirectDelivery`, admits through `ReceiptGate`, serves the decision, cut, outcome and clone routes, isolates a clone at startup before apply, pauses direct delivery at the handover and schedules the cut cleanup.
The legacy outbox, its schema, the failure replay and the resync bodies in the Keycloak log are gone, as are the test selector `switchyard-staged` and the use-batches option of `WriterBoundaryIT`'s node2.

```shell
./mvnw -B -o verify -pl switchyard-common,switchyard-spi,switchyard-proxy -am
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='RecoveryIT,ApplyIT,SandboxIT' -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw -B -o verify -pl switchyard-e2e -P extended -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SchemaIT,MultiNodeIT,ProxyHaIT,CloneBoundaryIT,WriterBoundaryIT,DrainingIT,FederatedUsersIT' -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw -B verify
```

- `RecoveryIT` runs `R-TST-31`'s default scenario in `verify`: with `GREEN` stopped and the controller paused, `BLUE` commits a change that waits unsent in its outbox; the controller accepts it and a refresh, loses them on a restart, `BLUE` sends both to the new queue, and the same session refreshes after the switch and after the rollback.
- `ApplyIT` posts a batch without `recordingEpoch`, `attemptId` and obligation IDs to the production apply route and gets `400` naming the missing fields, with nothing applied (`D-370`).
- `WriterBoundaryIT` passes 28 tests on 26.6.4 and 26.8.3 beside the extension's capture; `SchemaIT` finds nine changesets for eight tables; `ProxyHaIT` and `FederatedUsersIT` heal a lost queue without a resync; `DrainingIT` holds closing on a dead letter (`R-PRX-159`).
- The controller's module verify passes 1,336 tests in about 3 minutes.

Deviations: `R-TST-46`'s closing in both directions moves to T-437, which lists it.
The controller still logs resync bodies for a forced cutover, a batch answered as queued during a route switch and a failed spill write, and `Ingestion` still names the SPI's resync bodies; T-433 replaced them.
`R-PRE-18` still says a cluster writes outbox entries or only logs; T-440 restates it, as every version writes them.

Results: the full verify passes in 12:35 min, above the 7:30 budget the maintainer waived for 031: the extension 21 s, the controller 3:15 min with 1,336 tests, the end-to-end module 8:51 min, of which `ApplyIT` and `SandboxIT` take 1:44 min each and `RecoveryIT` 33 s; `dev/ci.sh lint docs` and `CheckIds` pass.

### Session storage facts (T-441)

The node reports two more facts, both `null` from a node that does not report them: `persistentUserSessions` from `MultiSiteUtils.isPersistentSessionsEnabled()`, the same test Keycloak's session factory uses on 26.6.4, 26.7.5 and 26.8.3, and `sessionBatches` from the `useBatches` entry of the `infinispan` user-session factory's operational info, which is the effective value, already combined with persistent sessions, and which 26.7 and later no longer report.
The preflight check warns with `SESSIONS_IN_MEMORY` (`R-PRE-19`) and fails with `SESSIONS_IN_BATCHES` (`R-PRE-20`), each naming the cluster's nodes; `SESSIONS_IN_BATCHES` joins `VERSION_MISMATCH` and `CLOCK_DIFFERS` in the blocking checks, so a wake and the start of a cutover are refused with `409` and the advice names it as a blocker (`R-PRE-2`).

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest=NodeReporterTest
./mvnw -B -o test -pl switchyard-proxy -Dtest='PreflightTest,CutoverTest,AdviceTest,ReferencePageTest,CutoverRunTest'
./mvnw -B verify
```

- `NodeReporterTest` reads the use-batches option from a factory's operational info, and finds none without the entry or the factory.
- `PreflightTest` names only the nodes with sessions in memory or written in batches in a cluster of mixed nodes, raises nothing for a node that reports neither, refuses a wake and a cutover with `SESSIONS_IN_BATCHES`, shows it as the advice's blocker and clears it once the node reports no batches.
- `CutoverTest` refuses the start of a cutover while a node writes sessions in batches and accepts it once the node does not.

Results: `NodeReporterTest`, `PreflightTest` 42, `CutoverTest` 34, `CutoverRunTest` 52, `AdviceTest` 23 and `ReferencePageTest` 2 pass, and the full verify passes in 12:32 min.

The operations guide adds `L-54` to its limitations and no longer names a session kept only in memory under `L-48`, as such a session does not replicate at all.

### Actionable diagnostics (T-433)

A failed batch names its outbox entries on the source instead of a resync body: `BatchSummary` carries the batch's `users`, `sessions` and obligation IDs as `entries`, and `FailedBatch` keeps only `entries` and the trace, so the status's `failedBatches[]`, the rejection, give-up and spill lines name the source, the entries and the trace, never a body (`R-LOG-13`, `R-STA-1`, `R-DLV-16`).
A forced cutover and a batch answered as queued while the nodes switch routes log, per source, realm and recording epoch, the IDs of the users, sessions and outbox entries, at most 1,000 entries with the rest counted; the status keeps the same as `forcedCutover.pending` and `omittedEntries` (`R-LOG-14`, `R-PRX-114`).
A parked resync that gives up logs the realm, users and sessions and points to the outbox's dead letters (`R-PRX-46`); the unreadable key file, a full queue, a version refusal and a spill write that failed point to the source's outbox, which sends the batch again.
The administrative resync and the parked resync stay (`R-RSY-9`, `R-LOG-9`); the extension's capture failures still say to resync, as nothing was recorded.
No `resync` field, `outbox` resync flag or failure replay remains, so `R-SPI-25`, `R-SPI-31`, `R-DLV-20` and `R-RSY-11` stay withdrawn.

```shell
./mvnw -B -o test -pl switchyard-common -Dtest=WireContractTest
./mvnw -B -o test -pl switchyard-proxy -Dtest='DeliveryTest,ParkedKeyResyncTest,CutoverTest,CutoverRunTest,StatusTest,PreflightTest,InMemoryEventStoreReference'
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DrainingIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- `CutoverRunTest` records a forced cutover's pending changes by user, session and entry only when batches were pending, lists at most the limit of entries and counts the rest, and logs the entries and trace of a batch answered as queued during the route switch.
- `DeliveryTest`, `ParkedKeyResyncTest`, `StatusTest` and `CutoverTest` find entry, user and session IDs and no request body or `resync` field in the lines and the status.
- `DrainingIT` requeues a rejected batch by the entries that `failedBatches` and the `ERROR` line name, finds them among the source's dead letters (`R-TST-42`), and after a forced cutover removes exactly the entries that `forcedCutover.pending` names from the source's outbox.

Deviation: the plan's note that a forced entry lists no users or sessions holds for `forcedCutover.outbox`, the blockers; `forcedCutover.pending` names them from the queued batches.
Removing entries after a forced cutover does not stop the controller delivering a batch it already queued; it only prevents a resend after a failure or a restart, as the operations guide says.

Results: `WireContractTest`, the targeted controller tests, the extension's 250 tests and `DrainingIT` (8 tests, 1:55 min) pass; the controller's module verify passes 1,343 tests in 3:08 min; `dev/ci.sh lint docs` and `CheckIds` pass.

### Recovery without recounting (T-434)

A refresh counts the outbox only up to one more than `switchyard.drain.max-backlog`, which the controller sends with the capture poll: the entries on their own index, the dead letters per dead-lettered group and the oldest pending entry with one probe per bucket, in one query (`R-STA-43`, `D-378`).
The status marks a capped count with `capture.outbox.capped`, the page shows it as "at least", and a refusal says "more than" the limit; the preflight check counts exactly and warns with `BACKLOG_TOO_LARGE` (`R-PRE-21`).
On PostgreSQL with 1,000 dead letters, a refresh takes 27 to 31 ms at 100,000, 1 million and 10 million entries, with fresh or stale statistics; the exact count of the preflight takes up to 990 ms at 10 million (`SourceCutIT`).

Each node counts, per process and recording epoch, the obligations its committed transactions recorded and those they retired as confirmed, after commit; retries, queue copies, dead letters, administrative removals and cleanup count nothing (`R-STA-45`).
The controller compares the counts of each node over `max(60 s, 4 × refresh interval)` from a common start, sums the rates over the members, and shows the trend, the rates and the interval in `capture.progress` and the page's Replication diagnostics, with a flag for outstanding work without confirmations (`D-379`).
A restart, another epoch, a lower count, a missed report, a silent, missing or unsupported member, or too short a span makes the trend unknown with its reasons, never zero progress; the trend never decides readiness.

The extension's counter `switchyard_outbox_sent_total` is now `switchyard_outbox_confirmed_total`, fed by the same confirmations, and `switchyard_outbox_dead_lettered_total` counts the obligations of every dead letter, rejected, unreadable, expired or settled as failed, once its transaction committed (`R-MET-27`).
The gauges and the dashboard describe the same semantics on every supported version, with no zero for Keycloak 26.6, and say that counts stop at one more than the limit (`R-MET-28`, `R-MET-29`).

```shell
./mvnw -B -o test -pl switchyard-spi -Dtest='SwitchyardMetricsTest,DispatchStoreTest,GroupDispatchTest,ObligationCounterTest,ApplyResourceTest,DispatcherTest'
./mvnw -B -o test -pl switchyard-proxy -Dtest='NodeReportsTest,ReplicationSectionTest,StatusPageViewTest,StatusTest,PreflightTest,CutoverTest'
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=MetricsIT -Dfailsafe.failIfNoSpecifiedTests=false
```

- `DispatchStoreTest` counts up to one more than the limit, the dead letters per group and the oldest pending entry per bucket, and counts the obligations of a dead letter that a settlement makes.
- `NodeReportsTest` distinguishes shrinking, growing, steady and idle work, flags work without confirmations, and reports too few samples, a restart, another epoch, a reset count, a missed report, a silent node and an unsupported node as unknown, recovering once the change leaves the window; the rates of the nodes add up (`R-TST-45`).
- `GroupDispatchTest` counts each confirmed obligation once and neither retries nor dead letters as confirmations, and counts the obligation of a dead letter in the metric (`R-TST-38`).
- `PreflightTest` and `CutoverTest` warn and refuse with the exact count or "more than" the limit; `StatusTest` and the page tests show capped counts and the unknown trend.
- `MetricsIT` finds every outbox name that the dashboard and the rules use in a real scrape of each cluster.

Results: the extension's 252 tests, the targeted controller tests and `MetricsIT` (5 tests, 1:36 min) pass; the controller's module verify ran in 3:06 min with `StatusTest` its only failure, which passes since its expectation of the silent capture was updated; `dev/ci.sh lint docs`, including the promtool tests of the rules, and `CheckIds` pass.

### The next safe action (T-435)

The status JSON's `nextSwitch` and the overview's first line name the cluster that serves users, the next cutover or rollback and whether it can be requested now: `READY`, `CATCHING_UP`, `BLOCKED`, `UNKNOWN`, or `IN_PROGRESS` while a switch drains (`R-STA-44`).
It reuses the blockers of the advice's switch step, which are the cutover request's own checks, and adds `OUTBOX_DEAD_LETTERS` for a cluster with dead letters, which hold the entry step; only a backlog above the limit or a spilled queue counts as catching up, and missing or stale outbox counts never read as ready, while the trend never decides.
A switch is a rollback when its destination served users when Switchyard last woke and a switch has completed since.
The overview shows the clone progress as counts and phase, and the cluster verdict's `CLONE_NOT_READY` reason no longer quotes the barrier's reasons, which name members and cache clusters; the status JSON keeps them in `cloneReadiness` (`R-STA-42`, `R-STA-46`).
A request still checks fresh evidence: `CutoverTest` shows a status with `READY`, makes the target unready and gets `CLUSTER_NOT_READY` with the traffic unchanged (`R-TST-45`).

```shell
./mvnw -B -o test -pl switchyard-proxy -Dtest='AdviceTest,StatusPageViewTest,StatusPageSecretTest,StatusTest,CutoverTest'
./mvnw -B -o verify -pl switchyard-proxy
```

- `AdviceTest` covers ready, catching up, blocked by dead letters, failed batches or an unreachable cluster, unknown from missing counts, the rollback after a switch, the switch in progress in both directions and the sleeping state.
- `StatusPageViewTest` renders each readiness, the switch in progress, the evidence link that keeps the refresh setting, clone progress with known and unknown membership, the no-view and database waits, and no member or cache-cluster name.
- `StatusPageSecretTest` keeps the restricted page free of the new lines.

Results: the controller's module verify, 1,360 tests, ran in 3:11 min; `dev/ci.sh lint docs` and `CheckIds` pass.

### Recovery cost and direct throughput (T-436)

`RecoveryCostIT` runs the extension's store through Hibernate on the changelog's schema in PostgreSQL 17, as two nodes of one cluster with a pool each, sized to the writers and four slots so that the pool measures acquisition rather than waits for it.
Each write records a user and a session in one transaction, as a login does; the variants force one bucket with a trigger that keeps the bucket modulo one, so both variants pay for the trigger, and drop or recreate the two timestamp indexes.
Each variant starts with a checkpoint after a discarded warm-up round, and a sampler reads `pg_stat_activity` every 5 ms for buffer-content and lock waits.
The container runs with `fsync=off`, as the other database fixtures do; with `fsync=on` every commit on the development laptop took about 11 ms, dominated by the flush, in every variant.

```shell
./mvnw -B -o verify -Pextended -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=RecoveryCostIT -Dfailsafe.failIfNoSpecifiedTests=false -Dswitchyard.cost.rows=2000000
./mvnw -B -o verify -Pextended -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='RecoveryCostIT#writes*' -Dfailsafe.failIfNoSpecifiedTests=false -Dswitchyard.cost.rows=2000000 -Dswitchyard.cost.writers=16 -Dswitchyard.cost.writes=250
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='SourceCutIT#times*' -Dfailsafe.failIfNoSpecifiedTests=false -Dswitchyard.cut.sizes=1000000,10000000
./mvnw -B -o verify -pl switchyard-e2e -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DirectDeliveryIT -Dfailsafe.failIfNoSpecifiedTests=false
```

Capture with a backlog of 2 million obligations, 4,000 writes by 8 writers and 8,000 by 32 writers over two nodes, without delivery:

| Buckets | Indexes | 8 writers: commit p50 / p99 | Buffer-content waits | 32 writers: commit p50 / p99 | Buffer-content waits | WAL per write |
|---|---|---|---|---|---|---|
| 64 | both | 0.84 / 1.35 ms | 0 of 76 | 2.60 / 5.67 ms | 11 of 109 | 27–30 KB |
| 64 | due only | 0.71 / 1.20 ms | 0 of 66 | 2.36 / 4.89 ms | 9 of 99 | 26–30 KB |
| 64 | oldest only | 0.82 / 4.24 ms | 1 of 87 | 2.52 / 6.67 ms | 8 of 107 | 26–30 KB |
| 64 | neither | 0.67 / 1.02 ms | 0 of 62 | 2.19 / 4.98 ms | 5 of 91 | 26–29 KB |
| 1 | both | 0.69 / 1.27 ms | 1 of 66 | 2.63 / 8.72 ms | 68 of 113 | 27–29 KB |
| 1 | due only | 0.67 / 1.07 ms | 2 of 64 | 2.34 / 8.27 ms | 24 of 104 | 26–29 KB |
| 1 | oldest only | 0.69 / 1.12 ms | 1 of 64 | 2.44 / 6.12 ms | 40 of 102 | 26–29 KB |
| 1 | neither | 0.67 / 0.96 ms | 0 of 62 | 2.27 / 4.71 ms | 5 of 95 | 26–29 KB |

- Throughput was 7,500 to 11,300 writes per second with 8 writers and 10,400 to 13,500 with 32; the pool's wait stayed below 25 µs at p99.
- At 8 writers one bucket costs nothing measurable; at 32 writers one bucket with both indexes waits on buffer content in 60% of the samples and its p99 is 8.7 ms, against 10% and 5.7 ms with 64 buckets, which keep the p99 within 1 ms of no timestamp indexes at all.
- The WAL of a write, about 26 to 30 KB right after a checkpoint, comes from full-page images of the random UUID primary keys; the two timestamp indexes add about 1 KB.
- With the indexes, the due scan reads 8 pages and the probe for the oldest entry 5 pages at 2 million rows; the refresh summary takes 76 to 81 ms with 64 buckets, one probe each, and 14 to 16 ms with one.

Catch-up of a backlog of 5,000 at 100 writes per second for 10 s, with each slot sending pages of 16 to a peer that takes 5 ms:

| Run | Commit p50 / p99 | First delivery | Empty after the writes | WAL per write |
|---|---|---|---|---|
| Capture only | 0.95 / 1.53 ms | — | — | 5.8 KB |
| 1 slot per node | 0.65 / 1.44 ms | 13 ms | 11.0 s | 12.2 KB |
| 2 slots per node | 0.63 / 1.04 ms | 9 ms | 0.48 s | 18.2 KB |
| 4 slots per node | 0.69 / 1.35 ms | 10 ms | 5 ms | 18.5 KB |

Delivery with the reservation's extra commit (`D-358`) leaves the writers' commit time where capture alone has it, and every run ends with an empty outbox and no orphaned row.

Fairness and dead letters on the same schema:

- 1,280 groups with one timestamp across the 64 buckets, 146 of them retried, are each delivered once in 106 scans of 16; the last bucket is first reached in scan 56, so equal timestamps and retries starve no bucket.
- With 1,000 dead letters before 1,999,000 queued groups of an obsolete queue, the summary takes 84 ms; with 100,000 it takes 1.7 s.
- Rescheduling an obsolete queue moves its first page of 500 groups in 0.1 to 0.3 s and the last of 2 million after about 3 minutes in 4,000 pages, at about 11,000 groups per second, one update each; new work is not queued behind the sweep, and the due scan takes 1 to 21 ms after it.

Cut and refresh at 1 and 10 million outstanding obligations (`SourceCutIT`, with the earlier sizes in [Switch entry](#switch-entry-t-430)):

| Outstanding | Exact count | Take | First blocker, none | First blocker, one late | Cleanup of two cuts | Refresh limited to 100,000 |
|---|---|---|---|---|---|---|
| 1,000,000 | 52 ms | 4.3 s | 110 ms | 86 ms | 28 s in 201 passes | 23–30 ms |
| 10,000,000 | 384 ms | 106 s | 3.5 s | 64 s | 12 min in 2,001 passes | 24–28 ms |

A switch refuses more than `switchyard.drain.max-backlog`, by default 100,000, before it takes a cut, so the default stays within about 350 ms of the 10 s entry budget; a limit of a million uses about half of the budget, and much larger limits exceed it.

`DirectDeliveryIT` repeats the comparison in Keycloak 26.6.4 with the staged direct delivery: 20 writes per second, 5 password logins per second and a peer that takes 100 ms for each send, with the Agroal pool's metrics read before and after; a run without slots shows capture and logins alone.

| Slots | Write p50 / p95 | Login p50 / p99 | Backlog drained after | Concurrent sends | Pool blocked, total / longest |
|---|---|---|---|---|---|
| 0 | 7 / 10 ms | 29 / 97 ms | — (290 left) | 0 | 9 / 56 ms |
| 1 | 6 / 7 ms | 27 / 32 ms | 3.7 s | 1 | 14 / 56 ms |
| 2 | 5 / 6 ms | 26 / 33 ms | 1.3 s | 2 | 14 / 56 ms |
| 4 | 5 / 6 ms | 26 / 38 ms | 0.17 s | 4 | 22 / 56 ms |

The peer saw as many concurrent requests as the slots allowed, logins kept their latency, and the pool's blocking stayed at a few milliseconds in total, so four slots stay the default.

Conclusions for the decisions:

- `D-358`: the reservation's commit fits; writers commit as fast with delivery as without.
- `D-359`: fixed cuts fit the entry budget up to the default limit; a limit above about a million does not, which T-438's sizing guidance states.
- `D-362`: four slots per node drain 20 times faster than one without slowing logins or waiting for connections; no revisit.
- `D-363`: 64 buckets cost about 60 ms per refresh and nothing measurable per write, and avoid the buffer-content hotspot of one bucket at 32 writers; no revisit.
- `D-364`: an obsolete queue of 2 million groups recovers its first work at once and all of it in about 3 minutes, while new work goes ahead; prompt enough, no revisit; a set-based reschedule could shorten the tail if larger queues become common.

Results: `RecoveryCostIT`, `SourceCutIT` at 1 and 10 million (1:17 h), `DirectDeliveryIT` (5 tests, 1:55 min), and the extended `DispatchClaimIT`, `GuardedDispatchIT`, `OutboxIT` and `RecoveryCostIT` at their default sizes (14 tests, 5:14 min) pass; `CheckIds` and `dev/ci.sh lint docs` pass.

### Real recovery across upgrade paths (T-437)

`SwitchRecoveryIT`, an extended test, runs each recovery case on the activated protocol with real Keycloak, the production providers and no staged selector:

- `R-TST-46`: a login in flight across a controller restart leaves a committed but undispatched change, and closing waits for it in both directions, BLUE to GREEN and back.
- `R-TST-40` and the lost reply of `R-TST-31`: a replay after a lost confirmation finds its receipt and does not undo a later password change.
- `R-TST-39`: a controller without its state file resumes an expired drain from the clusters' committed decision and adopts a rollback; it also follows a sleep and the next wake.
- `R-TST-30` and `R-TST-35`: a sleep with the standby offline ends the epoch's work, clears the source's dispatch rows and leaves nothing for the new epoch to replay; repeated switches in one epoch keep every change, the session and the epoch.
- `R-TST-35`: an accepted purge of a paused cluster's queue makes the source send the outstanding change again, and a refused purge changes nothing.
- `R-TST-33` with a real clone marker, the repeat of T-417: a batch of the ended epoch answers 409 on the fresh clone, a relabelled one 422, and neither changes the clone.
- The repeat of T-410: obligations and state that the application created, with the standby paused, survive a restart of the source and of the controller unchanged and reach the target once it answers.

`SpillIT` proves `R-TST-47`: a corrupted segment of GREEN's spill raises the spill fault, refuses even a forced switch with `SPILL_FAULT`, and leaves BLUE's direction delivering without a new incarnation; after a controlled restart of the controller the shutdown report names GREEN's queue, the fault is gone, BLUE's outbox empties and every spilled session exists on GREEN.
The other cases of the task come from earlier tests that now run on the activated protocol: 26.6 as source and, after each rollback, as target from the default end-to-end tests that `dev/ci.sh upgrade-paths` runs on each path, both routes from `DirectRouteIT` and the proxy route, the missing epoch from `WriterBoundaryIT` and `DirectRouteIT`, the interrupted publication from `RecoveryIT` and `RouteRecoveryTest`.
`WriterBoundaryIT` still seeds its own state with `seedState` to reach boundaries that the protocol does not produce on demand.

The cases found three defects, fixed in the task:

- After a sleep with a paused standby, the status waited more than 8 s on the event loop, as the capture barrier read both clusters inside the state-change boundary; the barrier now queues its routing pass, and the capture request awaits it outside the boundary.
- A source that failed to sweep the groups of its replaced queue never repeated the sweep, so closing waited until the next controller restart; `QueueRecovery` now repeats it at the next node report.
- A sign-out on BLUE while the same session was refreshed on GREEN left the session alive on both clusters (`FlowsIT` against the nightly): BLUE's logout was only a snapshot, GREEN's crossing `SESSION_SYNC` re-created the row before BLUE sent it, and BLUE sent a `SESSION_SYNC` instead of a logout; the delete of a user session's row now seals its `SESSION_LOGOUT` (`D-380`).
  The controller's echo then removes the re-created session, but only while it keeps its memory, so the apply now also skips re-creating a session while the target's own sign-out waits unconfirmed in its outbox (`R-APL-39`, `D-381`); `L-56` keeps the rest until the roadmap's logout tombstones.

Deviations:

- The shutdown report counts the echo of a change, queued back with no attempt, as lost, and an administrator's resync as sent again; T-443 owns the report by real loss and names this finding, so `SpillIT` does not assert the split.
- The nightly pin of `pom.xml` had vanished from quay.io, as had the pins that the stuck update pull requests proposed, so the nightly runs used the nightly of the day, resolved and applied locally with `nightly-update.sh` and not committed; the roadmap now carries the removal of the committed pin and its update workflow as a follow-up.
- The repeat of T-410 restarts the source and the controller rather than upgrading Keycloak in place, as `SwitchRecoveryIT` shares its environment; the in-place upgrade stays with `SchemaIT` and the clones of `dev/ci.sh upgrade-paths`.

Results: `./mvnw -B verify -Pextended` passes (1,361 controller, 253 extension, 33 common, 20 e2e unit and 88 extended end-to-end tests, 28:46 min, of which the end-to-end module 24:41 min); `SwitchRecoveryIT` (8 tests) takes 3:05 min and `SpillIT` (2 tests) 1:18 min.
`dev/ci.sh upgrade-paths` passes 26.6.4 to 26.7.5, 26.7.5 to 26.8.3 and 26.8.0 to 26.8.3 in 26:04 min.
On the Keycloak nightly of 25 December 2026 (index `sha256:e54e9ec0…`, amd64 platform `sha256:8dfb1453…`, test providers `999.0.0-20261225.051217-177`, Keycloak source `9c76efc`), `./mvnw -B verify -pl switchyard-e2e -am -Pkeycloak-nightly` passes 135 tests, 1 skipped, in 13:44 min.
The extended suite, `./mvnw -B verify -pl switchyard-e2e -am -Pkeycloak-nightly -Pextended -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false` with the default run's evidence as `-Dswitchyard.nightly.evidence.previous`, ran 88 tests on the same inputs in 28:47 min; only `SchemaIT`'s Keycloak upgrade step failed, as its image lacked the option that lets the nightly migrate a database that a release created, which `SwitchyardEnvironment` already sets.
With the option, `SchemaIT` passes on the nightly (4 tests, 5:08 min).

### Shutdown by what is really lost (T-443)

An administrator's resync records outbox obligations through `WriterCapture` in the request's transaction, users and sessions as snapshots and the rest sealed, and answers `202` with their number (`D-383`); `Resync.send` with the `resync` flag stays for the controller's resync of parked keys only, and the controller refuses a flagged batch outside it.
`ResyncTest` maps users, a deletion and sessions online and offline to snapshots and `USER_SESSIONS`, a logout and a revoked token to sealed entries; `ResyncResourceTest` shows the answer with the number recorded, and that a request over the maximum, an empty one, a sleeping node and an unconfigured one record nothing; `IngestionTest` refuses a flagged batch in every mode while no parked-key resync runs.
`ShutdownReport` logs one `INFO` line per target that says the clusters send the changes again, with the echoes counted apart, and the recording line as a delay; `DiscardReport` counts echoes, the batches without an attempt, instead of the batches with one.
`ShutdownReportTest` covers recorded batches, parked keys and echoes at `INFO`.
`ResyncIT` answers `202` with `recorded` while the controller is paused and heals the stale peer once it runs; the shared-secret endpoint outside a parked-key resync gets the controller's `409`.
`FederatedUsersIT` queues an administrator's resync for the paused `GREEN`, restarts the controller, sees an `INFO` shutdown line that says nothing is lost, and finds the resync applied after the unpause.

Deviations:

- The line for leftover spill files at the controller's start said that their changes are lost, like the shutdown line; T-443 restates `R-PRX-81` to log it at `INFO` without a recovery action, as the clusters send these changes again too.
- `L-6` named `R-RSY-3` as its bound; it now names the runbook's advice to resync on the cluster that serves.

Results: the controller's and the extension's module verifies pass (1,366 and 257 tests, 3:49 min together); `SpillIT`, `CompletenessIT`, `ResyncIT` and `FederatedUsersIT` pass (27 tests, 3:31 min); `CheckIds` and `dev/ci.sh lint docs` pass.

### Drop the batches of an ended epoch (T-444)

`RoutingDecisions` lets the store follow the established epoch: when a committed decision or a read changes it, `InMemoryEventStore.followEpoch` ends every batch of another epoch that is not in delivery, in memory and in its spill, retires the parked keys and clears the failed batches, as neither carries an epoch, and the controller logs one `INFO` line per cluster with their number and `seqId` range (`R-DLV-33`).
The store does not filter before the first established epoch, and it discards a batch of another epoch when it becomes ready and when one in delivery is released, so a batch in delivery to a paused cluster stops counting as `pending` once its attempt fails; the outcome ledger forgets the attempts of the ended epoch without an outcome, as the sources cleared their obligations at the sleep (`R-TST-35`).
The spill records the epochs it holds, so a spill of only the ended epoch is deleted at once and one that also holds the established epoch discards its stale batches when their turn comes.
The shutdown report counts no batch of an ended epoch, as none stays in the store.
`InMemoryEventStoreTest` covers the discard in memory, with failed batches and with a batch in delivery, and no discard while no epoch is established; `SpillTest` covers a spill of the ended epoch and one that also holds the established epoch; `OutcomeLedgerTest` covers forgetting the ended epoch's attempts.
`SwitchRecoveryIT` sees both queues drain to `0` after a sleep without a purge, with the batch for the paused `GREEN` discarded and logged, and the wake with a fresh clone delivers only the new epoch's changes.
The operations guide's checklist step 11 stops the old cluster and checks that its `pending` reaches `0` on its own; the sleep and removal procedures purge nothing, and the purge stays for a cluster that will not return while Switchyard records.

Deviations:

- The spill cases are in `SpillTest`, the test class of the spill, instead of `InMemoryEventStoreTest`.
- Addition: the discard on release, as the delivery worker claims only for ready clusters, so a batch whose delivery to a paused cluster failed would otherwise wait as `pending` until the cluster returns.
- `CutoverTest` ingested batches without an epoch past the admission fence; they now carry the established epoch, as the fence admits only those.

Observed, not caused by T-444:

- One run of `SwitchRecoveryIT` timed out on the sleep request with `GREEN` paused: the request waits for a pass that reads the paused cluster, the push and the barrier's evaluation, which together approach the test client's 10 s; the rerun passed.
- One run of `DrainingIT` failed at the wake, as the capture barrier commits under the membership lock while a status request on the event loop that delivers the commit's answer waits for that lock, so the commit's outcome became unknown and the controller kept writing generations that `BLUE` refused as `CONFLICT`; a fix follows T-444.

Results: the controller's module verify passes (1,371 tests, 3:19 min); `SwitchRecoveryIT` (8 tests, 3:28 min), `ResyncIT` and `SpillIT` pass, and `DrainingIT` passes alone (8 tests); `CheckIds` and `dev/ci.sh lint docs` pass.

### Fence an uncertain routing commit (T-445)

The extension keeps the fenced generation in the single row of the new table `SWITCHYARD_DECISION_FENCE`, which the changeSet `switchyard-1-decision-fence` creates with the generation `0`, so a fence works before the first decision.
`StateStore.commit` locks the fence row before the state row and the epoch guards, and refuses a commit or copy at or below the fenced generation as `STALE`; `StateStore.fence` only ever raises the fenced generation and reads the stored decision under the same lock.
The decision route `POST decision/fence?generation=N` fences and reads in one transaction and answers like the read: `200` with the record, `404` `no_decision`, or `400` for a generation below 1.
`DecisionWriter.resolve()` fences the proposal's generation at its site instead of reading it; a fence that does not answer leaves the proposal `UNCERTAIN`, and the next resolve fences again.
A sleep keeps the fence row, like the state row and the stripes.
`StateStoreTest` covers a fenced generation refused before and after the first decision and a higher one accepted; `DecisionWriterTest` covers a resolve that fences instead of reading and stays uncertain without an answer, together with the existing cases of an abandoned and an adopted proposal, whose fence now answers.

Deviations:

- Addition: the reference and the threat model did not list the decision route; they now list it with the fence.
- `SchemaIT` counts the new table and changeSet, and expects the fence row to stay after a sleep.

Results: the controller's module verify passes (200 s); the extension's module verify passes; `DrainingIT` (8 tests, 94 s), `SwitchRecoveryIT` (8 tests, 148 s), `RecoveryIT` (1 test, 32 s) and `SchemaIT` (4 tests, 243 s) pass; `CheckIds` and `dev/ci.sh lint docs` pass.

### Refuse instead of park behind the spill (T-446)

While a cluster is behind its spill and unserved, the controller refuses a batch from it with a state snapshot, a single-use put or an unknown item type whole with `503 BEHIND_SPILL` before anything changes, and queues batches of terminal and append-only items with their echo as before (`R-PRX-164`).
The source counts a controller that answers `BEHIND_SPILL` as not ready for the proxy route, so the refused groups wait without being charged retry time until a batch is answered otherwise (`R-SPI-120`).
A single-use key's later group waits for its earlier pending, reserved or in-flight group and never joins its claim; a dead letter holds nothing back (`R-SPI-121`).
With nothing parked, the key file, the parked-key resync, the outcome ledger's parked and expected keys, their status fields, metrics, example alerts and dashboard panels, the `resync` flag of the batch, `ParkedKey`, the extension's resync endpoint for the controller and the dispatcher's resync path are gone; the administrator's resync stays and records ordinary outbox obligations.

`BehindSpillTest` covers the refusal of a snapshot, single-use or unknown batch without a change, the forwarding of terminal and append-only items with their echo, and the acceptance once the cluster is no longer behind; `IngestionTest` covers the refusal without a sequence number at ingestion.
`DispatcherTest.aRefusalBehindTheSpillKeepsTheControllerNotReadyUntilABatchIsAnsweredOtherwise` shows that the refusal makes no dead letter after the retry time and does not hold back other owners, and `DispatchStoreTest.aSingleUseKeysLaterGroupWaitsForTheEarlierOneUntilItIsResolved` the order of a single-use key's groups.
`SpillIT` shows `GREEN`'s user change and its approval of a device code waiting in `GREEN`'s outbox as `rejected 503` while it is behind its spill, and reaching `BLUE` after the catch-up without a resync, so the device code yields a token for the approving user there; `ResyncIT` shows that the controller's endpoint answers `404`.

Deviations:

- Addition, a fix outside the task: a routing pass held the cutover's state lock while it read both clusters, so a paused cluster held it for the readiness timeout on every pass and a capture change starved past the client's 10 s; this was the sleep timeout of `SwitchRecoveryIT` that T-444 observed.
  The pass now commits under the lock, reads outside it and uses the reads only if the decision record is unchanged; `RoutingDecisionsTest.aClusterThatDoesNotAnswerDoesNotHoldTheStateLock` fails without the fix.
- Addition: `SwitchRecoveryIT` waits after a controller restart with its state kept until the proxy has polled the restarted controller, as the kept state lists the proxy as active before, and a login submit in the next direction could time out.
- `DirectSendCounts.Origin.RESYNC` stays, as `R-SPI-95` names it, but no send counts towards it now; T-448 removes the counts with `R-SPI-95`.

Results: the controller's module verify passes (3:18 min); the extension's module verify passes (3:46 min); `SpillIT` (2 tests, 77 s, `-Pextended`), `ResyncIT` (6 tests, 67 s), `SwitchRecoveryIT` (8 tests, 197 s), `RecoveryIT`, `MetricsIT`, `ApplyIT`, `CaptureIT`, `CompletenessIT`, `FederatedUsersIT`, `WriterBoundaryIT` and `DrainingIT` pass; `CheckIds` and `dev/ci.sh lint docs` pass.

### Rehearse the operator procedures (T-438)

Walking the checklist and the incident runbook as a first-time administrator and an on-call SRE found these gaps, now closed in the operations guide:

- No guidance sized the outbox and the receipts; the new section Size the outbox states what to size for (the clone, an outage, a stopped rollback target, the receipts of a cycle), how to measure, the sandbox's figures, what to monitor and what to do when the database fills, and keeps `switchyard.drain.max-backlog` at or below about a million.
- The wake steps did not say how to check the clone point without the views (`cloneReadiness.fallback`) or on databases other than PostgreSQL, nor that a write committed after the snapshot from before the node recorded is in neither the clone nor the outbox; a subsection names the open-transaction views of MySQL, MariaDB, Oracle and SQL Server.
- No section rebuilt a standby (`R-CAP-29`); Rebuild the standby keeps the cycle, forbids a rebuild once the standby served users and forbids restoring an older snapshot.
- The purge section still forbade purging after a clone; a purge loses no change now, as the queue refills from the outboxes.
- The remedies of `L-32` (correct on the new cluster after a forced cutover) and `L-50` (the log line naming the users and sessions to check) were already distinct.

The first `dev/ci.sh compose` failed: the cutover was refused with `BACKLOG_TOO_OLD` for 300 s, as `ci-compose.sh` cloned right after the wake, before `cloneReady`, so the controller never delivered to `GREEN` (`CloneEvidence.peerEligible`, T-432).
The Kubernetes example and both READMEs had the same gap; `dev/wake.sh` and `examples/kubernetes/ci.sh` now wait for `cloneReady` (`aed39807`), and `SandboxMain.rebuildGreen` waits too.

Sandbox (PostgreSQL 17), driven by browser logins with a code exchange and refreshes through the proxy:

- Recording without a standby: `BLUE` recorded with `GREEN` not started; 3,000 logins wrote 3,111 entries, 7.9 MB for 3,458 entries across the outbox, dispatch and owner tables with indexes, about 2.2 KB each.
- 300 logins with 2,700 refreshes wrote 347 entries, and with `GREEN` up 200 logins with 1,800 refreshes 218 changes: a refresh seconds after the login rarely writes the session, and entries do not coalesce across transactions (`WriterCapture` merges within one transaction), so the guide sizes by `switchyard_outbox_written_total`, not by requests.
- Receipts measured 263 bytes each from live traffic and 375 bytes including those converted at the clone; the guide uses about 300 bytes.
- Rebuilding without bypasses: `rebuild-green` waited for `cloneReady`, cloned and started `GREEN`, which received `BLUE`'s 3,458 pending entries within about 15 s and the switch became `READY`.
- Both directions, sleep and a new cycle: a cutover to `GREEN` with 20 logins and 40 refreshes, without failure, and back to `BLUE` left both outboxes empty; sleeping deleted every entry and receipt on both databases; a new wake waited for `cloneReady`, a second `rebuild-green` started `GREEN` again and 20 more logins left nothing pending with the switch `READY`.

Results: `dev/ci.sh kubernetes` passes (7:17 min), `dev/ci.sh compose` passes (1:42 min), `dev/ci.sh lint docs` passes (2:01 min) and `CheckIds` passes.

Open for T-439: no status reason names a standby that is not eligible because it was cloned before the clone-ready marker; the only symptom is a backlog that does not shrink and `BACKLOG_TOO_OLD`.

### T-447 Show a standby that is not eligible

`EpochProof` now marks, on each read of the capture records, a cluster that records the established epoch without the clone-ready marker of the epoch's active source, once the source has one (`EpochProof.notEligible`); a cluster that did not answer keeps the last result, and a new or ended epoch clears them.
The controller shows such a cluster as `STANDBY_NOT_ELIGIBLE`, level `PROBLEM`, with the remedy to rebuild it from a new clone, in the status JSON, on the status page and as a blocker of the next switch (`R-STA-48`).
As the next switch's blockers are the cutover request's refusals (`R-STA-44`), a request that starts a switch is refused with `409 STANDBY_NOT_ELIGIBLE`, forced or not: a forced switch into a cluster that receives no changes would lose them unseen.
It is not a preflight check: the status shows it within one capture refresh interval after the cloned cluster starts, and a preflight check would report the same twice (maintainer agreed).

Tests: `CloneBarrierTest.aClusterOfTheEpochWithoutTheSourcesMarkerIsNotEligible` (no marker and another marker give the code; an eligible standby, the source itself, another epoch, a sleeping cluster and a source without a marker do not) and `AdviceTest.aStandbyClonedBeforeTheMarkerBlocksTheNextSwitchAndTheRequestForcedOrNot` (blocker, `BLOCKED`, the advice sentence and the refusal; none for an eligible standby).

Results: the proxy's module verify passes (3:11 min).

### T-448 Drop the direct-send counts

The extension no longer counts direct sends by origin and outcome: `DirectSendCounts`, the counters and the metric `switchyard_direct_send_attempts_total` are gone, and the node report carries the node's process identity (an incarnation and a sequence that increases with each report) instead of the counts (`R-CAP-15`, `R-CAP-20` restated).
The controller orders a node's reports and matches a departure by that identity (`NodeReports`), and no longer accumulates totals; the status JSON loses each target's `directSends`, the status page its table of direct send attempts, the dashboard its panel (id 44) and promtool its series (`R-SPI-95`, `R-STA-34`, `R-MET-32` withdrawn).
The outbox counts and metrics (`R-STA-30` to `R-STA-33`, `R-MET-28` to `R-MET-31`) show what is still to send and what failed.

Tests: `DispatcherTest.reportsKeepTheProcessIdentityAndIncreaseTheirSequence` replaces the five count tests; `NodeReportsTest` orders by incarnation and sequence and `departureRemovesOnlyTheMatchingIncarnation`; `StatusPageTest` asserts the page has no direct send attempts; `MetricsIT` selects only `switchyard_outbox_*`.

Results: the common module installs (3 s), the extension's module verify passes (35 s), the controller's (3:28 min), `dev/ci.sh lint docs` passes (1:57 min) and `CheckIds` passes; `git grep` finds the counts only in the 0.4.0 release notes and the specifications.

### T-449 Remove the shutdown report

`ShutdownReport`, the store's `discardReport` with its `DiscardReport`, and the spill's count of batches with an attempt, which only the report read, are gone, with `ShutdownReportTest` and the report's case in `SpillTest` (`R-DLV-9` withdrawn, `R-PRX-52` restated).
Each role logs `Completed the graceful shutdown of the … role` at `INFO`, with its version and, for a public proxy, its instance (`R-LOG-11`): `RoleStartup.onStop` composes the line and a static observer of `@Destroyed(ApplicationScoped.class)` logs it once every service has closed.
The remedy of an unreadable spill no longer says to follow the shutdown line, in the log line, the `SPILL_FAULT` refusal, the status page and the example alert: the clusters send the unread batches again after the restart.
The operations guide's controller restart section loses the report's example and its echoes, the runbook's counters no longer list a batch discarded on shutdown (`R-DOC-26`), and the reference, the architecture guide, the code map and the release notes follow.

Tests: `RoleStartupTest.theCompletedShutdownLogsAtInfoWithTheRoleInstanceAndVersion` (both roles); `FederatedUsersIT` and `SpillIT` find the controller's completion line after a graceful restart and still see the discarded changes arrive; `SpillTest` keeps the purge's and the reader's assertions with the queue's statistics.

Results: the controller's module verify passes (3:17 min); `FederatedUsersIT` and `SpillIT` pass (3:25 min with `-Pextended`).

### T-450 Drop the log line of a batch answered before it was applied

`CutoverRun.warnAnsweredQueued`, its two calls in `Ingestion` and its test in `CutoverRunTest` are gone (`R-PRX-114`, `R-LOG-14` restated); the two-step route switch stays.
A batch answered as queued during `CONFIRMING` or `LEAVING` cannot be overtaken, as the extension sends no later change of its users and sessions while the earlier one waits (`R-SPI-76`).
The reference's log table loses the line, the architecture guide states why such a batch cannot be overtaken, the threat model's residual no longer names the line nor the removed `L-17`, and the release notes say the line is gone; the operations guide named it nowhere.

Results: the controller's module verify passes (3:18 min); `dev/ci.sh docs` passes.

### T-451 Leave the order of a route change to the extension

`CutoverRun.RouteSwitch` keeps `OFF`, `CONFIRMING` and `DIRECT`: a choice of `direct` commits it at once and waits only for the nodes' reports, and a return to `proxy`, by choice or for a drain, takes effect at once (`R-PRX-114`, `R-PRX-139` restated, `D-384`).
`Ingestion` delivers before answering only while a switch drains, closes or enters (`R-DLV-8` restated); `QUEUE_NOT_EMPTY` is gone, and the route endpoint refuses an unconfirmed choice only with `ROUTE_NOT_CONFIRMED` (`R-PRX-44` restated).
The extension already keeps the order: `DispatchStore.blockedOwners` holds a later group of an owner while an earlier one is `QUEUED`, on either route, and `QueueRecovery` makes a group of a lost queue due again, which `GroupDispatch.claim` sends by the route in use (`R-SPI-76`, `R-SPI-107`).

Tests:

- `GroupDispatchTest.aDirectSendWaitsForAQueuedChangeOfItsOwnerUntilItIsConfirmed` and `aQueuedChangeThatTheControllerLostIsSentDirectlyBeforeTheLaterChangeOfItsOwner`;
- `CutoverRunTest.theNodesLeaveTheDirectRouteAtOnceForAnEntryStepAndLearnItAgainWithoutWaitingForTheQueues`;
- `RouteRoutesTest.switchesToDirectWhileAQueueHoldsABatch` and `answersOnceQueuedWhileTheNodesSwitchBetweenTheRoutes`;
- `IngestionTest.answersOnceQueuedAsSoonAsTheClosingStepEndsOnTheDirectRoute`.

The reference, the operations guide, the architecture guide and the release notes follow.

Results: the controller's module verify passes (3:38 min), the extension's (0:22 min); `dev/ci.sh compose` passes with its route switch (2:13 min); `dev/ci.sh lint docs` and `CheckIds` pass.

### T-440 Fold the feature into the capabilities

The capability files hold 031's added, restated and withdrawn requirements, with their verification; the decisions that shaped one requirement moved into it as its why, and `D-369`, `D-376` and `D-378`, which span requirements, joined the decision log.
`L-4`, `L-17`, `L-31`, `L-40`, `L-47` and `L-50` are retired, `L-32` has its revised remedy and `L-41` is narrowed to a delay.

The fold also restated or withdrew requirements that 031 made false without its spec naming them, each marked with a note that the fold caught it:

- capture: the event-based session capture (`R-SPI-1` to `R-SPI-3`, `R-SPI-20` to `R-SPI-27`, `R-SPI-33`, `R-SPI-51`, `R-SPI-52`, `R-SPI-98`, `R-SPI-100`), now row writes (`D-369`), the 026 outbox (`R-SPI-73` to `R-SPI-86`) and `R-CAP-15`;
- delivery and apply: the key file (`R-PRX-71`, `R-PRX-76`, `R-PRX-77`, `R-PRX-99`), a lost spill (`R-PRX-36`, `R-PRX-108`), resync bodies (`R-PRX-86`), `R-PRX-85`, `R-RSY-8` and `R-SPI-5`;
- status, observability and docs: a restart or a lost queue that loses changes (`R-STA-2`, `R-STA-22`, `R-STA-25`, `R-MET-22`, `R-MET-26`, `R-MET-27`, `R-DOC-27`, `R-DOC-36`, `R-DOC-53`, `R-DOC-56` to `R-DOC-58`);
- configuration: `R-CFG-21` for `switchyard.drain.max-backlog`, which the spec had left out.

The user docs and examples follow: the operations guide's section on refresh token rotation and the PRFAQ's sentence on it are gone, the reference lists the endpoints that the controller calls (`clone-barrier`, `clone-marker`, `cut`) and the threat model their trust paths, and the alert `SwitchyardControllerRestarted`, the reference's `lastStopGraceful`, `TM-24` and the Kubernetes example no longer say that a restart loses changes.
The outbox list no longer shows an attempt count, which the outbox of 031 does not keep.
The release notes follow the template: highlights with titles, the actions before an upgrade, including the endpoints to allow, and the lines grouped by persona; lines on internal answers and log lines without an effect for operators are gone.
The roadmap drops ideas that the controller's split and the outbox made obsolete and joins the two ideas for convergence while draining.
The Kubernetes example's CI wakes again while the answer is `CLOCK_DIFFERS`, as a late first report of a node refuses the wake until its next report (`R-PRE-17`); CI saw a 2-second difference between two Pods on one node.

Gaps recorded in the verification: no end-to-end step changes data on a 26.6 source while the controller's epoch is unknown (`R-TST-31`), and no test reads the measured lock wait (`R-MET-7`).

Results: `java .github/scripts/CheckIds.java` passes; `dev/ci.sh lint docs` passes; `dev/ci.sh kubernetes` passes in 7:51; the full `./mvnw -B verify` passes in 11:58 (proxy 3:01, end-to-end 8:25), above the budget of 7:30, slowest `ApplyIT` 98 s and `SandboxIT` 93 s.

## Design

### Durable records in `switchyard-spi`

Register a `SwitchyardJpaEntityProviderFactory` and provider through `META-INF/services/org.keycloak.connections.jpa.entityprovider.JpaEntityProviderFactory`.
Bundle a versioned changelog in the extension, with immutable changeset IDs and explicit indexes.
Keycloak runs provider migrations at startup under `update`; use its normal `manual` and `validate` paths unchanged.
Keep the first migration additive, including on an existing Keycloak database.
Preserve the controller file through a sleeping upgrade; never infer a recording cycle from the old `SERVER_CONFIG` or migrate Keycloak's `OUTBOX_ENTRY`.
For a future destructive changeset use a simple state precondition only where portable; never drop state.

| Record | Contents and access |
|---|---|
| `SWITCHYARD_STATE` | Singleton committed generation, destination, capture mode, route, decision time, active source, epoch, clone marker, drain phase, direction and absolute deadline; compare and update under row lock. Retain across sleep and upgrades. |
| `SWITCHYARD_OUTBOX` | One immutable row per obligation: UUID primary key also used by administration, local source, epoch, realm, original group UUID and position, bucket, kind, owner references, optional sealed wire item and authenticated header, creation time. |
| `SWITCHYARD_DISPATCH` | One mutable row per group: group UUID primary key, source, epoch, bucket, state, attempt UUID, route, incarnation, retry fence, due time, failure start, reason code and version. |
| `SWITCHYARD_RECEIPT` | Unique composite key of epoch, source, realm and obligation ID only. No payload, attempt, sequence or timestamps. |
| Auxiliary relations | Owner dependencies for sessions, users and hashed single-use keys. Remove dependent metadata with the corresponding work. |

Insert the obligations and their single dispatch row atomically with the captured change (`D-364`).
The group is the source transaction's batch for one realm and stays one unit for its whole life, as the target applies it in one transaction with one outcome (`R-APL-38`); a transaction that writes to two realms records two groups (`D-376`).
Claim, reserve, retry and record acceptance once per group without rewriting its obligations.
If a send combines groups, reserve all affected rows in stable ID order and retain their separate identities.

A callback confirms one delivered batch, named by source, realm, epoch and attempt, and settles every group of that attempt in that realm by its worst failure: a permanent one makes the whole group a dead letter, a retryable one makes it pending again, and a group without a failure retires (`D-376`).
It never counts members, as an attempt sends current state under new IDs and leaves out what a logout or deletion in the same batch removes.
A requeue or removal of a named obligation acts on its whole group; `all` takes only dead letters.
Requeue clears the attempt, so replies to the earlier attempt are stale; a requeue skips a group whose attempt is in progress, a removal does not.
A dead letter stays one until an administrator acts, even if a late confirmation of its attempt arrives.
Retire the group and its scheduling metadata atomically when settled; removal is not confirmation.
Keep counts, switch cuts and receipts per obligation, not per scheduling row.

Use opaque UUIDs for identities, never node-generated ordering numbers.
Store enum names and UTC instants consistently across supported databases.
Replace `JpaOutbox`'s dependency on Keycloak's outbox, `Outboxes` version selection and `NoOutbox` fallback.
Keep `Outbox`, `OutboxEntries`, `OwnerKeys` and `OutboxResource` as the boundaries for claims, grouping and authenticated administration.
Filter every lookup, claim, blocker and sample by source and current epoch before processing.
At first start turn foreign copied entries, including dead letters, into receipts and drop their dependent metadata in one transaction before accepting batches (`R-SPI-105`).
Retain the cloned routing state and marker; do not act for the other source.
Run bounded cleanup on sleep, startup and periodically even when asleep for positively ended cycles, including late commits and receipts.
Do not infer termination from absence of a report.

### Concurrency control

Map the revision of `SWITCHYARD_DISPATCH` and `SWITCHYARD_STATE` to an unindexed `@Version long version` (`D-365`).
Keep immutable obligations and insert-only receipts unversioned; the receipt key arbitrates duplicate inserts.
The version detects stale database updates, not stale network messages: retain attempt UUIDs and routing generations independently.
For bulk or native mutations that bypass Hibernate, explicitly check the expected version and advance it on update.
On a conflict roll back and re-evaluate in a fresh transaction, never repeat an HTTP send just because recording its result conflicted.
Keep pessimistic state transition locks; the owner relations are insert-only and take no tail lock (`D-366`).

### Outbox and dispatch indexes

Start with the common load: many nodes committing changes for unrelated users in one realm and recording cycle.
Even without any shared user, increasing `created_at` and clustered `due_at` values can concentrate inserts on the same B-tree leaf pages.
Source, epoch, realm and initial state provide little distribution in this workload.

Use these six indexes across the three delivery tables, excluding owner and coordination relations (`D-363`, `D-364`):

| Access | Index columns in order |
|---|---|
| Outbox primary key | `obligation_id` |
| Original batch | `group_id, position` |
| Oldest pending | `source, epoch, bucket, created_at, obligation_id` |
| Dispatch primary key | `group_id` |
| Due work | `source, epoch, bucket, due_at, group_id` |
| Receipt primary key | `epoch, source, realm, obligation_id` |

Derive one of 64 buckets from the random original group UUID on insertion, following Keycloak 26.8's session expiration indexes.
Keep the whole group together across retries; neither bucket nor timestamp determines causal order.
Rotate the dispatcher's starting bucket across scans and stagger it across nodes.
Seek `due_at <= now` in `(due_at, group_id)` order with bounded pages, visiting every bucket even under sustained writes.
For backlog age take the minimum of the first pending timestamp per bucket in one database query, not one network round trip per bucket.
Check dispatch state before selecting each bucket's oldest pending obligation, skipping dead letters.
Do not add an unbucketed timestamp index for status or administration that recreates the same write hotspot.
Retain the oldest-entry index unless measurements justify an alternative that preserves the metric.
Leave database-specific tuning such as PostgreSQL `fillfactor` to measurements.

### Capture, ordering and dispatch

`CaptureSwitch` publishes an immutable local view after reading committed state at startup, notification and refresh.
Bind each capture to its original epoch; never retag it on completion.
In `CaptureContext` collect the existing per-realm, first-position targets, putting the user before dependent sessions.
Scope collection and deduplication to the actual transaction, not the request thread or realm alone.
An immediate event can identify a model change to watch, but only its own stored event belongs to the event-store transaction unless that transaction also writes the model.
Do not make the enclosing request's model obligations eligible from the inner callback, even if a previous version of the row is already visible.
In particular, `CaptureContext.reuseExceeded` and `closed` illustrate the timing issue; a thread-local hint cannot replace durable capture at the actual writer.
In the writing transaction persist identifiers for snapshots and seal terminal or non-rereadable values through `ItemCipher` before inserting.
Use prepare for ordinary writes and the proven writer hook for later flushes.
For a deferred session change insert its obligation **only in the transaction that writes the session row**, not in the originating request's prepare step.
The relay cannot see that obligation until the session change commits; an absent row before then is not evidence of logout.
Bind related user work through the session's user dependency and preserve each actual transaction's group.
Require the hook to cover inserts and removals, including bulk operations, as well as updates.
Every insert, update and delete of a user or client session row, a timestamp-only update included, records a snapshot of its session in the writing transaction (`D-369`), except that a delete of a user session's row seals a `SESSION_LOGOUT` instead (`D-380`); events no longer add session obligations.
Of the persister's bulk statements, which raise no row events, `updateLastSessionRefreshes` records one snapshot per session, `removeUserSessions` of a realm is refused while recording (`R-SPI-119`), `onUserRemoved` is covered by the user's `USER_DELETE`, `onClientRemoved` and `onRealmRemoved` by the freeze, and `removeExpired` needs nothing, as the target expires its own sessions.
Where Keycloak writes session rows outside this hook, the preflight check of T-441 reports it once T-432 activates this capture: 26.6's batched session writes as an error that refuses a wake and a cutover (`R-PRE-20`), and online sessions kept only in memory, which write no rows, as a warning (`R-PRE-19`).
A snapshot stores the `OutboxEntries.Snapshot` identifiers without a sealed header; a sealed item stores the sealed `SwitchyardItem` and a header with the schema version, realm name, source version, key ID and capture time; sealing runs before completion, so its failure fails the commit.
If the hook cannot identify the originating epoch and distinguish mirror writes, stop at `A-99`; neither delayed dispatch nor a longer grace period fixes that gap.
Propagate failures and set rollback-only even when an event listener caller catches the exception.
Keep immediate surviving single-use writes separate on rollback; never send rolled-back user or session work.
Keep `CaptureContext.of`'s session-provider-first ordering (`D-62`, `A-35`): call `session.sessions()` before enlisting Switchyard's `AfterCompletion`.
On all three supported patches `DefaultKeycloakTransactionManager` appends callbacks and iterates in registration order.
This lets the session provider finish before Switchyard reads snapshots on the synchronous path, without polling for a row or adding a delay.
It cannot make a write from the second callback atomic with the first, or tell a competing relay that the writer has finished.
On the proxy route pass only committed IDs to `Dispatcher`; losing this invocation leaves the same work for `OutboxRelay`.
In the transaction probe pause the provider before its database commit, advance beyond dispatch grace and run a competing relay, then suppress Switchyard's callback after that commit.
Require neither a premature snapshot nor a spurious logout, and recovery without the callback.

On the steady direct route the callback only signals `OutboxRelay`, without queuing one task per request or running work on the caller.
Schedule one wake-up about 250 ms after the first signal to an idle dispatcher; later signals never push it back.
Keep the one-second periodic scan for missed signals and process loss.
Persist first-attempt eligibility with the obligation: direct work is due at commit, not after the 5 s grace for missing initial outcomes.
Keep one scheduled or running scan per node on the existing single-thread relay executor, but move direct delivery off that thread (`D-362`).
Retain first-send versus retry attribution in direct counters.
Measure commit-to-first-attempt separately from peer latency; the scheduling target is not an end-to-end bound.

#### Parallel direct delivery

The dispatcher reads bounded pages of candidate IDs and owner keys, then closes its read transaction.
It submits independent groups to a bounded worker pool, initially testing four concurrent sends per source node.
Reserve a slot and all the group's local owner keys before submission; skip busy groups and advance the scan cursor so a busy user cannot hide unrelated work.
Do not preclaim a backlog or queue tasks behind busy workers: excess work stays in the database.
Each worker opens its own Keycloak sessions and transactions for the common claim and guarded send below.
Pass no session, model, lock or transaction between threads.
Local key tracking avoids wasted work; database claims and predecessor checks remain authoritative across nodes, including when a claim adds dependencies.
If the expanded group conflicts, defer it rather than waiting with a worker slot.
Release keys and capacity on submission failure and in every completion path.
Refill freed slots promptly without another 250 ms delay or waiting for the slowest send in a round.
Back off when a scan finds only blocked work, and recheck pending signals before going idle.
Keep route and outage accounting on the dispatcher; worker completions carry the attempt and route they observed.
Handover and shutdown close admission to all workers and account for every active attempt, not just the scan.

#### Common dispatch path

Use a common claim operation for live proxy dispatch and relay:

1. Find candidate groups by indexed due scans, not a table count.
   Treat scan results as candidates only; neither the scan nor the claim locks immutable outbox rows.
   Start the scan from a random key and wrap to the lowest key, so relays spread without sorting the backlog.
   Record no predecessor links or owner tails: each obligation inserts only its owner relations (`D-366`).
   Claim with the candidate every due obligation that shares an owner with it, up to a bounded number, skipping locked ones; the send carries their terminal items and the state read after all of them were written.
   If a dialect requires waiting on a dispatch lock or ordinary contention causes request failures, reopen the design rather than add an unbounded wait or drop an obligation.
   Never infer commit order from timestamps, UUID sort or a database sequence.
2. Exclude the group's own entries and resolve dependencies for every touched owner including each session's user.
   A predecessor in flight, or unanswered before its fence, blocks the batch, and so does one accepted into a queue unless it is the very same current queue and the send goes through it (`D-373`).
   A direct send never takes that shortcut.
   A session whose user has another outstanding group goes with the user's current state instead of waiting for it.
   Claim eligible predecessors together in dependency order where the existing relay combines work; keep distinct obligation IDs and original group associations.
   A timed-out lock leaves work behind rather than sending unguarded.
3. Durably reserve a fresh attempt UUID, expected queue identity and absolute retry fence **before** network I/O.
   Take short `PESSIMISTIC_WRITE` locks on dispatch rows in stable ID order, skipping locked candidates (`FOR UPDATE SKIP LOCKED` on PostgreSQL).
   If any required row is missing, busy or ineligible, release the whole claim without sending a subset.
   Commit the reservation and release dispatch locks before opening the guarded send transaction.
   Under `Guard` take existing user, federated and session locks in canonical order and recheck ownership, predecessor state, current route, epoch, deadline and committed reservation.
   Defer only to another attempt in flight on a shared owner, not to an unsent reservation: overlapping reservations that defer to each other never drain (T-408).
   Overtaking an unsent reservation is safe for snapshots because the send carries the current state, and for sealed values only because they are terminal, with their effect visible as an absent entity, or insert-only (`R-SPI-76`).
   Before any I/O mark the attempt in flight durably while holding the guard, so a later sender sees it until it resolves or its fence expires.
   If the check fails before any I/O, cancel the reservation transactionally without imposing a new fence; preserve any prior fence.
   If cancellation cannot be committed or sending is uncertain, retain the conservative deadline and show when retry becomes eligible.
   Keep only the model guard locks through snapshot read and HTTP completion.
   Do not reclaim a reservation before both the bounded send and retry fence expire, including after administrative requeue.
   Bound the live lock and send independently at 300 ms each and relay at 5 s by default.
4. Re-read snapshots with `SnapshotReader`, using existing deletion and logout rules for absent entities.
   Reuse sealed terminal items only with their original authenticated fields.
   Set the applicable deadline to send time plus `direct-apply-window`; reserve a conservative upper bound covering the remaining preparation budget plus window and skew before sending.
   Narrow to the actual fence on outcome if known.
   Never let a crash before the outcome commit shorten the fence.

| Observation | Transition for the matching attempt only |
|---|---|
| No first outcome | Unattempted direct work is due immediately. Recover missing live proxy outcomes at original creation plus grace. Respect claims and fences on either route. |
| Rejection, send failure, timeout or spill write failure | Mark failed immediately; retain failure while retrying. Use existing backoff and do not charge time with an unavailable destination. |
| `queued` | Record accepting incarnation and attempt. Do not retire or repeatedly enqueue while waiting. |
| Direct success, immediate `applied` or matching positive callback | Retire a fully resolved group transactionally; preserve later writes. |
| Permanent rejection or exhausted ready-time budget | Dead-letter only affected entries. Requeue resets budget and invalidates old attempts, not identities. |

`due_at` is the only mutable indexed scheduling field, not a substitute for validating state under lock.
Set it to creation time for new direct work, creation plus grace for live proxy recovery, the safe recovery deadline for a reservation, and the next permitted retry time for a failure.
Set it to `NULL` for queued, dead-lettered and non-sending coordinator rows.
Restore eligibility on requeue or recovery without bypassing an existing fence.
An expired reservation recovers after process loss; a new claim never resets creation time.
Persist the failed bit independently of a claim.
Use compare-and-set on attempt, revision and prior state for replies, callbacks, operator actions and retry.
An early callback can match a reserved attempt; a late `queued` cannot undo its result.
Serialize refreshed queue knowledge per node and discard superseded local polls.
Treat a mismatch response as a hint to refresh, not authority to reuse the prepared send.
For idle retry take a bounded page of eligible queued IDs and revisions **before** sending the report, then claim only unchanged matches on a fresh positive answer.
Rotate the scan cursor fairly; do not rescan all queued entries per poll.
On incarnation replacement immediately start a bounded keyset sweep by dispatch primary key, filtering by source, epoch, queued state and obsolete incarnation without a dedicated incarnation index.
Continue page by page without waiting for another report, conditionally rescheduling only unchanged matches.
Use the same scan order with an independent rotating cursor for idle reports.
Repeat after restart and recheck late acceptances against current queue knowledge so a row behind the cursor cannot remain stranded.
Ordering checks treat obsolete acceptance as unresolved even before the sweep reaches it.
Neither event constitutes confirmation.

### Wire and target apply

In `switchyard-common` extend `SwitchyardBatch`, `SwitchyardItem`, `AssociatedData`, `WireHeaders`, `IngestResponse`, `CaptureRecord`, `CaptureReport`, `NodeReport`, `OutboxSummary` and `ResyncRequest`.
Add pure Java records for routing decisions, node replies and grouped outcomes.
Advance the incompatible batch schema from 3 to 4; require a coordinated Switchyard upgrade while sleeping.
Carry `recordingEpoch` and protected item IDs in the existing authenticated data encoding, not the mutable batch ID or item position.
Keep the original source identity for receipt lookup when forwarding or echoing items.
Distinguish original group, dispatch attempt and per-item ID; carry correlation through `QueuedBatch`, `SpillPayload`, parked work and callbacks.
Administrative resync does not invent protected obligations.
Use `Switchyard-Accept-By` and `Switchyard-Queue-Id` on controller sends only; preserve `Switchyard-Apply-By` on apply.
Validate all mandatory fields before mutating anything.

In `ApplyResource` authenticate, check deadlines, validate the entire envelope and decrypt and validate every item, including duplicates.
Require the local active epoch and persisted marker independently on both routes; a premature clone cannot accept direct traffic.
Fence apply against sleep with a separate fixed set of epoch guard rows.
Each apply locks one stripe chosen by group ID, then checks the active epoch and marker under that lock through commit.
Wake and sleep lock all stripes in order before changing epochs; ordinary routing commits do not take those locks.
This avoids serializing every apply on the state singleton where a shared JPA lock becomes exclusive.
Measure contention and test sleep racing a blocked apply on each supported database dialect.
In the existing isolated apply transaction set the mirror guard, acquire the existing model locks, look up receipts and insert missing keys in stable order before effects.
Flush uniqueness conflicts before applying, abort and retry the whole transaction on a concurrent insert within the existing deadline; never continue a failed transaction.
Skip receipted effects, run the remaining writers in wire order, and answer only after commit.
No split success response, no cache-only proof of commit.

### Controller admission, delivery and outcomes

`Ingestion` and `InMemoryEventStore` share a per-target admission boundary with purge and shutdown.
Under it check established recording epoch, expected incarnation and admission deadline immediately before sequencing and changing any chain.
Return the current ID on an authenticated mismatch without allocating `seqId`.
Generate two fresh IDs at startup and replace just the purged target's ID on successful purge.
Keep `DeliveryWorker`, `Deliverer`, `RequestHold`, readiness, per-key chains and the 200 ms forwarding budget.
Buffer within current bounds during preparation; deliver only with fresh matching clone evidence.
`PeerProbe` requires the same evidence for direct delivery.

Track each delivered batch by its attempt with unresolved item IDs, not a sequence watermark (`D-376`).
Transfer responsibility atomically from queue to delivery to outcome tracking, including spill transitions.
Suppression by logout resolves an item; `ParkedKeyResync` retains the original association until its separate delivery settles.
Once every item of the batch has settled, send one outcome: confirmed, or the failed items with their group, whether they may be retried, and the reason.
Do not treat partial success as a positive confirmation; the source settles the groups without a failed item, and a requeued group that is sent again finds its applied members receipted.
Purge or expiry alone never means supersession.

Reserve bounded per-direction outcome slots at delivery start, not once per admitted batch.
The bound is a constant of 10,000 attempts per direction, not an option, shown in the status and metrics: it holds identifiers only, and losing what it holds loses no work, as a restarted or purged controller presents a new queue incarnation and the source redelivers what earlier incarnations left unconfirmed (`R-SPI-107`).
An attempt that parks an item takes its slot at admission, as the source must not be confirmed before the resync; its parked obligations stay in memory within that bound, so a lost key file fails them at once instead of holding their slots until a restart.
Keep suppression dispositions in the spillable queued group until an outcome slot is available, including for a fully suppressed group with no HTTP delivery.
Reserve separate bounded failure capacity before starting each asynchronous spill write; release on success or transfer to the negative callback on failure.
When those slots are exhausted pause new spill writes, retaining accepted work within the existing queue bounds.
Charge identifiers and in-flight reservations to the respective bounds; verify the queue can spill beyond callback capacity while the source is offline.
Pause only affected delivery when full, leaving completion of already reserved work and callback retries runnable.
Send already waiting outcomes in bounded groups per source, realm and epoch via a new controller client and shared-secret `POST /realms/{realm}/switchyard/outcomes` on the source SPI.
Exclude it in `ExtensionPaths`.
Retry transport failures with backoff, never reapply just to retry a callback.
The source commits matching outcomes before answering and treats stale or duplicate notifications as no-ops.
Release slots only after acknowledgement or explicit invalidation on replacement.
Pending negative outcomes block switching; delayed positives alone do not.
Sample `NodeReports` idle from a single consistent view of this accounting, including disk, retries, resync, faults and callbacks, for that direction only.

On failed spill write roll back the write and queue indexes and notify retryable failure.
On unreadable spill latch a target fault until controller restart, stop its delivery, suppress idle, block switches and retain diagnostics even across purge.
Keep the other direction running.
`ShutdownReport` separates source-protected work from unknown recovery.
Remove resync bodies and the outbox flag in failure handling, not explicit administrative or parked resync.

### Wake, clone and routing decisions

Extend `ControllerState`, `FileStateStore`, `CaptureOperations`, `CaptureBarrier`, `DesiredStates` and the SPI capture resource.
Serialize transitions in the single controller; never hold an event-loop lock over a remote call.
Persist the complete proposal and generation in the state file before issuing an authenticated compare-and-commit at the destination.
Allocate above all known committed and attempted generations.
An identical retry succeeds, a lower generation or equal generation with different content cannot overwrite state.
After commit, persist settled state, publish to proxies, then copy best-effort to the other recording cluster.
Never install an epoch or marker on a standby through a copy.
An uncertain commit blocks publication until a fresh destination read resolves it or an operator cancels to the return cluster at a higher generation.
Fence delayed futures by operation identity.

| Transition | Commit site and order |
|---|---|
| First publication without a generation | Commit restored route or, only on proven first use, configured initial destination there. Repeat unchanged publication without increment. |
| Wake | Stage only the existing restrictive proxy freeze, wait for acknowledgements, then commit recording with a fresh UUID on the serving cluster. Restore the prior freeze policy on definite abort; retain the freeze through uncertainty until the committed decision is known. |
| Drain entry, deadline change, closing and completion | Commit on the target with direction and absolute deadline before publishing the corresponding state. |
| Cancel | Commit above even an uncertain generation on the return cluster. Do not wait for the unavailable target. |
| Sleep | Commit on the serving cluster, clear marker and epoch, retain destination and generation, then propagate sleep guarded by the ended epoch and decision generation. |

`CaptureMonitor` and `NodeReports` track first confirmation by member and epoch and fresh membership.
Require every expected cache cluster, agreement within each view and every known member, plus the no-view fallback wherever applicable.
A node confirms only after its drain is empty (`R-CAP-31`): `CaptureSwitch` counts open transactions that decided not to record, registered before reading the view and released in after-completion, and `NodeReporter` reports from the end of bootstrap.
After the last required first confirmation, one SPI node on PostgreSQL takes `X = pg_current_xact_id()` once in a transaction of its own and polls until `pg_snapshot_xmin(pg_current_snapshot())` exceeds it, persisting the sample with the epoch so a restart resumes it rather than restarting it.
Do not sample a snapshot's `xmax`: it is one past the latest completed ID and lies below a running transaction that received its ID after that, so the barrier would open at once (T-407).
Every transaction that reaches the database barrier already wrote and so holds a transaction ID, because the node drained every transaction that might still write.
For status read the oldest `xact_start` in `pg_stat_activity` for an older transaction where the role can see it.
Other databases store the marker after the confirmations and the no-view wait with an unverified flag.
Joining nodes extend the wait; duplicates do not.
Recompute on orderly departure, loss of freshness or view change; never age out a required member merely to finish.
Rebuild transient timers conservatively after restart.
Revalidate evidence before a conditional marker write on the original active source.
Only advise cloning after commit; a standby reads the inherited marker and can never create it.
Keep `C-14`'s installation and consistent-clone prerequisites; the marker strengthens them and does not establish snapshot freshness.

On restart generate fresh queues independently of route recovery.
With an intact settled file restore it; resolve any recorded proposal before changing routes.
Without the file expose freeze only, retain configured proxies' last routes and keep new proxies unready.
Read the two databases freshly, reject equal-generation conflicts and use the highest committed decision, not the configured colour or queue.
Before marker creation a confirmed original wake with no prior possible clone can establish preparation; a missing peer alone cannot.
After cloning require both reports except for a fresh committed sleeping destination naming itself.
For a new installation read the configured original source directly, not an arbitrary reachable cluster.
Under `A-98` and `C-14`, an intact original database with no generation or marker and no contrary evidence establishes first use: the first decision there precedes any supported clone.
Never make this inference from an empty replacement database, a stale report or an absent original source.
A pre-031 upgrade instead requires the retained controller file to identify the serving database.
Treat continuity of the original source database as an operating prerequisite, not something a missing generation can prove.
Document replacement or restoration of that database, including reuse of a retired cluster name with an empty database, as unsupported recovery.
If contrary evidence makes first use uncertain, remain unready.
Resume a committed drain at its original deadline or closing, never a merely proposed entry.
Send conditional sleep to a returning obsolete peer only with positive evidence of cycle termination.

### Fixed switch boundaries

`Cutover`, `CutoverRun`, `CutoverCheck` and `CutoverCoordination` share one recovery predicate with status.
Keep the existing single entry owner, direct-to-controller handover, freeze, preflight and fresh node checks.
At entry start the existing queue snapshot and synchronous forwarding, then open one fixed source cut per database in parallel.
Serialize direct send initiation with closing the node's direct dispatch gate, including direct resync.
Recheck the route at send initiation, not just when scheduling; a delayed worker uses the proxy route after handover.
Before reporting the proxy route, close that gate and finish or durably fence all started direct attempts.
Account separately for direct work committed between the entry cut and route acknowledgement, including a missed wake-up: check the fixed set of direct-origin obligations at handover, not a moving backlog of later proxy writes.
Use the same entry deadline and delivery checks for this set, without treating deadline expiry as proof of apply.
Reopen direct dispatch only on the coordinated return to that route.
At closing take only the drained-from cut after proxy acknowledgements and the bounded in-flight wait.

Use a source-local relational snapshot of outstanding IDs, taken by one statement into a transient `SWITCHYARD_CUT` relation keyed by cut UUID and obligation ID.
The statement's visibility point defines the local cut; do not page across different snapshots, compare clocks or use a maximum preallocated ID.
Include work still within grace and already queued, not just currently failed work.
On supported isolation levels verify statement consistency; require a transaction snapshot where a statement alone is insufficient.
Keep only IDs, never hold the snapshot transaction open across HTTP waits.
Find the fixed set's blockers from the blocking dispatch rows of the source and epoch through an index, then keep only the set's members (`D-377`).
For uncertain replies page candidate IDs and attempt IDs in bounded keyset order, matching against the controller's admission records for the pinned incarnation.
An exact match joins the corresponding delivery wait even when the source missed `queued`; continue past that match to find other blockers.
Never excuse a different attempt, negative outcome or dead letter, and do not retire an entry from this check.
Revalidate the cut before committing, including a lost reply followed by a second, genuinely unsent blocker.
Explicit abandonment is not success; invalidate the cut on administrative removal.
Expire abandoned cuts and remove completed cuts in bounded chunks.
Measure the worst case and refuse within budget rather than weakening the check.

Pin the two queue IDs and epoch for the check.
Track destination queue work at entry and retain admission-to-completion associations during the cut so that late admission of a member joins the entry wait even if it raced snapshot creation.
Recheck negative outcomes, replacement, readiness and source answers before committing the decision.
Never hold up the cut for later unrelated writes, positive callbacks or an exact count.
Invalidate on replacement and repeat against the new queue without restarting the entry clock.
`force` can skip the existing target queue delivery waits, the backlog limit and the wait for the entry cuts (`D-377`), not the closing cut, handover, stale evidence, spill refusal, unresolved negative outcomes or readiness.
Log the precise pending identifiers for a forced switch and early route handover.

One monotonic 10 s entry budget covers checks and waits.
The default 5 s grace and 1 s relay tick leave at most roughly 4 s after a full tick for other work; a 5 s relay send, skew fence, contention or longer override can exceed it.
Do not shorten a fence or promise success: return `409` on expiry, keep serving the original route and allow a later request.
Closing instead keeps serving the destination while blocked, rechecks the fixed source backlog and destination queue before completion or direct handover, and remains cancellable.

### Operator evidence

Use indexed oldest-entry and existence probes in `JpaOutbox`, not a recount on report or status refresh.
Use per-node monotonic committed and confirmed item counters advanced after transaction success only, sampled over a common interval by `NodeReports`.
Sum deltas across an unchanged, fresh set of node instances for each source; a gap, restart, missing member, counter reset or epoch change yields unknown until a new complete interval.
Do not count administrative removal, cleanup, retry or queue copies.
Distinguish sampled totals and unknown from exact values and show no confirmations separately when work remains.
`ControllerStatus` and the page advice use fresh recovery evidence, never a trend, as the readiness predicate.
The request repeats the checks.

Keep the existing restricted page and refresh-stable overview and diagnostics URLs.
For a first upgrade show who serves, recording, both clusters, the next action and blockers, including member progress, remaining wait and no-view caveat when relevant.
For the on-call SRE show the trend and distinguish delay, unknown outcome and known loss; link to rates, interval and delays in diagnostics.
Keep technical IDs in authenticated JSON and diagnostic logs only, including `forcedCutover` and source entry IDs, never bodies or captured values.
Align `SwitchyardMetrics`, `QueueMetrics`, `FailedBatch` and the example dashboard with these semantics.

## Decisions

- **D-357** Use the actual database writer as the atomicity boundary.
  A request callback alone misses deferred writes; a second transaction cannot repair a crash between commits.
  Revisit if Keycloak exposes a uniform transactional session hook or the feasibility checks fail.
- **D-358** Persist attempt reservations before sending and correlate outcomes by immutable obligation and mutable attempt.
  A lock alone disappears on crash and a sequence watermark can acknowledge unrelated out-of-order work.
  Revisit if the extra commit cannot fit the dispatch budget.
- **D-359** Use fixed source membership cuts rather than timestamps or an empty-outbox wait.
  Clocks and allocation order do not establish commit visibility, and continuous writes can prevent emptiness.
  Revisit if materializing IDs exceeds the entry budget at representative scale.
- **D-360** Separate a restrictive freeze from publishing the committed capture decision.
  Publishing recording early would violate destination durability; waiting to freeze until after wake would admit structural changes.
  Revisit if the proxy protocol can atomically stage and activate a decision.
- **D-361** Track original item dispositions through queue transformations and reserve bounded callback capacity before effects.
  A single delivery flag loses parked work and an unbounded retry list moves the outage into controller heap.
  Revisit if backpressure stalls independent directions or completion of already accepted work.
- **D-362** Use one dispatcher per source node with bounded parallel direct sends for independent groups.
  Serial delivery limits throughput to one batch per round trip; unbounded fan-out can exhaust Keycloak's database connections because each send holds a guarded transaction.
  Compare one, two and four slots under sustained writes and a slow peer, measuring backlog growth, login latency, database pool waits and actual concurrent HTTP requests across nodes.
  Revisit the proposed limit before acceptance if the peer or connection pools constrain throughput or foreground traffic suffers.
- **D-363** Distribute both timestamp indexes across 64 stable buckets by original group.
  A random ID after the timestamp breaks ties but does not distribute successive timestamps across the tree.
  Revisit the bucket count against measured insert latency and scan cost, not worker count.
- **D-364** Separate immutable obligations from batch scheduling, and keep a group all or nothing: it settles, requeues and is removed as a whole.
  Per-item updates and secondary indexes on state or incarnation multiply writes on the common path.
  The target applies a batch in one transaction with one outcome (`R-APL-38`), so members of one group rarely diverge, and receipts make a re-sent member that was applied a no-op.
  Rejected: splitting a group into child groups with a membership and an outcome table when members' outcomes or administration diverge, which keeps per-obligation dead letters but adds two tables, a coordinator row and their recovery for a case the target does not produce; a current-group column on each obligation, which still rewrites obligations on the rare path and leaves the original group's identity to reconstruct.
  Accept bounded recovery scans instead; revisit if queue replacement or idle detection cannot recover promptly at scale, or if a target starts to apply members of one batch separately.
- **D-365** Combine optimistic versions on mutable coordination rows with short non-waiting pessimistic dispatch claims and durable attempt reservations.
  An optimistic check after delivery is too late to exclude another sender; a dispatch lock across HTTP unnecessarily blocks callbacks.
  Revisit if a supported dialect cannot skip busy claims or a reservation cannot cover the full send and fence.
- **D-366** Order work by bounded claims re-read under the guard, not by explicit owner chains.
  A claim takes the due obligations that share an owner with its candidate, up to a bound, and sends their terminal items and the current state read under the guard, users first; only an attempt in flight on a shared owner defers it, until that attempt resolves or its fence expires.
  Preserve every obligation's identity, original group and dependencies; do not fold away receipts or infer supersession merely because a snapshot is newer.
  Sealed values are terminal or insert-only (`R-SPI-75`), so their relative order does not matter.
  Rejected: chains of predecessor links and owner tails, which preserve every rule too but write two more rows per transaction, double the median latency and deadlock unless appended after the last flush; deferring to every unsent reservation, which never drains overlapping claims (T-408 evidence).
  Revisit if a later item kind is sealed but neither terminal nor insert-only, or a dialect cannot mark an attempt in flight without waiting.
- **D-367** Put the extension's entities in `org.switchyardforkeycloak.spi.store`, outside `org.keycloak`, and keep the provider factory in `org.keycloak.switchyard.spi.store`.
  Keycloak 26.6 and 26.7 leave entities under `org.keycloak` out of the persistence unit, so they were never mapped there; a package under `org.switchyard-for-keycloak` is not a valid Java name.
  Rejected: `de.ahus1.switchyard.spi.store`, a personal namespace for a community project.
  Revisit if the project gets a domain of its own.
- **D-368** Store instants as `BIGINT` epoch milliseconds, enums by name in `VARCHAR(16)` and serialized items as `NCLOB` mapped to a `@Nationalized String` without `@Lob`, as Keycloak's `OUTBOX_ENTRY` does.
  `@Lob` maps to a PostgreSQL `oid` large object, which outlives its deleted row and which some PostgreSQL-compatible databases lack (keycloak/keycloak#55605); time zone columns differ between dialects.
  Rejected: `BLOB` or `@Lob` columns and `TIMESTAMP` columns.
  Revisit if a supported database cannot hold the largest item in its `NCLOB` mapping.
- **D-369** Take a session's obligation from every write of its user or client session rows, timestamp-only updates included, in the transaction that writes them, through Hibernate's row events, and no longer from events.
  The row write is the only point that sees every change of a session in the transaction that commits it, including the deferred and detached writes that run after the request's own transaction; an event names neither those writes nor their transaction.
  Rejected: a realm-wide logout item for the bulk removal, as a reordering could resurrect or remove the wrong sessions and the freeze already rejects the administrator's sign-out of all sessions; replaying Infinispan's session changelog at the target, whose tasks are code without a wire format, differ between minors, need exactly-once, in-order delivery and miss the bulk and detached paths.
  Revisit if Keycloak writes a session change without a row event, or offers a supported session change log.
- **D-370** Admit a protected batch only with the strict wire contract, another source and `Switchyard-Apply-By`, answering 400 `invalid_batch` otherwise, and answer 409 `epoch_not_active` for a batch outside the local epoch or before its clone-ready marker.
  An apply locks its stripes without waiting and retries the whole transaction through the guard until its apply deadline, as the capture's lock waits do (`D-265`), and a concurrent receipt insert retries the same way; a wake or sleep locks the state row, then every stripe in order, and an apply never locks the state row, so the two cannot deadlock.
  A refusal while sleeping or in another epoch is retryable, as the controller's retry budget and purge bound it, while a malformed batch is not; a relabelled item fails authenticated decryption with 422.
  Rejected: waiting on the stripe lock, which holds a database connection for as long as a sleep takes, and an optional deadline, which would leave an apply without a bound on its retries.
  Revisit if contention on the stripes shows in the apply latency, or a supported database reads a stale state row under its stripe lock, as MySQL's repeatable read might.

- **D-371** Fence an attempt from its reservation and narrow it at the mark: the reservation fence is the later of the lock deadline plus window and skew and the send bound, the mark's the later of the mark plus window and skew and the send deadline.
  A cancellation before I/O restores the prior attempt and fence, and a failure keeps the attempt ID, so a late confirmation still retires the groups; an unanswered failure keeps its fence and retries no earlier, a certain one drops it.
  The live dispatch claims due groups and unattempted ones before their grace; the relay claims only due ones, so later work waits for its own grace.
  Rejected: a new fence at the cancellation, which would shorten one an earlier send still needs, and clearing the attempt on failure, which would let a late confirmation of a delivered batch go unmatched.
  Revisit if the skew between nodes outgrows the configured bound.
- **D-372** Settle an attempt as a whole: 2xx retires it, `queued` records the queue, 422 dead-letters it as the destination can never accept it, and any other answer, an unsent batch or no answer reschedules it.
  The backoff equals the time the group has been failing, from 100 ms to one minute; the retry budget counts only the time the destination was ready, and its end dead-letters only the groups that failed for all of it; the reason column keeps a short code, such as `rejected 503` or `no answer`, with the detail in the log.
  Rejected: dead-lettering single items of a batch the destination applies in one transaction (`D-364`), and a free-text reason that overflows the column.
  Revisit if the destination answers 422 for a condition that can pass.
- **D-373** Hold back later work on a shared owner only while an attempt is in flight or unanswered before its fence, or accepted into another queue, and let a session carry its user's current state, under a fresh obligation ID, while a group of that user is outstanding outside the claim.
  A rejected or unsent attempt cannot apply later, and a later send carries the current state, so it need not hold anything back; holding back on it let a hot user's groups, split by the claim limit, wait on each other for the longest backoff.
  Rejected: blocking a session behind its user's outstanding group, which deadlocks with overlapping reservations as T-408 showed, and holding back on any failed attempt until its retry.
  Revisit if an item other than a snapshot or a terminal one needs its predecessor applied first.
- **D-374** Send a multi-realm attempt per realm in order and mark it once, retire the groups of a realm that is gone, reseal a sealed item only when its header differs from the batch's, and run each step of the attempt in a job transaction of its own, which suspends a surrounding JTA transaction.
  Rejected: one batch across realms, which the wire binds to one realm, and running inside the request's transaction, whose locks and rollback would leak into the send.
  Revisit if Keycloak's job transaction stops suspending the outer one.
- **D-375** Schedule direct attempts from the database: coalesce commit signals into one scan after 250 ms, scan every second for lost signals, refill a freed slot at once, and defer a refused, cancelled or failed group for 250 ms.
  A scan moves its bucket cursor past the last group it examined, and only deferred work that held back admission triggers a back-off scan; a busy owner's work waits for the refill of its owner's slot.
  The pool has a fixed number of threads, and admission bounds its queue to the slots; closing waits a bounded time, then interrupts, and the fences of the interrupted attempts protect their groups.
  Rejected: a queue of preclaimed work, which a restart loses and a busy owner blocks, and retrying a refused group at once, which loops hot against a held peer.
  Revisit when T-432 adds route and outage accounting, or if a node's scans contend on the dispatch index.
- **D-376** Confirm a delivered batch, not its items, and record one group per realm and transaction.
  The target applies a batch in one transaction, so its outcome is the batch's: a callback names the source, realm, epoch and attempt and lists only failed items with their group, and the source settles every group of that attempt in that realm.
  A transaction writing to two realms records a group for each, as the target applies each realm's batch in a transaction of its own; so an attempt answered `applied` for one realm and `queued` for another retires the first realm's groups at once and waits for the callback only for the second's, and a realm with nothing left to send retires its groups.
  Rejected: settling a group when every member is reported, which never happens as an attempt leaves out superseded members and adds current state under new IDs; one group across realms whose confirmation deletes the realm's obligations, which rewrites obligations against `D-364`.
  Revisit if the target ever applies one batch in more than one transaction.
- **D-377** Bound the switch entry by refusing a large backlog, and check a cut from its blockers rather than from its members.
  A switch is refused when a source's outstanding obligations exceed `switchyard.drain.max-backlog`, by default 100,000 (`R-PRX-162`): on the nodes' reports, then on an exact `COUNT` before the take, 54 ms at 1,000,000 on PostgreSQL, and finally on the take's count; a backlog that large already points to a problem, and the exact count tells the operator how large it is.
  The check pages the blocking dispatch rows of the source and epoch through an index on (`SOURCE_CLUSTER`, `EPOCH`, `STATE`, `INCARNATION`, `GROUP_ID`) and keeps only the cut's members, so its cost grows with the blockers, not the cut: 6 ms instead of 8 s at 1,000,000 without a blocker, as PostgreSQL plans the member join from statistics older than the cut.
  `force` skips the limit and the entry cuts' wait and delivers their obligations later, as it already does for the controller's queue (`L-32`); it never skips the epoch, recording, spill or proxy checks.
  Rejected: `ANALYZE` after the take, which Keycloak's database user may not be allowed to run; `pg_class.reltuples`, which only PostgreSQL has and only as fresh as its statistics; a bounded `OFFSET` probe, which gives no exact number; a warning instead of a refusal; applying the limit to route choices or the closing cut, which would trap a switch half done; dead-lettering the skipped obligations under `force`, which leaves resync to the operator.
  Revisit if the take itself grows beyond the entry budget below the limit, or a database plans the blocker query badly.
- **D-378** Count the outbox on each status refresh only up to one more than the backlog limit, and exactly only in the preflight check.
  The capture report a proxy polls every few seconds carries the limit; the extension counts the epoch's obligations and dead letters with a `LIMIT` of the limit plus one, and finds the oldest pending entry by one probe per epoch-guard bucket, skipping dead letters.
  On PostgreSQL with 1,000 dead letters, a refresh takes 27 to 31 ms at 100,000, 1,000,000 and 10,000,000 entries, with fresh statistics and with statistics taken on empty tables, while the exact count takes up to 990 ms at 10,000,000 (`SourceCutIT`); the expected scale is 10,000 to 10,000,000 entries and 1 to 1,000 dead letters.
  Above the limit, the status and refusals say "more than" the limit and the page "at least", which is all a refusal needs; the preflight check reads the exact counts on request (`R-PRE-21`), and the switch's entry still counts exactly before its take (`D-377`).
  Rejected: exact counts on every refresh, which load the database by seconds per minute at the upper scale while a backlog is large, exactly when it is busiest; no counts or planner estimates, which tell neither whether a switch will be refused nor, on stale statistics, anything at all.
  Revisit if a refresh exceeds 100 ms at the expected scale, or the limit is raised far above its default.
- **D-379** Judge the trend of outstanding work from each node's counts over the last minute, or four refresh intervals if longer, starting at the newest first report among the nodes, and call it steady while both summed rates differ by no more than 5% of the larger.
  Each node reports its process, the recording epoch and its committed and confirmed counts; `NodeReports` keeps the reports it accepts, and a node's rate is its delta from its first report at or after the common start to its latest, over that node's own span, summed over the nodes.
  A trend needs every member reporting, with no other process, epoch, lower count or missed report in the window, and a span of at least two refresh intervals; otherwise it is unknown, with the reasons, until the window has passed.
  The flag of no confirmations needs a known trend, so an unknown trend never reads as a stall.
  Rejected: one controller-side sample per refresh of the page, which depends on how often someone looks; the outbox count's difference, which a cap, a removal or a dead letter changes without progress; an exact equality for steady, which flips on every batch.
  Revisit if operators read a steady trend while a backlog visibly grows or shrinks, or a minute proves too short for nodes reporting every 30 seconds or more.
- **D-380** Seal a `SESSION_LOGOUT` when the transaction deletes a user session's row, online or offline, and record no snapshot of that session in that transaction; a delete of a client session's row stays a snapshot, as it detaches a client and ends no session.
  The snapshot of `D-369` is read when its group is sent, and an inbound `SESSION_SYNC` of the other cluster that an apply commits in between re-creates the deleted row under the same ID, so the read found a session and sent a `SESSION_SYNC`, no logout ever left, and the echo of `R-PRX-27` had nothing to clean up: the session stayed alive on both clusters (T-437, `FlowsIT` against a nightly of Keycloak 999).
  The sealed logout leaves whatever the read finds, and its echo removes the session the apply re-created.
  Keycloak removes a user session's row only with an entity delete (`JpaUserSessionPersisterProvider.removeUserSessionFromDatabase`, verified in 26.6.4, 26.8.3 and main), so the row event sees every single logout; the bulk statements stay as `D-369` lists them.
  Rejected: re-reading under the guard and taking a session that a mirror wrote after the delete as absent, which needs the writer of each row and misreads a session the other cluster legitimately created; holding the apply of a session until the source's group is sent, which couples both directions; tombstones in the extension's tables, which would also make the echo unnecessary, are a follow-up feature with clearing by a watermark (roadmap, `L-56`).
  Revisit if Keycloak deletes a user session's row with a bulk statement on a path that the freeze does not cover.
- **D-381** Let the apply of a `SESSION_SYNC` skip re-creating a session while the target's own outbox holds an unconfirmed `SESSION_LOGOUT` of the same ID and form (`R-APL-39`), and keep the controller's echo.
  The echo of `R-PRX-27` lives only in the controller's memory, so a restart of the controller, a dead letter or a drain that ended loses it, and the session that `D-380`'s race re-created stays alive where the user signed out.
  The outbox entry is durable and stays until the other cluster confirms the logout, which it does only after it removed its copy, so it covers every sync captured before that removal that arrives while the entry stays.
  The apply reads the outbox in its transaction after `Guard` locked the session row; the logout's delete takes a pessimistic lock on that row and commits the outbox entry with it, so an apply either waits for the logout or sees both the missing row and the entry, also under MySQL's repeatable read.
  The query joins through `SWITCHYARD_OWNER`'s primary key, so it reads only the session's few entries.
  It leaves a sync still queued when the confirmation arrives to the echo, and covers no `USER_LOGOUT` or `GRANT_REVOKE`, which need start times; both stay with the tombstones of the roadmap (`L-56`).
  A new offline session that the other cluster creates under a logged-out ID arrives with its next sync after the confirmation.
  Rejected: waiting for tombstones, which leaves `L-56` as wide as it is until release 1.0; reading the controller's queue, which the extension does not see.
  Revisit with the tombstones, which replace the check.
- **D-382** Call pending outbox entries stalled when the oldest is older than the rate's observation interval of `D-379`, the longer of one minute and four refresh intervals, or when that interval saw no confirmation, and only while the peer is ready and the counts are fresh.
  One interval serves both, so the page shows a stall exactly when the trend could have shown progress and did not; a shorter threshold flickers with each retry's backoff, a longer one hides a stall that the trend already shows.
  The age uses the oldest pending entry, not the oldest entry, so a dead letter, already a problem, does not make the pending entries stall.
  Stale counts and a peer that is not ready give no stall, as their own conditions name the cause.
  Rejected: a separate option for the threshold, which an operator would have to size against the refresh interval; the trend alone, which is unknown until enough reports arrived and so would hide a stall after a restart.
  Revisit if operators report stalls that the page shows too late or too often.
- **D-383** An administrator's resync records outbox obligations in the request's transaction and answers `202` with their number, instead of sending a batch with the `resync` flag and answering with the controller's response.
  The outbox gives it what every recorded change has: order behind earlier changes of the same owner, retries, confirmation, dead letters and survival of a controller restart, so the shutdown report has no lost category left, and the request holds no locks while it waits for the controller.
  The controller's mode check of `R-RSY-3` no longer applies to it, as its batch is ordinary; the operations guide tells administrators to resync on the cluster that serves (user decision).
  The controller's resync of parked keys keeps the `resync` flag and its synchronous answer, as the controller links the parked obligations to that batch (`R-DLV-30`).
  Rejected: the synchronous send, which a controller restart loses; the extension refusing a resync unless its cluster serves, which needs the mode in the extension's view (user decision); keeping the flag for the controller's check, which turns a refused resync into retries that end as a dead letter.
  Revisit if administrators need a resync to answer only once the other cluster applied it.
- **D-384** Leave the order of a route change to the extension: choosing `direct` commits the route and waits only for the nodes' reports, without emptying the controller's queues or delivering before answering, and the return to `proxy` and the end of a drain change the route without a handover.
  The extension already holds back a send of an entity while an earlier attempt on it is in flight or accepted by a queue and not confirmed (`R-SPI-76`), in the cluster's shared database, so a queued batch cannot be overtaken by a direct send from any node; the controller's two steps guard the same order twice, cost a refusal (`QUEUE_NOT_EMPTY`) while a cluster catches up, and slow ingestion while the nodes move.
  This replaces the part of `D-320` that carried delivery before answering into the direct-route handover.
  Rejected: keeping the handover as a second guard, which hides a defect of `R-SPI-76` rather than showing it; also dropping the wait for the nodes' reports, which would answer the operator before the route is in effect (maintainer decision).
  Revisit if a test shows a direct send passing a queued batch of the same owner, for example after the controller lost the queue that accepted it.

## Requirement → verification mapping

Names below designate existing suites to extend or new focused suites.
Run deterministic unit cases in the owning module with injected clocks and barriers, not elapsed sleeps.
Use real Keycloak for transaction, migration and cross-process evidence.

| Requirements | Verification |
|---|---|
| `R-SPI-10`, `R-SPI-30`, `R-SPI-89`, `R-SPI-118`, `R-TST-49` | `DirectDeliveryTest` and `DirectDeliveryIT` for the staged scheduler (T-419), then `OutboxRelayTest`, `DirectRouteIT`, `CutoverTest`: controlled wake timing, lost notification and multi-worker handover. Hold one apply open, observe unrelated applies in parallel up to the limit, keep dependent work ordered across nodes and refill a freed slot before the first apply returns. Verify capacity recovery on failure and shutdown with all slots occupied. |
| `R-CAP-1`, `R-CAP-3`, `R-CAP-5`, `R-CAP-7`, `R-CAP-8`, `R-CAP-18`, `R-CAP-25`, `R-CAP-26`, `R-CAP-27`, `R-CAP-29`, `R-CAP-31`, `R-TST-30` | `CloneBarrierTest` (extension and controller), `CloneEvidenceTest`, `CloneMarkerIT`, `CaptureIT`, `SwitchRecoveryIT`: mixed views, joins, exact deadlines, marker persistence, early and rebuilt clones, repeated wake and switches. |
| `R-CAP-28`, `R-CAP-32`, `R-SPI-85`, `R-SPI-87`, `R-SPI-105`, `R-SPI-116`, `R-PRX-37`, `R-TST-35` | `CaptureIT`, `OutboxIT`, `InMemoryEventStoreTest`, `PurgeTest`, `SwitchRecoveryIT`: clone cleanup, late writes, offline sleep, delayed commands, scoped purge and refusal. |
| `R-DLV-33` | `InMemoryEventStoreTest`, `SpillTest`, `OutcomeLedgerTest`, `SwitchRecoveryIT`: discard in memory, in the spill and on a later claim, without an outcome; after a sleep both queues drain to `0` without a purge, and a new wake with a fresh clone delivers only its own epoch. |
| `R-SPI-84`, `R-SPI-112`, `R-CAP-30`, `R-TST-41` | `SchemaIT`: default install, existing database, restart, sleeping extension upgrade, Keycloak upgrade, state survival, initial publication, manual and validation modes. |
| `R-SPI-8`, `R-SPI-12`, `R-SPI-72`, `R-SPI-101`, `R-SPI-102`, `R-SPI-103`, `R-SPI-104`, `R-SPI-108`, `R-SPI-119`, `R-TST-31` | `CaptureContextTest`, `OutboxIT`, `RecoveryIT`: transaction probes, rollback, lost dispatch, controller loss, absent standby and both directions on each minor. |
| `R-SPI-114`, `R-TST-44` | `ItemCipherTest`, `OutboxIT`: inspect rows and clone, fail sealing, check all failure outputs and receipts. |
| `R-WIRE-1`, `R-WIRE-12`, `R-WIRE-16`, `R-WIRE-17`, `R-WIRE-18`, `R-ING-6`, `R-ING-7`, `R-APL-1`, `R-APL-36`, `R-TST-33` | `WireContractTest`, `IngestionTest`, `ApplyResourceTest`, `ReceiptGateTest`, `WriterBoundaryIT`, `DirectRouteIT`, `SwitchRecoveryIT`: absent, altered, old and premature epochs on both routes, replay and echo. |
| `R-APL-38`, `R-TST-40` | `ReceiptGateTest`, `WriterBoundaryIT`, `RecoveryIT`, `SwitchRecoveryIT`: concurrent duplicate on two nodes, missing reply, later password or logout, new ID, restart and receipt cleanup. |
| `R-APL-39` | `DispatchStoreTest` (the source's entries of one kind and owner), `WriterBoundaryIT` (a sync after an unconfirmed sign-out leaves the session removed) |
| `R-STA-8` (restated) | `OutboxStallTest` (age past the interval, no confirmations, a peer not ready, stale counts), `StatusTest` and `StatusOutboxStaleTest` (pending entries for a peer that is not ready raise no code; dead letters stay a problem) |
| `R-SPI-76`, `R-SPI-77`, `R-DLV-26`, `R-DLV-27`, `R-PRX-155`, `R-TST-32` | `GroupDispatchTest`, `DispatchStoreTest`, `GuardedDispatchIT`, `OutboxRelayTest`, `InMemoryEventStoreTest`, `DirectRouteIT`: conflicting claims, owner dependencies, terminal items, holds, saturation and continued synchronous dispatch. |
| `R-SPI-106`, `R-SPI-107`, `R-SPI-115`, `R-ING-8`, `R-ING-10`, `R-DLV-29`, `R-APL-37`, `R-TST-34` | `DispatcherTest`, `IngestionTest`, `InMemoryEventStoreTest`, `OutcomeResourceTest`, `DispatchStoreTest`, `OutboxIT`, `PublicBlockIT`, `RecoveryIT`: purge during dispatch, stale reports, callback races, authentication and public exclusion. |
| `R-ING-11`, `R-SPI-117`, `R-TST-48` | `NodeReportsTest`, `OutboxRelayTest`: all busy states, idle per direction, two competing reporters and revision races. |
| `R-SPI-90`, `R-SPI-109`, `R-SPI-110`, `R-SPI-111`, `R-CFG-17`, `R-ING-9`, `R-TST-37` | `GroupDispatchTest`, `DispatcherTest`, `OutboxRelayTest`, `IngestionTest`: exact grace, skew, crash fence, delayed admission versus delivery and overrides. |
| `R-DLV-25`, `R-DLV-28`, `R-DLV-30`, `R-DLV-31`, `R-PRX-84`, `R-TST-36` | `DeliveryWorkerTest`, `OutcomeLedgerTest`, `ParkedKeyResyncTest`, `OutcomeBufferTest`, `RecoveryIT`: whole-batch rollback, parked siblings, suppressed items, lost replies and independent backpressure. |
| `R-DLV-5`, `R-DLV-16`, `R-DLV-32`, `R-SPI-113`, `R-PRX-79`, `R-PRX-46`, `R-PRX-114`, `R-LOG-9`, `R-LOG-13`, `R-LOG-14`, `R-RSY-9`, `R-STA-1`, `R-TST-42` | `DeliveryWorkerTest`, `OutboxIT`, `SpillIT`: negative callback ordering, dead letters, requeue, targeted removal and safe diagnostics. Check withdrawal of `R-SPI-25`, `R-SPI-31`, `R-DLV-20`, `R-RSY-11`. |
| `R-PRX-80`, `R-DLV-9`, `R-STA-37`, `R-TST-47` | `SpillIT`, `ShutdownReportTest`, `FederatedUsersIT`: unreadable segment, isolated fault, operator remedy, restart and recovered work, echoes and parked keys counted as recoverable, an administrator's resync recovered after a restart. |
| `R-PRX-81` (restated) | `SpillStartTest`: the leftover files of a previous run deleted with one `INFO` line that counts the parked keys and names no recovery action. |
| `R-RSY-1`, `R-RSY-2`, `R-RSY-3`, `R-RSY-4` (restated), `R-RSY-10` (withdrawn) | `ResyncTest`, `ResyncResourceTest`, `ResyncIT`, `IngestionTest`: recorded obligations and their number, no guard and no flag, an answer while the controller stalls, a flagged batch refused outside a parked-key resync. |
| `R-PRX-28`, `R-PRX-29`, `R-PRX-100`, `R-PRX-157`, `R-PRX-158`, `R-PRX-160`, `R-PRX-161`, `R-PRX-163`, `R-TST-39` | `RouteRecoveryTest`, `DecisionWriterTest`, `RecoveryIT`, `SwitchRecoveryIT`: crash at proposal, commit and publication, conflicts, lost file, cancellation, proxy continuity and retired peer; `StateStoreTest`, `DecisionWriterTest`: a fenced generation refused, before and after the first decision, and a resolve that fences before it reads. |
| `R-PRX-164`, `R-SPI-120`, `R-SPI-121`, `R-PRX-84` (restated), `R-MET-10` and `R-MET-24` (restated) | `IngestionTest`, `BehindSpillTest`: a snapshot, put or unknown batch refused with `BEHIND_SPILL`, a terminal batch queued with its echo, an all-superseded batch answered `applied`; `GroupDispatchTest`, `DispatchStoreTest`: no dead letter while refused, other owners not held, a later group of a single-use key held behind an unresolved earlier one and kept out of its claim; `SpillIT`: a user change and a single-use record of the unserved cluster reach the serving cluster after the catch-up. |
| `R-CAP-11`, `R-SPI-93`, `R-PRX-111`, `R-PRX-112`, `R-PRX-113`, `R-PRX-153`, `R-PRX-154`, `R-PRX-156`, `R-PRX-162`, `R-DLV-12`, `R-TST-43` | `SourceCutTest`, `CutResourceTest`, `SourceCutCheckTest`, `SourceCutIT`, `CutoverTest`, `RecoveryIT`: both routes, force, fixed cut, later admissions, read failure, stale evidence and one deadline. |
| `R-PRX-44`, `R-PRX-45`, `R-PRX-159`, `R-TST-46` | `SourceCutTest`, `SourceCutIT`, `CutoverTest`, `RecoveryIT`, `SwitchRecoveryIT`: late source commit, restart, continued destination traffic and delayed positives. |
| `R-STA-41`, `R-STA-42`, `R-STA-47`, `R-STA-48`, `R-STA-43`, `R-STA-44`, `R-STA-45`, `R-STA-46`, `R-MET-28`, `R-MET-29`, `R-TST-38`, `R-TST-45` | `ControllerStatusTest`, status HTML tests, `OutboxIT`: advice, refresh, disclosure, counter resets, missing samples, stale zero and query plans. |
| `R-PRE-2`, `R-PRE-19`, `R-PRE-20` | `PreflightTest`, `CutoverTest`: a node with sessions only in memory or written in batches, a node that reports neither and a cluster of mixed nodes; a wake and a cutover refused while a node writes in batches. |
| `R-STA-19` | `StatusPageViewTest`, `StatusResponseTest`: a proxy behind a version younger than two seconds is applying, without a notice and with a one-second refresh, and behind once the version is older; the version's age restarts with each new version. |
| `R-DOC-60`, `R-DOC-66`, `R-DOC-67`, `R-DOC-68` | `dev/ci.sh docs`, Compose and Kubernetes walkthroughs and manual first-upgrade and incident review against the personas. |

Keep the default continuation scenario in `verify`: log in, interrupt dispatch, start the clone, lose the queue, recover, switch, refresh the same session and roll back.
Use controlled restarts and test-provider latches, not production fault options.
Run cross-minor coverage in `upgrade-paths`, multi-node races and large relational fixtures in extended verification, and the existing nightly compatibility checks.
Run the [task list's extended gates](tasks.md#verification-gates) at T-405 through T-410, T-412, T-416 through T-419, T-429 and T-436 as applicable, then the complete extended suite at T-437.
Measure query plans, write amplification, contention and time to first blocker with millions of rows, including no blockers and one late blocker.
On PostgreSQL compare identical multi-node workloads with one and 64 buckets at fixed delivery concurrency.
Separate capture-only growth with an absent standby from concurrent capture, retry and confirmation during catch-up.
Compare foreground commit and login p99, throughput, WAL per change, buffer-content waits and pages read per due scan and age probe.
Isolate each timestamp index in the comparison; a buffer-content wait alone does not identify an index.
Verify equal timestamps, retry rescheduling, bounded scan fairness and oldest-entry age across buckets.
In `OutboxIT` race two nodes for the same group, skip a locked group without partially reserving it and verify unrelated work proceeds.
Hold the HTTP reply while another transaction records a callback, then verify the stale sender cannot overwrite that outcome or trigger a second send.
Include buckets with a long prefix of dead letters and measure time to reschedule the first and last obsolete queue entries.
In `OutboxIT` restart after a partial failure, requeue a subset, remove one member and race an old callback with the remaining delivery.
Verify original IDs, no repeated effects, no premature confirmation and no orphaned scheduling rows after settlement, sleep or clone cleanup.
Record full verify runtime against the [testing budget](../../../docs/development/testing.md#runtime-budget).

## Documents to update

Update the release notes with each visible change.
Keep `docs/operations.md`, examples and sandbox steps to observed progress, safety prerequisites and operator decisions.
Put exceptional remedies in the runbook, internals in `docs/architecture.md` and protocol fields in `docs/reference.md`.
Review README, PRFAQ, feedback, dashboard, threat model, limitations, Keycloak follow-ups, code map and the linked capability files at acceptance.
Cover retained identifiers, sealed values, copied databases, outcome authentication and replay boundaries.
Record approved decisions in the decision log and fold single-requirement rationale at feature close.

## Risks

The main blockers are transactional scope and timeout evidence, not queue implementation.
Prioritize timestamp index contention across unrelated writes; keep same-owner races as ordering and lock-safety checks.
Also measure reservation latency, large cut storage, transaction isolation across databases, and callback saturation under prolonged outage.
Compare ordering alternatives with two unsent changes, a crash between claims and a concurrent terminal change on another node.
Recovery still assumes fenced replacements, surviving source storage and no restoration of old snapshots.
Receipts prevent duplicate effects, not conflicting first deliveries (`L-32`, `L-37`, `L-50`).
