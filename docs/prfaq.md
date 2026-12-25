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
A small Keycloak extension on each cluster records logins, token refreshes, logouts and user changes, and sends them to the other cluster moments later, through the Switchyard controller or directly, and during a switch before the user's request completes.
Each cluster keeps every change in its own database until the other cluster has applied it, so a network failure, a crashed node or a restart of the controller delays a change, but does not lose it.
Switchyard proxies sit in front of both clusters, and the controller lets the operator switch public traffic from blue to green with one call.
Logins already in progress finish where they started; everything else moves over.
Users keep their sessions and refresh tokens, and applications need no changes.

If the new version shows a problem, the operator switches back the same way.
Because the clusters keep synchronizing in both directions, sessions created on the new version still work on the old one.

"An upgrade should be a routine traffic switch with an undo button, not a maintenance window," said the Switchyard maintainers.

To try it, wake Switchyard on the running cluster, clone its database once Switchyard says it is ready to clone, start the new version on the clone with the Switchyard extension, put Switchyard proxies in front of both, and switch through the controller when the new cluster has caught up.
Developers can explore all of this locally in a sandbox that starts both clusters, a controller and a proxy with one script.

## External FAQ

**Who is this for?**
Operators of self-hosted Keycloak who need upgrades without downtime and with a fast rollback.
Many of them use Switchyard once, for one upgrade, so it has to work the first time for someone who has never used it: Switchyard checks the setup before it acts, refuses what would go wrong, and says what to do next.

**Which upgrades does it cover?**
Minor and major upgrades of Keycloak; today, upgrades from Keycloak 26.6 to 26.8 and from one 26.8 patch release to a later one, and a later version such as 27.0 once it is tested.
Both clusters run the same Switchyard version.
You install Switchyard once and leave it asleep between upgrades, where it adds no overhead; you wake it before an upgrade, so patch releases and releases of your own extensions use the same switch.
You can run several proxy instances while it sleeps or records, so the loss of one does not stop public traffic.
One controller coordinates them and orders the changes that pass through Switchyard.

**Can I use it for other changes than an upgrade?**
Yes, for any change that moves Keycloak to a new cluster with its own database, on the same Keycloak version or a newer one.
A database upgrade is the closest fit: clone the database to the new database version, start the green cluster on it, and switch.
The same applies to moving to new infrastructure, such as another database host or another platform.
A switchover from one region to another works too, with the proxy outside both regions: with the direct route, the clusters send their changes to each other in the background, and only around a switch, when the changes go through the controller, does the latency between the regions add to logins and refreshes.

**Will my users be logged out?**
No.
Sessions keep their IDs and start times on both clusters, so existing refresh tokens and SSO cookies keep working after the switch and after a rollback.

**What about someone who is halfway through logging in when I switch?**
The proxy keeps every step of a login flow on the cluster where it started, including the client's code exchange, even for confidential clients that redeem the code from their backend.
New logins start on the cluster being switched to.
The operator requests the new cluster's mode with a drain time; the proxy drains for that time, then switches once the new cluster has the queued changes, waiting only briefly for requests still on the old cluster.
A request that finishes late can send a change after the switch and overwrite a newer change on the new cluster.
A login still open when the drain ends starts again on the new cluster.

**How do I roll back?**
Switch the mode back.
Rollback uses exactly the same mechanism as the forward switch.

**What do I have to do before and during the migration window?**

- Send all traffic to the clusters through the proxy, including back-channel and admin calls.
- Wake Switchyard, and take the database copy once the status says the database is ready to clone.
- Give each cluster's database space for the changes it keeps until the other cluster has applied them.
- Keep online sessions in the database, which is Keycloak's default.
- Don't rotate realm keys.
- Use the same public hostname on both clusters.
- Keep the clocks of the proxy and the nodes in sync within 2 seconds.
- Run LDAP and federation syncs only on the active cluster.
- Freeze configuration changes to realms, clients, roles, groups, organizations, identity providers and flows.

Refresh token rotation may stay on; it behaves as on a single cluster.

**What is synchronized?**

- Users, including users of a user federation, with their credentials, role, group and organization memberships, consents, identity provider links and verifiable credentials.
- Sessions, online and offline, including those of service accounts, and logouts.
- Single-use records and revoked tokens, such as device codes and used action tokens.
- The stored user and admin events.

The resources of user-managed access (UMA) that users own and the permissions they share are not synchronized; the proxy refuses changes to them while Switchyard records, and replicating them may follow if users ask for it.
Realm settings, clients, roles, groups and the other structural configuration are not synchronized, which is why they are frozen during an upgrade; the proxy refuses changes to them while Switchyard records.

