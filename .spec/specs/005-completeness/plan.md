# 005 Completeness: technical plan

Status: implemented; awaiting milestone review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [004 plan](../004-operating/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-88` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked in the Keycloak source of 26.6.4 and 26.8.2.

## Spec changes

None.

## Versions

Unchanged from the 001 plan (`D-1`): `BLUE` 26.6.4, `GREEN` 26.8.2, SPI compiled against 26.6.4, Quarkus 3.40.1.2.
Verified across the range for this milestone:

- `UserCredentialStore` has the same eight methods in both versions; neither has the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)` of keycloak/keycloak#55030 yet, nor do the 26.6.6 artifacts.
- `UserCredentialManager.getStoreForUser` takes the user provider from `DefaultDatastoreProvider.userLocalStorage()`, which is `session.getProvider(UserProvider.class)`, so Keycloak's default provider for the SPI receives every credential write of a user with a stored row (`A-40`).
- `JpaUserProvider` and `JpaEventStoreProvider` close nothing in `close()`.
- `EventStoreProvider` extends `EventListenerProvider` and adds `createQuery`, `createAdminQuery` and the `clear` methods, the same in both versions.
- `EventBuilder.send` sets the event's ID and time, filters by the realm's enabled event types, and calls `store.onEvent(event)` in the request's transaction for a success event, or in a session of `runJobInTransaction` for an error event; `AdminEventBuilder` calls `store.onEvent(event, includeRepresentation)` in the request's transaction (`A-42`).
- `JpaEventStoreProviderFactory.invalidate` casts the session's event store to `JpaEventStoreProvider` and calls its protected `clearExpiredAdminEvents`; `JpaEventStoreProvider` is a public, non-final class with the public constructor `(KeycloakSession, EntityManager)`.
- `JpaEventStoreProvider` keeps a given ID and time, and `JpaEventQuery` and `JpaAdminEventQuery` filter time with `>=` and `<=` on milliseconds (`A-45`).
- `Event`, `AdminEvent` and `AuthDetails` have the same fields in both versions; an admin event's resource type is a string, its operation type an enum (`A-43`).
- The client credentials grant puts the session on the event (`event.session(userSession)`) for a stored and a transient session alike; `TokenManager`'s response builder adds the detail `refresh_token_type` only when it issues a refresh token.
- Keycloak registers its own meters in Micrometer's `Metrics.globalRegistry`, for example `PasswordCredentialProviderFactory`; Keycloak exposes them on its management interface when `metrics-enabled` is set.

## switchyard-common

- **D-88** `STORED_EVENT` and `STORED_ADMIN_EVENT` carry the event as a nested object with the field names of Keycloak's `EventRepresentation` and `AdminEventRepresentation`: `StoredEvent(event)` with `event` holding `id`, `time`, `type`, `realmId`, `clientId`, `userId`, `sessionId`, `ipAddress`, `error` and `details`, and `StoredAdminEvent(event)` with `id`, `time`, `realmId`, `authDetails` (`realmId`, `clientId`, `userId`, `ipAddress`), `operationType`, `resourceType`, `resourcePath`, `representation`, `error` and `details` (`R-WIRE-13`, `R-WIRE-14`).
  Both answer `null` to `SwitchyardPayload.userId()`, so the envelope's `userIds` and `sessionIds` stay free of the event's user and session without a special case (`R-SPI-55`).
  Types are strings, so a batch from a newer source parses and the apply decides on an unknown type (`R-APL-21`).
  Why: a flat record would collide with the item's `type` discriminator and would make `userId()` the event's user; the representation's names are the ones administrators know from the admin API.
  Alternatives: flat records with renamed fields (`eventType`, `eventUserId`), Keycloak's representation classes themselves (a Keycloak dependency in `switchyard-common`, `C-1`).
- `SwitchyardPayload` permits and registers both types (`R-WIRE-2`).
- `ResyncRequest` gains `events` and `adminEvents`, each a list of `StoredEventRef(id, time)`, absent when empty (`R-RSY-6`).
- `BatchSummary` identifies a stored event as `STORED_EVENT <id> <type> at <time>` and an admin event as `STORED_ADMIN_EVENT <id> <operationType> at <time>`, never with details, IP addresses or representations (`R-CFG-4`), counts them in `itemCounts`, and adds them to the resync body (`R-SPI-25`, `R-DLV-9`).
  The resync body leaves out the event's user, as the event is no user change.

## switchyard-spi

### Credential writes

- **D-89** `SwitchyardUserProviderFactory` implements `UserProviderFactory` with the provider ID `switchyard` and `Wrapping.ORDER`, and chooses its delegate with `Wrapping` as the single-use and revoked-token wrappers do (`D-39`).
  `create(session)` gets the delegate with `session.getProvider(UserProvider.class, delegateId)`; if it does not implement `UserCredentialStore`, it returns the delegate itself (`R-SPI-50`), otherwise a `java.lang.reflect.Proxy` (`R-SPI-48`).
  The proxy implements every interface of the delegate's class and its superclasses, collected once per delegate class, with the delegate class's class loader.
  The handler calls the delegate with `Method.invoke` and rethrows the cause of an `InvocationTargetException`, so the delegate's own methods run, default methods included.
  It answers `equals`, `hashCode` and `toString` for the proxy itself and makes `close` a no-op, as Keycloak closes the delegate, which it registered in the session, itself.
  After a successful call it captures the user of `createCredential`, of the three-argument `updateCredential`, and of `removeStoredCredential` and `moveCredentialTo` when they return `true` (`R-SPI-46`).
  Why: the provider is created per Keycloak session, so the capture enlists in the session that writes, including a session of `runJobInTransaction` (`R-SPI-47`); the pattern is the one of the existing wrappers.
  Alternatives: see `D-54`.
- **D-90** The handler captures the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)` by its name, its four parameters and a result of `Boolean.TRUE`, with no reference to the method at compile time (`R-SPI-49`, `D-61`).
  Since no supported version has the method yet, `UserProviderProxyTest` covers it with an interface of the test that declares it; the end-to-end check waits for a Keycloak release that ships it, expected in 26.8.3 or 26.8.4.
  Why: the dynamic proxy dispatches every method anyway, so matching it by name costs one condition and needs no `@Override` trick.
  Alternatives: park the capture until a release ships the method (the proxy would still delegate it, but not capture it).
  Revisit: when a supported release ships the method, add it to the end-to-end scenario.
- `CaptureContext.credentialWritten(session, dispatcher, realm, user)` adds the user's target like any other user change, so a write and an invalidation or event for the same user give one `USER_UPSERT`.
  It returns at once while the node sleeps (`D-75`), while the session applies a batch (`MIRROR_INBOUND_APPLY`), and outside an active transaction.
- The listener's factory does not depend on the user provider's factory; the wrapper's factory takes the dispatcher on first use, as the single-use wrapper does.

### Service-account sessions

- **D-91** `CaptureContext.record` captures a `CLIENT_LOGIN` with a session only when the event has the detail `refresh_token_type`, and then like the session part of `CODE_TO_TOKEN`: the online session, and the offline one for an offline token (`R-SPI-51`, `R-SPI-52`).
  It adds no `USER_UPSERT` (`D-86`).
  Why: Keycloak issues a refresh token exactly when it stores the session, and the detail is on the event, so a transient session creates no capture context and takes no guard lock; client credentials grants are frequent machine traffic that would otherwise lock the service account's row for each token.
  Alternatives: the client's setting through `OIDCAdvancedConfigWrapper` (one more lookup for the same answer); reading the session after the commit (a capture context and a lock for each transient token).

### Stored events

- **D-92** `SwitchyardEventStoreProviderFactory` implements `EventStoreProviderFactory` with the provider ID `switchyard` and `Wrapping.ORDER`, and creates one store per session (`R-SPI-54`).
  When the delegate is Keycloak's JPA store (ID `jpa`), the store is `SwitchyardJpaEventStoreProvider`, a subclass of `JpaEventStoreProvider` built with the session and the entity manager of `JpaConnectionProvider`, as `JpaEventStoreProviderFactory.create` does; for any other delegate, it is a plain class that delegates every method.
  Both override only `onEvent(Event)` and `onEvent(AdminEvent, boolean)`: they write first, then capture a copy of the event as written, with the representation only if `includeRepresentation` is `true` (`R-SPI-53`).
  The JPA factory stays registered, so it keeps receiving its invalidations and its expiry tasks run.
  Why: `JpaEventStoreProviderFactory.invalidate` casts `session.getProvider(EventStoreProvider.class)` to `JpaEventStoreProvider` to clear expired admin events (verified, `ClearExpiredAdminEvents`), so a plain wrapper of the JPA store would make that task fail with a `ClassCastException`; the subclass keeps the cast and the protected `clearExpiredAdminEvents` working, and the constructor `(KeycloakSession, EntityManager)` is the same in both versions.
  The store is created per session, so an error event's capture enlists in the session of `runJobInTransaction` and goes out after that transaction commits.
  Alternatives: a plain wrapper for every store (breaks the expiry of admin events); a dynamic proxy (cannot offer the class); an event listener (sees events the realm does not store, and not admin events with their representation flag).
  Revisit: when Keycloak stops casting to its class (`KF-14`), drop the subclass.
- `CaptureContext` keeps the stored events of its transaction as values in a list next to the single-use records, not as targets (`CA-17`).
  `read` appends them after the single-use records; a rollback drops them, because the store's write rolled back too.
- The batch classification of `guardAndSend` becomes: no user and no session targets means the unguarded send of `R-SPI-43`, which now covers single-use records, revoked tokens and stored events; a batch that also carries a user or session target takes the lock as today.
- The capture checks the capture state, `MIRROR_INBOUND_APPLY` and an active transaction as the other paths do, so the apply's own writes on the target are not sent back.

### Apply

- **D-93** `BatchApplier` writes a stored event with `session.getProvider(EventStoreProvider.class)`, directly and not through an `EventBuilder`, so the target's event settings do not filter it and no listener runs (`R-APL-10`, `R-APL-19`).
  Before writing, it queries the store for the realm with the event's time as both bounds and skips the event if one with its ID is there (`R-APL-20`).
  It converts `type` with `EventType.valueOf` and `operationType` with `OperationType.valueOf`, and skips the item on an unknown name (`R-APL-21`).
  Why: the event's primary key would make a second insert fail the whole batch's transaction, and the time index makes the query cheap.
  Alternatives: catching the constraint violation (it marks the transaction for rollback).
- **D-94** A skipped item of `R-APL-21` logs one `WARN` with the event's ID, its type and the batch's `sourceVersion`, adds to the counter `switchyard.apply.skipped.events` in `Metrics.globalRegistry` with the tag `kind` (`user`, `admin`), and sets the attribute `switchyard.skipped_events` on the apply span.
  Micrometer's core is a `provided` dependency, as Keycloak ships it.
  Why: an operator sees the counter on Keycloak's metrics endpoint as Keycloak's own meters, without reading logs.
  Alternatives: the span attribute alone (not countable over time); a counter in the proxy (the proxy does not know which items the target skipped).

### Resync

- `Resync.validate` counts `events` and `adminEvents` towards the maximum of `R-RSY-4`, and rejects entries without an ID or a time.
- `Resync.read` queries the event store per entry for the request's realm with the entry's time as both bounds, adds the event with the matching ID as a `STORED_EVENT` or a `STORED_ADMIN_EVENT`, with its representation as stored, and skips an entry it does not find (`R-RSY-6`).
- A request with only revoked tokens and stored events is sent without the lock, as `R-SPI-43` allows.
- The dispatch's `WARN` line gets the event entries through `BatchSummary` (`R-SPI-25`).

## switchyard-proxy

- No code change: the proxy parses the new types through `switchyard-common`, orders nothing by them, and its shutdown report takes the resync body from `BatchSummary` (`R-DLV-9`).

## switchyard-e2e

- **D-95** `CompletenessIT` runs the scenario in the shared environment, with its own users and clients:
  1. it changes the label of a user's OTP credential through the admin API on `BLUE`, and `GREEN` shows the new label without a login;
  2. it creates a user with a HOTP credential, enters a valid code on `BLUE` in a login that stops at a required action, and the same code fails on `GREEN`;
  3. a client with refresh tokens for the client credentials grant gets a token on `BLUE`; after `DRAINING_TO_GREEN` and `GREEN`, its refresh token works on `GREEN`, and after the cutover back to `BLUE` as well;
  4. a client without the setting gets a token on `BLUE`, and `GREEN`'s queue does not grow;
  5. it enables user and admin events on `BLUE`'s test realm only, logs in, fails a login and changes a user; `GREEN` holds the three events with the same IDs and times, although `GREEN`'s realm does not store events (`R-APL-19`); the test posts the same batch again to `GREEN`'s apply endpoint and finds each event once;
  6. it deletes the login event on `GREEN`, resyncs it from `BLUE`, and finds it again on `GREEN` with the same ID and time;
  the test disables the events on `BLUE` and leaves the proxy in mode `BLUE`.
  Steps 1 and 2 pass on `BLUE` without the wrapper too, because the user cache's invalidations carry the writes (`R-SPI-37`), so `StatelessIT` repeats them from its `GREEN`, which has no user cache, and fails without the wrapper.
  Why: steps 3 and 5 need a cutover and two clusters, which the shared environment offers; a second environment would add a minute to every run.
  Alternatives: separate classes per item (three times the setup in the same environment).
- The `extended` profile runs once at the end of this milestone, because the batch classification and the new wrappers touch the paths that `MultiNodeIT` and `StatelessIT` cover.

## Documentation

- `docs/operations.md` (`R-DOC-5`): which credential changes reach the other cluster at once (every write of a user with a stored row) and which wait (users of a federation without import); service-account sessions only with the deprecated client setting; each cluster's stored events covering the migration window; the resync body with event entries; events the realm does not store reaching only the listeners of their cluster; the skipped-events counter.
- `docs/architecture.md`: the two new wrappers and why one is a dynamic proxy, the capture of stored events as values, the unguarded send, and the apply's direct write to the event store.
- [known-limitations.md](../../known-limitations.md): remove `L-3`, narrow `L-8` to users of a federation without import, narrow `L-21` to user changes without events other than credential writes.
- [keycloak-follow-ups.md](../../keycloak-follow-ups.md): narrow `KF-13` the same way; add `KF-14`, the JPA event store factory's cast of the session's event store to its own class, which forces the subclass of `D-92`.
- [threat-model.md](../../../docs/threat-model.md): add `TM-18` for stored events in batches, which carry IP addresses, details and admin representations through the proxy's memory; mitigations: the same transport and secret as other batches, no details, IP addresses or representations in logs (`R-CFG-4`), and the queue in memory only.
- `docs/prfaq.md`: check that it names complete event histories and credential changes.

## Requirement → test mapping

| Requirements | Test |
|---|---|
| `R-WIRE-2`, `R-WIRE-13`, `R-WIRE-14` | `WireContractTest` (common, unit: round trip, unknown type as a string, `userId()` is `null`) |
| `R-SPI-25`, `R-DLV-9`, `R-CFG-4` | `WireContractTest` for `BatchSummary`, `ShutdownReportTest` |
| `R-SPI-46` … `R-SPI-50` | `UserProviderProxyTest` (SPI, unit: interfaces of superclasses, default methods, unwrapped exceptions, `close`, the four writes, the compare-and-swap with a test interface, a provider without `UserCredentialStore`), `CompletenessIT` steps 1 and 2, `StatelessIT` (extended: steps 1 and 2 without the user cache) |
| `R-SPI-51`, `R-SPI-52` | `CaptureContextTest`, `CompletenessIT` steps 3 and 4 |
| `R-SPI-43`, `R-SPI-53` … `R-SPI-55` | `CaptureContextTest` (values, rollback, unguarded classification, envelope), `CompletenessIT` step 5 |
| `R-APL-10`, `R-APL-19` … `R-APL-21` | `ApplyIT` (an unknown type skipped with the counter, the others applied), `CompletenessIT` step 5 |
| `R-RSY-4`, `R-RSY-6` | `ResyncTest`, `CompletenessIT` step 6 |
| `R-DOC-5` | review of `docs/operations.md` |

## Risks

- **Class loader of the proxy**: an interface of the delegate that the delegate's class loader cannot see would fail the proxy's creation; `UserProviderProxyTest` and every container test create it with Keycloak's own loaders, and a failure stops Keycloak at the first user lookup rather than silently.
- **Subclass of the JPA event store**: a later Keycloak version may change the constructor or the protected method; the SPI compiles against 26.6.4 and the container tests create the store on 26.6.4 and 26.8.2 with the first stored event, so a changed constructor fails the build's tests rather than a production node.
- **Guard lock of service accounts**: with the deprecated setting, each token request of a client locks its service account's row after the commit; concurrent requests of one client queue for each other within the dispatch timeout.
- **Error events under attack**: each stored error event is a batch of its own (`D-87`); the queue's maximum bounds the memory.
- **Events with the same time**: the resync and the apply's duplicate check read all events of a realm in one millisecond; this stays small outside of a load test.
