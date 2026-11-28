# 005 Completeness (Milestone 2d)

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [queue and delivery](../../capabilities/queue-and-delivery.md) and [wire format](../../capabilities/wire-format.md) capabilities; this spec is history, with the review's decisions.

## Goal

Close the three gaps that remain in what Switchyard replicates for one upgrade.
Credential changes without an event reach the other cluster when Keycloak writes them, not with the user's next login or a resync (`D-54`, `D-61`).
A service-account session with a refresh token works after a switch, also before its first refresh (`D-68`, `D-86`).
Each cluster's stored event history covers the whole migration window, so an audit after a switch or a rollback finds every event in one place (`D-58`).
The ordering, the race guard, the capture state and the cutover state machine stay as they are (`D-69`).

## Scope

In scope, in the order of delivery (see [Delivery order](#delivery-order)):

1. Capture of credential writes through a wrapped `UserProvider` (`D-54`, `D-61`).
2. Service-account sessions with refresh tokens (`D-68`, `D-86`).
3. Mirroring of stored user and admin events (`D-58`), and their resync, as a resync covers every entity that Switchyard replicates.
4. Documentation of the three.

Out of scope (Milestone 2e, `D-96`):

- Users of a user federation without import: Keycloak keeps their credentials, required actions, role mappings, group memberships and other local data in `UserFederatedStorageProvider`, which the SPI does not replicate (`L-8`, `L-24`).

Out of scope (Milestone 2f, `D-18`, `D-53`, `D-69`, `D-96`):

- Diff-based apply, transient sessions, including the default service-account session, which Keycloak does not store.

Out of scope (Milestone 3):

- The JDBC queue (`C-12`), and answering the SPI before the peer applies a batch (`D-67`).

Out of scope (not scheduled):

- User changes without events other than credential writes, while Keycloak's user cache is disabled (`L-21`).
- Events that Keycloak does not store, for example event types that a realm does not save; those reach only the event listeners of the cluster where they happen.
- Compatibility with the wire contract of earlier milestones: while Milestone 2 runs, the SPI and the proxy are always deployed from the same build (`A-39`).

## Terms

The terms of the constitution and of the [001](../001-walking-skeleton/spec.md#terms), [002](../002-single-upgrade/spec.md#terms), [003](../003-multi-node/spec.md#terms) and [004](../004-operating/spec.md#terms) specs apply.
In addition:

- **Credential write**: a call that creates, updates, removes or moves a stored credential of a user through Keycloak's user provider: `createCredential`, `updateCredential`, `removeStoredCredential` or `moveCredentialTo` of `UserCredentialStore`.
- **User provider**: the `UserProvider` that Keycloak selects as the local storage of users (`session.getProvider(UserProvider.class)`), JPA by default.
- **Service-account session**: a user session that the client credentials grant creates for a client's service-account user.
  Keycloak stores it only when the client enables refresh tokens for the client credentials grant, which RFC 6749 section 4.4.3 advises against and Keycloak 26.8.2 deprecates for removal (`A-44`); otherwise it is transient.
- **Stored event**: a user event or an admin event that Keycloak writes to its event store, as the realm's event settings decide.
- **Event store**: the `EventStoreProvider` that Keycloak selects, JPA by default.

## Requirements

Requirements use EARS and continue the numbering of the 001 … 004 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.

### Wire contract (`switchyard-common`)

- **R-WIRE-2** THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `USER_DELETE`, `USER_LOGOUT`, `USER_SESSIONS`, `SESSION_SYNC`, `SESSION_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_PUT`, `SINGLE_USE_REMOVE`, `TOKEN_REVOKE`, `STORED_EVENT` or `STORED_ADMIN_EVENT` and a type-specific body.
- **R-WIRE-13** THE SYSTEM SHALL carry in a `STORED_EVENT` the event's ID, time, type as its name, realm ID, client ID, user ID, session ID, IP address, error and details, as the source wrote them to its event store.
- **R-WIRE-14** THE SYSTEM SHALL carry in a `STORED_ADMIN_EVENT` the event's ID, time, realm ID, authentication details (realm ID, client ID, user ID and IP address), operation type, resource type, resource path, error and details, and its representation only if the source stored it.

### Credential writes (SPI on the source cluster)

- **R-SPI-46** WHEN a Keycloak transaction makes a credential write for a user with a stored row and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`, `D-54`).
- **R-SPI-47** THE SPI SHALL capture credential writes by wrapping the user provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction`.
- **R-SPI-48** THE SPI SHALL wrap the user provider in a dynamic proxy that implements every interface the wrapped provider implements, including those of its superclasses, and delegates every call to the wrapped provider, so its own implementation runs, default methods included, and every cast of the user provider to an interface behaves as without the wrapper; exceptions of the wrapped provider pass through unchanged (`A-41`).
- **R-SPI-49** WHERE the wrapped user provider offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL delegate it and capture the write only when it returns `true` (`D-61`).
- **R-SPI-50** IF the user provider that Keycloak would otherwise select does not implement `UserCredentialStore`, THEN THE SPI SHALL leave it unwrapped, because Keycloak cannot write stored credentials through it, so there is nothing to capture.

### Service-account sessions (SPI on the source cluster)

- **R-SPI-51** WHEN a `CLIENT_LOGIN` event succeeds and Keycloak stores its user session, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch, as the capture of `REFRESH_TOKEN` already does for its later refreshes (`D-86`).
- **R-SPI-52** WHEN a `CLIENT_LOGIN` event succeeds and its user session is transient, THE SPI SHALL add nothing for it.

### Stored events (SPI on the source cluster)

- **R-SPI-53** WHEN a Keycloak transaction writes a user event to the event store, a success or an error event, THE SPI SHALL add a `STORED_EVENT` with the event as written to that transaction's batch, and WHEN it writes an admin event, a `STORED_ADMIN_EVENT` with the event as written and the representation only if Keycloak stores it.
- **R-SPI-54** THE SPI SHALL capture stored events by wrapping the event store that Keycloak would otherwise select, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the event, including the transaction of its own in which Keycloak stores an error event immediately (`A-42`).
- **R-SPI-55** THE SPI SHALL not add the user ID or session ID of a stored event to the envelope's `userIds` or `sessionIds`, so a stored event neither orders nor holds anything (`R-PRX-19`).
- **R-SPI-43** WHEN all items of a batch are single-use records, revoked tokens or stored events, THE SPI SHALL send it without a lock and without the `unguarded` flag, because it carries only the state that its transaction captured and names no user or session, and a stored event is immutable once Keycloak writes it, so no later write can overtake it; a batch with a removal or a logout takes the lock, so it is sent after every snapshot read before its commit (`A-34`, `D-37`, `CA-17`).

### Apply (SPI on the target cluster)

- **R-APL-10** WHILE applying a batch, THE SPI SHALL write to the target's event store only the stored events that the batch carries (`R-APL-19`), and call no event listeners.
- **R-APL-19** WHEN applying a `STORED_EVENT` or a `STORED_ADMIN_EVENT`, THE SPI SHALL write the event to the target's event store with the item's ID, time and fields, whatever the target realm's event settings, because the source stored it.
- **R-APL-20** WHEN applying a stored event whose ID the target's event store already holds, THE SPI SHALL skip it, so a batch delivered again, or a batch for an event that a database clone already holds, stores each event once.
- **R-APL-21** IF the target does not know a stored event's type or an admin event's operation type, THEN THE SPI SHALL skip that item, log one `WARN` line with the event's ID, its type and the batch's `sourceVersion`, count it, and apply the batch's other items.

### Resync

- **R-RSY-6** WHEN a resync request (`R-RSY-1`) also lists stored user events and admin events, each with its ID and time, THE SPI SHALL add to the resync batch a `STORED_EVENT` or a `STORED_ADMIN_EVENT` for each one that the source's event store holds for the request's realm with that ID at that time, as stored, and skip the others; the events count towards the maximum of `R-RSY-4`.
- **R-RSY-4** (restated) IF a resync request is not authorized, names no users, sessions, revoked tokens or stored events, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without building a batch.
- **R-SPI-25** (restated) WHEN a dispatch fails (`R-SPI-12`), THE SPI SHALL include in its `WARN` line the request body of a resync (`R-RSY-1`, `R-RSY-5`, `R-RSY-6`) that covers every user, session, revoked token and stored event of the batch, and the single-use key hashes and expiry times of its single-use records, without credential material, single-use keys, notes, or the details, IP addresses or representations of stored events.
- **R-DLV-9** (restated) WHEN the proxy shuts down gracefully, THE PROXY SHALL log, for each batch still queued or being delivered, a `WARN` line with its `seqId`, its source and target cluster, the identifiers of `R-SPI-25` and the request body of a resync that covers every user, session, revoked token and stored event of the batch, without credential material, single-use keys, notes, or the details, IP addresses or representations of stored events.

### Configuration

- **R-CFG-4** THE SYSTEM SHALL compare shared secrets in constant time, and never write them, `secretData`, `credentialData`, single-use keys, notes, or the details, IP addresses or representations of stored events to logs, status output or error responses (`C-11`).

### Documentation

- **R-DOC-5** THE operations guide SHALL describe which credential changes reach the other cluster when Keycloak writes them and which still wait for a later change or a resync, that a service-account session reaches the other cluster only when its client enables refresh tokens for the client credentials grant, a setting that Keycloak deprecates, that each cluster's stored event history covers the migration window, including the events of the cluster that was not active, how to resync a stored event of a batch that was not delivered, and that events Keycloak does not store, for example event types that the realm does not save, reach only the event listeners of the cluster where they happen.

## Delivery order

1. The credential writes (`R-SPI-46` … `R-SPI-50`): deepest in Keycloak internals, and removes the most of `L-8` and `L-21`.
2. The service-account sessions (`R-SPI-51`, `R-SPI-52`): small, and builds on the existing session capture.
3. The stored events (`R-WIRE-2`, `R-WIRE-13`, `R-WIRE-14`, `R-SPI-43`, `R-SPI-53` … `R-SPI-55`, `R-APL-10`, `R-APL-19` … `R-APL-21`, `R-CFG-4`), then their resync (`R-RSY-6`, `R-RSY-4`, `R-SPI-25`, `R-DLV-9`).
4. Documentation (`R-DOC-5`).

## End-to-end scenario

1. With the proxy in mode `BLUE`, an administrator changes the label of a user's OTP credential on `BLUE`, which emits no event: `GREEN` shows the new label without a login of the user (`L-8`).
2. A user with a HOTP credential enters a valid code on `BLUE` and abandons the login at a later step: the same code fails on `GREEN` (`L-21`, `KF-13`).
3. A client that enables refresh tokens for the client credentials grant gets a token on `BLUE`; after `DRAINING_TO_GREEN` and `GREEN`, its first refresh token works on `GREEN`, and after the rollback on `BLUE` again.
4. A client that does not enable them gets a token on `BLUE`, and no batch is queued for it.
5. With user and admin events stored in the test realm, a login, a failed login and an admin change on `BLUE` appear in `GREEN`'s stored events with the same IDs and times, and delivering the same batch again stores each once.
6. A resync of a login event that `GREEN` lacks stores it on `GREEN` with the same ID and time.

## Assumptions

- **A-40** Keycloak writes the stored credentials of a user with a stored row only through the `UserCredentialStore` of the user provider (`UserCredentialManager.getStoreForUser`), verified in 26.6.4 and 26.8.2; a user's credentials removed with the user (`removeUser`) need no capture, as the `USER_DELETE` removes them on the target.
- **A-41** Keycloak casts the user provider only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: to `UserCredentialStore` (`UserCredentialManager`) and to `PartialEvaluationStorageProvider` (`GroupAdapter`, and `JpaOrganizationProvider` in 26.8.2); the experimental SCIM of 26.6.4 asks for the JPA provider by its ID and only reads through it.
  Extensions of the operator do not cast the user provider to a class, such as `JpaUserProvider`, which the dynamic proxy cannot offer.
- **A-42** Keycloak writes a success user event and an admin event to the event store in the transaction of the request, and an error user event immediately in a transaction of its own (`EventBuilder.send`, `AdminEventBuilder`), and the event store keeps the event's ID and time (`JpaEventStoreProvider`), verified in 26.6.4 and 26.8.2.
- **A-43** `Event`, `AdminEvent`, `EventType` and `OperationType` are the same in 26.6.4 and 26.8.2; a later version may add event types, which `R-APL-21` covers.
- **A-44** The client credentials grant stores its user session only when the client enables refresh tokens for the grant (`ClientCredentialsGrantType`, verified in 26.6.4 and 26.8.2); the service-account user and its client exist on both clusters, as the database clone copies them and `C-14` freezes clients.
  The admin console's help for the setting cites RFC 6749 section 4.4.3, which says a refresh token should not be issued for this grant; 26.8.2 also logs a warning for each such token request that the setting is deprecated and will be removed ([`ClientCredentialsGrantType`](https://github.com/keycloak/keycloak/blob/26.8.2/services/src/main/java/org/keycloak/protocol/oidc/grants/ClientCredentialsGrantType.java#L121-L124)), 26.6.4 does not.
- **A-45** Keycloak's event store can find a stored event by its realm and time but not by its ID (`EventQuery`, `AdminEventQuery`, verified in 26.6.4 and 26.8.2), so a resync names each event with its time, and the SPI filters the events of that realm and time by ID.

## Open questions

None.
Error events are mirrored like every other stored event (`R-SPI-53`, `D-87`).

## Constitution amendments

- **CA-17** `C-3` lets a batch carry the stored events that its transaction wrote, as values captured at the write like single-use records, and sends a batch that holds only single-use records, revoked tokens and stored events without the lock: a stored event is immutable once Keycloak writes it, so there is no newer state that the lock would have to order it against.

## Known limitations

- `L-24`: users of a user federation without import are replicated only with their sessions, found while implementing `R-SPI-46`.

This milestone removes `L-3`, removes `L-8` for users with a stored row, and narrows `L-21` and `KF-13` to user changes without events other than credential writes.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-3` | `R-SPI-43`, `R-SPI-46`, `R-SPI-47`, `R-SPI-53`, `R-SPI-54` |
| `C-5` | `R-APL-21` |
| `C-6` | `R-WIRE-2`, `R-WIRE-13`, `R-WIRE-14` |
| `C-7` | `R-APL-10` |
| `C-8` | `R-SPI-55` |
| `C-11` | `R-CFG-4` |
| `C-14` | `A-44` |