**What is Switchyard not?**

- It is not a multi-region setup: one cluster serves at a time; on the proxy route, and on either route around a switch, each change reaches the controller before the user's request completes, and the other cluster before it while the switch drains.
  It suits a planned switchover between regions, not running in both regions concurrently.
- It is not permanent: it is meant for an upgrade, and the freeze on structural edits is too restrictive to run two clusters side by side for long.
- It is not active-active: the proxy sends the requests that touch a user or a session to one cluster at a time, so the two clusters never change the same data concurrently.
  Background jobs that run on both clusters, such as scheduled tasks of extensions, can still cause conflicts.
- It does not replay operations: each change carries the user's or the session's whole state, and the last write wins.
  Concurrent requests to one user or session are serialized to avoid conflicts and lost writes.

**What happens if Switchyard is down?**
If one public proxy is down, the others keep serving.
If the controller is unreachable, an established proxy keeps serving with its last configuration, but a new proxy waits for the controller before it serves, and no switch starts or completes.
Each cluster keeps every change in its own database until the other cluster has applied it, and sends it again until then, so a restart of the controller or of a Keycloak node delays changes, but loses none.
With the direct route, the clusters send their changes to each other without the controller, except during a switch.
The Switchyard extension never fails a Keycloak request because the controller or the other cluster is unreachable; a request fails only if its own database cannot store the change.
During a switch, a request may reach a cluster before a change it needs.
In an emergency, the load balancer can send traffic straight to the active cluster; the other cluster becomes a safe target of a switch again once a controller runs and both clusters have sent what they hold.
Existing single sign-on sessions keep working, but logins in progress have to start over, because their cookies and codes still carry the proxy's cluster markers.

**When can I clone the database, and can I switch more than once?**
Wake Switchyard on the serving cluster, wait until the status page says it is ready to clone, then start the new cluster on a fresh clone.
Users keep working during the wait.
If Switchyard cannot see the cluster's membership, check that every deployed node reports before you clone.
To rebuild the new cluster before it first serves traffic, take another fresh clone of the serving database: Switchyard refuses a clone taken before the wake's mark, but cannot tell an older snapshot of the same cycle, which lacks changes already delivered.
You can switch and roll back as often as you need until Switchyard sleeps; after the next wake, the other cluster needs a fresh clone.

**Do users wait for the other cluster?**
With the direct route, outside a switch, no: Keycloak records the change in its own database and answers, and the other cluster follows a little behind.
On the proxy route, a request waits for the controller to take the change, not for the other cluster.
Before it sends users to the other cluster, Switchyard checks that the cluster has caught up.
During a switch, a request may wait briefly for the delivery, because the user's next request can reach the other cluster.

**How do I know whether I can roll back?**
After a switch to green, the status page says whether you can request the rollback to blue now, what blocks it, and whether blue catches up.
Switchyard checks again when you request it.
If the new cluster goes down during a switch, you can cancel the drain and return to the cluster you left.

**What if the controller restarts during the upgrade?**
Both clusters send their outstanding changes again by themselves, and a change applied twice takes effect once.
The status page shows the progress in both directions.
A controller that lost its state file reads the routing decision from the clusters' databases, and stays unready rather than guess when one cluster alone cannot prove which cluster serves.
Once Switchyard sleeps on green, it recovers from green alone, even after you retired blue.
A change that fails for good stays in its cluster as a dead letter until you fix the cause and requeue it; no failure of the controller alone needs a new clone.

**What does it cost?**
While Switchyard records, each change costs extra database writes and space on both clusters until the other cluster has applied it, including the changes made while the new cluster is built.
If Keycloak cannot store a change, it rolls the change back and the request fails; an unreachable controller or cluster does not.
With its default settings, Keycloak creates or updates the extension's tables at startup, and they stay when you remove the extension.
Upgrade Switchyard itself only while it sleeps.

**Is it safe to expose?**
Only the reverse proxy faces the public, and it answers `404` for the Switchyard extension's own endpoints in Keycloak; if you run the extension without the proxy in front, your load balancer blocks them.
Ingestion, node reports, status, cutover, capture, purge and the timeline live on the controller's internal port, and every machine-to-machine and management call needs a shared secret; only a read-only status page for the browser needs none, and an option limits what it shows without the secret.
The [threat model](threat-model.md) lists what an attacker could do with each endpoint and what stops them.

## Internal FAQ

**What is the single most important outcome?**
A user who logged in on the old cluster keeps working on the new one after the switch, and again on the old one after a rollback, with no visible interruption.
The end-to-end tests prove exactly that on real Keycloak containers with two different minor versions.

