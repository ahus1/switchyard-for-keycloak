# 006 Federated users and closing gaps (Milestone 2e)

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [ingestion and nodes](../../capabilities/ingestion-and-nodes.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [wire format](../../capabilities/wire-format.md) capabilities; this spec is history, with the review's decisions.

## Goal

Users of a user federation without import keep their local data across a switch and a rollback, as users with a stored row already do (`L-24`, `D-96`).
Every user change that Keycloak writes through its user provider, its federated storage or their user models reaches the other cluster when Keycloak writes it, with or without events and with or without the user cache (`L-21`, `D-98`).
Because these wrappers see every such write, the SPI sends a user only when it changes, not with every login, refresh or event (`D-100`).
Verifiable credentials, which the OID4VC feature, a preview in 26.8.2, stores for users with and without a stored row, reach the other cluster like the user's other credentials (`D-103`).
The race guard orders the batches of users without import as it does for users with a stored row (`L-18`, `D-99`).
The proxy carries each item's body without being able to read or alter it (`TM-2`, `D-97`).
The ordering, the capture state and the cutover state machine stay as they are.

## Scope

In scope, in the order of delivery (`D-102`, see [Delivery order](#delivery-order)):

1. Capture of every write through the wrapped user provider, and of every write through the user models it returns (`D-98`).
2. Users of a user federation without import: capture through a wrapped `UserFederatedStorageProvider`, their snapshot, apply, removal and resync (`D-96`).
   The end-to-end environment gains a small test-only user storage provider without import on both clusters, because federated storage does not depend on the provider (`D-49`), and one LDAP directory that both clusters share, for a test with Keycloak's LDAP federation in a realm of its own (`D-120`).
   With them, the verifiable credentials of users with and without a stored row, in the Keycloak versions that store them (`D-103`).
3. The race guard's lock on the `FEDERATED_USER` row for these users (`D-99`).
4. Removal of the other user capture paths, once a check in the tests shows that the wrappers miss nothing (`D-100`).
5. End-to-end encryption of each item's body (`D-97`).
6. Documentation of all five.

Out of scope (Milestone 2f, `D-124`, `D-126`):

- User-managed access (UMA) permissions, which Keycloak keeps in the authorization store (`L-26`).
- The proxy enforces the freeze on structural edits (`L-27`, `D-126`).

Out of scope (Milestone 2g, `D-125`):

- Capture metrics per item type, also while asleep, and the size of the batches sent.

Out of scope (Milestone 2h):

- Transient sessions, including the default service-account session, which Keycloak does not store.

Out of scope (Milestone 3):

- The JDBC queue (`C-12`), and answering the SPI before the peer applies a batch (`D-67`).

Out of scope (not scheduled):

- Writes that bypass Keycloak's user provider and federated storage, for example directly to the database (`L-21`).
- Capture at a finer grain than the user, per changed field or relation (`D-101`).
- Compatibility with the wire contract of earlier milestones (`A-39`, `D-70`).

## Terms

The terms of the constitution and of the [001](../001-walking-skeleton/spec.md#terms) … [005](../005-completeness/spec.md#terms) specs apply.
In addition:

- **User without import**: a user of a user federation provider that does not import its users, for example LDAP with import off.
  Keycloak has no row for the user in `USER_ENTITY`, and its ID has the form `f:<component ID>:<external ID>` (`StorageId`).
- **Federated storage**: the `UserFederatedStorageProvider` that Keycloak selects, JPA by default, where Keycloak keeps what the federation provider does not store for a user without import: attributes the provider stores locally, required actions, realm and client role mappings, group memberships, stored credentials, identity provider links, consents and the not-before time.
- **Federated user row**: the user's row in Keycloak's `FEDERATED_USER` table (`FederatedUser`, keyed by the user ID), which federated storage inserts before each write for that user (`A-49`).
- **User model proxy**: the dynamic proxy that the SPI puts around each `UserModel` that the wrapped user provider returns.
- **Verifiable credentials**: the credentials of the OID4VC feature that Keycloak stores for a user since 26.7: the user's verifiable credentials, one per client scope (`UserVerifiableCredentialModel`), and the credentials issued from them (`IssuedVerifiableCredentialModel`), each with its expiry.
- **Clear fields**: the fields of an item that stay readable to the proxy after encryption (`R-WIRE-16`).

## Requirements

Requirements use EARS and continue the numbering of the 001 … 005 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.
A withdrawn requirement no longer applies.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** (restated) THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `sourceVersion`, `keyId` (the ID of the key that encrypted its items' bodies, `R-SPI-66`), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds`, `sessionIds`, `singleUseKeys`, where an absent list means none, and an ordered list `items` (`C-6`, `C-8`, `CA-9`, `D-65`, `D-70`, `D-97`).
- **R-WIRE-2** (restated) THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_DELETE`, `USER_LOGOUT`, `USER_SESSIONS`, `SESSION_SYNC`, `SESSION_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_PUT`, `SINGLE_USE_REMOVE`, `TOKEN_REVOKE`, `STORED_EVENT` or `STORED_ADMIN_EVENT`, its clear fields and an encrypted body (`R-WIRE-16`).
- **R-WIRE-15** THE SYSTEM SHALL carry in a `FEDERATED_USER_UPSERT` the user ID, its federation link, the not-before time, the attributes that federated storage holds, the required actions, the stored credentials in the user's order, the identity provider links, the directly assigned realm and client roles, the group memberships, the consents and the verifiable credentials (`R-SPI-68`), each in the form of `R-SPI-6`, and no username, email or other field that the federation provider supplies.
- **R-WIRE-16** THE SYSTEM SHALL carry each item as its `type`, its clear fields, a `nonce` and a `body`, where `body` is all of the item's fields, its clear fields included, encrypted with AES-256-GCM, and the authenticated data is the batch's `schemaVersion`, `keyId`, `realm` and `sourceVersion` with the item's `type` and clear fields (`D-106`, `D-107`).
  The authenticated data leaves out the batch's `batchId`, `sourceCluster` and `createdAt` and the item's position, because the proxy rebuilds batches by design (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`) and is trusted to order, drop and replay them (`C-8`).
  The clear fields are those the proxy needs to order, hold and drop items and to log each batch it rejects or discards with the resync request that heals it (`R-DLV-9`): the user ID; for a `SESSION_SYNC` and a `SESSION_LOGOUT`, the session ID, the offline flag and, for a `SESSION_SYNC`, the client IDs of its client sessions; for a `GRANT_REVOKE`, the client ID; for single-use records, the key's hash and the expiry; for a `TOKEN_REVOKE`, the token ID and the expiry; for stored events, the event's ID, its type or operation type, and its time.

### Capture through the user provider and its user models (SPI on the source cluster)

- **R-SPI-56** WHEN a Keycloak transaction writes through the wrapped user provider (`R-SPI-47`) a change to a user with a stored row, for example adding the user, an identity provider link, a consent or the not-before time, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`).
  The plan lists the write methods per supported Keycloak version.
- **R-SPI-57** THE SPI SHALL wrap each `UserModel` that the wrapped user provider returns, alone or in a stream or collection, in a user model proxy that implements every interface the returned model implements, including those of its superclasses, and delegates every call to it, so its own implementation runs, its exceptions pass through unchanged, and equality, hash code and every cast to an interface behave as without the proxy (`A-46`).
- **R-SPI-58** WHEN a Keycloak transaction calls a method of a user model proxy that the plan does not list as a read, for example a setter, `setAttribute`, `addRequiredAction`, `grantRole`, `joinGroup` or their removals, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch; a method that a later Keycloak version adds counts as a write until the plan lists it as a read.
- **R-SPI-59** WHILE applying a batch (`C-7`), THE SPI SHALL capture nothing through the wrapped user provider, the user model proxies or the wrapped federated storage.

### Users without import (SPI on the source cluster)

- **R-SPI-60** THE SPI SHALL wrap the federated storage that Keycloak would otherwise select in a dynamic proxy that implements every interface the wrapped provider implements and delegates every call to it, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction` (`A-47`).
- **R-SPI-61** WHEN a Keycloak transaction writes a user's attributes, required actions, role mappings, group memberships, credentials, identity provider links, consents or not-before time to federated storage, or removes one of them, and the write takes effect, THE SPI SHALL add a `FEDERATED_USER_UPSERT` for that user to that transaction's batch; WHERE federated storage offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL capture it only when it returns `true` (`D-61`).
- **R-SPI-62** WHEN a Keycloak transaction calls `preRemove(realm, user)` of federated storage, which Keycloak does when it removes a user without import, THE SPI SHALL add a `USER_DELETE` for that user to that transaction's batch and drop any other item for that user from the batch (`R-SPI-19`).
- **R-SPI-63** THE SPI SHALL capture nothing for the other `preRemove` methods of federated storage, which follow frozen structural edits (`C-14`, `CA-14`).
- **R-SPI-24** (restated) WHEN the user of a capture has no row in `USER_ENTITY`, THE SPI SHALL send a `FEDERATED_USER_UPSERT` for that user if it has a federated user row, and no user item otherwise, because the user then has no local data (`D-99`); it SHALL capture the user's sessions as for any other user.
- **R-SPI-64** WHEN the SPI builds a `FEDERATED_USER_UPSERT`, THE SPI SHALL read every field from the source's federated storage, not through the user federation provider, so building it never calls the federation, for example LDAP.

### Verifiable credentials (SPI on both clusters)

- **R-SPI-68** WHERE the source's Keycloak version stores verifiable credentials, WHEN the SPI builds a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL include the user's verifiable credentials (ID, client scope ID, revision, created and updated dates, user attributes) and the credentials issued from them (ID, verifiable credential ID, client ID, revision, issued and expiry times); WHERE it does not, THE SPI SHALL leave both fields out of the item.
- **R-SPI-69** WHEN a Keycloak transaction adds, updates or removes a user's verifiable credential, or adds or removes an issued credential, through the wrapped user provider or the wrapped federated storage, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` for the credential's user to that transaction's batch, also when the call names only the issued credential's ID; the plan says how the SPI finds that credential's user (`A-52`).
- **R-SPI-70** THE SPI SHALL capture nothing for the removal of expired issued credentials, which each cluster's scheduled task runs on its own.
- **R-APL-26** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` that carries verifiable credentials, THE SPI SHALL make the user's verifiable credentials and issued credentials equal to the item as exact sets with the given IDs, except that it SHALL NOT add an issued credential whose expiry has passed; a client scope that does not exist on the target is a missing reference (`R-APL-7`).
- **R-APL-27** IF an item carries verifiable credentials and the target's Keycloak version does not store them, THEN THE SPI SHALL apply the rest of the item, leave the credentials out, and log one `WARN` line with the user ID and the batch's `sourceVersion`, as for an unknown event type (`R-APL-21`).

### Race guard (SPI on the source cluster)

- **R-SPI-28** (restated) WHEN the transaction that captured a batch has committed, THE SPI SHALL start a new transaction, lock the stored rows of the batch's users, first the rows in `USER_ENTITY` in ID order, then, for users without import, the federated user rows in ID order, and then those of its online and offline sessions in ID order, without waiting (`D-38`), read the users' and sessions' snapshots in that transaction, send the batch, and end the transaction only after the dispatch has completed, failed or timed out (`CA-8`, `D-29`, `D-99`, `D-116`).

### Fewer user capture paths (SPI on the source cluster)

- **R-SPI-1** (restated) WHEN a `LOGIN` or `CODE_TO_TOKEN` event succeeds in any realm, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch, and no user item (`D-100`).
- **R-SPI-19** (restated) WHEN a Keycloak transaction removes a user through the wrapped user provider, or calls `preRemove(realm, user)` of federated storage (`R-SPI-62`), THE SPI SHALL add a `USER_DELETE` for the user ID to that transaction's batch, and drop any other item for that user from the batch.
- **R-SPI-20** (restated) WHEN an administrator signs a user out of all sessions, THE SPI SHALL add a `USER_LOGOUT` for that user to the current transaction's batch; the new not-before time reaches the batch through `R-SPI-56` or `R-SPI-61`.
- **R-SPI-22** (restated) WHEN a grant is revoked, by the user with `REVOKE_GRANT` from the account console or by an administrator who removes a user's consent, THE SPI SHALL add a `GRANT_REVOKE` with the user ID and client ID to the current transaction's batch, with the `online` flag of the 002 spec; the removed consent reaches the batch through `R-SPI-56` or `R-SPI-61`.
- **R-SPI-17**, **R-SPI-18**, **R-SPI-37**, **R-SPI-38**, **R-SPI-40** and **R-SPI-42** (withdrawn): the SPI no longer adds user items for admin events, user events, model events, user cache invalidations or refreshes, no longer wraps the `ClusterProvider`, and no longer logs the `INFO` line of a node without the user cache, whose message about refreshes no longer holds (`D-34`, `D-35`, `D-45`, `D-57`, `D-100`).
- **R-SPI-65** BEFORE the withdrawn paths are removed, THE test suite SHALL run the end-to-end tests with a test-only check that fails when one of those paths would add a user item for a user whose change none of `R-SPI-56`, `R-SPI-58`, `R-SPI-61` and `R-SPI-62` captured in the same transaction; the check is removed with the paths.

### Encryption (SPI on both clusters, proxy)

- **R-SPI-66** WHEN the SPI sends a batch, THE SPI SHALL encrypt each item's body with AES-256-GCM under the configured key, with a fresh random 96-bit nonce per item and the authenticated data of `R-WIRE-16`, and set the batch's `keyId` to the ID of that key.
- **R-SPI-67** THE SPI SHALL derive a key's ID from the key with a one-way function, so the ID names the key without revealing it, and never send the key to the proxy.
- **R-APL-22** WHEN applying a batch, THE SPI SHALL decrypt each item's body with the configured key and check that the decrypted fields match the item's clear fields, before it applies any item.
- **R-APL-23** IF a batch's `keyId` does not name the configured key, or any item fails decryption or authentication, or its decrypted fields do not match its clear fields, THEN THE SPI SHALL apply none of its items, respond with a not-applicable rejection that names the batch's `keyId` and the item, and log one `WARN` line with the batch ID and the `keyId`.
- **R-PRX-41** THE PROXY SHALL order, hold, drop, report and log items using only the batch's header and the items' types and clear fields, and pass each `nonce` and `body` on unchanged.

### Apply (SPI on the target cluster)

- **R-APL-24** WHEN applying a `FEDERATED_USER_UPSERT`, THE SPI SHALL make each field present in the item equal to the item in the target's federated storage, the attributes, required actions, credentials, identity provider links, role mappings, group memberships and consents as exact sets and the credentials in the given order, without calling the user federation provider and without creating a user in `USER_ENTITY`, and evict the user from the user cache before and after (`D-26`).
- **R-APL-25** IF a `FEDERATED_USER_UPSERT` names a user federation provider that does not exist on the target, THEN THE SPI SHALL handle it as a missing reference (`R-APL-7`).
- **R-APL-11** (restated) WHEN applying a `USER_DELETE`, THE SPI SHALL remove the user and with it the user's sessions, for a user without import by removing its data from the target's federated storage without calling the user federation provider, and treat an absent user as success.

### Resync

- **R-RSY-1** (restated) WHEN an administrator with the `manage-users` role of a realm sends `POST /admin/realms/{realm}/switchyard/resync` with a list of user IDs and a list of session IDs with their user IDs, THE SPI SHALL build one batch with the `resync` flag from the current state:
  - for each user with a row in `USER_ENTITY`, a `USER_UPSERT`; for each user without import, a `FEDERATED_USER_UPSERT`, with empty sets if the user has no federated user row; each followed by a `SESSION_SYNC` for each of the user's online and offline sessions and a `USER_SESSIONS` (`D-28`); for any other user, a `USER_DELETE`;
  - for each session, in both its online and offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, preceded by its user's item as above.

### Configuration

- **R-CFG-3** (restated) THE SPI SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the proxy ingestion URL, the shared secret, the dispatch timeout, the maximum number of entries in a resync request, and the encryption key, a base64-encoded 256-bit key; it takes no previous key, because the operator rotates the key while Switchyard sleeps with empty queues, when no batch needs the old key (`D-97`).
- **R-CFG-8** IF the SPI has no encryption key configured, or the configured key is not a base64-encoded 256-bit key, THEN THE SPI SHALL capture nothing, reject every inbound batch, and log an `ERROR` line at startup that names the option, as for a missing secret (`C-11`, `CA-18`).
- **R-CFG-4** (restated) THE SYSTEM SHALL compare shared secrets in constant time, and never write them, the encryption keys, `secretData`, `credentialData`, single-use keys, notes, or the details, IP addresses or representations of stored events to logs, status output or error responses (`C-11`).
- **R-SBX-11** THE sandbox and the end-to-end tests SHALL generate the encryption key at runtime, the sandbox in `dev/.generated/` like the shared secret, and give the same key to both clusters (`C-15`).
- **R-SBX-12** THE sandbox SHALL run the LDAP directory of the end-to-end tests, with the realm `switchyard-ldap` and its user federation without import, and one directory user whose generated password it writes to `dev/.generated/sandbox.env` (`C-15`, `D-121`).

### Documentation

- **R-DOC-6** THE operations guide SHALL describe that users without import keep their local data across a switch and a rollback, that both clusters must reach the same user federation backend (`A-48`), that user changes reach the other cluster when Keycloak writes them and a lost one heals only through a resync, not with the user's next login (`D-100`), how to generate, configure and rotate the encryption key while Switchyard sleeps with empty queues, and how a key mismatch shows as rejected batches; that verifiable credentials reach only a cluster whose Keycloak version stores them (`L-25`); THE architecture guide SHALL describe the wrappers and the user model proxy; THE threat model SHALL update `TM-1` and `TM-2` and the replicated data of users without import.

## Delivery order

1. The user provider writes and the user model proxies (`R-SPI-56` … `R-SPI-59`): they remove most of `L-21`, and the later steps rely on them.
2. Users without import (`R-WIRE-2`, `R-WIRE-15`, `R-SPI-24`, `R-SPI-60` … `R-SPI-64`, `R-APL-24`, `R-APL-25`, `R-APL-11`, `R-RSY-1`), the test user storage provider and the shared LDAP directory in the tests and the sandbox (`R-SBX-12`), then the verifiable credentials (`R-SPI-68` … `R-SPI-70`, `R-APL-26`, `R-APL-27`).
3. The lock on the federated user row (`R-SPI-28`).
4. The check of `R-SPI-65`, then the removal of the other user capture paths (`R-SPI-1`, `R-SPI-19`, `R-SPI-20`, `R-SPI-22`, and the withdrawn requirements).
5. The encryption (`R-WIRE-1`, `R-WIRE-16`, `R-SPI-66`, `R-SPI-67`, `R-APL-22`, `R-APL-23`, `R-PRX-41`, `R-CFG-3`, `R-CFG-4`, `R-CFG-8`, `R-SBX-11`).
6. Documentation (`R-DOC-6`).

Each step leaves a working system, so the milestone can stop after any of them (`D-102`).

## End-to-end scenario

1. With the proxy in mode `BLUE`, a user without import logs in on `BLUE` and sets up OTP; after `DRAINING_TO_GREEN` and `GREEN`, the user logs in on `GREEN` with an OTP code, and after the rollback on `BLUE` again.
2. An administrator adds a required action and removes a role mapping of a user without import on `BLUE`: `GREEN` holds the same required actions and role mappings in its federated storage without a login of the user (`L-24`).
3. A user without import enters a recovery code on `BLUE`: the same code fails on `GREEN`.
4. An administrator changes the label of that user's OTP credential on `BLUE`, which emits no event: `GREEN` shows the new label (`L-8`).
5. Code that changes a user with a stored row through its user model without an event, for example a test extension that sets an attribute, reaches `GREEN` (`L-21`).
6. A login on `BLUE` of a user whose data did not change queues a batch with a `SESSION_SYNC` and no user item.
7. With the OID4VC feature on and both clusters on a version that stores verifiable credentials, a user with a stored row and a user without import each get a verifiable credential and an issued credential on one cluster: both reach the other cluster, and an administrator's removal of one reaches it too; the plan decides how the environment runs both clusters on such a version.
   With `BLUE` on 26.6.4, `GREEN`'s items for these users apply on `BLUE` without the credentials and with a `WARN` line, and `GREEN` keeps the credentials.
8. An administrator deletes a user without import on `BLUE`: `GREEN` holds none of its local data and none of its sessions.
9. A resync of a user without import brings `GREEN`'s local data of that user to `BLUE`'s.
10. A batch queued in the proxy shows no credential material in the proxy's memory or logs, and a graceful shutdown still logs its resync request.
11. With a different key on `GREEN`, its batches are rejected with the `keyId` in a `WARN` line, and none of their items is applied.

## Assumptions

- **A-46** Keycloak casts the user models that the user provider returns only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: the JPA `UserAdapter` implements `UserModel` and `JpaModel<UserEntity>`, and no code casts to it or to `JpaModel`, or checks for them; the casts to `CachedUserModel`, the cache's `UserAdapter` and `LightweightUserAdapter` apply to models that the user provider does not return.
  Extensions of the operator do not cast a user model to `org.keycloak.models.jpa.UserAdapter`.
- **A-47** Keycloak reaches federated storage only through `session.getProvider(UserFederatedStorageProvider.class)`, verified in 26.6.4 and 26.8.2: `DefaultDatastoreProvider.userFederatedStorage`, `UserStorageUtil.userFederatedStorage` (used by `UserStorageManager` and `AbstractUserAdapterFederatedStorage`) and `ExportUtils`; `UserCredentialManager.getStoreForUser` writes the credentials of a user without import there.
- **A-48** The ID of a user without import names the same user on both clusters: it has the form `f:<component ID>:<external ID>`, the clone keeps component IDs (`A-15`), and both clusters reach the same user federation backend, for example the same LDAP directory, which the operator keeps so for the migration window.
- **A-49** `JpaUserFederatedStorageProvider.createIndex` inserts the federated user row before every write to federated storage and not for removals, and Keycloak deletes it only with the user, its provider or its realm, verified in 26.6.4 and 26.8.2 (`D-99`).
- **A-50** The bulk JPQL writes of `JpaUserProvider` and `JpaUserFederatedStorageProvider` that bypass the wrappers' per-user methods, for example `grantToAllUsers` and the `preRemove` methods for realms, roles, clients, groups and components, run only in database migrations or frozen structural edits (`C-14`, `CA-14`); the plan verifies them per supported version.
- **A-51** A first-login import of a federated user and a first broker login add the user through the wrapped user provider before the `LOGIN` event, so the batch carries the user's `USER_UPSERT` before its `SESSION_SYNC`; the plan verifies this per supported version.
- **A-52** In 26.8.2, Keycloak writes verifiable credentials only through the `UserProvider` and `UserVerifiableCredentialFederatedStorage` methods that name the user or the issued credential, and removes expired issued credentials only through `removeExpiredIssuedVerifiableCredentials`; a verifiable credential's client scope is a structural object that the freeze covers (`C-14`); the plan verifies this per supported version.

## Open questions

None.

## Constitution amendments

- **CA-18** `C-6` and `C-11` encrypt each item's body end to end: the SPI without a configured encryption key captures nothing and rejects every inbound batch, as without a secret; the proxy never holds the key and reads only the batch header and the items' clear fields; logs, status output and error messages never contain the key (`D-97`).

## Known limitations

- `L-25`: a cluster on a Keycloak version that does not store verifiable credentials, for example 26.6 after a rollback, receives them in the user's items but does not store them, so a user cannot use them there; the cluster on the newer version keeps them, so they are back after the next switch to it (`R-APL-27`).
- `L-26`: user-managed access (UMA) permissions are not replicated, found while reviewing this spec.

This milestone removes `L-24`, `L-8` and `L-18` for users without import, narrows `L-21` to writes that bypass Keycloak's user provider and federated storage, and narrows `L-15`, `TM-1` and `TM-2` (`D-97`).

## Traceability

| Constitution | Requirements |
|---|---|
| `C-3` | `R-SPI-1`, `R-SPI-19` … `R-SPI-22`, `R-SPI-24`, `R-SPI-28`, `R-SPI-56`, `R-SPI-58`, `R-SPI-60` … `R-SPI-62`, `R-SPI-64`, `R-SPI-68` … `R-SPI-70` |
| `C-4` | `R-SPI-28` |
| `C-6` | `R-WIRE-1`, `R-WIRE-2`, `R-WIRE-15`, `R-WIRE-16`, `R-APL-11`, `R-APL-24`, `R-APL-26`, `R-APL-27` |
| `C-7` | `R-SPI-59` |
| `C-8` | `R-PRX-41` |
| `C-11` | `R-SPI-66`, `R-SPI-67`, `R-APL-22`, `R-APL-23`, `R-CFG-3`, `R-CFG-4`, `R-CFG-8` |
| `C-14` | `R-SPI-63`, `A-48`, `A-50`, `A-52` |
| `C-15` | `R-SPI-65`, `R-SBX-11`, `R-SBX-12` |
