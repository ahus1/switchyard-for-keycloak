# Known limitations

The current list of limitations that users or operators may notice, across all milestones.
Each entry keeps its ID for good; when a milestone or a Keycloak version removes a limitation, its status says so and the entry stays.
Requirement and assumption IDs refer to the spec named in the entry's source.
Improvements to Keycloak that would remove a limitation are in [Keycloak follow-ups](keycloak-follow-ups.md).
`docs/operations.md` describes the open ones in the operator's words (`R-DOC-1`).

- **L-1** Synchronous delivery (`R-DLV-8`) applies one user's batches one at a time, so a single user's capture rate is bounded by the target's apply latency, and total throughput by the concurrency limit.
  Batches that exceed the forward timeout queue up and are delivered later, with the freshness gap that queueing implies.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; inherent in synchronous per-user delivery.
- **L-2** A request routed to a cluster before a queued batch it depends on was delivered fails as if the session did not exist.
  This happens only after a batch exceeded the forward timeout or found its target unavailable.
  `R-PRX-12` keeps a mode switch from routing traffic into such a backlog; the per-request check that would cover the remaining cases is out of scope.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; removed by the per-request hold in Milestone 2b.
- **L-3** With event persistence enabled, each cluster's stored event history shows only the events that happened on it.
  After a cutover or rollback, the history of the migration window is split between both clusters.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; removed by mirroring stored events in Milestone 2c.
- **L-4** The proxy runs as a single instance and is not stateless: it keeps the mode, the `seqId` counter, the queue and in-flight deliveries in memory.
  It cannot run as a cluster, so it is a single point of failure for public traffic during the migration window.
  A restart loses queued batches and starts in the configured initial mode (`R-PRX-15`), which the operator must set to the current mode.
  A graceful stop logs each lost batch with its resync request (`R-DLV-9`); a crash or forced kill does not.
  The JDBC queue in Milestone 3 keeps the queue across restarts.
  Running several proxy instances, which a rolling update of the proxy also needs, requires shared implementations of the sequencer and mode store and per-user delivery claims; `C-12` keeps these behind interfaces, and Milestone 3 adds them.
  - Source: [001 spec](specs/001-walking-skeleton/spec.md); status: open; the JDBC queue and multi-instance proxy in Milestone 3 remove it.
- **L-5** `USER_LOGOUT` removes every online session of the user on the target, including one created there in a draining mode after the source applied the sign-out.
  The window is the delivery latency of one batch.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; would be removed by `KF-5`.
- **L-6** A resync sends the current state, so it heals lost changes, but it would overwrite a newer change on the target and remove sessions the source does not have (`D-28`); `R-RSY-3` restricts resyncs to the case where the target cannot have one.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; by design, bounded by `R-RSY-3`.
- **L-7** Until Milestone 2b, two nodes of one cluster that change the same user at the same time can deliver their snapshots in the opposite order; the spike measures how often this happens.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; removed by the race guards in Milestone 2b.
- **L-8** Changing a credential's user label or position emits no event (`UserResource` in 26.6.4 and 26.8.2), so the target gets the change with the user's next captured change or a resync.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; would be removed by `KF-4`.
- **L-9** A refresh that Keycloak rejects as a reused refresh token detaches the client session only on the cluster that rejected it, because Keycloak reports it with a `REFRESH_TOKEN` error event and the SPI captures successful events only (`TokenManager.validateTokenReuseForRefresh` in 26.6.4).
  The other cluster keeps the client session, so the newest refresh token of that client session, which Keycloak revoked on one cluster after detecting the reuse, still works on the other.
  Follow-up: capture that error event and replicate the detached client session; the apply of `SESSION_SYNC` then has to remove client sessions that the item no longer lists, which also removes `L-10` and `L-11` (`KF-12`).
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; removed by the follow-up above, not yet assigned to a milestone; `KF-12` would make it simpler.
- **L-10** Ending a user's sessions of one application in the account console (`DELETE /account/applications/{clientId}/sessions`, new in 26.8.2) detaches that client from the user's online and offline sessions and removes a session only when no client is left, but emits a `LOGOUT` event per online session (`KF-11`).
  The SPI captures each as a `SESSION_LOGOUT`, so the other cluster removes the whole online session, including the client sessions of other applications, and keeps the offline sessions of that application.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; removed by the `L-9` follow-up for the online sessions, and fully by `KF-11`.
- **L-11** Revoking a refresh token of one client in a session that other clients share keeps the session, so the SPI sends a `SESSION_SYNC` (`R-SPI-26`); its apply adds and updates client sessions but removes none, so the other cluster keeps the revoked client session until the session ends.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; removed by the `L-9` follow-up.
- **L-12** Keycloak keeps single-use records in `SingleUseObjectProvider`, which emits no events, so they stay on the cluster that wrote them until Milestone 2b.
  On the other cluster, a revoked access token stays valid until it expires, an action token such as a password reset link can be used once more, an OTP code can be used once more within its time step, and a client assertion or DPoP proof can be replayed within its short lifespan.
  - Source: [002 spec](specs/002-single-upgrade/spec.md); status: open; removed by the replication of single-use records in Milestone 2b.