**Why not run both versions on one database?**
Keycloak migrates the schema on startup and does not support mixed versions on one database or one Infinispan cluster.

**Why separate public proxies from the controller?**
Several proxies route public traffic, while one controller coordinates their modes and puts changes that pass through it in order.
With the direct route, the nodes send their changes to the other cluster themselves while no switch runs, and the controller orders them only during a switch.
The controller is still a single point of coordination, but established proxies continue serving if they lose contact with it.
Switchyard works with multi-site deployments when it sits outside the sites, in front of them.

**Why wrap Keycloak's user provider instead of listening to events?**
Keycloak emits no event for many user changes, for example a used recovery code or a changed credential label, and its events for others name the user only by username.
The wrapped user provider, its user models and the wrapped federated storage sit under every write through Keycloak's user API, so one path captures every change, with or without an event.
Events still capture sessions, single-use records, revoked tokens and stored events.

**Why encrypt each queued item?**
The items carry credential material, such as password hashes and OTP secrets.
Only the Keycloak nodes hold the key, so the controller, its logs and anyone who can read its queue see only what the controller needs to order and route the items.
The key stays out of the database, so a database dump or backup does not reveal it either.

**How do I see how much latency Switchyard adds?**
With OpenTelemetry tracing enabled in Keycloak and the controller, one trace follows each change from the login or refresh that made it, through the controller, to the other cluster, and shows how long each hop takes.

**Why does the controller sometimes deliver before it answers, instead of always using the queue?**
Outside a switch only one cluster serves traffic, so the controller answers once it has queued a change and delivers it in the background; a slow peer then costs no change.
While a switch drains, a browser often follows a login with a request that lands on the other cluster, so the controller applies the change on the peer before it answers the source cluster.
The queue remains the fallback when the peer is slow or down.
<!-- R-DLV-8, D-67 -->

**What happens while the new cluster is built for hours?**
The controller queues the changes for it, the first `64M` in memory and the rest in encrypted files on its disk, up to `switchyard.queue.max-size`, `2G` by default, which holds about 2 hours of 10 logins and 100 refreshes per second.
Once the new cluster is ready, the controller delivers the queue in order, and a switch waits until it has caught up.
A full queue only delays changes, which wait in the source cluster's database; plan that database's space for the hours the new cluster takes.
The files only save memory: a restart of the controller empties the queue, and the clusters send its changes again from their outboxes.
<!-- R-PRX-68, D-206 -->

**What could make this fail?**

- Ignoring the operational preconditions, especially key rotation and structural edits.
- The multi-node edge cases accepted in the known limitations, for example both clusters changing the same user or session at the same moment while a switch drains.
- The controller: while it is down, no switch starts or completes, and the changes on the proxy route wait in the clusters' outboxes until it is back; a restart keeps its mode in a state file and loses no recorded change.

**What are we deliberately not doing yet?**
Switchyard switches all users at once, and leaves these directions for later:

- Canary routing: the proxy sends chosen users, applications or sessions to the new version before the switch, while everyone else stays on the old one.
  Application teams try the new version with real logins, and return to the old one without logging in again if something breaks.
- Comparing the two versions: the proxy sends the same requests to both clusters and compares the tokens and responses they return.
  A claim that a mapper now fills differently, or an error that changed, shows up before any user meets it; the design leaves room for it.

The [roadmap](../.spec/roadmap.md#not-scheduled) lists these with what they would cost.

**When can I download a release?**
Now: the [releases](https://github.com/ahus1/switchyard-for-keycloak/releases) hold each version's extension and proxy, with their checksums and SBOMs ([007 spec](../.spec/specs/007-release/spec.md)).
The pre-release [`nightly`](https://github.com/ahus1/switchyard-for-keycloak/releases/tag/nightly) holds the same files built from the latest commit on `main` that passed CI, to check whether a bug is fixed, not for production.
The [operations guide](operations.md#download) says how to verify the files.

**What has been delivered so far?**
Switchyard is ready for a first trial migration in a test environment: it keeps users and sessions in sync between two clusters of several nodes each, and switches traffic between them and back while users keep their sessions.
Each spec lists its acceptance criteria, and the automated tests run them on real Keycloak containers with two different minor versions.
It is not ready for production yet: it has not run under a load test, and no one has tried it on a copy of their own deployment.
The next step is a first user who runs a migration with it in a test or staging environment and reports what happened.
The [roadmap](../.spec/roadmap.md#done) lists what is done and what may come next, and the [feedback page](feedback.md) the questions that a first migration would answer.
