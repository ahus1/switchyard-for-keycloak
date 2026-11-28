# PRFAQ: Switchyard for Keycloak - zero-downtime upgrades

Status: draft, kept current as the goal evolves.
This document describes the target state, not what has shipped.
It aligns everyone on why Switchyard exists and what success looks like.
The constitution (`.spec/constitution.md`) and the feature specifications define how; if they and this document disagree, raise it.

The press release and the external FAQ are written for end users and will become the basis of the user-facing documentation.
Before that, the internal FAQ moves out of the published documentation, and statements are checked against what has shipped.

## Press release

### Switchyard for Keycloak: upgrade without downtime, and roll back the same way

*Operators can now move live Keycloak traffic to a new minor or major version, and back, while users stay signed in.*

Today, upgrading Keycloak across minor versions means downtime.
The new version migrates the database schema and cannot share an Infinispan cluster with the old one, so both versions can't serve traffic at the same time.
Operators schedule maintenance windows in which nobody can log in or refresh a token, and if the new version misbehaves, rolling back means restoring a backup and losing everything that happened since.

Switchyard for Keycloak runs two Keycloak clusters, blue and green, side by side, each with its own database: one on the current version, one on the next.
A small Keycloak extension on each cluster reports logins, token refreshes and logouts to the Switchyard proxy, which replays them on the other cluster moments later, and during a switch before the user's request completes.
The same proxy sits in front of both clusters and lets the operator switch public traffic from blue to green with one call.
Logins already in progress finish where they started; everything else moves over.
Users keep their sessions and refresh tokens, and applications need no changes.

If the new version shows a problem, the operator switches back the same way.
Because the clusters keep synchronizing in both directions, sessions created on the new version still work on the old one.

"An upgrade should be a routine traffic switch with an undo button, not a maintenance window," said the Switchyard maintainers.

To try it, clone the database of the running cluster, start the new version on the clone with the Switchyard extension, put the Switchyard proxy in front of both, and switch when the new cluster is ready.
Developers can explore all of this locally in a sandbox that starts both clusters and the proxy with one script.

## External FAQ

**Who is this for?**
Operators of self-hosted Keycloak who need upgrades without downtime and with a fast rollback.
Many of them use Switchyard once, for one upgrade, so it has to work the first time for someone who has never used it: Switchyard checks the setup before it acts, refuses what would go wrong, and says what to do next.

**Which upgrades does it cover?**
Minor and major upgrades of Keycloak; today, upgrades from Keycloak 26.6 to 26.8 and from one 26.8 patch release to a later one, and a later version such as 27.0 once it is tested.
Both clusters run the same Switchyard version.
You install Switchyard once and leave it asleep between upgrades, where it adds no overhead; you wake it before an upgrade, so patch releases and releases of your own extensions use the same switch.
While it sleeps, you can run several proxy instances, so a proxy that stays in place is as available as your load balancer; only during the upgrade window does it run as a single instance.

**Can I use it for other changes than an upgrade?**
Yes, for any change that moves Keycloak to a new cluster with its own database, on the same Keycloak version or a newer one.
A database upgrade is the closest fit: clone the database to the new database version, start the green cluster on it, and switch.
The same applies to moving to new infrastructure, such as another database host or another platform.
A switchover from one region to another works too, with the proxy outside both regions, but the latency between the regions adds to every login and refresh while Switchyard records; for some, that is acceptable for the length of the switchover.

**Will my users be logged out?**
No.
Sessions keep their IDs and start times on both clusters, so existing refresh tokens and SSO cookies keep working after the switch and after a rollback.

**What about someone who is halfway through logging in when I switch?**
The proxy keeps every step of a login flow on the cluster where it started, including the client's code exchange, even for confidential clients that redeem the code from their backend.
New logins start on the cluster being switched to.
The operator requests the new cluster's mode with a drain time; the proxy drains for that time, then switches by itself once the requests still on the old cluster have finished and the new cluster has the queued changes.
A login still open when the drain ends starts again on the new cluster.

**How do I roll back?**
Switch the mode back.
Rollback uses exactly the same mechanism as the forward switch.

**What do I have to do before and during the migration window?**
Send all traffic to the clusters through the proxy, including back-channel and admin calls, take the database copy after installing and configuring the extension on every node, don't rotate realm keys, use the same public hostname on both clusters, keep the clocks of the proxy and the nodes in sync within 2 seconds, run LDAP and federation syncs only on the active cluster, and freeze configuration changes to realms, clients, roles, groups, organizations, identity providers and flows.
Refresh token rotation may stay on; it behaves as on a single cluster.

