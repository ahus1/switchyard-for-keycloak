# Known limitations

The current list of limitations across all milestones, grouped by whom they affect.
IDs are never reused; removed limitations are listed at the end, with what removed them.
Requirement and assumption IDs refer to the spec named in the entry's source.
Improvements to Keycloak that would remove a limitation are in [Keycloak follow-ups](keycloak-follow-ups.md).
`docs/operations.md` describes the open ones in the operator's words (`R-DOC-1`).

Each entry's status says:

- whether it is accepted, which means switchyard keeps it by design, or not accepted, which means it is to be removed;
- whether a milestone is planned to remove it, and which one.

Goal: when Milestone 2 ends, no limitation that weakens Keycloak's security guarantees is open.
An entry in that group that no Milestone 2 stage plans to remove needs a decision.

## Security guarantees

A revocation, sign-out or disabled account that holds on one cluster does not hold on the other, or a single-use item can be used again.

- **L-17** A single-use record of a batch that the SPI or the proxy could not deliver is not resynced: its key can be a bearer secret, for example a device code, so the logs carry only its hash, and the store cannot find a record by its hash (`D-36`).
  Until the record's short lifespan ends, the other cluster accepts the record's token, code or proof once more, or lacks a device authorization or pushed request that the record held (`R-SPI-25`).
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-18** The row lock orders guarded batches, also those of one node, but an unguarded batch (`R-SPI-29`, `R-SPI-31`), mainly one for a user of a user federation without import, has no lock.
  So it can deliver an older snapshot after a newer one, including a session snapshot after the session's logout, whether the other batch comes from the same node or another.
  A batch whose lock wait timed out logs the `WARN` line of `R-SPI-31` with the resync request body that heals it.
  A batch without stored rows (`R-SPI-29`) is expected for these users, so it logs only at `DEBUG`; the operator resyncs a user that two nodes changed at the same moment.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-21** Without Keycloak's user cache, which the `stateless` feature always disables (`A-32`), Keycloak sends no invalidations.
  So user changes without events reach the other cluster only with the user's next login (`R-SPI-1`) or refresh (`R-SPI-42`), a later event for the user, or a resync (`R-RSY-1`); for a user without an active session, this can be much later.
  For example, Keycloak marks a HOTP or recovery code as used when it validates it, so in a login that the user then abandons or fails, the code works once more on the other cluster.
  A login that completes sends the used code with its `LOGIN` event.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for changes other than credential writes; planned for Milestone 2d for credential writes, the wrapped `UserProvider` (`D-54`); `KF-13` would remove it for credential writes.

## Users

Users see an error, log in again, or see outdated data.

- **L-5** `USER_LOGOUT` removes every online session of the user on the target, including one created there in a draining mode after the source applied the sign-out.
  The window is the delivery latency of one batch.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, the window is one batch's delivery latency; not planned, `KF-5` would remove it.
- **L-8** Changing a credential's user label or position emits no event (`UserResource` in 26.6.4 and 26.8.2), so the target gets the change with the user's next captured change or a resync.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted for users of a user federation without import; planned for Milestone 2d for users with a stored row, the wrapped `UserProvider` (`D-54`); `KF-4` would remove it.
- **L-16** An action token that is bound to an authentication session (`asid`) reaches the cluster that holds that session only if the browser carries that cluster's `AUTH_SESSION_ID` marker while draining.
  Otherwise, for example in another browser, after a newer flow in the same browser, or after the draining ended, it reaches a cluster without that session.
  There, a password reset, an email verification or required actions start a fresh flow and complete, and the user logs in again (`LoginActionsService.handleActionToken` in 26.8.2).
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made, because the handler needs the original session (`IdpVerifyAccountLinkActionTokenHandler`); the user starts the login with the identity provider again.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-19** A request that names neither a user nor a session, for example a device poll or a CIBA poll, is not held, so during a backlog it can still fail as if the session did not exist.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted for now, may be revisited in a later milestone; not planned.
- **L-22** While draining, the echo of a sign-out of all of a user's sessions (`USER_LOGOUT`) or a revoked grant (`GRANT_REVOKE`) to the cluster it came from (`R-PRX-27`) also removes the user's online sessions, or the offline sessions with the client, that started on that cluster after the logout and before the echo was applied there, so the user logs in again.
  The window is the delivery latency of the echo, and the status counts the echoed items.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: accepted, user decision (`D-55`); not planned.

