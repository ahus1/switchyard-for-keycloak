# Known limitations

The current list of limitations across all milestones, grouped by whom they affect.
Each entry keeps its ID for good; when a milestone or a Keycloak version removes a limitation, its status says so and the entry stays.
Requirement and assumption IDs refer to the spec named in the entry's source.
Improvements to Keycloak that would remove a limitation are in [Keycloak follow-ups](keycloak-follow-ups.md).
`docs/operations.md` describes the open ones in the operator's words (`R-DOC-1`).

Each entry's status says:

- whether it is open or removed;
- whether it is accepted, which means switchyard keeps it by design, or not accepted, which means it is to be removed;
- whether a milestone is planned to remove it, and which one.

Goal: when Milestone 2 ends, no limitation that weakens Keycloak's security guarantees is open.
An entry in that group that no Milestone 2 stage plans to remove needs a decision.

## Security guarantees

A revocation, sign-out or disabled account that holds on one cluster does not hold on the other, or a single-use item can be used again.

- **L-7** Until Milestone 2b, two nodes of one cluster that change the same user at the same time can deliver their snapshots in the opposite order; the [spike](../docs/spike-multi-node-race.md) measured it in every run of a password change racing a profile update, and in 2 of 50 runs of a logout racing a refresh.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, the race guard of `D-29` ([003 spec](specs/003-multi-node/spec.md), `R-SPI-28`), except for batches sent without the lock, which `L-18` keeps.
- **L-9** A refresh that Keycloak rejects as a reused refresh token detaches the client session only on the cluster that rejected it, because Keycloak reports it with a `REFRESH_TOKEN` error event and the SPI captures successful events only (`TokenManager.validateTokenReuseForRefresh` in 26.6.4).
  The other cluster keeps the client session, so the newest refresh token of that client session, which Keycloak revoked on one cluster after detecting the reuse, still works on the other.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, which captures that error event and replicates the detached client session ([003 spec](specs/003-multi-node/spec.md), `R-SPI-33`, `R-APL-16`); `KF-12` would make it simpler.
- **L-10** Ending a user's sessions of one application in the account console (`DELETE /account/applications/{clientId}/sessions`, new in 26.8.2) detaches that client from the user's online and offline sessions and removes a session only when no client is left.
  It emits a `LOGOUT` event with the `revoked_client` detail per affected session, online or offline, which does not say the session's form (`KF-11`).
  The SPI sends both forms of each session in their current state (`R-SPI-27`), so the other cluster removes the sessions the source removed, but keeps the detached client session in a session that other applications still use, as in `L-11`.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, whose apply of a `SESSION_SYNC` removes the client sessions it does not list ([003 spec](specs/003-multi-node/spec.md), `R-APL-16`); `KF-11` would make it simpler.
- **L-11** Revoking a refresh token of one client in a session that other clients share keeps the session, so the SPI sends a `SESSION_SYNC` (`R-SPI-26`); its apply adds and updates client sessions but removes none, so the other cluster keeps the revoked client session until the session ends.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b with `L-10` ([003 spec](specs/003-multi-node/spec.md), `R-APL-16`).
- **L-12** Keycloak keeps single-use records in `SingleUseObjectProvider`, which emits no events, so they stay on the cluster that wrote them until Milestone 2b.
  On the other cluster, a revoked access token stays valid until it expires, an action token such as a password reset link can be used once more, an OTP code can be used once more within its time step, and a client assertion or DPoP proof can be replayed within its short lifespan.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, the replication of single-use records and revoked tokens ([003 spec](specs/003-multi-node/spec.md), `R-SPI-34`, `R-SPI-41`), except for records of a batch that could not be delivered, which `L-17` keeps.
- **L-13** User changes that produce no event are not replicated: periodic user federation syncs and extensions that change users without events.
  A user disabled or a credential removed this way stays usable on the other cluster until the operator resyncs the user (`R-RSY-1`); `C-14` asks to run such syncs only on the active cluster.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, which tracks the user cache's invalidations through Keycloak's `ClusterProvider` ([003 spec](specs/003-multi-node/spec.md), `R-SPI-37`, `D-34`), except without the user cache, which `L-21` keeps, and for an invalidation of all users of a realm, which the SPI logs for a resync (`R-SPI-39`).
- **L-17** A single-use record of a batch that the SPI or the proxy could not deliver is not resynced: its key can be a bearer secret, for example a device code, so the logs carry only its hash, and the store cannot find a record by its hash (`D-36`).
  Until the record's short lifespan ends, the other cluster accepts the record's token, code or proof once more, or lacks a device authorization or pushed request that the record held (`R-SPI-25`).
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.
- **L-18** The row lock orders guarded batches, also those of one node, but an unguarded batch (`R-SPI-29`, `R-SPI-31`), mainly one for a user of a user federation without import, has no lock.
  So it can deliver an older snapshot after a newer one, including a session snapshot after the session's logout, as in `L-7`, whether the other batch comes from the same node or another.
  The `WARN` line of `R-SPI-31` carries the resync request body that heals it.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.
