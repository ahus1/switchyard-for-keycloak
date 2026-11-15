# 003 Correct with many nodes and every flow: technical plan

Status: implemented; awaiting milestone review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [002 plan](../002-single-upgrade/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-38` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked in the Keycloak source of 26.6.4 and 26.8.2; facts marked "spike" were proven by T-39 before anything depended on them.

## Spec changes

Verifying the spec against 26.6.4 found three places where it holds only for 26.8.2.
The user approved the changes below, and the spec states them.

- **SC-1** `RevokedTokenProvider` and the `stateless` feature exist only since 26.7 (verified: absent in 26.6.4, present in 26.7.5 and 26.8.1).
  26.6.4 records revoked tokens and used action tokens in the single-use store with the key suffix `.revoked` (`TokenRevocationEndpoint`, `AuthenticationManager`), and 26.8.2 without `stateless` does the same through `InfinispanRevokedTokenProvider`, which calls `putIfAbsent(id + ".revoked", …)`.
  Change: `R-SPI-34` captures a write of a key that ends with `.revoked` as a `TOKEN_REVOKE` of the ID before the suffix instead of excluding it; `R-SPI-41` wraps `RevokedTokenProvider` where Keycloak has it, and the SPI keeps one item per ID when both wrappers see the same revocation; `R-APL-17` applies a `TOKEN_REVOKE` through `RevokedTokenProvider` where the target has it, and otherwise as the single-use record `<id>.revoked`; `A-31` names both versions (`D-40`).
- **SC-2** `SingleUseObjectProvider.replace(key, notes)` keeps the record's lifespan, and the provider offers no way to read it (verified).
  Its only caller is the device flow, which approves or denies a device code that an earlier `put` created (`DeviceGrantType`).
  Change: `R-WIRE-10` lets a `SINGLE_USE_PUT` from `replace` carry no expiry time, and `R-APL-17` applies such an item with `replace`, so the record keeps the lifespan of its replicated copy, and skips it if the target has no record (`D-42`).
- **SC-3** `R-E2E-7` runs with `stateless` enabled on `GREEN` 26.8.2 only, and captures there after the switch to `NEW`, with `BLUE` 26.6.4 without it, because 26.6.4 has no `stateless` feature, and enabling it needs a fresh Keycloak start (update policy `SHUTDOWN`).
  As expected, 26.8.2 with `stateless` and embedded Infinispan requires `cache-embedded-cluster-name`, so `GREEN` sets that option too (`D-48`).
  The steps of `R-E2E-7` check the capture on `GREEN`; `BLUE` applies the `TOKEN_REVOKE` as the single-use record `<id>.revoked`, so the test also covers the fallback of `SC-1` (`D-48`).
  Applying into a stateless cluster stays untested.

## Versions

Unchanged from the 001 plan (`D-1`): `BLUE` 26.6.4, `GREEN` 26.8.2, SPI compiled against 26.6.4, Quarkus 3.40.1.2; `R-E2E-7` starts `GREEN` with `stateless` (`SC-3`).
Verified differences across the range that touch this milestone:

- `RevokedTokenProvider` and `stateless`: see `SC-1`.
- Refresh token reuse beyond the allowed count: both versions remove the client session (spike, T-39); 26.8.2 detaches it in a new transaction after the request's rollback (`KeycloakModelUtils.enlistAfterRollback` in `AbstractRefreshTokenProvider`).
- Both versions send an error event to the listeners in a new transaction that commits at once (`EventBuilder.error` with `sendImmediately`), before the request's transaction ends.
- Both versions send the user cache's invalidations with `ClusterProvider.notify(String, Collection, boolean)` under the task key `USER_INVALIDATION_EVENTS`, and a full clear under `USER_CLEAR_CACHE_EVENTS` (`CacheManager.sendInvalidationEvents`, `UserCacheSession`).
- Exactly one Keycloak `ClusterProvider` factory is supported: embedded or remote Infinispan, or with `stateless` and embedded Infinispan `infinispan-db` (`DatabaseAwareClusterProviderFactory`, spike, T-39).

## switchyard-common

- `SwitchyardBatch` gains `singleUseKeys` (`R-WIRE-1`) and `unguarded` (`R-WIRE-11`); Jackson reads absent values as `null`, which both sides treat as none and as guarded (`C-6`).
- New items: `SingleUsePut(key, expiresAt, notes)`, `SingleUseRemove(key)`, `TokenRevoke(tokenId, expiresAt)` (`R-WIRE-2`, `R-WIRE-10`); `SingleUsePut.expiresAt` is `null` for a `replace` (`SC-2`), and `userId()` is `null` for all three.
- `SingleUseKeys.hash(key)`: SHA-256 of the UTF-8 key in base64url without padding, with `java.security` only (`C-1`).
  A `TOKEN_REVOKE` orders on the hash of `<tokenId>.revoked`, the key under which the single-use store keeps it, so a revocation orders the same whichever wrapper captured it.
- `ResyncRequest` gains `revokedTokens: [{id, expiresAt}]` (`R-RSY-5`).
- `BatchSummary` lists single-use items by key hash and expiry time and revoked tokens by ID, and puts the revoked tokens into its resync body (`R-SPI-25`, `R-DLV-9`); it never holds keys or notes (`R-CFG-4`).

## switchyard-spi

### Configuration

- No new options (`R-CFG-3`).
- The SPI depends on `keycloak-model-infinispan` 26.6.4 as `provided`, for the user cache's event classes and task keys.

### Race guard

- **D-38** The guard runs in `KeycloakModelUtils.runJobInTransaction` after the triggering transaction commits, with the realm of its context, and locks with JPQL on `UserEntity` and then `PersistentUserSessionEntity` (both forms), each ordered by ID, with `LockModeType.PESSIMISTIC_WRITE` and the hint `jakarta.persistence.lock.timeout` set to `0`, which Hibernate renders as `NOWAIT` (`R-SPI-28`, `R-SPI-30`).
  A failed attempt leaves the transaction unusable on PostgreSQL, so each attempt runs in a transaction of its own; the backoff starts at 5 ms and doubles up to 50 ms, with full jitter, until the dispatch timeout has passed since the commit.
  Under the lock, it reads the snapshots as today and sends the batch; the job's commit releases the lock.
  Hibernate renders the lock on PostgreSQL as `FOR NO KEY UPDATE … NOWAIT`, which conflicts with another guard's lock, an update and a delete of the row, and fails with `LockTimeoutException` on 26.6.4 and `PessimisticLockException` on 26.8.2, so the guard catches both (spike, T-39).
  Why: NOWAIT never blocks a Keycloak thread on another node's lock and cannot deadlock, so the ID order only keeps attempts predictable; JPQL works on every database Keycloak supports, unlike the spike's native SQL.
  Alternatives: a lock timeout greater than zero (not portable: MySQL and PostgreSQL take it per session, Oracle and SQL Server per statement).
- If the lock attempts run out, the SPI reads and sends in a new transaction without locks, sets `unguarded`, and logs the `WARN` line of `R-SPI-31`; if the batch's rows don't exist, it does the same with a `DEBUG` line and a counter (`R-SPI-29`).
- A batch with only single-use and revoked-token items is sent right after the commit, without a new transaction (`R-SPI-43`).
- `CaptureContext` loses its prepare hook, which read the snapshot (`CA-8`); its after-completion hook runs the guard on commit and drops the targets on rollback.
  `UserLocks` and its test are removed (`R-SPI-13`, `D-31`), and so is the spike's system property `switchyard.spike.guard`.
- Items that record a removal, `USER_DELETE`, `USER_LOGOUT`, `SESSION_LOGOUT` and `GRANT_REVOKE`, are built from the captured targets as today; a user or session target that is gone under the lock is dropped, or becomes a `SESSION_LOGOUT` where the target says so (`R-SPI-32`).
- The snapshot reads users from local storage, as `R-SPI-24` already does, so a stale entry in the user cache, whose invalidation runs in another after-completion hook, cannot leak into a snapshot.
- The resync endpoint takes the guard in the same way and fails the administrator's request when the lock attempts run out (`R-RSY-2`).

### Wrapped providers

- **D-39** Three factories wrap the providers Keycloak would otherwise select: `SwitchyardSingleUseObjectProviderFactory`, `SwitchyardRevokedTokenProviderFactory` and `SwitchyardClusterProviderFactory`, each with ID `switchyard` and an order above every Keycloak factory (Keycloak's highest is `InfinispanUtils.PROVIDER_ORDER`, `1`).
  `create(session)` creates the delegate from the supported factory with the highest order other than its own, chosen once in `postInit`; every method delegates, and only the writes record items (`R-SPI-35`, `R-SPI-38`, `R-SPI-41`).
  `postInit` logs one `WARN` line if the session factory's default provider for the SPI is not the wrapper, for example because the operator set `--spi-single-use-object--provider`; the [operations guide](../../../docs/operations.md) says not to.
  The cluster wrapper is always supported, as Keycloak always has a `ClusterProvider` to wrap (see Versions).
  Verified: Keycloak selects the three wrappers as default providers in the Quarkus distribution of 26.6.4 and 26.8.2, also with `stateless` (spike, T-39), and no Keycloak code casts these providers (26.8.2 source).
- **D-41** `RevokedTokenProvider` and `RevokedTokenProviderFactory` exist only from 26.7, so the SPI compiles its wrapper against stub copies of both interfaces in `src/stub/java`, which the shade plugin leaves out of the JAR.
  On 26.6.4 Keycloak never reads the wrapper's service file, as no SPI declares it.
  Why: the SPI keeps compiling against the oldest version (`D-1`) and uses exactly the two interfaces it needs from the newer one.
  Alternatives: compiling against 26.8.2 (loses the check that the SPI uses no newer API); a separate module (more structure for two interfaces).

### Single-use records and revoked tokens

- The single-use wrapper records into the `CaptureContext` of its session, keyed by single-use key, so the last write of a key in a transaction wins (`R-SPI-34`):
  - `put` → `SINGLE_USE_PUT` with notes and `now + lifespan`;
  - `putIfAbsent` returning `true` → `SINGLE_USE_PUT` without notes and with `now + lifespan`;
  - `replace` returning `true` → `SINGLE_USE_PUT` with notes and without expiry (`SC-2`);
  - `remove` returning notes → `SINGLE_USE_REMOVE`;
  - keys starting with `code:` or `refreshLock:` are skipped (`D-32`), and keys ending with `.revoked` become a `TOKEN_REVOKE` (`SC-1`).
- **D-40** The revoked-token wrapper records a `TOKEN_REVOKE` when `put` returns `true`; the `CaptureContext` keys revoked tokens by ID, so a revocation seen by both wrappers on 26.8.2 without `stateless` yields one item.
- Writes in a session with `MIRROR_INBOUND_APPLY` are not recorded (`C-7`).
- **D-51** The wire names a pushed authorization request by `par:<key>`, the key of 26.6.4: capture strips the segment `<realmId>:` that 26.8.2 adds (`ParEndpoint.buildCacheKey`), and apply adds it with the batch realm's ID where the target's `ParEndpoint` has `buildCacheKey(String, String)`.
  Why: the record must be found on either version, and the proxy's single-use key hashes stay the same on both; detecting the method rather than comparing versions also covers a backport.
  Alternatives: documenting a PAR across versions as a limitation (a login during the switch fails).
- **D-52** `putIfAbsent`, `replace` and `remove` change the cache at once, while `put` waits for the commit (verified: `InfinispanSingleUseObjectProvider` in 26.6.4 and 26.8.2).
  The `CaptureContext` keeps the last of these immediate writes per key apart from the commit view, and on a rollback sends them as a batch of single-use items only, unguarded as in `R-SPI-43` (`R-SPI-44`, `CA-11`).
  A `replace` there keeps the expiry of an earlier `putIfAbsent` in the transaction, but never of a `put`, which the rollback discards.
- **D-43** A single-use or revoked-token item joins the batch of the realm in the session's context, or of the admin realm if the context has none, for example in a background job.
  Why: the apply endpoint is per realm, while both stores are global, so any existing realm applies them alike.
- **D-42** Apply (`R-APL-17`): `SINGLE_USE_PUT` with expiry → `put` with the lifespan left, skipped if it has passed; without expiry → `replace`, skipped if absent; `SINGLE_USE_REMOVE` → `remove`; `TOKEN_REVOKE` → `RevokedTokenProvider.put` where the class exists, else `putIfAbsent("<id>.revoked", …)`.
  All go through `session.getProvider(…)`, so they reach the wrappers, which record nothing under `MIRROR_INBOUND_APPLY`.
- Resync (`R-RSY-5`): `contains` on `RevokedTokenProvider`, or on the single-use store with the suffix where the class is missing, and the expiry time from the request.

### Detached client sessions

- **D-44** The reuse error event of `R-SPI-33` (`REFRESH_TOKEN_ERROR` with reason `Maximum allowed refresh token reuse exceeded`) reaches the listener in its own transaction, before the request's transaction ends and, on 26.8.2, before the detach.
  The listener therefore puts the session target into a per-thread list, tagged with the event's session, and the listener provider of the request's session sends it under the guard from its `close()`, which `DefaultKeycloakSession` calls after the transaction manager has finished, including the after-rollback detach (verified in 26.8.2).
  A provider whose session recorded the entry ignores it, so the event's own session never sends it; an entry left by a thread without a request is sent by the next session that closes on that thread.
  Why: the event names the session, and the listener needs the state after the detach.
  Alternatives: capturing in the event's transaction (reads the state before the detach); a delayed send on a timer (no order guarantee).
- Apply (`R-APL-16`): `SessionWriter` removes unlisted client sessions for every `SESSION_SYNC`, not only for resync batches.

### Tracking of user changes without events

- The cluster wrapper looks at `notify` calls with the task key `USER_INVALIDATION_EVENTS` (`R-SPI-37`, `R-SPI-38`):
  - `UserUpdatedEvent`, `UserFullInvalidationEvent`, `UserConsentsUpdatedEvent`, `UserFederationLinkUpdatedEvent`, `UserFederationLinkRemovedEvent`, `UserVerifiableCredentialsUpdatedEvent` name the user by `getId()`;
  - `CacheKeyInvalidatedEvent` names a cache key, which is a user ID if a user with that ID exists, and is ignored otherwise;
  - `UserCacheRealmInvalidationEvent` and `USER_CLEAR_CACHE_EVENTS` log the `WARN` line of `R-SPI-39` and count it.
- A user that no `CaptureContext` of the session names gets a batch of its own, read under the guard; its realm comes from the event where it carries one, else from the session's context, else from the user's row.
- The wrapper skips sessions with `MIRROR_INBOUND_APPLY`, so the apply path's cache evictions (`D-26`) are not tracked (`C-7`).
- **D-45** The SPI decides that the user cache is disabled when the session factory has no `UserCache` factory, which is the case with `stateless` or with the Infinispan user cache disabled; it logs the `INFO` line of `R-SPI-40` in `postInit`, and a `REFRESH_TOKEN` event then also captures the user (`R-SPI-42`).

## switchyard-proxy

### Ordering

- `InMemoryEventStore` adds the key `k:<hash>` for each entry of `singleUseKeys` (`D-25`, `R-DLV-2`, `R-DLV-5`); ingestion rejects a `singleUseKeys` list that contains `null`.

### Logout ordering

- **D-46** The store applies `R-PRX-24` … `R-PRX-27` in `store`, under its lock, so superseding and queuing are one step:
  - a stored entry's batch is replaced by a copy without the dropped items; its ordering keys and size stay as they were, which only orders more conservatively;
  - matching follows `R-PRX-24`: a `SESSION_LOGOUT` matches the session ID and form, a `USER_LOGOUT` the user's online `SESSION_SYNC`s, a `GRANT_REVOKE` the user's offline `SESSION_SYNC`s that list the client;
  - `R-PRX-25` checks the open entries of the other queue, claimed ones included;
  - while draining, the echo of `R-PRX-27` is a new batch with a new `batchId`, the logout's realm, its `SESSION_LOGOUT`, `USER_LOGOUT` and `GRANT_REVOKE` items (`D-55`) and the target cluster as source, so it lands in the origin cluster's queue with a later `seqId` than every batch already queued there.
  `Ingestion` passes the draining flag from the mode store.
- An empty batch is delivered and applied like any other; the apply endpoint already accepts an empty list of items (`R-PRX-26`).
- `TargetStats` and the status gain `droppedItems` and `echoedLogouts` per target.

### Hold

- **D-47** The hold sits in the public route's request interceptor, which already returns a future to buffer token bodies (`R-PRX-16`):
  - while draining, it reads `sub` and `sid` from the `KEYCLOAK_IDENTITY` cookie, and for `POST`s to the token, revocation, introspection and logout endpoints from the `refresh_token`, `token` or `id_token_hint` parameter of the buffered form body; it base64url-decodes the payload of the JWT and reads it with Jackson, without checking the signature (`R-PRX-20`);
  - it asks the store whether an open entry for the routed target has a key `u:<sub>` or `s:<sid>`, and if so, re-checks every 25 ms on a Vert.x timer until none has or the hold timeout expires (`R-PRX-19`);
  - a counter per target bounds the held requests (`R-PRX-21`), and the status shows held, timed-out and overflowed requests (`R-PRX-22`).
  Why: polling the store under its lock is cheap at this rate and needs no notification path from delivery to the routes.
  Alternatives: a completion listener per key (more state to clean up after timeouts).
- New options `switchyard.hold.timeout` (`2s`) and `switchyard.hold.max-requests` (`1000`) (`R-CFG-1`).

### Routing table

- The routing table needs no new code: every step of the spec's table either carries a marker already (`R-PRX-5` … `R-PRX-7`) or falls back to the mode's default (`R-PRX-23`); `RoutingTest` gets one case per row.

## switchyard-e2e

- `MultiNodeIT` (`R-E2E-5`) promotes the spike's harness into a test of the `extended` profile: two `BLUE` nodes on 26.6.4 that share PostgreSQL and form one cluster with `jdbc-ping`, `GREEN` on a clone, 20 runs per scenario, and the comparison of `R-E2E-3` after the queue drains.
  The cluster-view check of the spike stays (`C-14`).
- `FlowsIT` (`R-E2E-6`) runs in the shared environment:
  - step 1 sets the realm's refresh token revocation with a maximum reuse of `0` for the test client and asserts that `GREEN` no longer shows the client session of that client and still shows the other (see Versions);
  - step 2 drives the device flow with the existing browser helper;
  - **D-49** step 4 logs in with a recovery code on `BLUE`, which removes the code through the credential manager without a user event of its own (verified: `RecoveryAuthnCodesFormAuthenticator`; the feature is on by default in 26.6.4); the `LOGIN` event of the same request names the user, so the login's batch carries the removed code to `GREEN` in its `USER_UPSERT` (T-50).
    `CaptureContextTest` covers the batch of `R-SPI-37` for invalidated users that no capture names, and `StatelessIT` covers `R-SPI-42` also with a change of the user's first name made directly in `GREEN`'s database, which only the refresh carries to `BLUE`;
  - step 5 holds `GREEN`'s apply with a `SELECT … FOR UPDATE` on the session's row in `GREEN`'s database from the test, released after one second, and asserts the status's hold counters and the refresh's success; no test-only provider is needed.
  Why for D-49: login-time credential changes (recovery codes, HOTP and WebAuthn counters, password rehashing) are the changes without events that matter most for security, and the test needs no LDAP server; `A-27` is verified in the source instead.
  Alternatives: an LDAP changed-users sync (an LDAP container in the shared environment); an HOTP login (changes the shared realm's OTP policy).
- **D-48** `StatelessIT` (`R-E2E-7`), in the `extended` profile, starts its own environment, `BLUE` 26.6.4 as usual and `GREEN` 26.8.2 with `--features=stateless` and `--cache-embedded-cluster-name`, which 26.8.2 requires with `stateless` and embedded Infinispan (spike, T-39).
  It switches to `NEW`, so `GREEN` captures and `BLUE` applies, and repeats steps 3 and 4 on `GREEN`, with a refresh after the recovery code login (`SC-3`, `R-SPI-42`).
  Why: the shared versions stay (`D-1`), no third Keycloak version is needed, and the rollback direction covers the apply of `TOKEN_REVOKE` into 26.6.4.
  Alternatives: `stateless` on a `BLUE` 26.8.1 (a third version, and the fallback apply stays untested).

### Extended profile

- **D-50** The e2e module gets a Maven profile `extended`, which runs `MultiNodeIT` and `StatelessIT`; the default build excludes both (`C-15`, `CA-10`).
  They run once after the guard's task, and once at the end of this milestone's implementation, before it is offered for acceptance.
  Why: each adds several minutes, and only the guard and the stateless capture change what they check.
  Alternatives: keeping them in the full verify (several minutes on every task).

## Spike setup

T-39 proved these facts with `ProvidersLocksSpike` under the `spike` profile, which T-46 removes:

- Verified: Keycloak 26.6.4 and 26.8.2 select the three wrappers as default providers, and 26.8.2 also with `stateless`, where the delegates are `jpa` and `infinispan-db`.
- Verified: 26.8.2 with `stateless` starts on a database cloned from 26.6.4 once `cache-embedded-cluster-name` is set (`SC-3`).
- Verified: the NOWAIT attempt fails within 12 ms while another transaction holds the row, and a session-row delete waits for a held lock, on PostgreSQL with both versions (`A-34`).
- Verified: the listener provider's `close()` runs on the event's thread after the client session is detached, on both versions (`D-44`).
- Verified: `GREEN`'s apply waits on a row lock that the test holds, and delivers without a failure once it is released (step 5).

## Documentation

- `docs/operations.md` (`R-DOC-2`): the guard and its `WARN` lines, the unguarded batches and their resync, the replicated single-use records and their credential material (`TM-2`, `TM-13`), the hold and its options, user changes without events and their limits, the larger refreshes of `R-SPI-42` in the queue sizing, the routing table, and not to select the wrapped providers by option.
- [known-limitations.md](../../known-limitations.md): close `L-2`, `L-7`, `L-9` … `L-14` as the spec states, and add `L-16` … `L-22`.
- The [constitution](../../constitution.md): apply `CA-8` to `C-3` and `CA-9` to `C-8`.
- [threat-model.md](../../../docs/threat-model.md): check `TM-8`, `TM-10`, `TM-13` and `TM-15` against the implementation.

## Requirement → test mapping

| Requirements | Test |
|---|---|
| `R-WIRE-1`, `R-WIRE-2`, `R-WIRE-10`, `R-WIRE-11` | `WireContractTest` (common, unit) |
| `R-SPI-28` … `R-SPI-32`, `R-SPI-43` | `GuardIT` (one node, a held row lock from the test: retries, the timeout, unguarded) and `MultiNodeIT` |
| `R-SPI-33`, `R-APL-16` | `FlowsIT` step 1, `ApplyIT` |
| `R-SPI-34`, `R-SPI-35`, `R-SPI-41`, `R-SPI-44`, `R-APL-17` | `FlowsIT` steps 2 and 3, `StatelessIT`, `CaptureContextTest` for the key mapping and the rollback, `ApplyIT` |
| `R-SPI-25`, `R-RSY-4`, `R-RSY-5`, `R-DLV-9` | `ResyncIT`, `ShutdownReportTest`, `DispatcherTest` |
| `R-RSY-2` | `ResyncIT` |
| `R-SPI-37` … `R-SPI-40` | `FlowsIT` step 4, `CaptureContextTest` for invalidated users that no capture names, `CaptureIT` for the realm invalidation |
| `R-SPI-42` | `StatelessIT` |
| `R-DLV-2`, `R-DLV-5` | `InMemoryEventStoreTest`, `DeliveryTest` with shared key hashes |
| `R-PRX-19` … `R-PRX-22`, `R-CFG-1` | `HoldTest` (proxy, unit), `FlowsIT` step 5 |
| `R-PRX-23` | `RoutingTest` |
| `R-PRX-24` … `R-PRX-27` | `InMemoryEventStoreTest`, `FlowsIT` step 6 |
| `R-CFG-3`, `R-CFG-4` | `SwitchyardConfigTest`, `DispatcherTest`, `ShutdownReportTest` |
| `R-E2E-5` … `R-E2E-7` | `MultiNodeIT`, `FlowsIT`, `StatelessIT` |
| `R-DOC-2` | review of `docs/operations.md` |

## Risks

- **NOWAIT across databases**: Hibernate renders the hint per dialect; only PostgreSQL runs in the tests, so MySQL, MariaDB, Oracle and SQL Server rely on Hibernate's dialects, and the operations guide says so.
- **Provider selection**: an operator who selects a provider by option bypasses a wrapper; the startup `WARN` line names it.
- **Per-thread hand-over (`D-44`)**: it depends on Keycloak closing the request's session on the thread that sent the error event; the spike checks it, and a miss only delays the item to the next session on that thread.
- **Late failures**: `MultiNodeIT` and `StatelessIT` run only in the `extended` profile (`CA-10`), so a change that breaks them shows only at their next run.
- **Stateless untested on the target (`SC-3`)**: apply into a stateless cluster uses the same model calls, but no test covers it.