## Operators and administrators

Operators plan around a constraint or do extra work.

- **L-1** Synchronous delivery (`R-DLV-8`) applies one user's batches one at a time, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: accepted, inherent in synchronous per-user delivery; not planned.
- **L-3** With event persistence enabled, each cluster's stored event history shows only the events that happened on it.
  After a cutover or rollback, the history of the migration window is split between both clusters.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: not accepted; planned for Milestone 2d, mirroring of stored events (`D-53`).
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the mode, the `seqId` counter, the queue and in-flight deliveries in memory.
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  A restart loses queued batches and starts in the configured initial mode (`R-PRX-15`), which the operator must set to the current mode.
  A graceful stop logs each lost batch with its resync request (`R-DLV-9`); a crash or forced kill does not, so a sign-out or revocation in a lost batch does not hold on the other cluster, and no log line names it.
  While `BLUE` is active, the operator restores the guarantee by stopping `GREEN`, cloning `BLUE`'s database again and starting `GREEN` on the new clone; while `GREEN` is active, Keycloak cannot downgrade a database, so the operator resyncs the users who changed since the crash.
  The JDBC queue in Milestone 3 keeps the queue across restarts.
  Running several proxy instances, which a rolling update of the proxy also needs, requires shared implementations of the sequencer and mode store and per-user delivery claims; `C-12` keeps these behind interfaces, and Milestone 3 adds them.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: not accepted; planned for Milestone 3, the JDBC queue and the multi-instance proxy.
- **L-6** A resync sends the current state, so it heals lost changes, but it would overwrite a newer change on the target and remove sessions the source does not have (`D-28`); `R-RSY-3` restricts resyncs to the case where the target cannot have one.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, by design and bounded by `R-RSY-3`; not planned.
- **L-15** One shared secret guards the ingestion, apply, status, cutover and resync paths in both directions (`C-11`), the batches are not signed, and changing the secret needs a restart of the proxy and of every Keycloak node.
  Whoever holds the secret can create users, set credentials and create sessions on either cluster ([threat model](../docs/threat-model.md) `TM-1`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: accepted, user decision; not planned.

## Removed

- **L-2** A request routed to a cluster before a queued batch it depends on: removed by Milestone 2b, the per-request hold (`R-PRX-19`), except for `L-19`.
- **L-7** Two nodes of one cluster delivering one user's snapshots in the opposite order: removed by Milestone 2b, the race guard of `D-29` (`R-SPI-28`), except for `L-18`.
- **L-9** A refresh rejected for token reuse detaching the client session on one cluster only: removed by Milestone 2b (`R-SPI-33`, `R-APL-16`).
- **L-10** Ending a user's sessions of one application in the account console: removed by Milestone 2b (`R-APL-16`).
- **L-11** A revoked client session kept in a session that other clients share: removed by Milestone 2b (`R-APL-16`).
- **L-12** Single-use records and revoked tokens kept on one cluster: removed by Milestone 2b (`R-SPI-34`, `R-SPI-41`), except for `L-17`.
- **L-13** User changes without events not replicated: removed by Milestone 2b, the user cache invalidations (`R-SPI-37`, `D-34`), except for `L-21` and the invalidation of all users of a realm (`R-SPI-39`).
- **L-14** No tracking of user changes without events with an external Infinispan: removed by Milestone 2b, which uses Keycloak's `ClusterProvider` (`R-SPI-38`, `D-34`).

The [003 spec](specs/003-multi-node/spec.md) has the requirements; the [002 spec](specs/002-single-upgrade/spec.md) and the [001 spec](specs/001-walking-skeleton/spec.md) have the original wording.