**What is synchronized?**
Users, including users of a user federation, with their credentials, role, group and organization memberships, consents, identity provider links and verifiable credentials; sessions, online and offline, including those of service accounts, and logouts; single-use records and revoked tokens, such as device codes and used action tokens; and the stored user and admin events.
The resources of user-managed access (UMA) that users own and the permissions they share are not synchronized; the proxy refuses changes to them while Switchyard records, and replicating them may follow if users ask for it.
Realm settings, clients, roles, groups and the other structural configuration are not synchronized, which is why they are frozen during an upgrade; the proxy refuses changes to them while Switchyard records.

**What is Switchyard not?**
It is not a multi-region setup: each change reaches the proxy before the user's request completes, and the other cluster before it while a switch drains, so the latency between regions would slow down every login and refresh; it suits a planned switchover between regions, not running in both regions concurrently.
It is temporary, for an upgrade: the freeze on structural edits is too restrictive to run two clusters side by side for long.
It is not active-active: the proxy sends the requests that touch a user or a session to one cluster at a time, so the two clusters never change the same data concurrently.
Background jobs that run on both clusters, such as scheduled tasks of extensions, can still cause conflicts.
It synchronizes state, not operations: each change carries the user's or the session's whole state, and the last write wins.
Concurrent requests to one user or session are serialized to avoid conflicts and lost writes.

**What happens if the Switchyard proxy is down?**
All public traffic passes through the proxy, so users can't reach either cluster until it is back; it is a single point of failure during the migration window, by design.
Both clusters keep running, and the Switchyard extension never blocks or fails a Keycloak request because the proxy is unreachable.
Changes made while the proxy couldn't record them aren't replicated and are logged so they can be reconciled.
In an emergency, the load balancer can send traffic straight to the active cluster; the queue toward the other cluster is lost then, and the migration starts again from a new clone.
Existing single sign-on sessions keep working, but logins in progress have to start over, because their cookies and codes still carry the proxy's cluster markers.

**Is it safe to expose?**
Only the reverse proxy faces the public, and it answers `404` for the Switchyard extension's own endpoints in Keycloak; if you run the extension without the proxy in front, your load balancer blocks them.
Ingestion, node reports, status, cutover, capture, purge and the timeline live on an internal management port, and every machine-to-machine and management call needs a shared secret; only a read-only status page for the browser needs none, and an option limits it to the proxy's name without the secret.
The [threat model](threat-model.md) lists what an attacker could do with each endpoint and what stops them.

## Internal FAQ

**What is the single most important outcome?**
A user who logged in on the old cluster keeps working on the new one after the switch, and again on the old one after a rollback, with no visible interruption.
The end-to-end tests prove exactly that on real Keycloak containers with two different minor versions.

**Why not run both versions on one database?**
Keycloak migrates the schema on startup and does not support mixed versions on one database or one Infinispan cluster.

**Why does everything go through one proxy?**
One component switches public traffic between the clusters and puts all replicated changes in order, so the Keycloak nodes don't have to coordinate with each other.
The price is a single point of failure during the migration window; the proxy runs as a single instance while Switchyard records, and you replace it, or run several instances, only while Switchyard sleeps.
It works with multi-site deployments when it sits outside the sites, in front of them.

**Why wrap Keycloak's user provider instead of listening to events?**
Keycloak emits no event for many user changes, for example a used recovery code or a changed credential label, and its events for others name the user only by username.
The wrapped user provider, its user models and the wrapped federated storage sit under every write through Keycloak's user API, so one path captures every change, with or without an event.
Events still capture sessions, single-use records, revoked tokens and stored events.

**Why encrypt each queued item?**
The items carry credential material, such as password hashes and OTP secrets.
Only the Keycloak nodes hold the key, so the proxy, its logs and anyone who can read its queue see only what the proxy needs to order and route the items.
The key stays out of the database, so a database dump or backup does not reveal it either.

**How do I see how much latency Switchyard adds?**
With OpenTelemetry tracing enabled in Keycloak and the proxy, one trace follows each change from the login or refresh that made it, through the proxy, to the other cluster, and shows how long each hop takes.

**Why does the proxy sometimes deliver before it answers, instead of always using the queue?**
Outside a switch only one cluster serves traffic, so the proxy answers once it has queued a change and delivers it in the background; a slow peer then costs no change.
While a switch drains, a browser often follows a login with a request that lands on the other cluster, so the proxy applies the change on the peer before it answers the source cluster.
The queue remains the fallback when the peer is slow or down.
<!-- R-DLV-8, D-67 -->

