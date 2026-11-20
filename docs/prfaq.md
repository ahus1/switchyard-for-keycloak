# PRFAQ: Switchyard - zero-downtime upgrades for Keycloak

Status: draft, kept current as the goal evolves.
This document describes the target state, not what has shipped.
It aligns everyone on why Switchyard exists and what success looks like.
The constitution (`.spec/constitution.md`) and the feature specifications define how; if they and this document disagree, raise it.

The press release and the external FAQ are written for end users and will become the basis of the user-facing documentation.
Before that, the internal FAQ moves out of the published documentation, and statements are checked against what has shipped.

## Press release

### Switchyard: upgrade Keycloak without downtime, and roll back the same way

*Operators can now move live Keycloak traffic to a new minor or major version, and back, while users stay signed in.*

Today, upgrading Keycloak across minor versions means downtime.
The new version migrates the database schema and cannot share an Infinispan cluster with the old one, so both versions can't serve traffic at the same time.
Operators schedule maintenance windows in which nobody can log in or refresh a token, and if the new version misbehaves, rolling back means restoring a backup and losing everything that happened since.

Switchyard runs two Keycloak clusters, blue and green, side by side, each with its own database: one on the current version, one on the next.
A small Keycloak extension on each cluster reports logins, token refreshes and logouts to the Switchyard proxy, which replays them on the other cluster, usually before the user's request completes.
The same proxy sits in front of both clusters and lets the operator switch public traffic from blue to green with one call.
Logins already in progress finish where they started; everything else moves over.
Users keep their sessions and refresh tokens, and applications notice nothing.

If the new version shows a problem, the operator switches back the same way.
Because the clusters keep synchronizing in both directions, sessions created on the new version still work on the old one.

"An upgrade should be a routine traffic switch with an undo button, not a maintenance window," said the Switchyard maintainers.

To try it, clone the database of the running cluster, start the new version on the clone with the Switchyard extension, put the Switchyard proxy in front of both, and switch when the new cluster is ready.
Developers can explore all of this locally in a sandbox that starts both clusters and the proxy with one script.

## External FAQ

**Who is this for?**
Operators of self-hosted Keycloak who need upgrades without downtime and with a fast rollback.

**Which upgrades does it cover?**
Minor and major upgrades of Keycloak, starting with Keycloak 26; the tested pairs are listed in the operations guide, and a major version such as 27.0 is supported once it is tested.
Both clusters run the same Switchyard version.
You install Switchyard once and leave it asleep between upgrades, where it adds no overhead; you wake it before an upgrade, so patch releases and releases of your own extensions use the same switch.

**Will my users be logged out?**
No.
Sessions keep their IDs and start times on both clusters, so existing refresh tokens and SSO cookies keep working after the switch and after a rollback.

**What about someone who is halfway through logging in when I switch?**
The proxy keeps every step of a login flow on the cluster where it started, including the client's code exchange, even for confidential clients that redeem the code from their backend.
New logins start on the cluster being switched to.

**How do I roll back?**
Switch the mode back.
Rollback uses exactly the same mechanism as the forward switch.

**What do I have to do before and during the migration window?**
Send all traffic to the clusters through the proxy, including back-channel and admin calls, take the database copy after installing and configuring the extension on every node, don't rotate realm keys, use the same public hostname on both clusters, run LDAP and federation syncs only on the active cluster, and freeze configuration changes to realms, clients, roles, groups, organizations, identity providers and flows.
Refresh token rotation may stay on; it behaves as on a single cluster.

**What is synchronized?**
Users, including users of a user federation, with their credentials, role, group and organization memberships, consents, identity provider links and verifiable credentials; sessions, online and offline, including those of service accounts, and logouts; single-use records and revoked tokens, such as device codes and used action tokens; and the stored user and admin events.
The resources of user-managed access (UMA) that users own and the permissions they share come in a later version.
Realm settings, clients, roles, groups and the other structural configuration are not synchronized, which is why they are frozen during an upgrade.

**What is Switchyard not?**
It is not a multi-region setup: each change reaches the other cluster before the user's request completes, so the latency between regions would slow down every login and refresh.
It is temporary, for an upgrade: the freeze on structural edits is too restrictive to run two clusters side by side for long.
It is not active-active: the proxy sends the requests that touch a user or a session to one cluster at a time, so the two clusters never change the same data concurrently.
Background jobs that run on both clusters, such as scheduled tasks of extensions, can still cause conflicts.
It synchronizes state, not operations: each change carries the user's or the session's whole state, and the last write wins.
Concurrent requests to one user or session are serialized to avoid conflicts and lost writes.

**What happens if the Switchyard proxy is down?**
All public traffic passes through the proxy, so users can't reach either cluster until it is back; it is a single point of failure during the migration window, by design.
Both clusters keep running, and the Switchyard extension never blocks or fails a Keycloak request because the proxy is unreachable.
Changes made while the proxy couldn't record them aren't replicated and are logged so they can be reconciled.
In an emergency, the load balancer can send traffic straight to the active cluster.
Existing single sign-on sessions keep working, but logins in progress have to start over, because their cookies and codes still carry the proxy's cluster markers.

