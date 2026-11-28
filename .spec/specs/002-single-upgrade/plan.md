# 002 Correct for one real upgrade: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [001 plan](../001-walking-skeleton/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-19` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked in the Keycloak source of 26.6.4 and 26.8.2; facts marked "spike" are proven by the first task before anything depends on them.

## Versions

Unchanged from the 001 plan (`D-1`): `BLUE` 26.6.4, `GREEN` 26.8.2, SPI compiled against 26.6.4, Quarkus 3.40.1.2.
Verified differences across the range that touch this milestone:

- `OrganizationProvider.updateMembershipType` exists only in 26.8; the apply path does not use it (`D-24`).
- `UserConsentManager.revokeConsentToClient` additionally calls `onConsentRevoked` of the login protocols in 26.8; this has no effect on stored state.
- `TokenManager.dettachClientSession` (26.6) was renamed to `detachClientSession` (26.8); the SPI uses `AuthenticatedClientSessionModel.detachFromUserSession`, which exists in both.
- The `EventType` enums are identical; every event type of `R-SPI-18`, and `DELETE_ACCOUNT` and `REVOKE_GRANT`, exists in both.

## switchyard-common

- `SwitchyardBatch` gains `sessionIds` (`R-WIRE-1`); Jackson reads an absent list as `null`, which the proxy treats as empty (`C-6`).
- New items: `UserDelete(userId)`, `UserLogout(userId)`, `GrantRevoke(userId, clientId, online)`.
- `SessionSync` and `SessionLogout` gain `offline` (`R-WIRE-7`); `SessionLogout.userId` may be `null` (`R-SPI-21`).
- The envelope gains `resync` (`R-WIRE-8`).
- The new item `USER_SESSIONS` lists a user's online and offline session IDs (`R-WIRE-9`); only resync batches carry it.
- `UserUpsert` gains the fields of `R-SPI-6`, each nullable, with records for the nested values: `CredentialSnapshot`, `IdentityProviderLink`, `OrganizationMembership`, `OrganizationGroupMembership`, `ConsentSnapshot`.
  Client roles are a map from client ID to role names.
- **D-19** `UserUpsert.credentials` replaces the Milestone 1 field `password`, which is removed together with `PasswordCredential`.
  Why: a password is one credential among others, and a separate field would need rules for which of the two wins; Milestone 1 was never released, so no queued batch carries the old field.
- Every field of a `UserUpsert` is applied only when present (`R-APL-3`), so a later version can add fields without breaking an older target.

## switchyard-spi

### Configuration

- New option `--spi-events-listener--switchyard--resync-max-entries`, default `100` (`R-CFG-3`, `R-RSY-4`).

### Capture triggers

The SPI captures from three sources, each recording targets in the `CaptureContext` of the `KeycloakSession` that carries the change, as in Milestone 1 (`C-3`).
All three ignore the session while `MIRROR_INBOUND_APPLY` is set (`C-7`).

