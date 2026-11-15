# PRFAQ: keycloak-switchyard

Status: draft, kept current as the goal evolves.
This document describes the target state, not what has shipped.
It aligns everyone on why keycloak-switchyard exists and what success looks like.
The constitution (`.spec/constitution.md`) and the feature specifications define how; if they and this document disagree, raise it.

The press release and the external FAQ are written for end users and will become the basis of the user-facing documentation.
Before that, the internal FAQ moves out of the published documentation, and statements are checked against what has shipped.

## Press release

### keycloak-switchyard: upgrade Keycloak without logging anyone out, and roll back the same way

*Operators can now move live Keycloak 26.x traffic from one version to the next, and back, while users stay signed in.*

Today, upgrading Keycloak across minor versions means downtime.
The new version migrates the database schema and cannot share an Infinispan cluster with the old one, so both versions can't serve traffic at the same time.
Operators schedule maintenance windows, users get logged out, and if the new version misbehaves, rolling back means restoring a backup and losing everything that happened since.

keycloak-switchyard runs two Keycloak clusters, blue and green, side by side, each with its own database: one on the current version, one on the next.
A small Keycloak extension on each cluster reports logins, token refreshes and logouts to the switchyard proxy, which replays them on the other cluster, usually before the user's request completes.
The same proxy sits in front of both clusters and lets the operator switch public traffic from blue to green with one call.
Logins already in progress finish where they started; everything else moves over.
Users keep their sessions and refresh tokens, and applications notice nothing.

If the new version shows a problem, the operator switches back the same way.
Because the clusters keep synchronizing in both directions, sessions created on the new version still work on the old one.

"An upgrade should be a routine traffic switch with an undo button, not a maintenance window," said the keycloak-switchyard maintainers.

To try it, clone the database of the running cluster, start the new version on the clone with the switchyard extension, put the switchyard proxy in front of both, and switch when the new cluster is ready.
Developers can explore all of this locally in a sandbox that starts both clusters and the proxy with one script.

## External FAQ

**Who is this for?**
Operators of self-hosted Keycloak 26.x who need upgrades without downtime and with a fast rollback.

**Which upgrades does it cover?**
Any pair of Keycloak 26.x versions, including different minor versions.
Both clusters run the same keycloak-switchyard version.
Later, the proxy can stay in place between upgrades with the extension asleep, so patch releases and releases of your own extensions use the same switch.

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
Send all traffic to the clusters through the proxy, including back-channel and admin calls, take the database copy after installing and configuring the SPI on every node, don't rotate realm keys, use the same public hostname on both clusters, run LDAP and federation syncs only on the active cluster, and freeze configuration changes to realms, clients, roles, groups, organizations, identity providers and flows.
Refresh token rotation may stay on: like a login, a refresh then relies on replication arriving in time; only clients that refresh one session concurrently, which rotation does not support on a single cluster either, may see a failed refresh around the switch.

**What is synchronized?**
In the first version: users with their core profile fields, password and realm roles, user sessions with their client sessions, and logouts.
Later versions add other credential types, federation and identity provider links, client roles, groups, required actions, user deletion and the stored event history.

**What happens if the switchyard proxy is down?**
All public traffic passes through the proxy, so users can't reach either cluster until it is back; it is a single point of failure until Milestone 3.
Both clusters keep running, and the switchyard extension never blocks or fails a Keycloak request because the proxy is unreachable.
Changes made while the proxy couldn't record them aren't replicated and are logged so they can be reconciled.
In an emergency, the load balancer can send traffic straight to the active cluster.
Existing single sign-on sessions keep working, but logins in progress have to start over, because their cookies and codes still carry the proxy's cluster markers.

**Is it safe to expose?**
Only the reverse proxy faces the public.
Ingestion, status and cutover live on an internal management port, and every machine-to-machine and management call needs a shared secret.

## Internal FAQ

**What is the single most important outcome?**
A user who logged in on the old cluster keeps working on the new one after the switch, and again on the old one after a rollback, with no visible interruption.
The Milestone 1 end-to-end test proves exactly that.

**Why not run both versions on one database?**
Keycloak migrates the schema on startup and does not support mixed versions on one database or one Infinispan cluster.

**Why does everything go through one proxy?**
One component switches public traffic between the clusters and puts all replicated changes in order, so the Keycloak nodes don't have to coordinate with each other.
The price is a single point of failure during the migration window until Milestone 3 makes the proxy highly available.

**Why synchronous replication instead of a queue?**
A browser often follows a login with a request that can land elsewhere.
Applying the change on the peer before the source cluster answers the user removes that race in the normal case.
The queue remains the fallback when the peer is slow or down.

**What could make this fail?**
Ignoring the operational preconditions, especially key rotation and structural edits.
Same-user races across nodes of one cluster before Milestone 2b.
Changes that happen while the proxy is unreachable, or while its queue is full because the other cluster was down for too long: they are logged on the cluster, and an admin can resync the affected users and sessions.
The proxy itself: it runs as a single instance that keeps its state in memory, so it cannot be clustered and is a single point of failure during the migration window until Milestone 3.

**When does refresh token rotation fail across the clusters?**
Keycloak keeps the rotation state per client session: the ID of the last used refresh token, its use count, and the issue time of the newest token.
It rejects a refresh token that is older than the newest one it has seen, or one that it has seen used more often than the realm's maximum reuse allows.
Each refresh replicates this state to the other cluster, usually before the client receives its new token.
If the update arrives late, because the dispatch timed out, the proxy was unreachable, or the target still had a backlog at the switch, the other cluster still knows only the older state.
It then accepts the client's newer token, as Keycloak accepts any token newer than the one it knows, and the client notices nothing.
The cost is on the security side: until the update arrives, the other cluster also accepts the previous refresh token once more; if the update is lost, that lasts until the next refresh of the same client session reaches it.
A refresh fails only when a client sends an older token after a newer one, for example two concurrent refreshes with the same token.
With a maximum reuse of 0 that fails on a single Keycloak cluster as well, so it is not a case switchyard has to support; during draining the two requests can even both succeed, each on its own cluster, and the later update may then make the token the client kept look stale.
A failed refresh detaches the client session on that cluster only, because Keycloak reports it only with an error event, and switchyard captures successful events only; the user then has to log in to that client again on that cluster.
So rotation adds no new kind of failure: like a late login, it depends on replication arriving in time, and it is milder, because a late update alone never makes a refresh fail.

**What are we deliberately not doing yet?**
Multi-node race guards come in Milestone 2b.
A sleeping mode, so you can add switchyard to your infrastructure without it capturing anything and leave the proxy in place between upgrades, and end-to-end OpenTelemetry tracing that shows the latency switchyard adds, come in Milestone 2c.
A persistent queue, rolling updates of the proxy, and running several proxy instances come in Milestone 3.
Comparing tokens or HTTP responses between versions is a later extension; the design leaves room for it but does not build it.

**How do we know we are done with Milestone 1?**
The end-to-end test passes on real Keycloak containers with two different minor versions, through login, buffered catch-up, switch, refresh, SSO, sync back, rollback and logout, and every Milestone 1 requirement has an automated test.

**How do we know we are done with Milestone 2a?**
A user with a password, an OTP credential, attributes, a required action, realm and client roles, a group, an identity provider link, organization memberships, a consent and an offline session is the same on both clusters after each step of a switch and a rollback, on real Keycloak containers with two different minor versions.
A change that could not be sent is healed by a resync from the log line it left, the operations guide and the threat model describe how to run and protect a migration, and every Milestone 2a requirement has an automated test.