**Is it safe to expose?**
Only the reverse proxy faces the public, and it answers `404` for the Switchyard extension's own endpoints in Keycloak; if you run the extension without the proxy in front, your load balancer blocks them.
Ingestion, status, cutover, capture and purge live on an internal management port, and every machine-to-machine and management call needs a shared secret; only a read-only status page for the browser needs none.

## Internal FAQ

**What is the single most important outcome?**
A user who logged in on the old cluster keeps working on the new one after the switch, and again on the old one after a rollback, with no visible interruption.
The Milestone 1 end-to-end test proves exactly that.

**Why not run both versions on one database?**
Keycloak migrates the schema on startup and does not support mixed versions on one database or one Infinispan cluster.

**Why does everything go through one proxy?**
One component switches public traffic between the clusters and puts all replicated changes in order, so the Keycloak nodes don't have to coordinate with each other.
The price is a single point of failure during the migration window; the proxy runs as a single instance, and you replace it only while Switchyard sleeps.

**How do I see how much latency Switchyard adds?**
With OpenTelemetry tracing enabled in Keycloak and the proxy, one trace follows each change from the login or refresh that made it, through the proxy, to the other cluster, and shows how long each hop takes.

**Why synchronous replication instead of a queue?**
A browser often follows a login with a request that can land elsewhere.
Applying the change on the peer before the source cluster answers the user removes that race in the normal case.
The queue remains the fallback when the peer is slow or down.

**What could make this fail?**
Ignoring the operational preconditions, especially key rotation and structural edits.
The multi-node edge cases accepted in the known limitations, for example a change that a node sends without the race guard's lock, which can arrive after a newer one.
Changes that happen while the proxy is unreachable, or while its queue is full because the other cluster was down for too long: they are logged on the cluster, and an admin can resync the affected users and sessions.
The proxy itself: it runs as a single instance, so it cannot be clustered and is a single point of failure during the migration window; a restart keeps its mode in a state file but loses the queue until Milestone 3.

**What are we deliberately not doing yet?**
User-managed access (UMA) permissions, such as the resources that users share with others, and a proxy that enforces the freeze on structural edits come in Milestone 2f, metrics that show how much Switchyard will queue, even while asleep, in Milestone 2g, and transient sessions in Milestone 2h.
A persistent queue comes in Milestone 3.
Rolling updates of the proxy and running several proxy instances are not planned: you replace the proxy while Switchyard sleeps.
Comparing tokens or HTTP responses between versions is a later extension; the design leaves room for it but does not build it.

**How do we know we are done with Milestone 1?**
The end-to-end test passes on real Keycloak containers with two different minor versions, through login, buffered catch-up, switch, refresh, SSO, sync back, rollback and logout, and every Milestone 1 requirement has an automated test.

**How do we know we are done with Milestone 2a?**
A user with a password, an OTP credential, attributes, a required action, realm and client roles, a group, an identity provider link, organization memberships, a consent and an offline session is the same on both clusters after each step of a switch and a rollback, on real Keycloak containers with two different minor versions.
A change that could not be sent is healed by a resync from the log line it left, the operations guide and the threat model describe how to run and protect a migration, and every Milestone 2a requirement has an automated test.

**How do we know we are done with Milestone 2b?**
Two nodes of one cluster that share a database change the same users and sessions concurrently in at least 20 runs per scenario, and the other cluster ends up with the same users and sessions.
A reused refresh token, a device authorization that spans the switch, a revoked access token, a used recovery code, a refresh held until its session's change arrived, and a logout that races a refresh on the other cluster all end up the same on both clusters, on real Keycloak containers with two different minor versions, also with Keycloak's `stateless` feature on the new version.
The operations guide describes running a migration with several nodes per cluster, and every Milestone 2b requirement has an automated test.

**How do we know we are done with Milestone 2c?**
A new installation sleeps until an operator wakes it, a cluster started on a clone of a recording cluster's database records from its first request, a restarted proxy keeps its mode, and a sleeping Switchyard sends nothing, on real Keycloak containers with two different minor versions.
A login while recording yields one trace from the Keycloak request to the apply on the other cluster, the operations guide describes installing Switchyard asleep, waking it and putting it back to sleep, and every Milestone 2c requirement has an automated test.

**How do we know we are done with Milestone 2d?**
A changed credential label and a HOTP code used in an abandoned login reach the other cluster without a login or an event, also on a cluster without Keycloak's user cache.
A service-account session with a refresh token works after a switch and a rollback, and each cluster's stored user and admin events cover the whole migration window, each stored once, on real Keycloak containers with two different minor versions.
A lost stored event is healed by a resync, the operations guide describes which changes reach the other cluster and which do not, and every Milestone 2d requirement has an automated test.

**How do we know we are done with Milestone 2e?**
A user of a user federation without import keeps its OTP credential, required actions, role mappings and other local data after a switch and a rollback, with the test federation and with an LDAP directory that both clusters share, and a password change on the new cluster reaches the directory and works on the old one.
A user change without an event, written through Keycloak's user API, reaches the other cluster without a login, a login of an unchanged user sends no user, and verifiable credentials reach a cluster that stores them, on real Keycloak containers with two different minor versions.
A queued batch shows no credential material in the proxy, a batch sealed with another key or with a moved item applies nothing, the operations guide describes configuring and rotating the encryption key, and every Milestone 2e requirement has an automated test.