**What happens while the new cluster is built for hours?**
The proxy queues the changes for it, the first `64M` in memory and the rest in encrypted files on its disk, up to `switchyard.queue.max-size`, `2G` by default, which holds about 2 hours of 10 logins and 100 refreshes per second.
Once the new cluster is ready, the proxy delivers the queue in order, and a switch waits until it has caught up.
The files only save memory: a restart of the proxy still loses the queue.
<!-- R-PRX-68, D-206 -->

**What could make this fail?**
Ignoring the operational preconditions, especially key rotation and structural edits.
The multi-node edge cases accepted in the known limitations, for example a change that a node sends without the race guard's lock, which can arrive after a newer one.
Changes that happen while the proxy is unreachable, or while its queue is full because the other cluster was down for too long: they are logged on the cluster, and an admin can resync the affected users and sessions.
The proxy itself: it runs as a single instance, so it cannot be clustered and is a single point of failure during the migration window; a restart keeps its mode in a state file but loses the queue, in memory and on disk; a graceful stop logs how many batches each cluster loses, and then the administrator clones the database again or resyncs the users who changed.

**What are we deliberately not doing yet?**
Rolling updates of the proxy and several proxy instances during the migration window are not planned: you replace the proxy, or run several instances, while Switchyard sleeps.
Comparing tokens or HTTP responses between versions is a later extension; the design leaves room for it but does not build it.

**When can I download a release?**
Now: Switchyard 0.1.0 is out, with the extension, the proxy, their checksums and SBOMs ([007 spec](../.spec/specs/007-release/spec.md)).
While the repository is private, the [releases](https://github.com/ahus1/switchyard-for-keycloak/releases) are visible to preview users with read access to it; the [operations guide](operations.md#download) says how to verify the files.

**What has been delivered so far?**
Each milestone's spec lists its acceptance criteria, and every requirement has an automated test on real Keycloak containers with two different minor versions:

- Milestone 1, the walking skeleton: a session survives the switch and the rollback ([001](../.spec/specs/001-walking-skeleton/spec.md)).
- Milestone 2a: every replicated feature of a user, offline sessions, and resync of what could not be sent ([002](../.spec/specs/002-single-upgrade/spec.md)).
- Milestone 2b: several nodes per cluster, the race guard, and flows that span the switch, also with Keycloak's `stateless` feature ([003](../.spec/specs/003-multi-node/spec.md)).
- Milestone 2c: sleeping and waking, a restarted proxy that keeps its mode, and tracing ([004](../.spec/specs/004-operating/spec.md)).
- Milestone 2d: credential writes without events, service-account sessions, and stored events ([005](../.spec/specs/005-completeness/spec.md)).
- Milestone 2e: users of a user federation without import, capture through the wrapped user provider, verifiable credentials, and end-to-end encryption of queued items ([006](../.spec/specs/006-federated-users/spec.md)).
- Milestone 2f: the proxy enforces the freeze on structural edits and UMA permissions while Switchyard records, with rules for custom endpoints ([015](../.spec/specs/015-security-gaps/spec.md)).
- Milestone 2g: the proxy sends the forwarding headers of Keycloak's `--proxy-headers` type, `Forwarded` or `X-Forwarded-*`, and holds device and CIBA polls, requests with a bearer token, and admin and SCIM requests for a user while it drains ([013](../.spec/specs/013-completeness/spec.md)).
- Milestone 2h: metrics of what each node sends, also while Switchyard sleeps, so operators size the queue before they wake it, and of the proxy's queue, delivery and replication lag, with a Grafana dashboard and example alerts ([011](../.spec/specs/011-metrics/spec.md)).
- Milestone 2i: the queue for the cluster that serves no traffic spills to encrypted files on the proxy's disk, so it bridges a build of that cluster that takes hours ([018](../.spec/specs/018-queue-spill/spec.md)).
- Queue complexity: the proxy's queue stays fast with tens of thousands of batches in memory, and a held request goes on as soon as the batches it waits for are applied, with a trace span that shows what it waited for ([019](../.spec/specs/019-queue-complexity/spec.md)).
- Hardening for first-time operators, on-call SREs and security reviewers: a preflight check, reports from each node, a timeline of every switch, a switch in one request with a forced form for emergencies, and SAML logouts that continue on the other cluster ([009](../.spec/specs/009-hardening/spec.md)).
- Releases: CI on every supported upgrade path, a nightly build, and releases with checksums and SBOMs ([007](../.spec/specs/007-release/spec.md)).
