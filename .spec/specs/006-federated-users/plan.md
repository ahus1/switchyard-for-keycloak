# 006 Federated users and closing gaps: technical plan

Status: implemented; awaiting milestone review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [005 plan](../005-completeness/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-106` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked in the Keycloak source of 26.6.4 and 26.8.2.

## Spec changes

For review with this plan; they go into [spec.md](spec.md) once the plan is approved:

- `R-WIRE-16`: the authenticated data of an item is the batch's `schemaVersion`, `keyId`, `realm` and `sourceVersion` with the item's `type` and clear fields, not the batch's `batchId`, `sourceCluster` and `createdAt` or the item's position (`D-106`).
  The proxy rebuilds batches by design: the echo of `R-PRX-27` puts a cluster's logout items in a new batch with a new ID, the peer as its source and a new time, and `R-PRX-24` and `R-PRX-25` drop superseded `SESSION_SYNC` items, which shifts the positions of the others.
  Binding an item to its batch would reject these batches, and would not stop what the proxy can do anyway, since it is trusted to order, drop and replay batches (`C-8`).
- `R-WIRE-16`: the `body` is all of the item's fields, the clear fields included, and the SPI rejects an item whose decrypted fields do not match its clear fields (`D-107`).
- `R-SPI-28`: the guard locks the `USER_ENTITY` rows in ID order, then the federated user rows in ID order, then the session rows; the locks do not wait (`D-38`), so the two groups cannot deadlock (`D-116`).
- Scope item 2: the end-to-end environment also runs one LDAP directory that both clusters share, for a test with LDAP's own user federation (`D-120`); the test-only provider stays for the other steps.
- New `R-SBX-12`: THE sandbox SHALL run the same LDAP directory, with the realm `switchyard-ldap` and its user federation without import, and one directory user whose generated password it writes to `dev/.generated/sandbox.env` (`D-121`).

## Versions

Unchanged from the 001 plan (`D-1`): `BLUE` 26.6.4, `GREEN` 26.8.2, SPI compiled against 26.6.4, Quarkus 3.40.1.2.
Verified across the range for this milestone:

- The method sets of `UserProvider` and its super-interfaces (`UserLookupProvider`, `UserQueryProvider`, `UserRegistrationProvider`, `UserBulkUpdateProvider`), of `UserModel` with `RoleMapperModel`, and of `UserFederatedStorageProvider` with its super-interfaces are the same in both versions, except that 26.8.2 adds the verifiable credential methods to `UserProvider` and `UserVerifiableCredentialFederatedStorage` to federated storage.
- `DefaultDatastoreProvider.userLocalStorage()` is `session.getProvider(UserProvider.class)`, and `UserStorageManager` reaches local storage only through it; the user cache's `UserAdapter` loads its delegate through `UserStorageManager.getUserById` and writes to that delegate, so the user model proxy receives the writes made through the cache (`A-46`).
- `JpaUserFederatedStorageProvider` implements `UserFederatedStorageProvider` and `UserCredentialStore`; `UserCredentialManager.getStoreForUser` casts federated storage to `UserCredentialStore` for a user without import, so the credential writes of such a user, `moveCredentialTo` included, arrive through the `UserModel`-based methods.
- `JpaUserFederatedStorageProvider.createCredential` keeps a given credential ID and appends the credential at the end of the user's order; `createIndex` inserts the `FederatedUser` row before each write, not before a removal (`A-49`).
- `JpaUserFederatedStorageProvider.preRemove(realm, user)` uses only the user's ID; `UserCacheSession.evict(realm, user)` uses only the ID, the username and the email, and tolerates `null` for both.
- `UserStorageManager.removeUser` publishes `UserPreRemovedEvent`, calls federated storage's `preRemove(realm, user)` and then the federation provider's `removeUser`; the provider publishes the removal; `UserManager.removeUser` publishes `UserRemovedEvent`, on which the session providers remove the user's sessions.
- `grantToAllUsers` has one caller outside tests, `MigrateTo1_6_0`; `removeImportedUsers`, `unlinkUsers` and the `preRemove` methods other than `preRemove(realm, user)` run only for the removal of a realm, client, client scope, role, group, identity provider, protocol mapper or component (`A-50`).
- A first broker login adds the user through `session.users().addUser` before the `LOGIN` event (`IdpCreateUserIfUniqueAuthenticator`); in 26.6.4 the LDAP import adds the user through `UserStoragePrivateUtil.userLocalStorage(session).addUser`; `LdapIT` verifies the LDAP import of both versions end to end, because the local checkout of 26.8.2 lacks the LDAP module (`A-51`, `D-120`).
- In 26.8.2, `JpaUserProvider.addVerifiableCredential` and `addIssuedVerifiableCredential` generate a new ID, and `updateVerifiableCredential` computes a new revision and new user attributes; the removals by user and client scope, by issued credential ID, and by user and issued credential ID keep their meaning; the entities are `UserVerifiableCredentialEntity`, `IssuedVerifiableCredentialEntity`, `FederatedUserVerifiableCredentialEntity` and `FederatedUserIssuedVerifiableCredentialEntity`, without a foreign key to the client scope; removing a verifiable credential removes its issued credentials first (`A-52`).
- `UserCacheSession` caches a user's verifiable credentials under `<userId>.verifiableCredentials`, which `evict(realm, user)` does not invalidate; every add, update and removal through `session.users()` invalidates it, also when the removal finds nothing; the issued credentials are not cached.
- The storage methods of verifiable credentials do not check the `oid4vc-vci` feature; the admin and account endpoints do.

## switchyard-common

### Encrypted items

- `D-106` The wire item becomes `SwitchyardItem(type, clear fields, nonce, body)`, with the clear fields as one flat record of nullable fields: `userId`, `sessionId`, `offline`, `clientIds`, `clientId`, `keyHash`, `expiry`, `tokenId`, `eventId`, `eventType` and `time`.
  `SwitchyardBatch.items` holds `SwitchyardItem`; the typed `SwitchyardPayload` records stay in `switchyard-common` and are what the SPI encrypts and decrypts; the proxy no longer deserializes them.
  `ClearFields.of(payload)` derives the clear fields of each type, and `AssociatedData.of(batch header, type, clear fields)` builds the authenticated data from typed values, length-prefixed UTF-8 in a fixed order after the label `switchyard-item-1`, so the proxy's serialization of the JSON does not change it.
  The authenticated data leaves out the batch ID, the source cluster, the time and the item's position (see [Spec changes](#spec-changes)), so an echo batch and a batch with dropped items carry their items unchanged.
  Why: the proxy handles items by type and clear fields only (`R-PRX-41`), and a type that it cannot read cannot leak; the authenticated data still binds an item to its realm, its key and its clear fields, so the proxy cannot move it to another realm or point it at another user or session.
  Alternatives: a per-item origin (source batch ID, cluster and position) in the clear and in the authenticated data, which would only bind an item to a batch that the proxy can replay anyway; keeping the typed payloads in the proxy with an encrypted field, which would put the body's types in the proxy's model.
  Revisit if the proxy stops rebuilding batches, for example with the JDBC queue (`C-12`).
- `D-107` The `body` is the JSON of the whole typed payload, the clear fields included; after decrypting, the SPI derives the clear fields from the payload and rejects the item as failing authentication if they differ from the received ones (`R-APL-23`).
  Why: one serializer for the whole payload, no merging of JSON objects, and the comparison catches a mistake in `ClearFields.of` as well as tampering; the repeated fields are a few short strings.
  Alternatives: a body without the clear fields, merged back after decrypting, which needs a per-type list of field names that must stay in step with the records.
  Revisit if the repeated fields grow notably, for example with the client IDs of large sessions.
- `BatchSummary` reads the types and clear fields of `SwitchyardItem` instead of the payload types, so the SPI's log lines, the proxy's rejection and shutdown lines and the resync request are the same as before (`R-DLV-9`).
- `FederatedUserUpsert` carries the fields of `R-WIRE-15`; the federation link is the component ID of the user's `StorageId`.
  `UserUpsert` and `FederatedUserUpsert` gain `verifiableCredentials` and `issuedVerifiableCredentials`, `null` when the source does not store them (`R-SPI-68`), as lists of `VerifiableCredentialSnapshot(id, clientScopeId, revision, createdDate, updatedDate, userAttributes)` and `IssuedVerifiableCredentialSnapshot(id, verifiableCredentialId, clientId, revision, issuedAt, expiresAt)`.
- The batch header gains `keyId` (`R-WIRE-1`); `SCHEMA_VERSION` increases, and a peer on an earlier schema rejects the batch as before (`A-39`).

## switchyard-spi

### The wrapped user provider and the user model proxy

- `D-109` Every method of the three wrapped types belongs to one of three lists: reads, writes with the argument that names the user, and structural writes that capture nothing (`R-SPI-63`, `R-SPI-70`, `A-50`).
  The user model proxy counts every method that is not a read as a write (`R-SPI-58`); the two provider proxies capture only listed writes, because a method without a `UserModel` or user ID argument names no user, and their factories log one `WARN` line at startup for each method of the delegate's interfaces that is in none of the lists, so a new Keycloak version shows its new methods before a test misses them.
  Why: the lists are the plan's per-version record that `R-SPI-56` asks for, and the startup check keeps them current without a test per Keycloak version.
  Alternatives: treating every unlisted provider method with a `UserModel` argument as a write, which captures reads such as `getConsentsStream(realm, userId)` only if the list is complete anyway.
  Revisit when the supported range gains a version, by reading the `WARN` lines of its first test run.

The lists for 26.6.4 and 26.8.2:

| Type | Writes, with the user they capture | No capture |
|---|---|---|
| `UserProvider` | `addUser` (both forms, the returned user), `removeUser` (`USER_DELETE`), `setNotBeforeForUser`, `addFederatedIdentity`, `updateFederatedIdentity`, `removeFederatedIdentity`, `addConsent`, `updateConsent`, `revokeConsentForClient`, the `UserCredentialStore` writes of `D-89`; in 26.8.2 `addVerifiableCredential`, `updateVerifiableCredential`, `removeVerifiableCredential`, `addIssuedVerifiableCredential` (the model's user ID), and both `removeIssuedVerifiableCredential` (`D-113`) | `grantToAllUsers`, `removeImportedUsers`, `unlinkUsers`, all `preRemove`, `removeExpiredIssuedVerifiableCredentials`, `close` |
| `UserModel` | every method except the reads: the getters, `hasRole`, `hasDirectRole`, `isMemberOf`, `isServiceAccount`, `isFederated`, the role mapping and group streams and counts, and `credentialManager` (its writes reach the provider) | — |
| federated storage | `setAttribute`, `setSingleAttribute`, `removeAttribute`, `addRequiredAction`, `removeRequiredAction`, `grantRole`, `deleteRoleMapping`, `joinGroup`, `leaveGroup`, `addFederatedIdentity`, `updateFederatedIdentity`, `removeFederatedIdentity`, `addConsent`, `updateConsent`, `revokeConsentForClient`, `setNotBeforeForUser`, the credential writes by user ID and through `UserCredentialStore` (`moveCredentialTo` and a compare-and-swap that returns `true` included), `preRemove(realm, user)` (`USER_DELETE`); in 26.8.2 the verifiable credential writes as for `UserProvider` | the other `preRemove`, `removeExpiredIssuedVerifiableCredentials`, `close` |

- `D-110` `UserProviderProxy` wraps each `UserModel` it returns, alone, in a `Stream` (mapped lazily), a `List`, a `Set` or another `Collection`, in a `UserModelProxy` over every interface of the model's class and superclasses; `equals`, `hashCode` and `toString` delegate to the model, and a model that is already a proxy is not wrapped again.
  Arguments pass to the delegate as they are, proxies included, because no code casts a user model to a class (`A-46`).
  The proxy records a write only after the delegate returns, and only if the write took effect, so a write that throws or answers `false` leaves no item, like the credential writes of `D-89`.
  Why: the cache, the federation providers and `UserManager` all receive models from these methods; delegating `equals` keeps the equality of the JPA `UserAdapter`, which compares IDs, symmetric for a proxy and its model.
  Alternatives: unwrapping arguments before delegating, which needs no further work today but hides from the delegate nothing it uses; wrapping only `getUserById`, which misses the search streams that the admin console uses before an edit.
  Revisit if `A-46` breaks.
- Each capture adds the target `user:<id>`; the read in the guard's transaction decides between `USER_UPSERT` and `FEDERATED_USER_UPSERT` (`D-112`), and a target from `removeUser` or `preRemove(realm, user)` is a `USER_DELETE` that drops the user's other items (`R-SPI-19`, `R-SPI-62`).
  While applying, the capture is off as for every other path (`R-SPI-59`, `C-7`).

### Federated storage

- `D-111` `SwitchyardFederatedStorageProviderFactory` registers for the `userFederatedStorage` SPI with the ID `switchyard` and `Wrapping.ORDER`, takes its delegate through `Wrapping` (`D-39`), and returns a `FederatedStorageProxy` over every interface of the delegate's class and superclasses, `UserCredentialStore` included; the capture joins the `CaptureContext` of the session that makes the call, so a write in a session of `runJobInTransaction` joins that session's batch (`R-SPI-60`, `A-47`).
  Why: the same mechanism as the user provider (`D-89`), with the same startup check that Keycloak selected the wrapper.
  Alternatives: a subclass of `JpaUserFederatedStorageProvider`, which ties the SPI to Keycloak's class and to its constructor.
  Revisit if Keycloak casts federated storage to its JPA class.
- `D-112` There is one capture kind for a user change, `USER`; the read in the guard's transaction chooses the item: `USER_UPSERT` if the user has a `USER_ENTITY` row, otherwise `FEDERATED_USER_UPSERT` if the user ID is a `StorageId` of a federation and the user has a federated user row, otherwise no user item (`R-SPI-24`).
  Why: `UserStorageManager` routes a write through `session.users()` to local or federated storage by the user ID, so the wrapper that sees it does not decide which snapshot the user needs; reading the rows in the locked transaction decides it with the data that the batch carries.
  Alternatives: a kind per wrapper, which sends the wrong item for a user that the cache wrote through the other path.
  Revisit if a user with a `USER_ENTITY` row can also have data in federated storage.
- `SnapshotReader.federatedUser` reads, from the unwrapped federated storage and never through the user federation provider (`R-SPI-64`): the attributes, the required actions, the role mappings split into realm and client roles, the group memberships in the form of `R-SPI-6` (organization groups as organizations), the stored credentials in priority order, the identity provider links, the consents, the not-before time and, where supported, the verifiable credentials.

### Verifiable credentials

- `D-113` One class, `VerifiableCredentials`, reaches the 26.8.2 methods and entities by reflection, resolved once at startup from Keycloak's class loader; on a version without `UserVerifiableCredentialModel` it reports that verifiable credentials are not stored (`R-SPI-68`, `R-APL-27`).
  - Capture: the wrappers capture the writes of `D-109`; for `removeIssuedVerifiableCredential(credentialId)`, the wrapper first reads the user ID with a JPQL query by entity name on its own table (`IssuedVerifiableCredentialEntity` for the user provider, `FederatedUserIssuedVerifiableCredentialEntity` for federated storage), because `UserStorageManager` tries local storage first and then federated storage, and captures the user if the call returns `true` (`A-52`).
  - Snapshot: `getVerifiableCredentialsByUser` and `getIssuedVerifiableCredentialsStreamByUser` of the unwrapped local provider or federated storage.
  - Apply: the removals go through `session.users()`; the additions and changes write the entities with the given IDs, revisions, dates and attributes through the entity manager (`em.persist`, or the setters of an entity from `em.find`), and create the `FederatedUser` row first for a user without import; an issued credential whose expiry has passed is not added (`R-APL-26`); a client scope ID that the target realm lacks is a missing reference.
    Afterwards, the SPI invalidates the cached verifiable credentials with a call to `session.users().removeVerifiableCredential(userId, "switchyard-cache-invalidation")`, which finds nothing and invalidates the cache entry on every node.
  - Why: Keycloak's add methods generate IDs and its update computes a new revision, so the exact sets of `R-APL-26` need the entities; the SPI compiles against 26.6.4, which has neither the methods nor the entities.
  - Alternatives: a second module compiled against 26.8.2 and loaded only there, which doubles the provider JAR's build for one class; Hibernate's HQL `insert`, which still needs the entity names and gives no managed entity to update; reaching the user cache's `UserCacheManager`, which is an internal class of the Infinispan module.
  - Revisit when Keycloak offers adds that keep a given ID, a cache eviction by user ID (`KF-15`), or when the SPI's baseline reaches 26.7.
    Revisit also when a second Keycloak API needs a path per version: then a module per Keycloak minor version, each compiled against its version, holds the classes that differ, and a common SPI module holds the rest; the build packages them into one provider JAR that selects its classes at startup by the running Keycloak version, so operators still deploy one JAR on both clusters, and a class of a newer version is never loaded on an older one.
    Separate provider JARs per version were considered and rejected for that case, because an operator who deploys the wrong JAR on a cluster breaks capture on it.
- A follow-up for Keycloak, `KF-15`: an eviction by user ID in `UserCache` that also covers consents and verifiable credentials, which would remove the invalidation call above and the detached user model of `D-114`.

### Race guard

- `D-116` `Guard.lock` locks the batch's `USER_ENTITY` rows in ID order, then, for the user IDs without such a row, the `FederatedUser` rows in ID order, then the session rows as before, each with a pessimistic write lock and lock timeout 0 (`R-SPI-28`, `D-99`).
  `FederatedUser` exists in both versions, so the query compiles against 26.6.4; `Guard.realms` reads the realm ID from either table.
  Why: the locks do not wait, so the order between the two groups cannot deadlock, and two queries keep the existing one for stored users unchanged.
  Alternatives: one ordered sequence across both tables, which needs a lock per row.
  Revisit if the locks start to wait (`D-38`).

### Fewer capture paths

- `D-117` The check of `R-SPI-65` is a hidden SPI option `capture-check`, set only by the end-to-end environment: while it is on, the old paths still compute their user targets, and before the guard reads the batch the SPI logs one `ERROR` line with the marker `SWITCHYARD-CAPTURE-CHECK`, the path and the user ID for each target that no wrapper captured in the same transaction; after each test class, `SharedEnvironment` fails if a Keycloak container's log holds the marker.
  The check covers the paths that run in the transaction of the change: user events (`R-SPI-18`), admin events (`R-SPI-17`) and the user's pre-removal (`R-SPI-19`); not the snapshot with each login (`R-SPI-1`) and refresh (`R-SPI-42`), which do not follow a change, and not the cache invalidations (`R-SPI-37`), which follow a write that a wrapper captured in its own transaction on another node.
  An event that changes nothing, for example an admin `ACTION` that sends an email, is on an allow list in the check with the reason.
  Why: the tests already exercise every user change of the earlier milestones, so a marker in the logs points at a missed path with its event; the check and the paths go together in one task.
  Note from `T-89`: the scan runs in the test extension `Diagnostics` after each class, not in `SharedEnvironment`, from the lines that the environment's log consumer collects across classes, since a line may arrive after its class ended.
  Note from `T-89`: the full verify found no missed path; it added to the allow list `REVOKE_GRANT`, which without a consent removes only offline sessions and otherwise goes through the wrapped `revokeConsentForClient`, and `UPDATE_PASSWORD`, `RESET_PASSWORD` and `UPDATE_CREDENTIAL` of a user without import, whose provider stores the password itself, for example in the directory.
  Alternatives: comparing the batches of two test runs with and without the paths, which needs two environments and a stable order of batches.
  Revisit if the check finds a gap that the wrappers cannot close, which would keep that path.
- The removal deletes the user parts of `CaptureContext.record(Event)`, `record(AdminEvent)`, `record(ProviderEvent)` and `invalidated()`, the refresh capture, and the `cluster` package with its provider factory (`R-SPI-37`, `R-SPI-38`); a `LOGIN` and `CODE_TO_TOKEN` add only the session (`R-SPI-1`); `USER_LOGOUT` and `GRANT_REVOKE` stay on their events (`R-SPI-20`, `R-SPI-22`).
  Note from `T-90`: the removal also drops the `INFO` line of a node without the user cache (`R-SPI-40`), whose message that such a node captures user changes on a refresh became false with `R-SPI-42`, and `StatelessIT`'s tests of that line and of a direct database change healed by a refresh, which `D-100` gives up; `T-94` marks `R-SPI-40` as withdrawn.
  Note from `T-90`: step 6 reads the items of BLUE's dispatch spans in Jaeger, through the helper `Jaeger` extracted from `TracingIT`; since `T-93`, it sets the user's first name in `GREEN`'s database only, and checks that the login leaves it and a change on `BLUE` overwrites it (`D-122`); a timed-out guard's resync request now names the session of a login instead of its user (`GuardIT`).

### Apply

- `D-114` `FederatedUserWriter` applies a `FEDERATED_USER_UPSERT` through the unwrapped federated storage with a `DetachedFederatedUser`, a `UserModel` that answers its ID, its federation link and `null` or empty for every other read, and throws for every write; the federated storage methods by user ID take the ID, and the `UserCredentialStore` methods and the cache eviction take the detached model (`R-APL-24`).
  The credentials are created with their IDs and then put in the item's order with `moveCredentialTo`, the role mappings, group memberships, required actions, attributes, identity provider links and consents are set as exact sets, and the user is evicted from the cache with `evict(realm, detached)` before and after (`D-26`); a federation component that the target realm lacks is a missing reference (`R-APL-25`).
  Why: `session.users().getUserById` would call the federation, for example LDAP, which the apply must not (`R-APL-24`), and the writes need only the ID.
  Alternatives: the federation's own `UserModel` through `session.users()`, which calls the federation; writing the `FED_USER_*` entities, which duplicates federated storage.
  Revisit with `KF-15`.
  Amended in T-83: `DetachedFederatedUser` is a dynamic proxy of `UserModel`, because Keycloak adds methods to it between versions; the identity provider links and consents go through `session.users()`, which routes a user ID of a federation to federated storage without calling the federation and invalidates the user cache's consent and link entries, which the unwrapped storage would leave stale; a change of the organization memberships invalidates the organization cache's entries of the member with the key formats of `InfinispanOrganizationProvider`, identical in 26.6.4 and 26.8.2, because its invalidation method is package-private and `OrganizationProvider.addMember` calls the federation; no group membership events are fired, as Keycloak's federated adapter fires none.
  Why: the cache entries would otherwise show the old links, consents and organizations until they expire.
  Alternatives: evicting the whole realm's caches, which costs every other user; the unwrapped storage for links and consents, which leaves their cache entries.
  Revisit if a supported version changes the organization cache's key formats, which `FederatedUsersIT` would show, or with `KF-15`.
- `D-115` A `USER_DELETE` for a user ID of a federation removes the user's data with `preRemove(realm, detached)` of the unwrapped federated storage, publishes `UserPreRemovedEvent` and `UserRemovedEvent` with the detached model so the session providers and the organization cache clean up as for any user, and evicts the user from the cache (`R-APL-11`); it never calls the federation's `removeUser`, which would delete the user in LDAP.
  Why: it is what `UserStorageManager.removeUser` does around the federation's own removal.
  Alternatives: removing only the sessions directly, which misses the other listeners of the removal event.
  Revisit if a listener of the removal event reads more of the user than the ID.
  Amended in T-83: the removal first removes the identity provider links and consents through `session.users()` (`D-114`), then publishes `UserPreRemovedEvent` before `preRemove`, as the organization cache's listener finds the user's organizations through the memberships that `preRemove` deletes, then publishes `UserRemovedEvent` after it.
  Why: the listener queries the memberships by user ID, so after `preRemove` it finds none and leaves the organization cache's entries of the member; `UserStorageManager.removeUser` publishes the event after `preRemove` and so misses them for a user without import.
  Alternatives: Keycloak's order, which leaves those entries until they expire.
- `BatchApplier` decrypts every item before it applies any (`R-APL-22`); a batch whose `keyId` does not name the configured key, or an item that fails decryption, authentication or the comparison of `D-107`, makes the whole batch not applicable with the `keyId` and the item's index in the rejection and one `WARN` line (`R-APL-23`).

### Encryption and configuration

- `D-108` The key ID is the first 8 bytes of HMAC-SHA256 over the label `switchyard-key-id` with the key, as 16 lowercase hex characters (`R-SPI-67`).
  Why: a one-way function names the key without revealing it, and 64 bits make two keys of one installation collide with negligible probability; HMAC needs only the JDK.
  Alternatives: a configured key ID, which an operator can get wrong; a hash of the key without a label, which is the same value as any other unlabeled use of the key.
  Revisit if keys come from a key store that names them.
- `ItemCipher` encrypts each payload with AES-256-GCM, a 96-bit nonce from one `SecureRandom` per node and a 128-bit tag, and decrypts it with the same authenticated data (`R-SPI-66`); only the JDK's `javax.crypto` is used.
- `SwitchyardConfig` gains the option `encryption-key` (`--spi-events-listener--switchyard--encryption-key`), a base64-encoded 32-byte key; a missing or malformed key logs one `ERROR` line at startup that names the option and leaves the SPI unconfigured, so it captures nothing and rejects every apply, as without a secret (`R-CFG-3`, `R-CFG-8`).
  The key never reaches a log line, the status output or an error response (`R-CFG-4`).
  Note from `T-91`: `Secrets` generates the key and the environment passes it to both clusters already in `T-91`, not in `T-92`, since without it every node would stay unconfigured; the sandbox's key file stays in `T-92`.
  Note from `T-91`: `ClearFields` and `AssociatedData.of` with the header's values as parameters come with `T-91`, which `ItemCipherTest` needs; `ClearFields.of` and the overload for a batch header come with `T-92`.
  Note from `T-91`: a missing key logs its `ERROR` line even when other options are missing too, whose `WARN` line stays as before (`R-SPI-16`).

### Resync

- `Resync` builds, for a user ID of a federation, a `FEDERATED_USER_UPSERT` from federated storage, with empty sets when the user has no federated user row, followed by the user's sessions as before; a user ID without a `USER_ENTITY` row that is not of a federation gets a `USER_DELETE` (`R-RSY-1`).
  It no longer calls `session.users().getUserById` for these users, so a resync never calls the federation.

## switchyard-proxy

- The store, the status page, the tracing attributes and the log lines read only `SwitchyardItem.type()` and its clear fields (`R-PRX-41`); `isLogout`, `removes` and the echo use `type`, `userId`, `sessionId`, `offline`, `clientIds` and `clientId`, and `withItems` and the echo copy each item unchanged.
- `GET /q/switchyard/events` shows each item's type, clear fields, nonce and body as received.
  Note from `T-92`: the proxy has no `GET` on `/q/switchyard/events`; `InMemoryEventStoreTest` shows that the store keeps the nonce and body unchanged, and `ItemCipherTest` shows that a sealed item's JSON hides the password hash; `FederatedUsersIT` step 10 checks only the proxy's log, because the unit test makes a heap dump search of the proxy redundant (user decision).
  Note after `T-93`: `SwitchyardItem` holds the nonce and body as `byte[]`, base64 only in JSON, so the proxy queues bytes; ingest rejects a nonce or body that is not base64 as a malformed batch (`D-123`, user decision).
  Note from `T-92`: ingest rejects a batch without `keyId` or with an item without `type`; an item with a well-formed but unknown type passes the proxy, which does not read it, and the peer rejects the batch as not applicable, as for any type it does not know.

## switchyard-e2e

- `D-118` A new module, `switchyard-e2e-providers`, compiled against the baseline Keycloak version with `provided` dependencies, builds a test JAR that the environment copies into both clusters' images next to the time offset provider.
  It holds:
  - `TestFederationProviderFactory` (ID `switchyard-test-federation`): a `UserStorageProvider` without import with `UserLookupProvider`, `CredentialInputValidator` for passwords and `UserRegistrationProvider`, whose users and passwords come from the component's configuration and whose models extend `AbstractUserAdapterFederatedStorage`, so every other field lives in federated storage;
  - an admin realm resource `switchyard-test`, for an administrator with `manage-users`, that sets a user attribute through the user model without an event (scenario step 5), and adds a verifiable credential and an issued credential through `session.users()` by reflection (step 7).
  The test environment adds the component with two users from `realm-test-federation.json` when it imports the realm, because the sandbox's images lack the JAR and Keycloak refuses to import a component without its provider.
  The users' email and names default to values derived from the username until federated storage holds others, so the realm's user profile asks for no update at login.
  Note, from `T-87`: `VerifiableCredentialsIT` creates the client scope for the verifiable credentials with a fixed ID through the admin API on `BLUE` before the clone, rather than in `realm-test.json`, because a `clientScopes` array in a realm import replaces Keycloak's default client scopes; `FederatedUsersIT` needs no scope, because the storage call does not check it and `BLUE` on 26.6.4 skips the items before the apply checks it.
  Why: federated storage does not depend on the provider, so these steps need no directory (`D-49`) and stay independent of LDAP's mappers and edit modes, which `LdapIT` covers (`D-120`); the same JAR provides the writes without events that only an extension can make.
  Alternatives: the LDAP directory of `D-120` for these steps too, which ties them to LDAP's mappers and edit modes and tests the LDAP provider rather than federated storage; OID4VCI issuance in the test, which needs a credential configuration, a wallet client and the issuance protocol for what one storage call does.
  Revisit if the scenario needs a federation feature that the test provider lacks, for example group or role mappers.
- `D-120` A new class, `LdapIT`, in the default build, shows that Switchyard works with Keycloak's LDAP federation against one OpenLDAP directory that both clusters share (`A-48`).
  The environment builds the directory's image from Alpine with OpenLDAP (`alpine.image` in the parent POM, pinned like `postgres.image`) and starts it in parallel with the other containers; its administrator password comes from `Secrets`, and the seed LDIF is generated at runtime with the users' generated passwords (`C-15`).
  The LDAP components live in a realm of their own, `switchyard-ldap`, which `realm-ldap.json` defines with fixed component IDs, explicit attribute mappers because a realm import does not create the default ones, and placeholders for the directory's URL and bind password; `BLUE` imports it next to `realm-test.json`, and the clone carries it to `GREEN`, as for the realm `switchyard`.
  The realm has two LDAP components, in different subtrees:
  - with import off and edit mode `WRITABLE`: a user sets up OTP on `BLUE` with the application-initiated action `CONFIGURE_TOTP`; after `DRAINING_TO_GREEN` and `GREEN` the user logs in on `GREEN` with the LDAP password and an OTP code; a password change on `GREEN` with `UPDATE_PASSWORD` reaches the directory, not the batch, and works on `BLUE` after the rollback; an administrator's removal of the user on `BLUE` deletes it from the directory, and `GREEN` then holds none of its local data, without calling LDAP for it;
  - with import on: a first login on `BLUE`, and after the switch another user's first login on `GREEN`, each queue a batch with the user's `USER_UPSERT` before its `SESSION_SYNC` (`A-51`, both versions).
  Note from `T-85`: the plan first had an administrator grant a role and add a required action to the user without import; Keycloak 26.6.4's LDAP provider refuses both for such a user, even in edit mode `WRITABLE` (`ReadOnlyUserModelDelegate` under `LDAPWritesOnlyUserModelDelegate`), as it refuses attributes that no mapper writes to the directory, so its local data is its credentials other than the password, its consents and its offline sessions; `FederatedUsersIT` covers the other fields with the test-only provider (`D-118`).
  Note from `T-85`: the first login with import on `GREEN` showed that the apply's check of a `USER_UPSERT`'s username and email looked them up through `session.users()`, which asked the directory, imported the user under a new ID and rejected the item; the check now looks only at the local storage, as the rest of `UserWriter` does (`R-APL-3`).
  Why: the test-only provider of `D-118` covers federated storage, but only a real directory shows that Keycloak's LDAP provider, its user models and its import behave with the wrappers as the plan assumes; Alpine's packages need no third-party image.
  Alternatives: `osixia/openldap`, last released in 2021; Bitnami's OpenLDAP image, which moved out of the free catalog in 2025; 389 Directory Server (`quay.io/389ds/dirsrv`), which needs a backend created with `dsconf` after start and starts slower; Keycloak's embedded ApacheDS, which runs in the test JVM and is not reachable as one directory from both clusters' containers; replacing the test-only provider with LDAP in all steps, which ties the federated storage steps to LDAP's mappers and edit modes.
  Why a realm of its own: in the realm `switchyard` every lookup of an unknown username or email and every admin search would query the directory, so every other test would depend on it and on its users' names; a second realm also shows that batches of two realms flow through one queue.
  Alternatives for the realm: the components in the realm `switchyard`, created and removed by `LdapIT` through the admin API, which other tests would see while it runs and which a failed run would leave behind.
  Revisit if the directory's startup shows in the runtime of the full verify, or if a later milestone needs Active Directory specifics.
- `D-121` The sandbox starts the directory of `D-120` too, and its realm `switchyard-ldap`, whose component with import off and edit mode `WRITABLE` the sandbox's directory user logs in through; the realm `switchyard` stays as it is.
  `sandbox.env` gains `LDAP_URL` (the directory on a fixed port on localhost, for `ldapsearch`), `LDAP_BIND_DN`, `LDAP_BIND_PASSWORD`, `LDAP_USERNAME` and `LDAP_PASSWORD`, and `docs/sandbox.md` gains a walkthrough step: log in as the directory user, set up OTP, switch, and log in on `GREEN`.
  Why: users without import are what 2e adds, and a developer can try them only with a federation that keeps the users outside Keycloak; the directory is already built for `LdapIT`.
  Alternatives: the test-only provider of `D-118`, whose users have fixed passwords in the component config and no password change; leaving LDAP out of the sandbox, so trying 2e needs a directory of one's own.
  Note from `T-86`: the directory listens on the public port plus 5 (`8085` by default), the sandbox seeds only its directory user, and `sandbox.env` also gains `LDAP_REALM` and `LDAP_ACCOUNT_URL`, as the realm `switchyard` has `REALM` and `ACCOUNT_URL`; the realm `switchyard-ldap` gets the sandbox's account theme too.
  Revisit if the sandbox's startup time grows noticeably.
- `D-119` A new class, `FederatedUsersIT`, runs scenario steps 1 to 6 and 8 to 11 in the shared environment, and the second half of step 7 there: `GREEN` on 26.8.2 stores the credentials without the feature, and `BLUE` on 26.6.4 applies the items with a `WARN` line.
  The first half of step 7 runs in `VerifiableCredentialsIT` in the `extended` profile, with an environment of its own in which both clusters run the latest version with `--features=oid4vc-vci`, so an administrator's removal through the feature's admin endpoint reaches the peer.
  Why: the shared environment keeps `BLUE` on the baseline for every other test; an environment of its own costs about 40 seconds, which the extended profile can carry and the default build should not.
  Alternatives: restarting `BLUE` on the latest version in the shared environment, which migrates its database one way; testing the apply only with a batch built in the test, which skips the capture on the source.
  Revisit when the baseline reaches 26.7, which moves the whole step into `FederatedUsersIT`.
- `Secrets` generates the encryption key, and the environment passes the same key to both clusters as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY`; the sandbox writes it to `dev/.generated/` like the shared secret (`R-SBX-11`).
  Step 11 restarts `GREEN` with another key and restores it afterwards.
  Note from `T-92`: step 11 posts batches to `GREEN`'s apply endpoint instead, one sealed with another key and one with an item's clear fields swapped, then the untampered batch; it checks the same rejection and `WARN` line without a restart of about 40 seconds.
  Note from `T-92`: the tests build their batches through a helper of their own, `Sealing`, with its own key ID and AES-GCM code, so a fault in the SPI's `ItemCipher` does not cancel out.
  Note from `T-92`: `restartProxy` stops the proxy with `docker stop` first, so Quarkus runs its shutdown and logs the discarded batches that step 10 reads; `KeycloakNode` gains `pause` and `unpause` to hold a batch in the queue.
- The environment sets `capture-check` on both clusters until the removal of the old paths removes it (`D-117`).
- The `extended` profile runs once at the end of this milestone, because the wrappers and the removal of the old paths touch the paths that `MultiNodeIT` and `StatelessIT` cover.

## Documentation

- `docs/sandbox.md`: the directory, its entries in `sandbox.env`, and the walkthrough step for the directory user (`D-121`).
- `docs/operations.md`: users without import, the same federation backend on both clusters (`A-48`), changes that reach the other cluster when Keycloak writes them and heal only through a resync (`D-100`), generating, configuring and rotating the encryption key while Switchyard sleeps with empty queues, a key mismatch as rejected batches with the key ID, and verifiable credentials on an older cluster (`L-25`) (`R-DOC-6`).
- `docs/architecture.md`: the user model proxy, the federated storage wrapper, the detached user model, the encrypted items with their clear fields, and the removed capture paths.
- `docs/threat-model.md`: `TM-1` and `TM-2` narrowed by the encryption, the clear fields that the proxy still reads, the key as a new secret of the extension, the replicated data of users without import, and the test JAR's realm resource as test-only.
- `.spec/known-limitations.md`: `L-24`, `L-8` and `L-18` resolved for users without import, `L-21` narrowed, `L-15` narrowed.

## Requirement → test mapping

| Requirements | Test |
|---|---|
| `R-WIRE-1`, `R-WIRE-2`, `R-WIRE-15`, `R-WIRE-16` | `WireContractTest` (common, unit: round trip of `SwitchyardItem` and `FederatedUserUpsert`, `ClearFields.of` per type, `AssociatedData` independent of JSON field order and of the batch ID, source, time and position) |
| `R-SPI-56` … `R-SPI-58` | `UserProviderProxyTest` (SPI, unit: each listed write, the returned model wrapped alone and in streams and collections, no double wrapping, `equals` and `hashCode`, a throwing write leaves no target, an unlisted provider method logs the startup `WARN`), `UserModelProxyTest` (every non-read captures), `FederatedUsersIT` step 5 |
| `R-SPI-59` | `ApplyIT` (an apply of each user item captures nothing) |
| `R-SPI-60` … `R-SPI-64`, `R-SPI-24` | `FederatedStorageProxyTest` (SPI, unit: each listed write, `UserCredentialStore` methods, the compare-and-swap, `preRemove(realm, user)` as a delete, the other `preRemove` without capture), `CaptureContextTest` (the item chosen by the rows), `FederatedUsersIT` steps 1 to 4 and 8, `LdapIT` |
| `R-SPI-68` … `R-SPI-70`, `R-APL-26`, `R-APL-27` | `VerifiableCredentialsIT` (extended: capture and apply both ways, removal by an administrator and by issued credential ID, an expired issued credential not added, a missing client scope), `FederatedUsersIT` step 7 (the `WARN` on 26.6.4) |
| `R-SPI-28` | `GuardTest` (both groups locked, a held `FederatedUser` row fails the lock), `GuardIT` (a user without import) |
| `R-SPI-1`, `R-SPI-17` … `R-SPI-20`, `R-SPI-22`, `R-SPI-37`, `R-SPI-38`, `R-SPI-42`, `R-SPI-65` | the whole suite with `capture-check` until the old paths are removed, then `FederatedUsersIT` step 6 and the existing `CaptureIT`, `FullFidelityIT` and `CompletenessIT` without the old paths |
| `R-SPI-66`, `R-SPI-67`, `R-APL-22`, `R-APL-23` | `ItemCipherTest` (SPI, unit: round trip, tampered body, nonce, clear field or authenticated data, another key, the key ID), `FederatedUsersIT` steps 10 and 11 |
| `R-PRX-41` | `InMemoryEventStoreTest` (supersede, drop and echo with opaque bodies), `ItemCipherTest` (the sealed item's JSON), `FederatedUsersIT` step 10 (the proxy's log) |
| `R-APL-24`, `R-APL-25`, `R-APL-11` | `FederatedUsersIT` steps 1 to 4 and 8, `LdapIT` (apply and removal without calling LDAP), `ApplyIT` (a missing component) |
| `A-48`, `A-51` | `LdapIT` |
| `R-RSY-1` | `ResyncTest`, `FederatedUsersIT` step 9 |
| `R-CFG-3`, `R-CFG-4`, `R-CFG-8` | `SwitchyardConfigTest` (missing, malformed and short keys), `ItemCipherTest` (no key in messages) |
| `R-SBX-11`, `R-SBX-12` | `SandboxIT` (the LDAP entries in `sandbox.env`, a login of the directory user on `BLUE`) |
| `R-DOC-6` | review of `docs/operations.md`, `docs/architecture.md` and `docs/threat-model.md` |

## Risks

- The user model proxy sits under every user read of Keycloak; a reflective call per method is far below a database round trip (`D-98`), but a cast to a class that `A-46` missed fails at runtime; the full suite and the extended profile run every flow with the proxy.
- The verifiable credential apply writes Keycloak's entities by reflection; a change of their fields in a later version breaks the apply, which the extended profile's `VerifiableCredentialsIT` shows for the latest version, and the startup resolution logs a `WARN` line and treats them as not stored if a setter is missing.
- Removing the old paths loses the healing of a lost change at the next login (`D-100`); the check of `D-117` and the startup `WARN` lines of `D-109` are the safeguards.
- A wrong or missing key stops all replication; the `ERROR` line at startup and the rejected batches with the key ID make it visible on the status page and in the logs.
- The full verify gains `FederatedUsersIT`, `LdapIT` with its directory, and the encryption; the last task reports the runtime against the 5-minute limit.