- **D-20** User events and admin events come through the event listener (`onEvent(Event)`, `onEvent(AdminEvent, boolean)`); model events come through a `ProviderEventListener` that the event listener factory registers with `KeycloakSessionFactory.register` in `postInit`.
  Verified: `publish` delivers model events synchronously in the publishing transaction, and each event carries its `KeycloakSession` (`A-21`).
  Why: model events fire on every path that changes a membership, a role mapping, an identity provider link or removes a user, also without an admin event, for example joining an organization by invitation or removing a managed organization member (`R-SPI-17`, `R-SPI-19`).
  Admin events stay necessary, because no model event exists for user creation, attributes, credentials or consents (`KF-8`).
  Alternatives: admin events only (misses the cases above); a custom `UserProvider` wrapper (replaces Keycloak's provider and is far more invasive).

Triggers per item (verified in 26.6.4 and 26.8.2; admin paths are relative to `/admin/realms/{realm}/`):

| Source | Trigger | Target |
|---|---|---|
| User event | `R-SPI-18` types, success | user of the event |
| User event | `DELETE_ACCOUNT` | `USER_DELETE` |
| User event | `REVOKE_GRANT` without `refresh_token_id` | user, `GRANT_REVOKE` for `revoked_client` |
| User event | `REVOKE_GRANT` with `refresh_token_id` | the event's session, both forms (`R-SPI-26`) |
| User event | `LOGOUT` with `revoked_client` | the event's session, both forms (`R-SPI-27`) |
| User event | `CODE_TO_TOKEN`, `REFRESH_TOKEN` with `refresh_token_type` `Offline` | offline session in addition to the online one, which becomes a `SESSION_LOGOUT` if Keycloak removed it (`R-SPI-23`, `A-23`) |
| Admin event | `USER` `CREATE`, `UPDATE`, `ACTION` on `users/{id}` and below | user `{id}` |
| Admin event | `USER` `DELETE` on `users/{id}` | `USER_DELETE` |
| Admin event | `USER` `ACTION` on `users/{id}/logout` | user, `USER_LOGOUT` (`R-SPI-20`) |
| Admin event | `USER` `ACTION` on `users/{id}/consents/{clientId}` | user, `GRANT_REVOKE` (`R-SPI-22`) |
| Admin event | `GROUP_MEMBERSHIP`, `REALM_ROLE_MAPPING`, `CLIENT_ROLE_MAPPING` on `users/{id}/…` | user `{id}`; paths of groups are ignored |
| Admin event | `USER_SESSION` `DELETE` on `sessions/{id}` with `{"offline":…}` | `SESSION_LOGOUT` (`R-SPI-21`) |
| Model event | `GroupMemberJoinEvent`, `GroupMemberLeaveEvent`, `RoleGrantedEvent`, `RoleRevokedEvent`, `FederatedIdentityCreatedEvent`, `FederatedIdentityRemovedEvent`, `OrganizationMemberJoinEvent`, `OrganizationMemberLeaveEvent` | user of the event |
| Model event | `UserPreRemovedEvent` | `USER_DELETE` |

- The admin event's `resourcePath` has no query (verified), so the triggers match on path segments.
- Admin events that name only usernames, such as adding an organization member, are covered by the model events (`KF-2`).
- Changing a credential's label or position emits nothing (`L-8`, `KF-4`).

### Snapshot

`SnapshotReader.user` reads the full `R-SPI-6` snapshot inside the prepare hook:

- Attributes: `getAttributes()` without `username`, `email`, `firstName` and `lastName`, which are separate fields.
- Credentials: `credentialManager().getStoredCredentialsStream()`, which returns them in the user's order.
- Identity provider links: `users().getFederatedIdentitiesStream`, including the stored token (`A-16`).
- Realm and client roles: `getRoleMappingsStream()`, split by container.
- Groups: `getGroupsStream()` without groups whose `getType()` is `ORGANIZATION`, as paths from `ModelToRepresentation.buildGroupPath`.
- Organizations: `OrganizationProvider.getByMember(user)` with `isManagedMember` for the type, and `getOrganizationGroupsByMember` with the path relative to the organization.
- Consents: `users().getConsentsStream` with client IDs and client scope names.
- Not-before: `users().getNotBeforeOfUser`.
- A user without a local copy (`R-SPI-24`) is detected with `UserStoragePrivateUtil.userLocalStorage(session).getUserById` returning `null` (verified); the SPI skips its `USER_UPSERT`.
- `R-SPI-25`'s `WARN` line and `BatchSummary` keep logging identifiers only, never credentials or tokens (`R-CFG-4`).
  `BatchSummary` lives in `switchyard-common`, so the proxy's shutdown lines (`R-DLV-9`) have the same form; each side serializes the resync body with its own Jackson, as `C-1` allows only annotations in `switchyard-common`.

### Removals and revocations

- `USER_DELETE` drops every other item of that user from the batch (`R-SPI-19`); `UserPreRemovedEvent` arrives during the delete, so the prepare hook sees the deletion before it reads snapshots.
- The trigger is `UserPreRemovedEvent`, not `UserRemovedEvent`: `UserStorageManager.removeUser` publishes the former on every removal, while only `UserManager` publishes the latter, and removing a managed organization member calls `session.users().removeUser` directly (`JpaOrganizationProvider.removeMember` in 26.6.4 and 26.8.2; found in T-25).
- **D-21** `R-SPI-21` resolves the user ID with `UserSessionPersisterProvider.loadUserSession(realm, id, offline)` in `onEvent`, before the commit, and leaves it `null` when the row is absent.
  Verified: the removal is in the transaction's change log until the commit (`A-20`); the end-to-end test checks it on both versions.
  The batch declares the session ID in `sessionIds` in every case (`C-8`, `CA-4`).
  Why: the stored row is the only place that still knows the user; the cache entry is equally intact but internal to the Infinispan provider.
  Revisit if Keycloak adds the user ID to the event (`KF-1`).
- `GRANT_REVOKE`'s `online` flag is computed in the prepare hook: no online user session of the user has a client session of that client (`R-SPI-22`).
  Verified: `backchannelLogoutUserFromClient` detaches the client sessions in the same transaction, so the check sees its result.
- Every batch fills `sessionIds` with the session IDs of its `SESSION_SYNC` and `SESSION_LOGOUT` items.

### Apply

All paths use model APIs, never `EventBuilder` (`R-APL-10`), under `MIRROR_INBOUND_APPLY` (`C-7`).

- `USER_UPSERT` (`R-APL-3`), field by field where present:
  - scalars, not-before (`setNotBeforeForUser`), federation link, required actions and attributes as exact sets;
  - credentials: remove the IDs not in the item, `updateStoredCredential` for existing IDs, `createStoredCredential` with the item's ID and created date for new ones (verified: the JPA store keeps both), then `moveStoredCredentialTo` in item order;
  - identity provider links, realm and client roles, groups, organization groups and consents by diff against the target's exact set;
  - a missing role, client, group, organization, client scope or identity provider is not applicable (`R-APL-7`).
- **D-22** Consents are applied with `addConsent`, `updateConsent` and `revokeConsentForClient`; the target sets their created and last updated times itself (verified: the JPA store ignores the model's times).
  The end-to-end comparison therefore compares consents by client and client scopes only.
  Why: the times are informational and no token check reads them; writing them would need direct JPA access.
- `USER_DELETE` (`R-APL-11`): `new UserManager(session).removeUser`, which also removes the user's sessions through Keycloak's own listeners.
- `USER_LOGOUT` (`R-APL-12`): `removeUserSession` for each online session; no backchannel calls, because the source already made them.
- `SESSION_SYNC` and `SESSION_LOGOUT` with `offline` (`R-APL-13`): the offline form uses `getOfflineUserSession`, and a new offline session is written with `createUserSession(model, true)` and its client sessions with `createClientSession(model, true)` of the persister, as `D-7` does for online sessions (verified by T-20 on both versions).
  A client session added later to an existing offline session uses `createOfflineClientSession`.
- `USER_SESSIONS` (`R-APL-15`): `removeUserSession` and `removeOfflineUserSession` for each of the user's sessions the item does not list, after the batch's `SESSION_SYNC` items created the listed ones.
- `SESSION_SYNC` of a resync batch (`R-APL-16`): `detachFromUserSession()` on each client session whose client the item does not list.
- `GRANT_REVOKE` (`R-APL-14`): `new UserSessionManager(session).revokeOfflineToken(user, client)`; with `online`, `detachFromUserSession()` on the client's client session of each online session.
- **D-26** `UserWriter` reads and writes the user in Keycloak's local storage (`UserStoragePrivateUtil.userLocalStorage`) and evicts it from the `UserCache` before and after, with the old and the new username and email.
  Why: the item carries the stored state, so it must reach the database rows, not a federation provider or a cached adapter; a cached adapter would keep the old values, and the old username and email would still resolve.
  Alternatives: `session.users()` (goes through the cache and the federation providers).
- **D-23** The target never sends backchannel logout requests while applying.
  Why: the source cluster already notified the clients, and the clients' back-channel URLs are the same for both clusters.

### Organization memberships

- **D-24** A membership is added with `addMember` or `addManagedMember` and removed with `removeMember` only for an unmanaged member; a change of type leaves and rejoins the organization's internal group with `MembershipMetadata` of the new type, which is how both versions store it (`A-18`).
  Why: `removeMember` deletes a managed member (verified), and `updateMembershipType` exists only in 26.8; the source sends a `USER_DELETE` when it deletes a managed member, so the target never needs to remove one.
  Revisit when the oldest supported version has `updateMembershipType`.

### Resync endpoint

- `SwitchyardAdminResourceProviderFactory`, an `AdminRealmResourceProvider` with ID `switchyard`, serves `POST /admin/realms/{realm}/switchyard/resync` (verified in both versions).
- It checks `auth.users().requireManage()`, validates the request (`R-RSY-4`), takes the user locks (`R-RSY-2`), reads the state as `R-RSY-1` describes, and sends the batch with `resync: true` synchronously, returning the proxy's status and body.
- Request: `{"users":["…"],"sessions":[{"id":"…","userId":"…"}]}`; the `WARN` line of `R-SPI-25` prints exactly this body.

## switchyard-proxy

- Ingestion accepts an absent or empty `sessionIds` and rejects one that contains `null`.
- **D-25** `InMemoryEventStore` orders on keys `u:<userId>` and `s:<sessionId>`, so the ordering rules apply to the union of both lists unchanged (`R-DLV-2`, `R-DLV-5`).
  Why: the prefixes keep the two ID spaces apart without assuming that user and session IDs never collide.
- Resync: ingestion returns `409` with a reason unless the mode is `BLUE` or `GREEN` and names the batch's source cluster (`R-RSY-3`).
- Trusted proxies (`R-PRX-17`, `R-PRX-18`, `R-CFG-1`):
  - `switchyard.trusted-proxies` (list of addresses and CIDR ranges, empty by default) and `switchyard.trusted-proxy-headers` (`forwarded` or `xforwarded`, default `forwarded`);
  - `TrustedProxies` parses IPv4 and IPv6 ranges into address bytes and a prefix length, without a library;
  - a small parser reads `Forwarded` elements (RFC 7239, quoted values, IPv6 in brackets, ports) and the `X-Forwarded-*` lists, and falls back to the peer on any malformed value.

## switchyard-e2e

- The test realm adds: organizations enabled with one organization and one organization group, a realm role, a client role, a top-level group, an OIDC identity provider that is never used for login, OTP as an optional credential, and a confidential client that requires consent and allows `offline_access`.
- The steps of `R-E2E-3` run in a new class `FullFidelityIT`, on a fresh clone and `GREEN` like `EndToEndIT` (`D-12`); since Milestone 2e, it sets the realm's profile policy on both clusters and runs on the shared `GREEN`.
- The state comparison reads both clusters' admin API: the user representation, credentials (ID, type, label, created date, order), role mappings, groups, organizations with membership type, identity provider links, consents (`D-22`), and sessions with their offline flag.
- OTP codes are computed in the test from the credential's secret, read from the OTP setup page.
- `ResyncIT` covers `R-E2E-4`, reading the resync body from `BLUE`'s container log.
- The proxy on the shared environment gets no trusted proxies; `RoutingTest` covers `R-PRX-17` and `R-PRX-18` with Vert.x stubs.

## Spike setup

- A Maven profile `spike` runs `MultiNodeRaceSpike` in `switchyard-e2e`; the regular build skips it.
- Two `BLUE` nodes of 26.8.2 share one PostgreSQL database and form one cluster with Keycloak's default `jdbc-ping` discovery; both dispatch to the proxy, and `GREEN` runs on a clone.
- The spike sends each scenario's requests straight to the two nodes, so it controls which node handles which request; the proxy's routing, which names one base URL per cluster, is not involved.
  Why 26.8.2 for both nodes: the race is a property of one cluster, so the version pair does not matter.
- Each scenario of `R-SPK-2` runs a configurable number of times with requests released together by a latch; after the queue drains, the comparison of `R-E2E-3` runs per touched user and session (`R-SPK-3`).
- A second run enables a prototype of the candidate guard behind a system property of the SPI, which never ships enabled (`R-SPK-5`).
- The report goes to `docs/spike-multi-node-race.md` (`R-SPK-4`).

## Documentation

`docs/operations.md` (`R-DOC-1`): preconditions (`C-14`), the recommendation to keep online sessions in the database (the default), the hint on refresh token rotation with its trade-off (`CA-5`), the cutover procedure with the sandbox scripts' calls, the trusted proxy options with an example, finding a failed dispatch's `WARN` line and sending its resync with `curl`, and the open entries of the [known limitations](../../known-limitations.md) in the operator's words, each with the Keycloak follow-up that would remove it.

## Requirement → test mapping

| Requirements | Test |
|---|---|
| `R-WIRE-1`, `R-WIRE-2`, `R-WIRE-7` … `R-WIRE-9` | `WireContractTest` (common, unit) |
| `R-SPI-6`, `R-SPI-17`, `R-SPI-18` | `FullFidelityIT` and `CaptureIT` (one change per trigger row) |
| `R-SPI-19` … `R-SPI-23`, `R-SPI-26`, `R-SPI-27` | `FullFidelityIT` steps 4–7 and `CaptureIT` |
| `R-SPI-21` without a stored row | `CaptureContextTest` (spi, unit) |
| `R-SPI-24` | `CaptureContextTest` (spi, unit) |
| `R-SPI-25`, `R-RSY-1` … `R-RSY-4` | `ResyncIT`, `IngestionTest` for `R-RSY-3` |
| `R-APL-15`, `R-APL-16` | `ResyncIT` |
| `R-APL-3`, `R-APL-7`, `R-APL-11` … `R-APL-14` | `ApplyIT` (one batch per item type and per not-applicable reference) |
| `R-DLV-2`, `R-DLV-5` | `InMemoryEventStoreTest`, `DeliveryTest` with shared session IDs |
| `R-DLV-9` | `ShutdownReportTest` (proxy, unit) |
| `R-DLV-10` | `InMemoryEventStoreTest`, `DeliveryTest` (proxy, unit) |
| `R-PRX-1`, `R-PRX-17`, `R-PRX-18`, `R-CFG-1` | `RoutingTest`, `TrustedProxiesTest`, `ForwardedParserTest` |
| `R-CFG-3` | `SwitchyardConfigTest` |
| `R-E2E-3`, `R-E2E-4` | `FullFidelityIT`, `ResyncIT` |
| `R-SPK-1` … `R-SPK-5` | `MultiNodeRaceSpike` and the report |
| `R-DOC-1` | review of `docs/operations.md` |

## Risks

- **Offline session writes (verified)**: `OfflineSessionSpikeIT` (T-20) showed on both versions that `D-7`'s persister path keeps an offline session's ID, start times and client session timestamps, and that the source's offline token refreshes on the target.
- **Admin event paths**: the triggers match on resource paths, which Keycloak may change; `CaptureIT` covers each row on both versions.
- **Model events from extensions**: an extension that changes users without these events is not captured (out of scope until 2b).
- **Test duration**: `FullFidelityIT` adds a fresh `GREEN` (about 14 seconds), no longer since Milestone 2e; the spike runs only on demand.
