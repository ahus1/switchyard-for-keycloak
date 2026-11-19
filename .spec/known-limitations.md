# Known limitations

The current list of limitations across all milestones, grouped by whom they affect.
IDs are never reused; removed limitations are listed at the end, with what removed them.
Requirement and assumption IDs refer to the spec named in the entry's source.
Improvements to Keycloak that would remove a limitation are in [Keycloak follow-ups](keycloak-follow-ups.md).
`docs/operations.md` describes the open ones in the operator's words (`R-DOC-1`).

Each entry's status says:

- whether it is accepted, which means Switchyard keeps it by design, or not accepted, which means it is to be removed;
- whether a milestone is planned to remove it, and which one.

Goal: when Milestone 2 ends, no limitation that weakens Keycloak's security guarantees is open.
An entry in that group that no Milestone 2 stage plans to remove needs a decision.

## Security guarantees

A revocation, sign-out or disabled account that holds on one cluster does not hold on the other, or a single-use item can be used again.

- **L-17** A single-use record of a batch that the SPI or the proxy could not deliver is not resynced: its key can be a bearer secret, for example a device code, so the logs carry only its hash, and the store cannot find a record by its hash (`D-36`).
  Until the record's short lifespan ends, the other cluster accepts the record's token, code or proof once more, or lacks a device authorization or pushed request that the record held (`R-SPI-25`).
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-24** A user of a user federation without import, for example LDAP with import off, has no row in Keycloak's user table, so the SPI sends no `USER_UPSERT` for that user and replicates only the user's sessions (`R-SPI-24` of the 002 spec).
  Keycloak keeps what the federation does not store in `UserFederatedStorageProvider`, and none of it reaches the other cluster, with or without an event and with or without the user cache: stored credentials such as OTP, recovery codes and WebAuthn, including a used HOTP or recovery code and a removed credential; required actions; realm and client role mappings; group memberships; identity provider links; consents; the not-before time of an administrator's sign-out of all the user's sessions; verifiable credentials; and attributes that the provider stores locally.
  So a removed credential, role, group membership or consent, or a sign-out of all sessions, holds only on the cluster where it happened, and a used one-time code works once more on the other cluster.
  Covering these users needs a snapshot and an apply through `UserFederatedStorageProvider`, and the same dynamic proxy around it for credential writes without events; their batches take the locks of `D-99` (`L-18`).
  - Source: [005 spec](specs/005-completeness/spec.md); status: not accepted; planned for Milestone 2e (`D-96`).
- **L-18** The row lock orders guarded batches, also those of one node, but an unguarded batch (`R-SPI-29`, `R-SPI-31`), mainly one for a user of a user federation without import, has no lock.
  So it can deliver an older snapshot after a newer one, including a session snapshot after the session's logout, whether the other batch comes from the same node or another.
  A batch whose lock wait timed out logs the `WARN` line of `R-SPI-31` with the resync request body that heals it.
  A batch without stored rows (`R-SPI-29`) is expected for these users, so it logs only at `DEBUG`; the operator resyncs a user that two nodes changed at the same moment.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: not accepted; planned for Milestone 2e, the user's `FEDERATED_USER` row as the lock for users without a stored row (`D-99`); a batch whose lock wait timed out then remains an error that its `WARN` line and a resync heal, not a limitation.
- **L-21** Without Keycloak's user cache, which the `stateless` feature always disables (`A-32`), Keycloak sends no invalidations.
  So user changes without events other than credential writes reach the other cluster only with the user's next login (`R-SPI-1`) or refresh (`R-SPI-42`), a later event for the user, or a resync (`R-RSY-1`); for a user without an active session, this can be much later.
  For example, a periodic user federation sync that disables a user, or an extension that changes a user's attributes directly, reaches the other cluster only then.
  Credential writes, such as a HOTP or recovery code that Keycloak marks as used before the login completes, reach it at once through the wrapped user provider (`R-SPI-46`), except for users of a user federation without import (`L-24`).
  - Source: [003 spec](specs/003-multi-node/spec.md); status: credential writes removed by Milestone 2d, the wrapped `UserProvider` (`D-54`); planned for Milestone 2e for the other writes through the user provider and its user models (`D-98`); accepted for writes that bypass the user provider, for example directly to the database.

## Users

Users see an error, log in again, or see outdated data.

