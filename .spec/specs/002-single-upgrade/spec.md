# 002 Correct for one real upgrade (Milestone 2a)

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [ingestion and nodes](../../capabilities/ingestion-and-nodes.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md) and [wire format](../../capabilities/wire-format.md) capabilities; this spec is history, with the review's decisions.

## Goal

Make one real upgrade of a Keycloak deployment, with all its realms, correct for the user data and sessions that real deployments have, with the proxy behind a load balancer and with a way to heal changes that Keycloak could not send.
The proxy and the delivery stay as in Milestone 1, except that delivery orders batches by session as well as by user (`CA-4`); this milestone widens what the SPI captures and applies, and adds the trusted `Forwarded` option and the manual resync (`D-13`, `D-18`).
It also measures the multi-node race, so the effort of Milestone 2b is known before it starts.

## Scope

In scope:

- An option to trust the `Forwarded` or `X-Forwarded-*` headers of an upstream proxy or load balancer.
- Capture of user changes from admin events, from user events beyond login and from Keycloak's model events, and the item `USER_DELETE`.
- Full user fidelity: all credentials in their order, attributes, required actions, federation link, identity provider links, client roles, groups, organization memberships, consents and the user's not-before time.
- Session removals that Milestone 1 misses: an admin removing a session, an admin signing a user out, and revoked grants.
- Offline sessions.
- Manual resync of users and sessions after a batch that Keycloak could not send (`D-13`).
- A spike that measures the multi-node race (see [Spike](#spike-multi-node-race)).
- An operations guide for the new options and the resync.

Out of scope (Milestone 2b, `D-18`):

- Multi-node race guards, invalidation-based dirty tracking, stickiness for protocol steps other than browser authentication flows and code redemption, the per-request hold, the replication of single-use records (`L-12`), and the replication of detached client sessions (`L-9`, `L-11`).
- User changes that produce no event: periodic user federation syncs and changes made by custom extensions without events.
  Until dirty tracking exists, the operator resyncs such users manually (`R-RSY-1`) or avoids these changes during the migration window (`C-14`).

Out of scope (Milestone 2c, `D-18`):

- Diff-based apply, OpenTelemetry tracing, transient and service-account sessions, and mirroring of stored events.

Out of scope (not scheduled):

- Impersonation sessions.
- Brute-force detection state: failure counters and temporary lockouts stay per cluster; only a permanent lockout, which disables the user, is replicated.
- A realm-wide "sign out all sessions", which changes the realm's not-before time, a frozen realm setting (`C-14`).

## Terms

The terms of the constitution and the [001 spec](../001-walking-skeleton/spec.md#terms) apply.
In addition:

- **Trusted proxy**: an upstream proxy or load balancer whose address is in the configured list of trusted proxy addresses.
- **Offline session**: a user session that Keycloak stores with the offline flag, created for an offline token.
  It shares its session ID with the online session it was created from, so a session is identified by its ID and its offline flag.
- **Resync**: a batch that the SPI builds on an administrator's request from the current state of users and sessions, instead of from an event.

## Requirements

Requirements use EARS and continue the numbering of the 001 spec.
Where this spec changes a Milestone 1 requirement, it restates it with the same ID; the restated text replaces the 001 text.

### Wire contract (`switchyard-common`)

- **R-WIRE-1** THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `realm` (realm name), `createdAt` (epoch milliseconds), `userIds` (the IDs of all users its items name), `sessionIds` (the IDs of all sessions its items touch, where an absent list means none) and an ordered list `items` (`C-8`, `CA-4`).
- **R-WIRE-2** THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `USER_DELETE`, `USER_LOGOUT`, `USER_SESSIONS`, `SESSION_SYNC`, `SESSION_LOGOUT` or `GRANT_REVOKE` and a type-specific body.
- **R-WIRE-7** THE SYSTEM SHALL carry an `offline` flag in `SESSION_SYNC` and `SESSION_LOGOUT`, where an absent flag means an online session, so Milestone 1 batches keep their meaning (`C-6`).
- **R-WIRE-8** THE SYSTEM SHALL carry a `resync` flag in the envelope, where an absent flag means a batch captured from events.
- **R-WIRE-9** THE SYSTEM SHALL carry in a `USER_SESSIONS` item the user ID and the IDs of all the user's online sessions and of all the user's offline sessions on the source (`D-28`).

### Capture (SPI on the source cluster)

- **R-SPI-6** WHEN the SPI builds a `USER_UPSERT`, THE SPI SHALL include the user ID, username, email, email-verified flag, first name, last name, enabled flag, creation timestamp, not-before time, federation link, all stored attributes, required actions, all stored credentials in the user's order (ID, type, user label, created date, `secretData`, `credentialData`), identity provider links (alias, user ID, username, stored token), the names of directly assigned realm roles, directly assigned client roles by client ID and role name, group memberships by group path without organization groups, organization memberships by organization alias with the membership type (managed or unmanaged), organization group memberships by organization alias and group path within the organization, and consents by client ID with their granted client scope names.
- **R-SPI-17** WHEN an admin event succeeds that creates, updates or acts on a user, or changes a user's credentials, role mappings, group memberships, organization memberships, organization group memberships, identity provider links or consents, or WHEN Keycloak publishes a model event for a user that joins or leaves a group or an organization, is granted or loses a role, or gains or loses an identity provider link, THE SPI SHALL add a `USER_UPSERT` for that user to the current transaction's batch.
  The plan lists the resource types, resource paths and model events per supported Keycloak version.
  Model events cover changes that the admin event does not name the user of, for example adding an organization member, and changes made without an admin event, for example joining an organization by invitation.
- **R-SPI-18** WHEN one of the user events `REGISTER`, `UPDATE_PROFILE`, `UPDATE_EMAIL`, `VERIFY_EMAIL`, `VERIFY_PROFILE`, `UPDATE_PASSWORD`, `UPDATE_TOTP`, `REMOVE_TOTP`, `UPDATE_CREDENTIAL`, `REMOVE_CREDENTIAL`, `RESET_PASSWORD`, `FEDERATED_IDENTITY_LINK`, `REMOVE_FEDERATED_IDENTITY`, `FEDERATED_IDENTITY_OVERRIDE_LINK`, `IDENTITY_PROVIDER_LINK_ACCOUNT`, `GRANT_CONSENT`, `UPDATE_CONSENT`, `CUSTOM_REQUIRED_ACTION`, `EXECUTE_ACTION_TOKEN` or `USER_DISABLED_BY_PERMANENT_LOCKOUT` succeeds, THE SPI SHALL add a `USER_UPSERT` for the event's user to the current transaction's batch.
  The plan verifies that each event type exists on every supported version, and adds any event type that a version uses for the same changes.
- **R-SPI-19** WHEN a user is deleted, by an admin, with `DELETE_ACCOUNT`, or by Keycloak itself, for example when a managed member is removed from its organization, THE SPI SHALL add a `USER_DELETE` for the user ID to the current transaction's batch, and drop any other item for that user from the batch.
- **R-SPI-20** WHEN an administrator signs a user out of all sessions, THE SPI SHALL add a `USER_UPSERT`, which carries the new not-before time, and a `USER_LOGOUT` for that user to the current transaction's batch.
- **R-SPI-21** WHEN an administrator removes a single user session, online or offline, THE SPI SHALL add a `SESSION_LOGOUT` with that session's ID and offline flag to the current transaction's batch, and the session's user ID if the SPI can find it.
  The admin event names only the session, so the SPI reads the user ID from the session's stored row, which still exists until the commit (`A-20`); with online sessions kept only in memory there is no such row, and the batch is ordered by the session ID alone (`C-8`).
- **R-SPI-22** WHEN a grant is revoked, by the user with `REVOKE_GRANT` from the account console or by an administrator who removes a user's consent, THE SPI SHALL add a `USER_UPSERT` and a `GRANT_REVOKE` with the user ID and client ID to the current transaction's batch.
  The `GRANT_REVOKE` carries an `online` flag when, at the end of the transaction, no online user session of the user has a client session of that client, because Keycloak then also signed the user out of that client.
- **R-SPI-23** WHEN a `CODE_TO_TOKEN` or `REFRESH_TOKEN` event succeeds for an offline token, THE SPI SHALL add a `SESSION_SYNC` with the offline flag for the event's offline session, in addition to what `R-SPI-1` and `R-SPI-2` capture for the online session, and a `SESSION_LOGOUT` for the online session instead if it no longer exists (`A-23`).
- **R-SPI-24** WHEN the user of a capture is linked to a user federation provider and has no local copy in Keycloak's database, THE SPI SHALL not send a `USER_UPSERT` for that user, and SHALL capture its sessions as for any other user.
- **R-SPI-25** WHEN a dispatch fails (`R-SPI-12`), THE SPI SHALL include in its `WARN` line the request body of a resync (`R-RSY-1`) that covers every user and session of the batch, without credential material.
- **R-SPI-26** WHEN a `REVOKE_GRANT` event succeeds for a revoked token, which the event's refresh token ID tells apart from a revoked grant, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`.
- **R-SPI-27** WHEN a `LOGOUT` event with the `revoked_client` detail succeeds, which ends a user's sessions of one application in the account console, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, because the event does not say the form and Keycloak may only have detached the client (`L-10`, `KF-11`).

### Apply (SPI on the target cluster)

- **R-APL-3** WHEN applying a `USER_UPSERT`, THE SPI SHALL create the user with the given ID if absent, otherwise update it, and make each field present in the item equal to the item: the scalar fields, the not-before time and the federation link; the stored attributes and required actions as exact sets; the credentials as an exact set with the given IDs, stored values and order; and the identity provider links, realm role mappings, client role mappings, group memberships, organization memberships with their membership type, organization group memberships and consents as exact sets.
- **R-APL-7** IF an item references a user, realm role, client, client role, group, organization, organization group, client scope, identity provider, user federation provider or realm that does not exist on the target, or a `USER_UPSERT` username or email belongs to a different user ID, THEN THE SPI SHALL roll back the whole batch and respond with a not-applicable rejection that names the item and the missing reference.
- **R-APL-11** WHEN applying a `USER_DELETE`, THE SPI SHALL remove the user and with it the user's sessions, and treat an absent user as success.
- **R-APL-12** WHEN applying a `USER_LOGOUT`, THE SPI SHALL remove all online user sessions of that user and leave offline sessions unchanged, as Keycloak does on the source.
- **R-APL-13** WHEN applying a `SESSION_SYNC` or `SESSION_LOGOUT` with the offline flag, THE SPI SHALL apply `R-APL-4` … `R-APL-6` to the offline session with that ID and leave the online session with the same ID unchanged, and vice versa.
- **R-APL-14** WHEN applying a `GRANT_REVOKE`, THE SPI SHALL remove the client's offline client sessions of that user, and remove the user's offline user sessions that have no client session left, as Keycloak does on the source.
  With the `online` flag, it also removes the client's client sessions from the user's online sessions.
- **R-APL-15** WHEN applying a `USER_SESSIONS`, THE SPI SHALL remove the user's online sessions and offline sessions whose IDs the item does not list in the same form (`D-28`).
- **R-APL-16** WHEN applying a `SESSION_SYNC` of a batch with the `resync` flag, THE SPI SHALL also remove the session's client sessions whose clients the item does not list (`D-28`).

### Manual resync

- **R-RSY-1** WHEN an administrator with the `manage-users` role of a realm sends `POST /admin/realms/{realm}/switchyard/resync` with a list of user IDs and a list of session IDs with their user IDs, THE SPI SHALL build one batch with the `resync` flag from the current state:
  - for each user, a `USER_UPSERT` if the user exists, followed by a `SESSION_SYNC` for each of the user's online and offline sessions and a `USER_SESSIONS` (`D-28`), otherwise a `USER_DELETE`;
  - for each session, in both its online and offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, preceded by its user's `USER_UPSERT`.
- **R-RSY-2** WHEN the SPI has built a resync batch, THE SPI SHALL send it to the proxy's ingestion endpoint under the user locks of `R-SPI-13`, and respond to the administrator with the proxy's outcome; unlike a captured batch, a failed resync dispatch fails the administrator's request.
- **R-RSY-3** WHEN the proxy receives a batch with the `resync` flag, THE PROXY SHALL accept it under `R-ING-1` only while the mode is steady and names the batch's source cluster, and otherwise respond `409` with the reason and store nothing (`D-13`).
- **R-RSY-4** IF a resync request is not authorized, names no users and no sessions, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without building a batch.

### Delivery (proxy)

- **R-DLV-2** WHILE a target cluster is ready, THE PROXY SHALL send its queued batches to the SPI apply endpoint of the batch's realm such that batches sharing a user ID or a session ID are delivered one at a time in increasing `seqId` order, while batches that share neither are delivered concurrently up to the configured concurrency limit (`C-8`).
- **R-DLV-5** IF the delivery fails in any other way, THEN THE PROXY SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID or a session ID with it.
- **R-DLV-9** WHEN the proxy shuts down gracefully, THE PROXY SHALL log, for each batch still queued or being delivered, a `WARN` line with its `seqId`, its source and target cluster, the identifiers of `R-SPI-25` and the request body of a resync (`R-RSY-1`) that covers every user and session of the batch, without credential material.
- **R-DLV-10** IF the batches still queued or being delivered for a target cluster reach the configured maximum size, measured as the bytes of their ingested JSON, THEN THE PROXY SHALL store no further batch for that target, respond `503` with the reason, count each rejected batch as `rejected` for that target in the status, and log one `WARN` line when the target's queue becomes full and one `INFO` line when it accepts batches again; the SPI's line of `R-SPI-25` is the only log line per rejected batch (`D-30`).

### Routing (proxy public listener)

- **R-PRX-1** THE PROXY SHALL reverse-proxy every public request to exactly one cluster chosen by the current mode, preserve the request's method, path, query, body, `Host` header and cookies, and send a `Forwarded` header (RFC 7239) with the `for`, `proto` and `host` parameters of the client.
  The proxy removes any `Forwarded` and `X-Forwarded-*` headers it receives before forwarding.
  The client is the peer of the connection, unless the peer is a trusted proxy (`R-PRX-17`).
- **R-PRX-17** WHEN the peer of a public connection is a trusted proxy, THE PROXY SHALL take the client from the received headers of the configured type (`forwarded` or `xforwarded`):
  - the address is the first `for` or `X-Forwarded-For` value, walking from right to left, that is not a trusted proxy;
  - `proto` and `host` come from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values.
- **R-PRX-18** IF the peer is a trusted proxy and the received headers are missing or malformed, THEN THE PROXY SHALL use the peer as the client, as for an untrusted peer.

### Configuration

- **R-CFG-1** THE PROXY SHALL take as configuration the public and management ports, for each cluster the base URL and the management base URL, the shared secret, the forward timeout, the delivery concurrency limit per target, the token request body limit, the initial mode, the trusted proxy addresses (single addresses and CIDR ranges, none by default), the trusted header type (`forwarded` or `xforwarded`) and the maximum size of the queue per target (`64M` by default).
- **R-CFG-3** THE SPI SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the proxy ingestion URL, the shared secret, the dispatch timeout, and the maximum number of entries in a resync request.

### Documentation

- **R-DOC-1** THE SYSTEM SHALL provide `docs/operations.md`, which describes the operational preconditions (`C-14`), the recommendation to keep online sessions in Keycloak's database (the default), so that removals and their resync requests name the session's user (`R-SPI-21`), the hint on refresh token rotation and what happens with it on (`CA-5`), the cutover procedure, the sizing of the queue (`R-DLV-10`), the replicated credential material and the TLS configuration between the components (`CA-7`), the trusted proxy options, how to find failed dispatches in the logs and resync them, and the open [known limitations](../../known-limitations.md) that users may notice with the Keycloak improvements that would remove them in a later version ([Keycloak follow-ups](../../keycloak-follow-ups.md)).

## Spike: multi-node race

The spike measures how often the multi-node race (the last rule of `C-3`) changes the target's state in practice, so Milestone 2b can be sized and prioritized.
It is a measurement, not a feature, and runs outside the regular build.

- **R-SPK-1** THE SYSTEM SHALL provide an opt-in test setup with two `BLUE` nodes that share one database and form one Keycloak cluster, the proxy, and `GREEN` on a clone.
- **R-SPK-2** WHEN the spike runs, THE SYSTEM SHALL drive concurrent changes to the same user and session on both `BLUE` nodes, at least: profile updates on both nodes, a password change on one node with a profile update on the other, refreshes of one session on both nodes, and a logout on one node with a refresh on the other.
- **R-SPK-3** WHEN the queue has drained after a run, THE SYSTEM SHALL compare each touched user and session on `BLUE` and `GREEN`, and report per scenario the number of runs, the number of differences, and their kinds.
- **R-SPK-4** THE SYSTEM SHALL record the results, the setup and the conclusion for Milestone 2b in a report under `docs/`, and, after the user's review, the conclusion as a decision in `.spec/decisions.md`.
- **R-SPK-5** THE SYSTEM SHALL evaluate in the report whether the following candidate guard removes the measured differences, by running the scenarios of `R-SPK-2` with a prototype of it.

Candidate guard for Milestone 2b, to be confirmed or replaced by the spike: a best-effort lock on the user's row, if it exists, while the batch is sent.

- After the commit, the SPI starts a separate transaction that writes nothing, locks the user's row with `SELECT … FOR UPDATE NOWAIT`, reads the snapshots, sends the batch, and only then ends the transaction.
  A user without a local copy (`R-SPI-24`) has no row; the SPI locks its session rows instead.
- The proxy then receives the batches for a user in lock order, and each snapshot includes every earlier commit, without a version column or a lease in the proxy.
- Removals that the request made (`USER_DELETE`, `SESSION_LOGOUT`) are sent as captured; their rows are gone, and Keycloak's delete waited for any lock on them before it committed.
  Any other item whose row is gone is skipped, because a concurrent removal reports it.
- `NOWAIT` fails at once on a held lock, so nodes never wait on each other and cannot deadlock; the SPI retries with backoff and jitter within the dispatch timeout, and then sends without the lock and logs the `WARN` line of `R-SPI-25`.
- An item sent without the lock carries an `updateOnly` flag on the wire, and the target applies it only to an existing user or session and skips it otherwise, so a late item never re-creates a removed entity.
  An absent flag keeps the meaning of Milestone 1 and 2a, which create a missing entity (`C-6`).
- The lock uses the database, because Keycloak's own deletes already wait for it; a replacement, for example an entry in the replicated `work` cache, is unlikely, so the SPI keeps the lock code in one place instead of adding an interface for it.
  Such a replacement would not block Keycloak's deletes, so captured removals would have to take it too.
- It needs an amendment of `C-3`, because the batch is sent inside a transaction; that transaction writes nothing, so no uncommitted data is shipped.

## End-to-end scenario

A Testcontainers test (`R-E2E-3`) runs in the shared environment of Milestone 1 (`D-12`), with `GREEN` ready and the mode `BLUE`.
After each step, once the queue has drained, it checks that `GREEN`'s admin API shows the same state as `BLUE`'s for that user.

1. Through the proxy, create a user with the admin API: a password, an OTP credential, an attribute, a required action, a realm role, a client role, a group, an identity provider link, and a membership in an organization and in one of its groups.
2. Log the user in through the proxy, completing the required action, with a client that requests `offline_access` and requires consent.
   `GREEN` shows the online session, the offline session and the consent.
3. Through the account REST API, update the profile and remove the OTP credential.
4. Switch to `GREEN` through `DRAINING_TO_GREEN`, and refresh the offline token through the proxy.
   It succeeds with the same `sid`, and `BLUE` shows the offline session's later refresh time.
5. Revoke the grant through the account REST API.
   `BLUE` no longer shows the offline session or the consent.
6. Sign the user out with the admin API.
   `BLUE` no longer shows the online session.
7. Switch back to `BLUE` through `DRAINING_TO_BLUE`, and delete the user with the admin API.
   `GREEN` no longer shows the user.

A second test (`R-E2E-4`) covers the resync.
It makes one dispatch of a profile update fail, for example by pausing the proxy container, takes the resync request body from `BLUE`'s log, sends it through the proxy with the admin API, and checks that `GREEN` shows the update.
It also gives `GREEN` what a lost sign-out and a lost consent revocation with the `online` flag leave behind, an online and an offline session that `BLUE` does not have and a client session that `BLUE`'s session does not have, resyncs the user, and checks that `GREEN` no longer shows them.
It also checks that the proxy rejects a resync while draining, and one whose source is not the active cluster.

## Assumptions

- **A-12** Admin events reach the event listeners of the administered realm whether or not the realm stores admin events (`AdminEventBuilder.send` in 26.8.2), and they run in the request's transaction, so `C-3` holds for them as for user events (`A-3`).
- **A-13** An administrator signing a user out removes the user's online sessions with `backchannelLogout`, which emits no `LOGOUT` event (`UserResource.logout` in 26.8.2); only the admin event names the user, so `R-SPI-20` sends one `USER_LOGOUT` instead of a `SESSION_LOGOUT` per session.
- **A-14** Keycloak creates an offline session with the ID of the online session it comes from (`PersistentUserSessionProvider.createOfflineUserSession` in 26.8.2).
- **A-15** The clone keeps component IDs, so a federation link names the same user federation provider on both clusters.
- **A-16** A stored identity provider token is credential material: it is copied like `secretData` and never logged (`R-CFG-4`).
- **A-17** An administrator reaches the resync endpoint through the proxy, which routes it to the active cluster; that is the cluster that logged the failed dispatch, as long as no switch happened since (`R-RSY-3`).
- **A-18** Keycloak stores an organization membership as a membership of the organization's internal group, with the membership type as metadata, and organization groups are groups of the organization type (`JpaOrganizationProvider` in 26.8.2).
  Administrators change memberships through the organization API, which emits the admin events `ORGANIZATION_MEMBERSHIP` and `ORGANIZATION_GROUP_MEMBERSHIP` (26.6.4 and 26.8.2).
  Every membership change, also by invitation or through an organization's identity provider, publishes a model event, so `R-SPI-17` captures it.
- **A-19** The configuration of organizations does not change during a migration window (`C-14`, `CA-3`): the organizations themselves, their settings, domains, identity provider links and groups.
  Memberships in organizations and in their groups are user data and change freely; this milestone replicates them.
- **A-20** Keycloak removes a session in the transaction's change log and writes the removal to the cache and the database only at the commit, while admin event listeners run before the commit (`PersistentSessionsChangelogBasedTransaction` and `RealmAdminResource.deleteSession` in 26.6.4 and 26.8.2).
  The session's stored row is readable with `UserSessionPersisterProvider.loadUserSession` until the commit; the end-to-end test verifies this.
- **A-21** Keycloak publishes model events synchronously in the request's transaction (`KeycloakSessionFactory.publish`), so `C-3` holds for them as for user events.
- **A-22** Some user changes have no event that names them; [Keycloak follow-ups](../../keycloak-follow-ups.md) lists them with the improvements that would let the SPI capture them.
- **A-23** When a login was made only to get an offline token, Keycloak removes the online session in the same code exchange, and the `CODE_TO_TOKEN` event does not say so (`FIRST_OFFLINE_ACCESS` in `OAuth2GrantTypeBase` in 26.6.4 and 26.8.2, `KF-10`).
  The `LOGIN` event's batch has already created the online session on the target, so the code exchange's batch removes it again (`R-SPI-23`).

## Known limitations

This spec introduced `L-5` … `L-12`; their current status is in the [known limitations](../../known-limitations.md).

## Traceability

| Constitution | Requirements |
|---|---|
| `C-3` | `R-SPI-17` … `R-SPI-23`, `R-SPI-26`, `R-SPI-27`, `R-RSY-2` |
| `C-4` | `R-SPI-19`, `R-RSY-1` |
| `C-5` | `R-SPI-25`, `R-DLV-9`, `R-DLV-10` |
| `C-6` | `R-WIRE-2`, `R-SPI-22`, `R-WIRE-7`, `R-WIRE-8`, `R-WIRE-9`, `R-SPI-6`, `R-APL-3`, `R-APL-7`, `R-APL-11` … `R-APL-16` |
| `C-7` | `R-APL-11` … `R-APL-16`, which apply under `R-APL-1` with `MIRROR_INBOUND_APPLY` set |
| `C-8` | `R-WIRE-1`, `R-DLV-2`, `R-DLV-5`, `R-SPI-21` |
| `C-9` | `R-E2E-3` steps 4–7 |
| `C-10` | `R-RSY-3` |
| `C-11` | `R-RSY-1`, `R-RSY-4`, `R-PRX-1`, `R-PRX-17`, `R-PRX-18` |
| `C-14` | `R-DOC-1` |
| `C-15` | `R-E2E-3`, `R-E2E-4`, `R-SPK-1` … `R-SPK-3`, `R-SPK-5` |