- **L-21** Without Keycloak's user cache, which the `stateless` feature always disables (`A-32`), Keycloak sends no invalidations.
  So user changes without events reach the other cluster only with the user's next login (`R-SPI-1`) or refresh (`R-SPI-42`), a later event for the user, or a resync (`R-RSY-1`); for a user without an active session, this can be much later.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.
- **L-22** While draining, a `USER_LOGOUT` or `GRANT_REVOKE` on one cluster while a `SESSION_SYNC` of one of the affected sessions is being applied there can bring that session back on that cluster, because the proxy cannot send these logouts back without removing sessions that started later (`R-PRX-27`).
  The status counts the dropped and echoed items, and a resync of the session heals it.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.

## Users

Users see an error, log in again, or see outdated data.

- **L-2** A request routed to a cluster before a queued batch it depends on was delivered fails as if the session did not exist.
  This happens only after a batch exceeded the forward timeout or found its target unavailable.
  `R-PRX-12` keeps a mode switch from routing traffic into such a backlog; the per-request check that would cover the remaining cases is out of scope.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: removed by Milestone 2b, the per-request hold ([003 spec](specs/003-multi-node/spec.md), `R-PRX-19`), except for requests that name neither a user nor a session, which `L-19` keeps.
- **L-5** `USER_LOGOUT` removes every online session of the user on the target, including one created there in a draining mode after the source applied the sign-out.
  The window is the delivery latency of one batch.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; accepted, the window is one batch's delivery latency; not planned, `KF-5` would remove it.
- **L-8** Changing a credential's user label or position emits no event (`UserResource` in 26.6.4 and 26.8.2), so the target gets the change with the user's next captured change or a resync.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; accepted; not planned, `KF-4` would remove it.
- **L-16** An action token that is bound to an authentication session (`asid`) reaches the cluster that holds that session only if the browser carries that cluster's `AUTH_SESSION_ID` marker while draining.
  Otherwise, for example in another browser, after a newer flow in the same browser, or after the draining ended, it reaches a cluster without that session.
  There, a password reset, an email verification or required actions start a fresh flow and complete, and the user logs in again (`LoginActionsService.handleActionToken` in 26.8.2).
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made, because the handler needs the original session (`IdpVerifyAccountLinkActionTokenHandler`); the user starts the login with the identity provider again.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.
- **L-19** A request that names neither a user nor a session, for example a device poll or a CIBA poll, is not held, so during a backlog it can still fail as in `L-2`.
  - Source: [003 spec](specs/003-multi-node/spec.md); status: open; accepted for now, may be revisited in a later milestone; not planned.

## Operators and administrators

Operators plan around a constraint or do extra work.

- **L-1** Synchronous delivery (`R-DLV-8`) applies one user's batches one at a time, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; accepted, inherent in synchronous per-user delivery; not planned.
- **L-3** With event persistence enabled, each cluster's stored event history shows only the events that happened on it.
  After a cutover or rollback, the history of the migration window is split between both clusters.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; not accepted; planned for Milestone 2d, mirroring of stored events (`D-53`).
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the mode, the `seqId` counter, the queue and in-flight deliveries in memory.
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  A restart loses queued batches and starts in the configured initial mode (`R-PRX-15`), which the operator must set to the current mode.
  A graceful stop logs each lost batch with its resync request (`R-DLV-9`); a crash or forced kill does not, so a sign-out or revocation in a lost batch does not hold on the other cluster, and no log line names it.
  While `BLUE` is active, the operator restores the guarantee by stopping `GREEN`, cloning `BLUE`'s database again and starting `GREEN` on the new clone; while `GREEN` is active, Keycloak cannot downgrade a database, so the operator resyncs the users who changed since the crash.
  The JDBC queue in Milestone 3 keeps the queue across restarts.
  Running several proxy instances, which a rolling update of the proxy also needs, requires shared implementations of the sequencer and mode store and per-user delivery claims; `C-12` keeps these behind interfaces, and Milestone 3 adds them.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; not accepted; planned for Milestone 3, the JDBC queue and the multi-instance proxy.
- **L-6** A resync sends the current state, so it heals lost changes, but it would overwrite a newer change on the target and remove sessions the source does not have (`D-28`); `R-RSY-3` restricts resyncs to the case where the target cannot have one.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; accepted, by design and bounded by `R-RSY-3`; not planned.
- **L-14** With an external Infinispan (`RemoteInfinispanClusterProvider`), the embedded `work` cache does not exist, so a tracking of user changes without events through that cache would not apply, and the operator would resync the users such changes touched (`R-RSY-1`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: removed by Milestone 2b, which tracks these changes through Keycloak's `ClusterProvider` instead of the `work` cache, with an embedded or an external Infinispan ([003 spec](specs/003-multi-node/spec.md), `R-SPI-38`, `D-34`).
- **L-15** One shared secret guards the ingestion, apply, status, cutover and resync paths in both directions (`C-11`), the batches are not signed, and changing the secret needs a restart of the proxy and of every Keycloak node.
  Whoever holds the secret can create users, set credentials and create sessions on either cluster ([threat model](../docs/threat-model.md) `TM-1`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; accepted, user decision; not planned.