- **L-8** For a user of a user federation without import, changing a credential's user label or position, or disabling a credential type, emits no event (`UserResource` in 26.6.4 and 26.8.2), and Keycloak keeps the credential in `UserFederatedStorageProvider`, so the change stays on the cluster where it happened (`L-24`).
  For users with a stored row, the wrapped user provider sends these changes when Keycloak writes them (`R-SPI-46`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: planned for Milestone 2e with `L-24`; removed by Milestone 2d for users with a stored row, the wrapped `UserProvider` (`D-54`); `KF-4` would emit events for them.
- **L-25** A cluster on a Keycloak version that does not store verifiable credentials of the OID4VC feature, for example 26.6 after a rollback, receives them in the user's items but does not store them, so a user cannot use them there; the cluster on the newer version keeps them, and they are back after the next switch to it (`R-APL-27`, `D-103`).
  - Source: [006 spec](specs/006-federated-users/spec.md); status: accepted.
- **L-26** User-managed access (UMA) permissions are not replicated: a resource that a user owns, a permission the user shares with others in the account console, and a permission request the user receives stay on the cluster where they were made, because Keycloak keeps them in the authorization store, not with the user.
  - Source: [006 spec](specs/006-federated-users/spec.md); status: not accepted; planned for a future milestone, not scheduled (`D-104`).
- **L-16** An action token that is bound to an authentication session (`asid`) reaches the cluster that holds that session only if the browser carries that cluster's `AUTH_SESSION_ID` marker while draining.
  Otherwise, for example in another browser, after a newer flow in the same browser, or after the draining ended, it reaches a cluster without that session.
  There, a password reset, an email verification or required actions start a fresh flow and complete, and the user logs in again (`LoginActionsService.handleActionToken` in 26.8.2).
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made, because the handler needs the original session (`IdpVerifyAccountLinkActionTokenHandler`); the user starts the login with the identity provider again.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-19** A request that names neither a user nor a session, for example a device poll or a CIBA poll, is not held, so during a backlog it can still fail as if the session did not exist.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.

## Operators and administrators

Operators plan around a constraint or do extra work.

- **L-1** Synchronous delivery (`R-DLV-8`) applies one user's batches one at a time, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: accepted, inherent in synchronous per-user delivery; not planned.
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the `seqId` counter, the queue and in-flight deliveries in memory, and its mode and the desired capture state in its state file (`R-PRX-28`).
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  A restart loses queued batches; it keeps the mode from the state file, and starts in the configured initial mode (`R-PRX-15`) only without one.
  A graceful stop logs each lost batch with its resync request (`R-DLV-9`); a crash or forced kill does not, so a sign-out or revocation in a lost batch does not hold on the other cluster, and no log line names it.
  While `BLUE` is active, the operator restores the guarantee by stopping `GREEN`, cloning `BLUE`'s database again and starting `GREEN` on the new clone; while `GREEN` is active, Keycloak cannot downgrade a database, so the operator resyncs the users who changed since the crash.
  The JDBC queue in Milestone 3 keeps the queue across restarts.
  The single instance is by design: several proxy instances and rolling updates are not planned, and the proxy is replaced only while Switchyard sleeps (`D-60`).
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: single instance accepted (`D-60`); the lost mode removed by Milestone 2c, the state file (`D-64`); the lost queue planned for Milestone 3, the JDBC queue.
- **L-6** A resync sends the current state, so it heals lost changes, but it would overwrite a newer change on the target and remove sessions the source does not have (`D-28`); `R-RSY-3` restricts resyncs to the case where the target cannot have one.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, by design and bounded by `R-RSY-3`; not planned.
- **L-15** One shared secret guards the ingestion, apply, capture, status, cutover and purge paths in both directions (`C-11`), the batches are not signed, and changing the secret needs a restart of the proxy and of every Keycloak node.
  Whoever holds the secret can create users, set credentials and create sessions on either cluster ([threat model](../docs/threat-model.md) `TM-1`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, user decision; narrowed by Milestone 2e, the end-to-end encryption, after which the proxy and a holder of the secret alone can neither read nor forge an item's body (`D-97`); the restart for a change of the secret stays.
- **L-23** A node that misses the cluster notification of a capture change (`R-CAP-1`) and every refresh after it (`R-CAP-2`), for example because its database is unreachable, captures in its previous state until it reads the record again.
  Waiting one capture refresh interval before cloning a cluster's database covers a missed notification, not a longer outage, so the operator clones only while all the cluster's nodes are healthy.
  - Source: [004 spec](specs/004-operating/spec.md); status: accepted, bounded by the refresh interval; not planned.

## Removed

- **L-2** A request routed to a cluster before a queued batch it depends on: removed by Milestone 2b, the per-request hold (`R-PRX-19`), except for `L-19`.
- **L-7** Two nodes of one cluster delivering one user's snapshots in the opposite order: removed by Milestone 2b, the race guard of `D-29` (`R-SPI-28`), except for `L-18`.
- **L-9** A refresh rejected for token reuse detaching the client session on one cluster only: removed by Milestone 2b (`R-SPI-33`, `R-APL-16`).
- **L-10** Ending a user's sessions of one application in the account console: removed by Milestone 2b (`R-APL-16`).
- **L-11** A revoked client session kept in a session that other clients share: removed by Milestone 2b (`R-APL-16`).
- **L-12** Single-use records and revoked tokens kept on one cluster: removed by Milestone 2b (`R-SPI-34`, `R-SPI-41`), except for `L-17`.
- **L-13** User changes without events not replicated: removed by Milestone 2b, the user cache invalidations (`R-SPI-37`, `D-34`), except for `L-21`; an invalidation of all users of a realm follows only a cache clear or a frozen change (`D-57`).
- **L-14** No tracking of user changes without events with an external Infinispan: removed by Milestone 2b, which uses Keycloak's `ClusterProvider` (`R-SPI-38`, `D-34`).
- **L-5** A sign-out of all of a user's online sessions that also removes a session the user started at the same moment on the other cluster while draining: not a limitation, because nobody can tell it from a sign-out a moment later (`D-56`).
- **L-3** Each cluster's stored event history showing only the events that happened on it: removed by Milestone 2d, the mirroring of stored events (`R-SPI-53`, `D-58`); events that Keycloak does not store, for example event types that a realm does not save, reach only the event listeners of the cluster where they happen, which is out of scope.
- **L-22** The echo of a sign-out of all of a user's sessions or a revoked grant while draining that also removes a session the user started at the same moment on the cluster it came from: not a limitation, for the same reason (`D-56`).

The [005 spec](specs/005-completeness/spec.md) and the [003 spec](specs/003-multi-node/spec.md) have the requirements; the [002 spec](specs/002-single-upgrade/spec.md) and the [001 spec](specs/001-walking-skeleton/spec.md) have the original wording.
