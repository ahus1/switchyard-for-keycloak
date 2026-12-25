# Operations guide

This guide is for three readers: the administrator who installs Switchyard and runs an upgrade, the on-call SRE who watches the migration window, and the migration consultant who runs upgrades for many customers and hands each one over.
It covers one upgrade: `BLUE` runs the current version, `GREEN` the new one on a clone of `BLUE`'s database, and the proxy in front of both switches traffic between them and back.

Read [How Switchyard works](#how-switchyard-works) first, then follow the [checklist](#checklist), which links each step to its details.
On call, start at the [runbook](#runbook).
To try the procedure before production, run the [Compose example](../examples/compose/README.md), which uses TLS everywhere, or the [developer sandbox](sandbox.md); their helper scripts send the same requests as the commands below.
The [reference](reference.md) lists every option, endpoint, status field and log message, the [architecture guide](architecture.md) explains how Switchyard works inside Keycloak and the proxy, and the [threat model](threat-model.md) what it protects against.
Forward the page [for application owners](applications.md) to the teams whose applications log in through Keycloak; it tells them what they may notice and what they must not change during the migration window.

Switchyard aims at minor and major upgrades of Keycloak, with a rollback to the version you started from.
Between patch releases, Keycloak's own rolling update may already be enough: when `kc.sh update-compatibility check` allows a rolling update and you need no rollback with the sessions kept, you don't need Switchyard.

## How Switchyard works

Everyone who runs or watches an upgrade needs these few ideas; each step of the checklist follows from them, and they help with a case this guide does not list.

With the proxy route, the default and the route of every switch, the nodes send their changes to the controller, which applies them on the other cluster:

```mermaid
flowchart TB
    clients["Browsers and applications"]
    operator["Operator"]

    public["Switchyard public proxies<br/>regular port 8443"]
    controller["Switchyard controller<br/>regular port 8443"]

    subgraph green["GREEN cluster"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database,<br/>a clone of BLUE's")]
        greenNodes --- greenDb
    end

    subgraph blue["BLUE cluster"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    clients -- "HTTPS" --> public
    operator -- "status, cutover,<br/>capture, route" --> controller
    public <-- "state, holds" --> controller
    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    controller <-- "changes, capture state,<br/>node reports" --> blueNodes
    controller <-- "changes, capture state,<br/>node reports" --> greenNodes
```

With the direct route, which you can choose while no switch runs, the nodes send their changes to the other cluster themselves:

```mermaid
flowchart TB
    clients["Browsers and applications"]
    operator["Operator"]

    public["Switchyard public proxies<br/>regular port 8443"]
    controller["Switchyard controller<br/>regular port 8443"]

    subgraph green["GREEN cluster"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database,<br/>a clone of BLUE's")]
        greenNodes --- greenDb
    end

    subgraph blue["BLUE cluster"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    clients -- "HTTPS" --> public
    operator -- "status, cutover,<br/>capture, route" --> controller
    public <-- "state, holds" --> controller
    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    controller <-- "capture state,<br/>node reports" --> blueNodes
    controller <-- "capture state,<br/>node reports" --> greenNodes
    blueNodes <-- "changes" --> greenNodes
```

In both, the controller and proxies reach each cluster on one URL, a load balancer in front of that cluster's nodes, and a load balancer or ingress may sit in front of the public proxies.
Each role also exposes health and metrics on its management port, `9000` by default; keep that port and the controller's regular port private.

- **Two clusters, two databases.**
  `BLUE` and `GREEN` are separate Keycloak clusters, each with its own database and its own Infinispan, and they share no cluster traffic.
  With the direct route, each node sends its changes to the other cluster's URL over HTTPS, and nothing else passes between them.
  `GREEN` starts on a clone of `BLUE`'s database and migrates it to the new version; Keycloak migrates a database only forward, so `BLUE` keeps running on its own database, ready for a rollback.
- **Proxies in front, one controller.**
  Users, applications, administrators and the admin console reach Keycloak only through the public proxies.
  The controller coordinates the mode that each proxy applies to decide which cluster serves them.
- **The same users and sessions on both.**
  After each Keycloak transaction that changes users, sessions or a few short-lived records, the Switchyard extension on that node sends the change as a batch to the other cluster, usually before the user's request completes.
  With the proxy route, the default, the node sends the batch to the controller, which applies it on the other cluster; with the direct route, which you choose, the node sends it to the other cluster's URL itself, see [The route of replication](#the-route-of-replication).
  The clone gives both clusters the same keys and the same realm configuration, and both use the same public hostname, so a session, a token or a cookie from one cluster works on the other.
- **The freeze.**
  Switchyard replicates users and their sessions, not the realm configuration, so realm settings, clients, roles, groups, flows and keys stay frozen during the migration window, from the clone until you no longer need the rollback.
  While Switchyard records, the proxy refuses such edits through it, see [The freeze](#the-freeze).
- **Recording and sleeping.**
  The extension captures and sends changes only while Switchyard records; while it sleeps, it adds no overhead.
  You wake it before you clone `BLUE`'s database, so every change after the clone reaches `GREEN`.
  Between upgrades, it can stay installed asleep.
- **The queue.**
  Until `GREEN` runs and is ready, the controller keeps the changes for it in a queue in memory and spill files, and delivers them in order once `GREEN` is ready.
  A pending batch is only delayed.
  A restart of the controller loses its queue, and the clusters send the lost changes again from their outboxes; a public proxy restart loses nothing.
- **The outbox.**
  A node keeps each change it records in its cluster's database until the other cluster has applied it, and the cluster's nodes send it again until it arrives, see [The outbox](#the-outbox).
  A change that the other cluster refuses to apply, for example because a role it names does not exist there, becomes a dead letter in the outbox until you fix the cause and requeue it.
- **Draining.**
  A login in progress and an authorization code exist only on the cluster that started them, because Keycloak keeps them in memory and Switchyard does not replicate them.
  So a request for the other cluster's mode starts a drain: new requests go to the new cluster, while the logins that started on the old one finish there, and when the drain time has passed the proxy switches by itself.
  The controller refuses a switch to a cluster that is not ready, has pending batches or does not record.

The [architecture guide](architecture.md) explains each of these in depth.

## Supported versions

Each Switchyard release supports upgrades between the Keycloak versions on the page [Supported Keycloak versions](supported-versions.md), with the rollback to the version you started from; the page also lists the upgrade paths that CI tests, and the release notes on GitHub repeat it.
A patch release of a supported minor release works too; the [preflight check](#the-preflight-check) warns about a minor release that no test covers.

Both clusters run the same Switchyard version; to change it, see [Upgrade Switchyard](#upgrade-switchyard).

## Checklist

This is the one path through an upgrade, in the order you act, from installing the extension to removing Switchyard.
Each step says how to check that it worked, and links to its details.
The [Compose example](../examples/compose/README.md#walkthrough-an-upgrade-and-a-rollback) walks through the same steps with `curl`.

1. **Check the preconditions**: one URL per cluster behind a load balancer that routes only to ready nodes, the freeze, TLS, a queue large enough for the time a clone takes, and database space for the outbox of each cluster.
   Check: each item of [Preconditions](#preconditions) holds for your deployment.
2. **Block the extension's endpoints** in every load balancer that reaches Keycloak without the proxy, before any node starts with the extension, see [Block the extension's endpoints](#block-the-extensions-endpoints).
   Check: `/realms/master/switchyard/capture` answers `404` or `403` from outside.
3. **Install the extension asleep** on every node of the running cluster, here `BLUE`, with its [start options](#start-keycloak-with-the-extension), and restart the nodes one at a time; keep your current `--proxy-headers` setting for now.
   Every node needs the extension before Switchyard wakes, because a node without it does not capture its writes.
   With Keycloak's [metrics](#metrics) on, the nodes count what they would send, so you can size the queue from your traffic before you wake Switchyard.
   Check: no node logs a `WARN` or `ERROR` line from `org.keycloak.switchyard` at startup, and `/realms/master/switchyard/capture` answers `401` without the secret on the cluster's URL from the proxy's network.
4. **Start the controller and proxies** in mode `BLUE`, with the controller's [state file](#the-state-file) on a persistent volume, [put the proxies in the traffic path](#put-the-proxy-in-the-traffic-path), and restart `BLUE`'s nodes one at a time with `--proxy-headers` set to the proxies' `switchyard.proxy-headers`, only if their setting differs.
   Check: the [status](#cutover) shows `mode` `BLUE`, `BLUE` `ready`, its `switchyardVersion` equal to `proxyVersion`, and its capture `state` `SLEEPING`; a login through the public URL works.
5. **Wake Switchyard** with the capture state `RECORDING`, and wait until the status shows that all nodes record, see [Wake before an upgrade](#wake-before-an-upgrade).
   Check: the status shows `capture` `RECORDING`, `BLUE`'s capture `state` `RECORDING` with an `ageMillis` larger than its `refreshIntervalMillis`, and `cloneReady` `true`.
6. **Clone `BLUE`'s database and start `GREEN`** on it, with the extension and the cluster name `GREEN`, see step 2 of the [cutover procedure](#cutover).
   Check: the status shows `GREEN` `ready`, with its `keycloakVersion` the new version, `pending` near `0` and `failed` `0`, and both clusters' `capture.outbox` with `deadLetters` `0` and only the few `pending` entries of the latest changes.
   Optionally, choose the [direct route](#the-route-of-replication) now, so a restart of the controller until the switch loses no change.
7. **Switch** by requesting the mode `GREEN`; the mode becomes `DRAINING_TO_GREEN` for the drain time, and the proxy then switches by itself.
   Check: the status shows the mode and `cutover`; new logins reach `GREEN`.
8. **Wait for the switch** to finish, or end the drain early when the logins started on `BLUE` have finished.
   Check: the status shows `mode` `GREEN`, and a refresh token issued by `BLUE` works.
9. **Watch `GREEN`**, and [roll back](#cutover) by requesting `BLUE` if needed.
   Check: `BLUE` stays `ready` with `pending` near `0` and `failed` `0`, and both outboxes without dead letters, so a rollback is possible at any time.
10. **Put Switchyard to sleep** when you [no longer need the rollback](#decide-when-to-give-up-the-rollback), see [Sleep after an upgrade](#sleep-after-an-upgrade).
    Check: the status shows `capture` and every running cluster's capture `state` as `SLEEPING`.
11. **Stop the old cluster**.
    Check: the status shows the old cluster not `ready`, and its `pending` reaches `0` on its own, as the controller discards what the sleep ended, see [Sleep after an upgrade](#sleep-after-an-upgrade).
12. **Hand over or remove**: [hand the proxy over](#hand-over-the-proxy) to the team that runs Keycloak for the next upgrade, or [remove Switchyard](#remove-switchyard).
    Check: the team that runs Keycloak monitors the proxy, or no request passes through it any more.

## Preconditions

Before you install anything, check that your deployment keeps these during the migration window, from cloning `BLUE`'s database until you stop the cluster you no longer need:

- Start `GREEN` from a database clone of `BLUE` taken after every `BLUE` node records, see [Wake before an upgrade](#wake-before-an-upgrade).
- Don't rotate, add or reprioritize realm keys; the clone shares them, so tokens from one cluster are valid on the other.
- Give both clusters the same public hostname (`--hostname`), so the token issuer and the cookies are the same.
- Keep the clocks of the controller, proxies and every Keycloak node in sync to within 2 seconds, for example with NTP: the controller refuses a wake and the start of a cutover with `CLOCK_DIFFERS` while a node's clock differs from its own by more, and a cluster refuses a batch that it would apply after the time the controller gives it, and a token issued on one cluster is checked on the other.
- Give both clusters the same user federation backends, for example the same LDAP directory, and keep them reachable from both; a user of a user federation is the same user on both clusters only if both see the same entry.
- Run periodic LDAP and user federation syncs only on the active cluster.
- Freeze structural changes: realm settings, clients, client scopes, protocol mappers, roles, groups, organizations (their settings, domains, identity provider links and groups), identity providers, authentication flows and keys.
  Switchyard replicates users, their memberships and their sessions, not the realm configuration.
  While Switchyard records, the proxy refuses these edits, see [The freeze](#the-freeze).
- Don't use **Remove imported users** or **Unlink users** of a user federation; they change users in bulk, without naming them, and the proxy refuses them while Switchyard records.
- Send all traffic through the proxy: browsers, applications on the back channel (token, introspection, userinfo, logout), the admin REST API and the admin console.
  The only exception is an [urgent edit](#an-urgent-edit-while-switchyard-records), which you make on both clusters.
- Make each write that a rule of your [rules file](#the-rules-file) opens on both clusters, as for an urgent edit.
- Don't call an endpoint of your extensions that changes data on a `GET` during the window: the proxy forwards every `GET`, and its rules apply only to `POST`, `PUT`, `PATCH` and `DELETE`, so it cannot refuse such a change.
- Change users only through Keycloak's user API, as the admin console, the admin REST API, logins and user federations do: not directly in the database, and not with an extension that writes Keycloak's user tables on its own.
  Switchyard captures only these changes; [resync](#failed-dispatches-and-resync) a user whom you changed in another way.
- Don't start a node with a realm import (`--import-realm` or `kc.sh import`) during the window; an import changes only the cluster that runs it, and a switch runs none.
- Give each cluster one URL for the proxy, a load balancer that routes only to ready nodes, see [A load balancer in front of each cluster](#a-load-balancer-in-front-of-each-cluster).
- Keep the controller's regular port, the management ports and the Keycloak instances on the internal network.
- Use TLS between the components, see [TLS](#tls).
- Keep `BLUE` and `GREEN` in separate Keycloak clusters: block the cluster traffic between them with network policies, and clean the clone as step 2 of the cutover describes.
  For the [direct route](#the-route-of-replication), allow each cluster's nodes to reach the other cluster's URL over HTTPS.
- Size the controller's queue for the time the clone and the start of `GREEN` take, see [Size the queue](#size-the-queue).

### A load balancer in front of each cluster

The proxy and controller each reach a cluster on one configured URL, `switchyard.clusters.blue.url` or `switchyard.clusters.green.url`: the proxy routes public traffic, and the controller delivers batches and reads capture reports.
Make that URL a load balancer that routes only to the nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up for any cluster, for example a Kubernetes Service with Keycloak's readiness probe.

The controller considers a cluster ready while the extension's capture report at `/realms/master/switchyard/capture` on that URL answers `200`; Keycloak serves it only after its startup and database migration.
It delivers to a cluster and switches to it only while the cluster is ready.
A wrong secret (`401`) or a cluster without the extension (`404`) shows as not ready, and the controller names the cause when it refuses a switch.
Neither role needs access to Keycloak's management port, `9000` by default; only Keycloak's own probes and your monitoring use it.

### Size the queue

The controller queues the changes for `GREEN` from the moment you clone `BLUE`'s database until `GREEN` is ready and has caught up, so the queue must hold at least the changes made while you clone the database and start `GREEN`.
A full queue rejects further changes, which wait in the [outbox](#the-outbox) of the cluster that sent them until the queue has room again.

`switchyard.queue.max-size` counts the JSON size of the queued changes, and on disk the bytes their files take.
One MB of queue holds about:

| Change | Size | Per MB |
|---|---|---|
| Login (two batches: login and code exchange) | 4.0 KB | 250 logins |
| Token refresh | 2.0 KB | 500 refreshes |
| Logout | 0.7 KB | 1,400 logouts |
| Change to a user, such as a new password | 1.9 KB | 520 changes |

These sizes come from a session with one client and a user with a password and two realm roles.
Logins and refreshes carry only the session; a change to the user adds a batch with the user.
A login sends the session twice: once when the user has logged in, so that the other cluster knows the session before the browser follows the redirect, and once when the client exchanges the code for its tokens, which changes the session again.
Attributes, more credentials, groups, client roles and sessions with several clients make the batches larger, so plan with a margin, for example half these numbers.

One GB of queue so holds about 250,000 logins or 500,000 refreshes.
Single-use records and revoked tokens add small batches, for example for a device authorization, a used action token or a revoked token.

To estimate the time the queue can bridge, divide the limit by the rate of changes.
For example, 10 logins and 100 refreshes per second need 10 × 4.0 KB + 100 × 2.0 KB = 240 KB per second, so the default `2G` lasts about 2 hours, or 1 hour with the margin.
If your clone and the start of `GREEN` take longer, raise the limit.
To size it from your own traffic, turn on the metrics some days before and read what the nodes would send, see [Size the queue from the metrics](#size-the-queue-from-the-metrics).

#### Memory and disk

The controller keeps the first `switchyard.queue.memory-size` of each cluster's queue in memory, `64M` by default, which lasts about 4 minutes in the example.
Beyond that, the queue of the cluster that serves no traffic spills to encrypted files in `switchyard.queue.spill-directory`, up to `switchyard.queue.max-size` for memory and files together, and the controller reads them back as that cluster takes its batches.
The queue of the serving cluster never spills, so its limit is `switchyard.queue.memory-size`.
A cutover waits until the spill is read back, see [While a cluster is behind its spill](#while-a-cluster-is-behind-its-spill).

The files are scratch space, not persistence: the controller deletes them when it starts, so a controller restart still loses the queue, and the clusters send its changes again, see [After a controller restart](#after-a-controller-restart).
The container image writes them to `/home/build/spill`.
Give that directory a volume of its own, apart from the [state file's](#the-state-file), as the [Kubernetes notes](#kubernetes-notes) show; it needs no persistence, so a Kubernetes `emptyDir` with a size limit fits.
Put it on a local SSD or a fast block volume.
Avoid a network filesystem, whose writes can stall for seconds: the batches waiting to be written then reach their bound of 10,000, and the controller rejects further batches, which wait in the outbox of the cluster that sent them.
Avoid a volume in memory, such as an `emptyDir` with the medium `Memory`, which puts the spill back into the container's memory.
Only one cluster spills at a time, and the controller never lets the queue's memory and files together pass `switchyard.queue.max-size`, so a volume of that size suffices.
The controller logs a `WARN` line when it starts if the directory has less free space, and the [preflight check](#the-preflight-check) warns about it at each run; the controller refuses to start if it cannot create, empty or write the directory.
If a write fails, for example because the disk is full or the record would pass `switchyard.queue.max-size`, the controller logs the batch with its outbox entries and counts it as failed, and the cluster that sent it sends its changes again from its [outbox](#the-outbox).

To run without a disk, set `switchyard.queue.spill-directory` to an empty value: the controller then keeps the whole queue in memory, bounds it by `switchyard.queue.memory-size` and ignores `switchyard.queue.max-size`, so raise `switchyard.queue.memory-size` and the heap for the time your clone takes.

<!-- markdownlint-disable-next-line MD033 -->
<a id="the-proxys-heap"></a>

#### The controller's heap

The controller keeps the batches in memory as Java objects with the encrypted bodies as bytes, which take about as much memory as their JSON plus the overhead of the objects.
Size its heap from about 1.6 times `switchyard.queue.memory-size` per cluster, as the limit counts the batches' JSON and the objects that hold a batch in memory take up to 1.6 times its JSON, plus about 40 MB per cluster for the batches that wait to be written to the spill, plus what the controller needs without a queue: with the defaults, (1.6 × 64 MB + 40 MB) × 2 is about 290 MB for the queues.
The batches in the spill files take no heap: the controller keeps only a few counters and the details of two records for each spill, however many batches the files hold.
The files don't count against the heap, but the operating system caches what the controller writes, and in a container with a memory limit that cache counts against the limit.
Leave room in the limit beyond the heap for it, for example 1 GB; with too little, single writes stall for a few hundred milliseconds while the cache is written back, which the alert `SwitchyardSpillWriteSlow` shows.
Check the heap with the JVM's metrics while the queue is full in memory, for example `jvm_memory_used_bytes{area="heap"}` and `jvm_gc_pause_seconds`, see [Metrics](#metrics).

### Size the outbox

While Switchyard records, each cluster's database keeps an [outbox](#the-outbox) entry for each change until the other cluster has applied it, and the other cluster's database keeps a receipt of each change it applied until Switchyard sleeps. <!-- R-DOC-67 -->
Plan the space for both in each cluster's database, as a full database fails the users' requests.

The outbox grows for as long as the other cluster does not take its entries, so size it for the longest such time you expect:

- from the wake until `GREEN`, started on the clone, has caught up, which includes the time to clone `BLUE`'s database and to start `GREEN`;
- an outage of the other cluster or of the controller;
- after a cutover, the time that the cluster you left stays stopped, for example for an upgrade, while you still want it as the target of a rollback.

Receipts grow for the whole recording cycle, by one for each change that the cluster applied, however short the outbox stays.

Measure the growth on your own traffic: wake Switchyard while only `BLUE` runs, and read the size of the tables `SWITCHYARD_OUTBOX`, `SWITCHYARD_DISPATCH` and `SWITCHYARD_OWNER` twice, for example an hour apart, on PostgreSQL with `SELECT pg_size_pretty(sum(pg_total_relation_size(c.oid))) FROM pg_class c WHERE c.relname IN ('switchyard_outbox', 'switchyard_dispatch', 'switchyard_owner');`.
Their growth per hour times the hours of the longest interruption, with a margin, for example twice that, is the space the outbox needs.
Without a measurement, plan with about 2.2 KB per outbox entry and 300 bytes per receipt on PostgreSQL, indexes included, as measured with sessions in the sandbox, and read the changes per second from `switchyard_outbox_written_total`.
Count changes, not requests: a login writes about one entry, while a token refresh writes one only when Keycloak writes the session to the database, which in the sandbox was rare for refreshes a few seconds apart.
For example, at 100 changes per second, a day without delivery needs about 100 × 86,400 × 2.2 KB, about 19 GB of outbox, and a week of receipts about 100 × 604,800 × 300 bytes, about 18 GB.

Watch on both clusters while Switchyard records:

- the free space of each database, with your database's monitoring;
- the age of the oldest pending entry, `switchyard_outbox_oldest_pending_age_seconds`, and the alert `SwitchyardOutboxPendingTooOld`;
- the growth of `switchyard_outbox_entries{status="pending"}`, and `targets.<cluster>.capture.progress.trend` in the status, which is `growing` while the other cluster takes fewer entries than the cluster writes.

Before the space runs out, add storage to the database.
If you give up the upgrade, or no longer need the rollback, put Switchyard to sleep instead, while the database can still commit: the nodes then delete the cycle's entries and receipts, see [Sleeping and recording](#sleeping-and-recording).
If the database is full, add storage first: Keycloak's own writes fail, so users cannot sign in, and deleting entries needs writes too, so neither a sleep nor the removal of dead letters frees space until the database can write again.

Keep `switchyard.drain.max-backlog` at its default of 100,000 or at most about a million.
A switch counts the outbox entries of the cluster it leaves before it moves the traffic; at a million entries this takes about 4 seconds of the 10 seconds that a switch may take to begin, and with more it does not finish in time.

### Keep online sessions in the database

Keycloak 26 stores online user sessions in its database by default (the `persistent-user-sessions` feature).
Keep it that way during the migration window.
Switchyard replicates a session when Keycloak writes it to the database, so online sessions kept only in memory don't replicate at all: every user with an online session has to log in again after the switch.
Offline sessions are always in the database, and users replicate either way.
The [preflight check](#the-preflight-check) warns with `SESSIONS_IN_MEMORY` about a cluster that has a node with the feature disabled.

On Keycloak 26.6, don't set `--spi-user-sessions--infinispan--use-batches`.
With it, Keycloak writes sessions in batches in the background, apart from the change they belong to, so Switchyard would lose some session changes and send others back to the cluster they came from.
The controller refuses a wake and the start of a cutover with `SESSIONS_IN_BATCHES` while a node runs with it; remove the option and restart the node.

### Clusters far from the controller

When a cluster runs far from the controller, as in a switchover between regions, set the extension's dispatch timeout, `--spi-events-listener--switchyard--dispatch-timeout`, on each cluster's nodes for that cluster's way to the controller: <!-- R-DOC-35 -->

- In modes `BLUE` and `GREEN`, the controller answers once it has queued a batch, so the dispatch timeout has to exceed the round trip between a node and the controller and the wait for the [race guard](#the-race-guard)'s lock.
- While a switch drains, in its closing step and in its entry step, the controller delivers each batch to the other cluster before it answers, for up to `switchyard.forward-timeout`, so the dispatch timeout also has to exceed the forward timeout, for each cluster.

Measure the round trip from a node of each cluster to the controller's regular port, for example with `curl -w '%{time_total}'`, and add a margin.
Each Keycloak request that changes users or sessions waits up to the dispatch timeout after its commit, and a dispatch that runs out of time leaves the change in the [outbox](#the-outbox), which sends it later, so a short timeout delays changes and a long one delays requests.

### Refresh token rotation

Refresh token rotation (**Revoke Refresh Token** in the realm's token settings) can stay on.
Switchyard copies its state with the session to the other cluster, so it behaves as on a single cluster.
If an update is lost, the other cluster accepts the previous refresh token once more until the next refresh of that client session reaches it, or until you resync the session.

## Install asleep

The administrator installs Switchyard into the running deployment while it sleeps, without interrupting users: the extension on every node of the running cluster, here `BLUE`, then the proxy in front of it.
A sleeping extension captures nothing, sends nothing and takes no lock, so it adds no overhead; with Keycloak's [metrics](#metrics) on, it only counts what it would send; Switchyard does nothing until you [wake it](#wake-before-an-upgrade).

### Download

Each [release](https://github.com/ahus1/switchyard-for-keycloak/releases) holds:

- the Switchyard extension, `switchyard-spi-<version>.jar`, for Keycloak's `providers` directory;
- the controller and public proxy application as a single file, `switchyard-<version>.jar`, which you start with Java 21 or later;
- `switchyard-<version>.zip` with both JARs, the user docs, the examples, the helper scripts, the licence and the licences of the libraries the JARs bundle;
- a CycloneDX SBOM, `.cdx.json`, for each JAR and the ZIP, and a SHA-256 checksum, `.sha256`, for each file.

The pre-release [`nightly`](https://github.com/ahus1/switchyard-for-keycloak/releases/tag/nightly) holds the same files built from the latest commit on `main` that passed CI with every upgrade path and both examples; use it to check whether a bug is fixed, not in production.

Download the files with their checksums into one directory, and verify them before you install them:

```shell
sha256sum -c *.sha256
```

To build Switchyard from source, see the [contributing guide](../CONTRIBUTING.md#build-from-source).

### The container image

Both roles use the container image `quay.io/ahus1/switchyard`, for `amd64` and `arm64`:

- `<version>-0`, the image that the release published, which the workflows never move; releases before 0.6.0 may have none;
- `<version>`, such as `0.1.0`, the latest build of that release; it moves when a respin rebuilds the release on a newer base image;
- `<version>-<n>`, the `n`-th respin of that release, starting at `-1`, which the workflows never move; a respin takes the next number above the highest existing one, and keeps the numbered tags of older releases;
- `latest`, the highest release;
- `nightly`, the snapshot of the pre-release `nightly`.

Every day, and when a maintainer starts it, the workflow *Security respin* compares the image of the latest stable release with the current base image.
If the base has changed and Red Hat's security data lists a fix of Moderate, Important or Critical severity for an installed operating system package, the workflow starts a respin of that release, which publishes the next `<version>-<n>` tag as above.
The workflow's summary names each package, architecture, advisory, CVE and severity, or says that the base is unchanged or that the data lists no fix; a failed check is visible in its workflow run.
The summary also lists changed installed packages and discarded fix candidates with their reasons, such as Low severity or a fixed version the base has not reached.
The check's logs name advisory search results and explain exclusions for package metadata, product, architecture, repository and already-fixed installed versions.
The run keeps image pins, package inventories, comparisons and fix records in the `security-respin-evidence` artifact for seven days, including available evidence when a check fails.
Red Hat's data can lag or omit advisories, and a change to its package-list format can make the check miss a fix, so a run without a fix does not prove that the image has no known vulnerabilities.
Monitor Red Hat's advisories independently and notify the maintainer if a fix appears to be missing.
A started respin is a separate run that reports on its own whether it published.
Releases other than the latest and the `nightly` image are not respun automatically.

The image runs the proxy JAR of the release on the Red Hat Hardened Image `registry.access.redhat.com/hi/openjdk:21-runtime`, as the user `65532`.
Its labels name the commit, the version and the digest of the base image it was built on.

### Add the extension to the Keycloak image

Add the extension to your Keycloak image with one pinned line, which the build caches:

```dockerfile
FROM quay.io/keycloak/keycloak:26.6.4
ADD --checksum=sha256:<sum> https://github.com/ahus1/switchyard-for-keycloak/releases/download/v<version>/switchyard-spi-<version>.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true
```

`<sum>` is the first word of the release's `switchyard-spi-<version>.jar.sha256`.
The builder downloads the JAR, refuses it if the checksum differs, and reuses the layer until you change the line; `ADD --checksum` needs Docker with BuildKit or another builder that supports it.
Your own provider JARs go into the same directory, next to the extension.

Without a custom image, copy the JAR into Keycloak's `providers` directory and run `kc.sh build`, or start without `--optimized`.

### Start Keycloak with the extension

Start every node of a cluster with the same options; only the cluster name, the database and the node's certificate differ between `BLUE` and `GREEN`:

```shell
export KC_DB_PASSWORD=…
export KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET=…
export KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY=…
bin/kc.sh start --optimized \
  --hostname=https://keycloak.example.com \
  --proxy-headers=forwarded \
  --https-certificate-file=/certs/kc-blue.pem --https-certificate-key-file=/certs/kc-blue-key.pem \
  --truststore-paths=/certs/switchyard-ca.pem \
  --db-url=jdbc:postgresql://db-blue:5432/keycloak --db-username=keycloak \
  --spi-events-listener--switchyard--cluster=BLUE \
  --spi-events-listener--switchyard--controller-url=https://switchyard-controller:8080 \
  --spi-events-listener--switchyard--peer-url=https://keycloak-green.internal:8443
```

- Set `--hostname` to the proxy's public URL, the same on both clusters, so the token issuer and the cookies are the same.
- Set `--proxy-headers` to the type of headers that the proxy sends, its option `switchyard.proxy-headers`: `forwarded`, the default, for the standard `Forwarded` header, or `xforwarded` for the `X-Forwarded-*` headers.
  Keycloak then takes the client's address, protocol and host from them; with a type that does not match, it sees the proxy as the client and builds its URLs from the cluster's own address.
  If your nodes run with `--proxy-headers=xforwarded` behind a load balancer today, set `switchyard.proxy-headers=xforwarded` too, and they need no restart for the proxy.
  Keycloak trusts these headers from whoever reaches it, so when you install the extension, keep your current `--proxy-headers` setting, and change it only when you [put the proxy in the traffic path](#put-the-proxy-in-the-traffic-path), unless the load balancer in front of Keycloak already sets or overwrites the headers of the new type.
- `--https-certificate-file` and `--https-certificate-key-file` set the certificate that the proxy checks on the cluster's URL, see [TLS](#tls).
- `--truststore-paths` adds the authority of the controller's regular port and of the other cluster's URL, which the extension calls.
- `--spi-events-listener--switchyard--peer-url` is the other cluster's URL, here `GREEN`'s on a node of `BLUE`, and `BLUE`'s on a node of `GREEN`: a load balancer in front of the other cluster's ready nodes, as the proxy uses it, never the proxy.
  The nodes check that they reach it, and send their changes to it once you choose the [direct route](#the-route-of-replication); without it, the controller refuses the direct route, and everything else works as before.
- `--health-enabled=true`, a build option in the image above, serves `/health/ready` on Keycloak's management port for the cluster's load balancer and Keycloak's own probes; the proxy does not use it.
- Pass the shared secret, the encryption key and the database password as environment variables, not as options, which process listings show.

The reference lists [all options of the extension](reference.md#options-of-the-extension) with their defaults; as environment variables, they are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.
Without the cluster, the URL or the secret, the extension logs one `ERROR` at startup, captures nothing and rejects every apply request.
Without a valid encryption key, it logs one `ERROR` that names the option, and does the same.

The event listener `switchyard` is global: it captures the changes of every realm, including `master`, as soon as the extension is configured, so you don't enable it per realm.
Don't add it to a realm's event listeners; Keycloak rejects a realm's events configuration that names a global listener.

The extension also wraps five Keycloak providers to see every change to users, single-use records and revoked tokens, also those without events, and the events that Keycloak stores.
Don't select a provider for these with an option such as `--spi-user--provider`; Keycloak then bypasses the wrapper, and the extension logs an `ERROR` at startup, see [Custom extensions](#custom-extensions).

Restart the nodes one at a time, as for any rolling update; Keycloak loads providers only at startup.
At its first start, the extension adds its own tables to Keycloak's database, named `SWITCHYARD_*`, and its changelog table `DATABASECHANGELOG_SWITCHYARD`; it leaves Keycloak's tables unchanged.
With Keycloak's default migration strategy, `update`, this needs no action: Keycloak's database user creates the tables and their indexes, which needs the same rights as Keycloak's own schema updates.
With `manual`, Keycloak refuses the start and writes the SQL for the new tables to its export file, as for its own changes, and a user with these rights runs it; with `validate`, it refuses the start until you allow the migration.
After that, Keycloak's database user only needs to read and write the rows of these tables.
On Keycloak 26.6, 26.7 and 26.8 before 26.8.3, start one node with the extension first and the others when it is up: these versions create the changelog table without the database lock, even with `manual` or `validate`, and nodes that start at the same moment can collide, so one of them fails to start. <!-- L-53 -->
With `manual` on Keycloak 26.6, the refused start already creates the extension's tables instead of writing them to the export file; start the node again, and it starts. <!-- L-53 -->
The nodes sleep, as on every new installation.
[Block the extension's endpoints](#block-the-extensions-endpoints) before the first node starts with the extension.

### The shared secret

One shared secret guards the calls between the controller, the public proxies and the extension, and your calls to the controller's operator endpoints.
It has at least 32 bytes in UTF-8, or Switchyard and Keycloak refuse to start.
Generate it, for example with `openssl rand -hex 32`, and give the same value to the controller and every proxy as `SWITCHYARD_SECRET` and to every node of both clusters as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__SECRET`.
Keep it in your secret store, and pass it as an environment variable, never as a command-line option, which process listings show.
Changing it needs a restart of the controller, every proxy and every Keycloak node. <!-- L-15 -->
A request with a missing or wrong secret logs a `WARN` line with the caller's address, in the controller or on the Keycloak node it reached, at most once per address and minute.

The controller logs every cutover, sleep, wake and purge, done or refused, with the caller's address and the old and the new state, so the log shows who changed what.

### The encryption key

The extension encrypts the body of each change with AES-256-GCM under a key that both clusters share and the proxy never sees.
The controller stores and forwards the encrypted bodies as it receives them, and the other cluster decrypts them before it applies anything.
An altered body, or a change moved to another batch or realm, fails to decrypt there, and the other cluster applies none of the batch.

Generate a key, for example with `openssl rand -base64 32`, and give the same key to every node of both clusters as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY`, or as the option `--spi-events-listener--switchyard--encryption-key`.
Don't give it to the controller or public proxies.
Keep it like the shared secret, in your secret store; Switchyard writes it nowhere, not to the database, the logs or the status.
Each batch names its key by a key ID, the first 16 hex characters of an HMAC-SHA256 of the text `switchyard-key-id` with the key, which reveals nothing about the key:

```shell
printf %s switchyard-key-id | openssl dgst -sha256 -mac HMAC -macopt hexkey:$(printf %s "$KEY" | base64 -d | od -An -tx1 | tr -d ' \n') | sed 's/.* //' | cut -c1-16
```

If the clusters have different keys, every batch fails on the other cluster.
The controller counts them as failed in the status and logs `Cluster … rejected batch …` with the reason and the batch's outbox entries, which wait as [dead letters](#dead-letters) on the cluster that sent them, and the other cluster logs:

```text
ERROR [org.keycloak.switchyard.spi.apply.ApplyResource] (executor-thread-1) Rejected batch 6f1c… from BLUE for realm switchyard with keyId 999b9b677e9863fd at item 0: the batch is encrypted with key 999b9b677e9863fd, not with key 2a41c0e8d7b35f60; correct the configuration, then requeue the dead letters that the source's outbox keeps
```

Give both clusters the same key, restart the nodes with the wrong one, and requeue the dead letters of the failed batches, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.
A rejection at an item other than the key check, for example `the item's type or clear fields do not match its body`, means that something between the clusters changed the batch.
To change the key, see [Rotate the encryption key](#rotate-the-encryption-key).

### Start the proxy

Switchyard's proxy is one Quarkus application that starts in one of two roles, which you set with `SWITCHYARD_ROLE`; there is no default, and a process without it, or with another value, does not start.
The `controller` keeps the mode, the capture state, the queue and the [state file](#the-state-file), receives the extension's batches, and serves the status, cutover, capture and purge endpoints for you, all on its regular port.
The `proxy` serves the public traffic to Keycloak, keeps no state file, spill or queue on disk, and takes its mode, capture state and rules from the controller, so it needs `SWITCHYARD_CONTROLLER_URL`, the controller's URL on the internal network, and `SWITCHYARD_INSTANCE_ID`, a name that is unique among the proxies and the same after a restart.
Both roles need the shared secret and the URLs of both clusters.
Each option is a property or an environment variable; the reference lists [all options of the proxy](reference.md#options-of-the-proxy) with their defaults.
With the container image, mount a persistent volume, writable by the user `65532`, at the [state directory](#the-state-file) `/home/build/data` of the controller, and pass the options as environment variables.
For example, on a Docker network named `switchyard`, start the controller first and then one proxy.
The controller certificate must name `switchyard-controller`, and the trust store must trust the authorities of the controller and both clusters:

```shell
docker run -d --name switchyard-controller --network switchyard -p 127.0.0.1:9443:8443 \
  -v switchyard-state:/home/build/data -v /etc/switchyard/certs:/certs:ro \
  --env-file /etc/switchyard/proxy.env -e SWITCHYARD_ROLE=controller \
  -e SWITCHYARD_CLUSTERS_BLUE_URL=https://keycloak-blue.internal:8443 \
  -e SWITCHYARD_CLUSTERS_GREEN_URL=https://keycloak-green.internal:8443 \
  -e QUARKUS_HTTP_SSL_CERTIFICATE_FILES=/certs/controller.pem -e QUARKUS_HTTP_SSL_CERTIFICATE_KEY_FILES=/certs/controller-key.pem \
  -e QUARKUS_HTTP_INSECURE_REQUESTS=disabled \
  -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES=/certs/controller.pem -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_KEY_FILES=/certs/controller-key.pem \
  -e JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=…' \
  quay.io/ahus1/switchyard:<version>

docker run -d --name switchyard-proxy --network switchyard -p 8443:8443 \
  -v /etc/switchyard/certs:/certs:ro \
  --env-file /etc/switchyard/proxy.env -e SWITCHYARD_ROLE=proxy \
  -e SWITCHYARD_INSTANCE_ID=proxy-1 -e SWITCHYARD_CONTROLLER_URL=https://switchyard-controller:8443 \
  -e SWITCHYARD_CLUSTERS_BLUE_URL=https://keycloak-blue.internal:8443 \
  -e SWITCHYARD_CLUSTERS_GREEN_URL=https://keycloak-green.internal:8443 \
  -e QUARKUS_HTTP_SSL_CERTIFICATE_FILES=/certs/proxy.pem -e QUARKUS_HTTP_SSL_CERTIFICATE_KEY_FILES=/certs/proxy-key.pem \
  -e QUARKUS_HTTP_INSECURE_REQUESTS=disabled \
  -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES=/certs/proxy.pem -e QUARKUS_MANAGEMENT_SSL_CERTIFICATE_KEY_FILES=/certs/proxy-key.pem \
  -e JAVA_TOOL_OPTIONS='-Djavax.net.ssl.trustStore=/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=…' \
  quay.io/ahus1/switchyard:<version>
```

`/etc/switchyard/proxy.env` holds the line `SWITCHYARD_SECRET=…`, readable only by the user who starts the container, so the secret appears neither in the command line nor in your shell's history.
A named volume takes the owner of the image's directory; a directory on the host must belong to the user `65532`.
The cluster URLs must resolve and be reachable from both containers.
For more proxies, use a unique, stable `SWITCHYARD_INSTANCE_ID` for each and put a load balancer in front of their public ports.

Without the image, start the JAR with the same variables, for example `java -jar switchyard-<version>.jar` with `SWITCHYARD_SECRET` exported from your secret store.

The regular port of the proxy role is its public port: it serves all traffic to Keycloak, except the extension's own paths, for which it answers `404`: `8080` for HTTP, and `8443` for HTTPS once you set a certificate.
The regular port of the controller role serves the ingestion endpoint for the extension, the endpoints for the proxies, and the status, cutover, capture and purge endpoints for you, each with the shared secret as a bearer token, and the [status page](#the-status-page); the reference lists [the endpoints](reference.md#endpoints-of-the-proxy) with their answers.
The management port, `9000`, of either role serves only its health endpoints and its metrics.
Expose the controller's regular port, the management ports and the Keycloak instances only on the internal network.

### Put the proxy in the traffic path

1. Start the controller with a [state file](#the-state-file) on a persistent volume, in mode `BLUE`, the default of `switchyard.initial-mode`, and start the public proxies.
2. Point your public load balancer or DNS name at the proxies' public ports instead of at `BLUE`'s nodes.
   A load balancer that stays in front keeps clients' addresses, if you list it as a [trusted proxy](#trusted-proxies), and the proxy forwards each request to `BLUE` as before.
3. If `BLUE`'s nodes run with a `--proxy-headers` setting other than the proxy's `switchyard.proxy-headers`, or without one, restart them one at a time with the proxy's type, so Keycloak takes the client's address from the proxy's headers; if the setting matches, they need no restart.

None of these steps interrupts users.
The proxy can now stay in place; `GREEN` does not exist yet, so the status shows it as not ready and unreachable.

### Block the extension's endpoints

The extension adds endpoints to Keycloak's public port: the apply, capture and preflight endpoints at `/realms/*/switchyard/…`, which the proxy calls with the shared secret, and the resync endpoint at `/admin/realms/*/switchyard/…` for administrators.
The proxy's public port answers `404` for them, but a client that reaches Keycloak without the proxy can try them with a stolen secret, see [Bypassing the proxy](threat-model.md#tm-3-bypassing-the-proxy) in the threat model.

In every load balancer or reverse proxy in front of Keycloak's public port that clients can reach without the Switchyard proxy, block `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them.
Match the path after percent-decoding and normalization, as Keycloak resolves it, and expose Keycloak only through that load balancer or the proxy.
Add the rule before the first node starts with the extension; it covers the time while you install the extension before you add the proxy, and the time after you take the proxy out of the traffic path.
Don't block these paths on the cluster's URL that the controller uses on the internal network: the controller delivers batches and reads the capture report and the preflight facts there, and you send resync requests there.

### The status page

The controller's regular port serves a status page at `/` for a browser, which refreshes itself and follows the browser's light or dark mode.
The overview puts the next migration step and its blockers beside the desired mode, capture state and the proxies' last acknowledgements and contact.
It starts with the cluster that serves users and whether you can request the next switch or rollback now: ready to request, catching up while only a large outbox shrinks, blocked with the reasons, or unknown while a cluster's outbox counts are missing; while a switch drains, it shows the switch in progress.
Ready to request uses the same checks as the switch itself, from the latest reports, and the request checks again when you send it, so a problem that appears in between still refuses it.
The **Evidence** link leads to the outbox, its trend and its rates in the diagnostics.
While the other cluster waits to be cloned, the overview shows how far the serving cluster is from ready to clone, as the number of nodes that confirm recording, an unknown membership, or the wait for transactions from before the wake; the names of the nodes are only in the status JSON.
A proxy acknowledges a change within a second, so for two seconds after a change the page shows a proxy that has not acknowledged it yet as applying it, and refreshes every second until it has.
The desired mode is the controller's instruction, not proof that every proxy has applied it or that public requests succeed.
A compact comparison shows each cluster's readiness, capture state, pending batches, recording nodes, outbox summary and migration verdict:
`OK`, `Attention` for pending batches or a capture state that differs from the desired one, or `Problem` for a cluster that is not ready while it is needed, for batches it could not apply, or for an extension from another Switchyard release than the proxy.
The migration verdict is not an end-to-end availability check: a standby that has not started can prevent a switch while the selected cluster remains available.
Current cluster problems, lost spill data and proxy coordination warnings remain visible in the overview.

Choose **Diagnostics**, at `/?view=diagnostics`, for the cluster URLs, replication routes and peers, outboxes, direct-send attempts, queue storage and full counters.
Its delivery table counts, for each cluster, pending, delivered, in-flight, failed and rejected batches and the items dropped because a logout supersedes them, and shows how long ago the controller accepted the oldest pending batch.
The following table shows requests held and holds that timed out for each cluster.
Cumulative counters are historical observations, separate from unresolved failures.
The holds are the sum of the proxies' last reports, and show `unavailable` while no proxy has reported.
A table of the proxies, numbered without their names, shows for each its counts' availability and age, its refused and unknown writes in total, and its held requests, hold timeouts and hold overflows for each cluster; it shows no key, path or realm, which only the status JSON has.
Diagnostics also lists all the advice, its blockers and the commands to copy; the status JSON lists the same steps in `advice`.
The last preflight summary shows when the check ran, separately from the page's read time, and diagnostics keeps its individual findings and next steps.
The controller reruns preflight when either cluster becomes ready, including after startup or recovery, so a standby that starts later refreshes the findings automatically.
It still runs a fresh check before recording starts or a cutover begins; unchanged readiness polls and browser refreshes do not run it.
Reading either view never runs a preflight check or changes the migration.
Both views name no causes, IDs, realms or versions; the [status JSON](#cutover) and the controller's log do.
The selected view survives automatic refresh, and changing views preserves whether refresh is off.
Use **Turn refresh off** to read or copy a command without a reload; there are no expand/collapse sections that close on the next refresh.

By default the page needs no credentials, and it shows the clusters' internal URLs and that an upgrade is underway, so whoever reaches the controller's port can read it; keep the port on the internal network, see [the status page without credentials](threat-model.md#tm-17-the-status-page-and-the-metrics-without-credentials) in the threat model.
Set `switchyard.status.require-secret` to `true` to show the page in full only to a request with the shared secret as a bearer token; any other request sees only the name Switchyard, the logo and that the proxy runs.
A browser cannot send the header by itself, so use it with a tool that adds the header, such as `curl`, or a proxy in front of the controller's regular port.

### Health and shutdown

The management port serves `/q/health/ready`, `/q/health/live` and `/q/health/started` without the shared secret, for a load balancer's health check or Kubernetes' probes.
The readiness of the controller says whether it has read its state, decided its initial write freeze and serves its endpoints; the readiness of the proxy says whether it applied the controller's first state and serves public traffic, so a new proxy that cannot reach the controller stays not ready.
Without a state file, the controller reads the routing decision that each cluster stores in its database and starts from the newest one, or sleeps if neither cluster holds one.
If only one cluster answers, it starts from that cluster's decision only when that cluster is `switchyard.initial-mode`'s cluster and holds none, or when it serves users while Switchyard sleeps or records without a clone; otherwise the controller stays unready until the other cluster answers, and its log says why.
An established proxy keeps serving its last applied state when contact is lost.
Readiness does not say whether the clusters are ready, so a cluster that is down does not take the proxy out of the load balancer.

When the proxy is asked to stop, for example with `SIGTERM`, it reports not ready and keeps serving for 5 seconds, so the load balancer or the Kubernetes Service stops sending it traffic.
It then waits for the requests in flight to finish, for at most 20 seconds, before it stops; its listener can still accept requests during that wait.
Both fit within Kubernetes' default grace period of 30 seconds.
If you change either setting, size the orchestrator's termination grace period for the delay and timeout together, plus any lifecycle hooks and process teardown.

The proxy also tells the controller that it departs, so that the controller no longer waits for it.
It does so after the wait for requests, within the same 20 seconds, so a request that takes a long time leaves less time for the departure, and a request that uses all of it leaves none.
The departure gets at most 20 seconds, also when you set a longer timeout, and it retries about every second while the controller is unavailable, for example while it is being replaced.
It ends as soon as the controller confirms it or refuses it for good.
The wait never goes beyond the timeout, but it does not make the stop faster either: neither the timeout nor the grace period guarantees that the departure is confirmed, and an orchestrator that ends the process earlier, a crash or a controller that stays unavailable for longer leaves it unconfirmed.

If the departure is not confirmed, the proxy logs an `ERROR` line with its instance.
Usually the controller then still counts the proxy as active, so a switch keeps waiting for it.
A request that was sent can reach the controller although its answer is lost, so the controller may already have recorded the departure; check the controller's proxy list before you act.
If it still lists the proxy as active, verify that the proxy has stopped, and then [report it as fenced](#a-proxy-that-lost-contact); do not report a proxy that still runs.

A request can reach a proxy after it has confirmed its departure and before its process stops, for example on a connection that is still open or before the load balancer notices that the proxy is not ready.
The controller no longer waits for such a proxy, so the request can use routing or freeze rules that are out of date.
The window normally ends when the process stops, but its length is not guaranteed.
When that exposure is not acceptable, do not change the route or the freeze while a proxy is stopping, and wait until its process has ended; with Kubernetes, check that the old Pod is gone and not only that the rollout finished.

The controller reports not ready for 1 second and then waits at most 5 seconds for the requests in flight, because no load balancer sends it public traffic.

Set `QUARKUS_SHUTDOWN_DELAY` and `QUARKUS_SHUTDOWN_TIMEOUT` to change the delay and the timeout of either role; each setting replaces only its own default.
Give the load balancer a health check interval shorter than the delay.

### Trusted proxies

The proxy sends each cluster the client's address, protocol and host in the headers of the type that `switchyard.proxy-headers` sets, and removes the forwarding headers of both types that it receives:

- `forwarded`, the default: one `Forwarded` header with `for`, `proto` and `host`.
- `xforwarded`: `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, and `X-Forwarded-Prefix` when a trusted proxy sent one, so a load balancer that strips a path prefix keeps working.

The same option sets the type that the proxy reads from a trusted proxy; it must match Keycloak's `--proxy-headers`, see [Start Keycloak with the extension](#start-keycloak-with-the-extension).
By default, the client is the peer of the connection.
When a load balancer or an ingress controller in front of the proxy terminates the connection, list it as a trusted proxy, so that Keycloak sees the user's address and not the load balancer's:

```properties
switchyard.trusted-proxies=10.0.0.0/24,192.168.10.5
switchyard.proxy-headers=xforwarded
```

This example is for a load balancer that sends `X-Forwarded-*` headers.
The default, `forwarded`, reads the standard `Forwarded` header instead; then `switchyard.trusted-proxies` alone is enough.

The proxy then takes the client from the headers of the configured type, walking the `for` or `X-Forwarded-For` values from right to left to the first address that is not a trusted proxy.
It takes the protocol and host from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values, with `X-Forwarded-Port` replacing the host's port and `X-Forwarded-Ssl: on` setting the protocol to `https`, as Keycloak reads them.
If the headers are missing or malformed, it uses the peer, as for an untrusted one.
List only proxies that overwrite or append these headers, because a client can send them itself.

### The state file

The controller keeps its mode and the desired capture state in `switchyard-state.json` in `switchyard.state.directory`, `data` relative to its working directory by default, and `/home/build/data` in the image.
A restarted controller retains the mode you last chose and sends it to the proxies.
The file holds a format version, the mode, the capture state, the last routing decision, known proxy membership, and the time and source of the last change; it holds no queue, no `seqId` and no secret.
The directory holds only this file and its temporary file, so mount it from a persistent volume, writable by the controller's user only.
This version reads earlier state files and writes the new format, which earlier Switchyard versions cannot read.

- The controller writes the file before it acts on a cutover or a capture change; if it cannot, it logs an `ERROR`, keeps its state, and answers the request with `503` and the cause, see [A full state volume](#a-full-state-volume).
- At startup, the controller creates the directory if needed, and refuses to start with an `ERROR` if it cannot write there, or if the file cannot be read or has an unknown format version.
- Without a file, as on the first start, the controller starts from the routing decision stored in the clusters, see [Health and shutdown](#health-and-shutdown), and in `switchyard.initial-mode` and asleep if neither cluster holds one.
- A file of an earlier version that names a draining mode stops the controller from becoming ready, with an `ERROR` that asks to upgrade the controller while Switchyard sleeps and no drain runs; start the earlier version again, finish or cancel the drain, and upgrade then.
- The Quarkus `dev` and `test` profiles keep the state only in memory, unless `switchyard.state.enabled` is set to `true`.

## Sleeping and recording

Switchyard records only during an upgrade, and sleeps the rest of the time; the administrator wakes it before the clone and puts it to sleep after the upgrade.
While it sleeps, the extension captures nothing, sends no batches and takes no lock, so it adds no overhead; it still applies the batches it receives.
With Keycloak's [metrics](#metrics) on, it counts the items it would send, which costs no time that a login shows.
While it records, it captures every change and sends it to the other cluster, through the proxy or [directly](#the-route-of-replication).

You set one capture state for both clusters through the controller.
Every running node follows it within a second, and at the latest within the capture refresh interval.
Each node reports its capture state to the controller, and the status shows how many nodes of each cache cluster record; the advice tells you when all of them do, or, for nodes without a cache cluster, when one capture refresh interval has passed.
On an orderly stop, a node attempts to remove its report from the controller; if that message is lost or an earlier report arrives later, the controller applies its existing silent-node and membership rules instead.
The controller refuses a cutover while a node that the reports of either cluster list does not record, or has not reported for two capture refresh intervals.
A cluster keeps its capture state across restarts, and a cluster started on a clone of another cluster's database starts in that cluster's capture state, so it records from its first request if the other cluster recorded.
A new installation sleeps until you set the capture state through the controller.

The commands below use the variables `MANAGEMENT_URL` and `SWITCHYARD_SECRET` of [Cutover](#cutover).
Set the capture state:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"state":"RECORDING"}' "$MANAGEMENT_URL/q/switchyard/capture"
```

The controller persists the change in its [state file](#the-state-file), coordinates the proxies' freeze, and stores the change in the database of the cluster that serves users before it applies it.
It answers `200` when the change completes, or `202` with the blockers while it waits for a proxy or cluster; the controller finishes it when they respond.
`RECORDING` goes only to the cluster that serves users; the other cluster records once you clone it, see [Wake before an upgrade](#wake-before-an-upgrade).
A cluster that is not running and still records gets `SLEEPING` when it starts, because the controller checks each cluster regularly.
The controller answers `409` while the mode is draining, and `503` if it cannot write its state file or the serving cluster does not store the change, with `DECISION_NOT_COMMITTED`.
The status shows the desired capture state as `capture`, and for each cluster what it reports under `targets.<cluster>.capture`, including its `state` and how long ago it was set in `ageMillis`; see [the status JSON](reference.md#the-status-json).
Each node logs `Switchyard on this node of BLUE is now RECORDING` when its state changes.
When a cluster receives `SLEEPING`, its nodes delete the [outbox](#the-outbox) entries of the recording cycle that ended, dead letters included, in the background, and a node that starts later deletes those that remain, so the next wake starts with an empty outbox.
While you still need the other cluster, for example for a rollback, put Switchyard to sleep only when both outboxes are empty, because the other cluster never receives the deleted changes.

### Wake before an upgrade

The [timeline](reference.md#the-status-json) records each change of mode and capture state with the caller's address, each change of the [rules file](#the-rules-file), and each start and graceful stop of the proxy while Switchyard records or a drain is open, and is the report of a migration.
Before each new migration, hand the last one's timeline to whoever signs it off, then clear it, so the new timeline holds only the new migration: <!-- R-DOC-37 -->

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status" > last-migration.json
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/timeline/clear"
```

1. Check that every node of the running cluster, here `BLUE`, runs the extension; a node without it does not capture its writes.
   Check the unknown writes that the proxy counted while Switchyard slept, and add rules for them, because the proxy refuses them once Switchyard records, see [Find unknown writes while Switchyard sleeps](#find-unknown-writes-while-switchyard-sleeps).
2. Set the capture state `RECORDING` while only `BLUE` runs.
3. Wait until the status shows `BLUE`'s capture `state` as `RECORDING` with an `ageMillis` larger than its `refreshIntervalMillis`.
   By then, every healthy node of `BLUE` records, also one that missed the change.
   The wait also lets requests and background tasks that started while `BLUE` slept finish, because a node captures only the changes it makes while it records.
   Don't run long tasks, such as a large partial import or a user federation sync, while you wake Switchyard, or wait until they finish before you clone.
4. Wait until the status shows `cloneReady` `true`.
   Switchyard then has marked `BLUE`'s database ready to clone: every node of `BLUE` confirmed the recording, and the transactions that started before the wake have ended.
   Until then, `BLUE` shows `CLONE_NOT_READY`, and `cloneReadiness` says what Switchyard waits for, such as the nodes that have not confirmed, or `oldestTransactionMillis`, the age of the oldest transaction that holds the mark.
   The status page shows the same progress without the names of the nodes.
   A clone taken before the mark does not count: the controller does not deliver to a cluster started on it, and you clone again.
   Without membership views, when `cloneReadiness` shows `fallback` `true`, Switchyard knows only the nodes that report; compare the nodes under `targets.BLUE.nodes` with the nodes of your deployment, as a node that never reports may not record, and its changes reach neither the outbox nor `GREEN`.
   On a database other than PostgreSQL, Switchyard does not wait for the transactions that started before the wake, see [Databases other than PostgreSQL](#databases-other-than-postgresql).
5. Clone `BLUE`'s database and start `GREEN` on it, as step 2 of the [cutover procedure](#cutover) describes.
   `GREEN` starts in `BLUE`'s capture state and records from its first request.
   The changes since the wake that the clone does not hold wait in `BLUE`'s outbox and the controller's queue, and reach `GREEN` once it is ready.

A change that a node made before it recorded, in a transaction that commits after the clone's snapshot, is neither in the clone nor in the outbox; that is what the wait for `cloneReady` prevents.

#### Databases other than PostgreSQL

On PostgreSQL, `cloneReady` waits until every transaction that started before the wake has ended.
On other databases, the marker does not check it: note the time when the status first shows `cloneReady` `true`, and before you clone, check in the database that no transaction that started before that time, in the database's clock, is still open:

| Database | Open transactions with their start |
|---|---|
| MySQL, MariaDB | `SELECT trx_id, trx_started FROM information_schema.innodb_trx ORDER BY trx_started;` |
| Oracle | `SELECT s.sid, s.username, t.start_date FROM v$transaction t JOIN v$session s ON s.taddr = t.addr ORDER BY t.start_date;` |
| SQL Server | `SELECT transaction_id, transaction_begin_time FROM sys.dm_tran_active_transactions ORDER BY transaction_begin_time;` |

If one started earlier, wait until it ends, or end it, and check again.

### Rebuild the standby

While Switchyard records, you can rebuild the standby, here `GREEN`, from a fresh clone of `BLUE`'s database, as long as `GREEN` has not served users since the wake, for example after a failed start or to try another version. <!-- R-CAP-29 -->

1. Stop every node of `GREEN`, and keep them stopped: a node of the old `GREEN` that still runs takes changes that the new database does not get.
2. Check that the status still shows `cloneReady` `true`.
3. Clone `BLUE`'s database and start `GREEN` on it, as in step 5 of [Wake before an upgrade](#wake-before-an-upgrade).

Switchyard accepts the new clone in the same recording cycle, so you don't wake it again; the clone-ready, catch-up and cutover checks apply as for the first clone.
Once `GREEN` has served users, its database holds changes that `BLUE`'s does not, so don't rebuild it; wait until both outboxes are empty, put Switchyard to sleep, and wake it again before you clone.

Never restore an older snapshot of `GREEN`, such as a backup or an earlier clone, instead of taking a fresh clone.
It lacks changes that Switchyard already delivered to `GREEN`, and Switchyard does not send them again.
Switchyard cannot reliably tell an older snapshot of the same recording cycle from the current database, so it delivers to it as usual, and the users and sessions it lacks differ without a warning.

The controller refuses a request that starts a switch while either cluster does not report `RECORDING`.

### The preflight check

The preflight check reads what both clusters report, and what the extension reads from each database, and lists what could surprise you during the upgrade.
The proxy runs it before every wake and before every request that starts a switch, and you run it any time with `POST /q/switchyard/preflight` and the shared secret as bearer token.
The status JSON and the status page show the result of the last run with its time and the next step of each finding; the page never runs a check.
Four findings refuse the wake or the cutover: a node whose extension comes from another Switchyard release than the proxy, a node whose clock differs from the proxy's by more than 2 seconds, a node that writes user sessions in batches, see [Keep online sessions in the database](#keep-online-sessions-in-the-database), and, for a cutover, a node that does not record.
The clock check uses the latest accepted node report.
A report delayed by a controller pause can briefly cause `CLOCK_DIFFERS` even when the clocks agree; wait for the next fresh node report, run preflight again, and retry the operation once the finding clears.
If it persists, synchronize the clocks before retrying.
On the direct route, preflight also compares the clocks of all live nodes: it refuses when the largest difference exceeds half the smallest reported `direct-apply-window`, or when any live node does not report that window.
Synchronize the nodes' clocks, update the extension so every node reports its window, or choose the proxy route.
Every other finding is a warning that blocks nothing; read it, and decide whether it applies to your upgrade.
The [reference](reference.md#preflight-checks) lists the checks.

## The route of replication

The extension sends the changes of a recording cluster to the other cluster on one of two routes, which you choose on the controller for both clusters:

- **`proxy`**, the default: each node sends its batches to the controller, which queues them and delivers them in order.
  The queue keeps the changes for a cluster that is not running yet, such as `GREEN` before it starts; a restart of the controller loses it, and the nodes send the lost changes again from their [outbox](#the-outbox). <!-- L-4 -->
- **`direct`**: each node sends its batches to the other cluster's URL, its `peer-url`, and the controller carries no changes while the mode is `BLUE` or `GREEN`.
  An unplanned restart of the controller then interrupts no replication; established public proxies keep serving.
  A change that a node cannot send directly waits in its cluster's [outbox](#the-outbox) until the other cluster takes it; it never goes to the controller instead, where it could overtake a newer change.

Choose the direct route once both clusters run and are ready:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"route":"direct"}' "$MANAGEMENT_URL/q/switchyard/route"
```

The controller accepts `direct` only while both clusters are ready and every node of both reports that it reaches the other cluster.
Otherwise it answers `409` with `ROUTE_NOT_READY` and names each cluster that is not ready, each node named by a live cache view or the shared database that has no report, and each node that does not reach the other cluster, for example because it has no `peer-url` or its call fails a TLS check.
Check the named nodes and their `peer-url`, wait for their next reports or for the cluster's view and database to reflect nodes that have left, and request again.
It writes the chosen route to its [state file](#the-state-file) and switches the nodes in two steps, so that no batch in its queue arrives after a newer direct send of the same user or session: <!-- R-PRX-114 -->

1. It delivers each new batch before it answers the node, and keeps the nodes on the proxy route until neither cluster's queue has a batch.
2. It then sends the direct route to both clusters, and answers once every live node reports it, usually within a second.

It answers `200` with the route, and logs `Route change by 10.0.0.5: PROXY -> DIRECT`.
If the queues do not empty or the nodes do not report the direct route within 10 seconds, it keeps the proxy route and answers `409` with `QUEUE_NOT_EMPTY` and the batches of each queue, or `ROUTE_NOT_CONFIRMED` and the nodes it waited for; check the status for failed batches and for the nodes, and request again.
While it waits, it refuses another choice of the route and a switch with `ROUTE_CHANGE_RUNNING`.
Return to the proxy route the same way, with `{"route":"proxy"}`, which the controller always accepts at once; until every live node reports the proxy route, the controller delivers each batch before it answers, as some nodes may still send directly.
The controller never changes the chosen route by itself, but it has the nodes send to it during a drain, see [The route in a drain](#the-route-in-a-drain).
The status shows the chosen `route`, and for each node the route it uses and whether it reaches the other cluster; the status page shows the same without node names.

Before you choose the direct route:

- Set each node's `peer-url` to the other cluster's URL, see [Start Keycloak with the extension](#start-keycloak-with-the-extension).
- Let the nodes trust the other cluster's certificate, see [TLS](#tls), and let your network allow the HTTPS calls between the clusters, while it still blocks their cluster traffic.
- Keep the nodes' clocks in sync: a node gives each direct batch a deadline, the time of the send plus `direct-apply-window`, `5s` by default, after which the other cluster does not apply it.
  On the direct route, the [preflight check](#the-preflight-check) refuses a wake and a cutover when the clocks of two live nodes differ by more than half the smallest `direct-apply-window`.

When the other cluster goes down on the direct route, the nodes' sends to it fail, and each change waits in the outbox until the other cluster is ready again; the status shows the outbox's pending entries growing, and the route stays `direct`.

To see whether an outbox catches up, read the outstanding work in the Replication diagnostics of the status page, or `capture.progress` in the status JSON.
It compares the changes that the cluster's nodes recorded with those the other cluster confirmed per second, over the last minute or less:
`shrinking` means the outbox catches up, `steady` that both rates differ by no more than 5%, and `growing` that it falls further behind.
"No confirmations" means the outbox has pending entries and the other cluster confirmed none of them in that time; check that the other cluster is ready and that its nodes reach it.
The trend is `unknown` for a minute after a node restarts or recording starts again, while a node has sent fewer than three reports, and while a node stops reporting; this does not mean that nothing moves.
The trend tells you how the backlog develops; it never allows or refuses a switch.

### The route in a drain

A drain always carries the changes through the controller, because only its queue knows which changes the new cluster still waits for, so it can [hold](#the-hold) a request until they arrive.
When you request a switch while the route is `direct`, the controller first has every node of both clusters send to it, and waits, within the 10 seconds of the switch's first step, until every live node reports the route `proxy`; the outboxes need not be empty.
Only then does the drain start.
If that does not happen in time, the controller refuses the switch with `409` and `ROUTE_NOT_PROXY`, names the nodes it waited for, and returns the nodes to the direct route; fix what it names, and request again.
While the switch drains and closes, the batches pass through the controller's queue, so a restart of the controller in that time loses the batches in its queue, which the nodes then send again, as on the proxy route.
When the switch ends, or you return to the mode you came from, the nodes return to the direct route in the same two steps as when you choose it, but without a time limit: they stay on the proxy route until both queues are empty.
A controller that starts with the direct route in its state file has an empty queue, and sends the direct route to the nodes at once.

## The freeze

Switchyard replicates users and their sessions, not the realm configuration, so an edit to a client, a role or a realm setting on one cluster would not reach the other.
While Switchyard records, the proxy enforces this freeze for the traffic through it: it refuses the writes that Switchyard does not replicate before they reach Keycloak, so they change neither cluster. <!-- R-PRX-56 -->
While Switchyard sleeps, it forwards every write.
Traffic that bypasses the proxy, such as a script on the internal network that calls a cluster directly, is not refused, so send all traffic through the proxy, see [Preconditions](#preconditions).

### What the proxy refuses and forwards

The proxy looks only at writes, `POST`, `PUT`, `PATCH` and `DELETE`, under `/admin/` and `/realms/{realm}/`, and forwards every other request, also a `GET` of an unknown endpoint.
It sorts each write into one of three kinds, by the rules of your [rules file](#the-rules-file) first and its built-in rules second, as the [reference](reference.md#built-in-rules) describes them:

- **Open** writes change what Switchyard replicates, or nothing, and always pass: users with their credentials, role mappings, group and organization memberships, consents and identity provider links, sessions and sign-outs, logins, tokens and the account console, except its sharing of resources.
- **Frozen** writes change what Switchyard does not replicate, and are refused while Switchyard records: realm settings, clients, client scopes, roles, groups, identity providers, authentication flows, components such as user federations and keys, organizations, workflows, the user profile's configuration, dynamic client registration, SSF streams and SCIM group writes other than membership changes.
  The user-managed access (UMA) writes of users and resource servers are frozen too: the resources that users own, the permission tickets with which they share them, and the user-managed policies, through the protection API and the account console. <!-- L-26 -->
  Organization invitations are frozen, because Switchyard does not replicate them; an invitation sent before the window and accepted during it stays pending on the other cluster, which is harmless, as the membership it grants is replicated. <!-- R-PRX-55 -->
- **Unknown** writes match no rule, for example the writes to the endpoints of your own extensions, and are refused while Switchyard records, so an endpoint that the built-in rules miss cannot change one cluster only. <!-- R-PRX-57 -->

Keycloak also writes some frozen data itself while it serves a login, which no rule can refuse.
A client with a secret rotation policy gets the expiry of its secret at its first authorization or token request, on the cluster that serves it, so the two clusters can disagree on when a secret expires.
A rotation itself happens only when a client is updated or registered, which the proxy refuses.
Before the window, let each client with a rotation policy authenticate once, so the expiry exists in the database that the clone copies, or leave the policy off during the window. <!-- L-44 -->

The proxy decides on the path as Keycloak resolves it, so an encoded or dotted path cannot turn a frozen write into an open one.

### What callers see

A refused write gets `409`, or the status of its rule, and a body that says only that the change is paused, with a reference, in the format the endpoint uses for its own errors:

```json
{"errorMessage":"This change is paused while Keycloak is being upgraded; try again later or contact your administrator (reference 3f9a2c1d)"}
```

- An administrator in the admin console sees the message as an error, and the change is not made; the same edit succeeds once Switchyard sleeps.
- A user who shares a resource in the account console sees the message too.
- A resource server that creates, changes or deletes resources or permission tickets through the protection API gets `409` with `{"error":"temporarily_unavailable","error_description":"…"}`, as does a client that registers itself through dynamic client registration.
  UMA authorization keeps working, because the protection API's permission endpoint, which issues a ticket without storing it, stays open, so a resource server that creates resources as part of normal use, such as one per upload, fails during the window; keep the window short for it.

Set the message with `switchyard.freeze.message`, for example to name a contact or the end of the window.
The body names no rule, path or code, so a caller cannot learn more about your infrastructure than that a change is paused; the reference leads you to the rule in the proxy's log:

```text
INFO  [org.keycloak.switchyard.proxy.freeze.WriteGate] (vert.x-eventloop-thread-1) Refused a write with STRUCTURAL_FREEZE by the rule "POST,PUT,PATCH,DELETE /admin/realms/{realm}/clients/**": 3 refused since the last line, reference 3f9a2c1d, caller={"azp":"security-admin-console","sid":"5a7b…","verified":false}
```

The proxy logs one line per rule and minute with the count, and the caller of one refusal from the token's unverified claims.
To see each refused request with its method and path, raise the category `org.keycloak.switchyard.proxy.freeze.WriteGate` to `DEBUG`.
The status JSON counts the refused writes per code since Switchyard last woke under `controller.proxies[].counters.refused`, one count set per proxy as of its last report, and the status page shows the totals of unknown writes and how many proxies reported.

The proxies own these counts and report them to the controller in their periodic poll, so they are samples, not live values.
While draining or closing a switch, a connected proxy reports about every second; in a stable mode, it reports about every 10 seconds, or sooner when the controller changes the desired state.
A sample is `CURRENT` while its proxy is connected, but can still lag behind it by up to a poll; it is `STALE` once the proxy lost contact, reported a graceful departure or was reported as fenced, and shows the age of the last report; it is `UNAVAILABLE` before the proxy's first report, after a restart of the proxy or of the controller, and shows no count, which is not zero.
The proxy's own metrics on its management port stay live and are the proxy's alone; read the controller's samples for the whole fleet, and a proxy's metrics for the latest value of one.
The [preflight check](#the-preflight-check) warns with `PROXY_COUNTS_INCOMPLETE` for each active proxy that has not reported or lost contact, so the unknown writes it lists may lack that proxy's writes; it names the proxy and the age of its last report, and blocks nothing.
A closed or fenced proxy does not warn.

### Find unknown writes while Switchyard sleeps

The built-in rules know Keycloak's own endpoints, not those of your extensions, such as a realm resource provider or an admin realm resource provider.
While Switchyard sleeps, the proxy forwards an unknown write, counts it under its key, its method and path up to the provider's segment, and logs at `ERROR` when the cluster did not answer `404` or `405`, because you need to add a rule before waking Switchyard:

```text
ERROR [org.keycloak.switchyard.proxy.freeze.WriteGate] (vert.x-eventloop-thread-1) Forwarded an unknown write "POST /admin/realms/{realm}/my-extension/…" while Switchyard sleeps: 12 since the last line, caller={"azp":"my-app","sid":"…","verified":false}; add a rule for it to the rules file before waking Switchyard
```

So keep the proxy in the traffic path asleep for a while before an upgrade, long enough for your applications' usual writes, and before you wake Switchyard:

1. Read `writes.unknown` of the [status JSON](reference.md#the-status-json), the keys with their counts since the proxy started, and the warnings of the [preflight check](#the-preflight-check), which names these keys and every realm or admin realm resource provider of a node that no rule covers.
2. Decide for each endpoint whether its writes change only users and sessions, which Switchyard replicates, or data that only the cluster that receives the write keeps.
3. Add an open rule for the first and a frozen rule for the second to the rules file, and reload it.

While Switchyard records, an unknown write is refused with `409` and logged at `INFO` as `Refused an unknown write "…"`, counted under the code `UNKNOWN_WRITE`.

### The rules file

Set `switchyard.rules-file` to a YAML file that the proxy can read, for example from a mounted volume or a Kubernetes ConfigMap, to classify writes that the built-in rules do not know, or classify differently:

```yaml
rules:
  - path: /realms/{realm}/my-extension/**
    methods: [POST, PUT]
    category: open
  - path: /admin/realms/{realm}/my-extension/settings
    category: frozen
    status: 403
    message: The settings of my-extension are frozen during the upgrade
```

The proxy tries your rules before its built-in rules, in the order of the file, and the first that matches decides.
Your rules don't replace the built-in rules: a rule of yours overrides them only for the writes it matches, for example to open a frozen write, and every other write falls through to them.
The release ZIP holds the built-in rules as `builtin-rules.yaml`, in the same format as your file: read it to see how the proxy classifies a write, and as an example for your own rules; the proxy does not read that copy, so changing it has no effect.
A frozen rule can set its own status, message, or body and media type, for clients that expect an error in their own format; the [reference](reference.md#the-rules-file) describes the format and its checks.
The proxy logs the file's path and SHA-256 hash at start, and does not start with an invalid file, naming the rule and the error.

After you edit the file, reload it on the controller's regular port:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/rules/reload"
```

The proxy reads the file, uses it only if it is valid, and answers with its SHA-256 hash and the rules it added, removed and changed, which it also logs; for an invalid file it answers `400` with the rule and the error, and keeps the rules it has.
The proxy does not watch the file, so a half-saved file never takes effect.
After a reload, the next unknown write of each key is logged at once, so you see whether the new rules cover it.
The status JSON shows the rules in use under `writes.rules`, and the [timeline](reference.md#the-status-json) records the file's hash each time it changes, so the report of an upgrade shows which rules applied.

A rule that opens a frozen or unknown write lets the clusters drift apart: the change reaches only the cluster that serves it, and you repeat it on the other yourself.

### An urgent edit while Switchyard records

When an edit cannot wait until Switchyard sleeps, such as disabling a compromised client, make the same edit on both clusters, directly from the internal network, bypassing the proxy:

1. Call each cluster's URL, the load balancer in front of its nodes, with the admin REST API, the same request on both.
2. Give explicit values where Keycloak would generate one, so both clusters store the same: for example, set a client's secret in the request instead of letting each cluster generate one, and give a new client its `id`.
3. Check that the result is the same on both clusters.

Each cluster stores the edit on its own; Switchyard does not replicate it.

### Registered nodes and SSF

Some of Keycloak's runtime data is not replicated, and a switch shows it:

- An application adapter that registers its nodes with Keycloak, for the push of revocations, registers them on the cluster that serves it; after a switch, the other cluster knows the nodes only if the adapter registers them periodically.
- With the Shared Signals Framework (SSF), Keycloak keeps each security event token in the outbox of the cluster where the change happened, which pushes it to the receiver or answers the receiver's poll with it. <!-- L-36 -->
  After a switch, a receiver that polls misses the tokens still pending on the other cluster, and a cluster that stops before its outbox is empty loses its tokens.
  The preflight check warns about each stream that delivers by poll; tell the receiver's owner, who decides whether the receiver needs to sync again after the switch, and let the outbox of a cluster empty before you stop it.

## Cutover

The administrator switches the traffic from `BLUE` to `GREEN` and, if needed, back; the on-call SRE watches the status while they do.
The proxy has four modes, but you request only `BLUE` and `GREEN`; the draining modes are states that the proxy passes through:

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The commands below use these variables; the sandbox's and the Compose example's `.generated/sandbox.env` set them:

- `MANAGEMENT_URL`, the controller's regular base URL, for example `https://switchyard-controller:8443`;
- `SWITCHYARD_SECRET`, the shared secret.

With a private certificate authority, add `--cacert` with its certificate to each `curl` command.
Show the status:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status"
```

It shows the mode, the desired capture state and, for each cluster, whether it is ready, its capture state and its pending, in-flight, delivered and failed batches; the reference describes [each field](reference.md#the-status-json) and its healthy value.

Request a mode:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"mode":"GREEN","drain":"300s"}' "$MANAGEMENT_URL/q/switchyard/cutover"
```

The controller answers `200` with the mode and the time the drain ends, `400` for a draining mode, which names the mode to request instead, or `409` with the reason when it refuses.
The field `drain` sets the drain time; without it the controller uses `switchyard.drain.time`, `60s` by default.
The controller still takes the query parameters `?mode=GREEN&drain=300s` without a body until 1.0, and logs a `WARN` line for each such request that names the body to send instead.
A request that starts a switch first waits, up to 10 seconds, for the batches that are queued for the new cluster at that moment to be applied or to fail, while the proxies keep routing to the active cluster and the controller delivers each new batch for the new cluster before it answers; so a queue that never empties under load no longer blocks the switch.
The request answers once the drain begins.
If a batch was accepted more than 10 seconds before the request, or the queued batches are not applied within 10 seconds, the controller answers `409` with the number of pending batches, changes nothing and records the refusal in the timeline: check that the new cluster is healthy and that no batches fail, wait and request again, or [force the cutover](#force-a-cutover).
A second request while the first waits answers `409` as well.
The closing step waits until the queue of the new cluster is empty; a batch that keeps failing for `switchyard.delivery.max-retry-time`, `5m` by default, counting only the time while the cluster is ready, goes back to the cluster that recorded it, which keeps its changes as [dead letters](#dead-letters), and the closing step waits until that cluster's outbox no longer holds them: fix the cause and requeue them, or return to the mode you came from.
It refuses a request for the mode it is in, one that would send regular traffic to a cluster that is not ready, and a request that starts a switch while either cluster does not report `RECORDING`; the reference lists [each refusal](reference.md#refusals) with its fix.
Within the same 10 seconds, each cluster takes a fixed cut of the changes it recorded but has not delivered, and the controller waits until its queue has accepted each of them, because a change delivered after the switch would overwrite newer changes of the new cluster with an older state.
Changes made after the cut do not hold the switch, and neither does an [outbox](#the-outbox) whose entries the controller has already accepted.
An entry that is still pending, a dead letter or one accepted by a queue that the controller has since replaced holds the switch; if one remains after 10 seconds, the controller answers `409` with `OUTBOX_NOT_ACCEPTED`, the cluster and the entry, and traffic does not change.
It also refuses with `FAILURE_NOT_ACKNOWLEDGED` while a cluster has not acknowledged changes that the controller reported as failed, and with `BACKLOG_TOO_LARGE` when a cluster holds more outstanding entries than `switchyard.drain.max-backlog`, before any node leaves the direct route.
The closing step checks the same once more for the cluster the switch leaves, with a cut taken after its requests ended, and waits until the controller has accepted each of those changes; the status shows `OUTBOX_UNSETTLED` and `cutover.closingCheck` with what it waits for, and neither `force` nor the deadline ends that wait, but returning to the mode you came from does.
The closing step does not wait for a change that the new cluster records, nor for one that arises after its cut.

The procedure:

1. [Install Switchyard](#install-asleep) if it is not in place yet, and [wake it](#wake-before-an-upgrade): set the capture state `RECORDING` and wait until the status shows that all nodes record and `cloneReady` is `true`.
2. Clone `BLUE`'s database and start `GREEN`, the new version, on the clone, with the extension and the cluster name `GREEN`.
   In production, a clone is usually a read replica promoted to a writer.
   Before `GREEN` starts, remove `BLUE`'s JGroups discovery rows and certificate from the clone:

   ```sql
   DELETE FROM jgroups_ping;
   DELETE FROM server_config WHERE server_config_key = 'crt_jgroups';
   ```

   Otherwise `GREEN` finds `BLUE`'s nodes, holds the certificate they trust, and may join their Infinispan cluster when both versions' JGroups are compatible.
   Clearing the discovery rows also makes `GREEN` start faster and with fewer warnings.
   `GREEN` creates a certificate of its own.
   Network policies should still block the cluster traffic between `BLUE` and `GREEN`; the cleanup is defence in depth.
   If `BLUE` runs Keycloak 26.7 or later with the feature `stateless`, it keeps the logins in progress in the database, so also remove them from the clone:

   ```sql
   DELETE FROM root_auth_session;
   ```

   The database removes their `auth_session` rows with them.
   Switchyard does not replicate logins in progress, so otherwise `GREEN` holds each one as it was at the clone, and a request that reaches `GREEN` continues from there, for example asks again for a step that the user already passed on `BLUE`, or continues a login that `BLUE` already finished.
   Without the copies, such a login starts again on `GREEN`, as it does without `stateless`.
   `GREEN` migrates the database when it starts.
   The clone also holds the entries of `BLUE`'s [outbox](#the-outbox), which are `BLUE`'s to send, and whose changes the clone already holds; `GREEN`'s first node turns them into receipts before it accepts changes, and logs `Switchyard turned 2 outbox entries of the other cluster, which this database inherited, into receipts`, so `GREEN` acknowledges them without applying them again when `BLUE` sends them.
   The controller queues the changes on `BLUE` for `GREEN` and delivers them once `GREEN` is ready.
   Keep the proxy route until then: the controller accepts the [direct route](#the-route-of-replication) only while both clusters are ready.
3. Wait until the status shows `GREEN` ready with no pending and no failed batches, and the outbox of both clusters empty.
   Now you can choose the [direct route](#the-route-of-replication) for the time until the switch.
4. Request `GREEN` with a drain time that lets the logins started on `BLUE` finish, for example `"drain": "300s"`.
   With the direct route, the controller first has every node of both clusters send to it again, as the drain needs every change in its queue, see [The route in a drain](#the-route-in-a-drain).
   The mode becomes `DRAINING_TO_GREEN`: new requests go to `GREEN`, and a login that a user started on `BLUE` finishes there.
   The status shows the end of the drain under `cutover`.
5. Wait until the drain ends.
   A new request for `GREEN` moves the end of the drain to its own drain time, so `"drain": "0s"` ends it at once.
   Most users finish a login within a few minutes; one that is still open afterwards starts again on `GREEN`.
   After the drain, the proxies send nothing more to `BLUE`.
   The controller waits for every known proxy to acknowledge the closing step and report its requests in flight to `BLUE`, or to be safely gone.
   It also waits for the batches queued for `GREEN` to be delivered and for `GREEN` to be ready; a forced switch skips the wait for the queue.
   It waits for the reported in-flight requests to finish only until `switchyard.hold.timeout` after the drain ends, `2s` by default.
   Missing proxy acknowledgements or reports can still keep the switch waiting after that time.
   Until the switch finishes, the status shows `cutover` with the step `CLOSING` and says what it waits for, and the timeline records each step.
   When the switch ends, the nodes return to the route you chose; during a direct-route handover the controller continues delivering batches before it answers, up to the forward timeout.
   If the controller switches while a proxy's last report still counts requests, it logs a warning naming the proxy and its count.
   With a drain long enough for ordinary requests to finish, requests to `BLUE` near its end are mostly login-flow continuations, marked code exchanges and logout confirmations.
   An unusually long request routed before the drain can still be running too.
   The count can include requests that already finished, but a request still running on `BLUE` can write after the switch and overwrite a newer change on `GREEN`, or leave the clusters with different states.
   Check the proxy and Keycloak access logs around the switch to identify affected requests, wait for them to finish, and reconcile affected users and sessions or resync them from the cluster with the intended state.
   Until a late single-use record arrives, `GREEN` might accept its token, code or proof once more, or lack an authorization request.
   The record cannot be resynced; restart an affected flow that cannot finish.
6. Watch `GREEN`.
   Changes on `GREEN` now flow to `BLUE`, so `BLUE` stays ready for a rollback.
7. To roll back, request `BLUE`, the same way.
   While the switch drains or closes, a request for the mode you came from returns to it at once.
   A controller that restarts during a drain resumes it with the stored end, or closes it if that time has passed; a restarted proxy applies the state it receives from the controller.
8. When you no longer need the rollback, [put Switchyard to sleep](#sleep-after-an-upgrade).

Sessions, tokens and cookies stay valid across each switch, because both clusters share the keys, the hostname and the replicated sessions.

### While a cluster is behind its spill

A cluster is behind its spill from the moment its queue spills until it has taken every batch from the spill, as the status shows in `targets.<cluster>.spill.behindSpill`.
Until then, its database lacks changes that the serving cluster made, so the controller treats what that cluster writes itself, for example through a workflow, an administrator or a client that calls it directly, with care:

- Sign-outs, revoked grants, used single-use records and deleted users reach the serving cluster at once, and the cluster they came from gets them again after its spill, so a session it had not yet received ends there too.
- Revoked tokens and stored events reach the serving cluster at once.
- Other changes of users and sessions, and new or changed single-use records such as the approval of a device code, reach the serving cluster only once the cluster has caught up.
  The controller refuses them with `503 BEHIND_SPILL`, and the cluster keeps them in its outbox and sends them again; the send then reads the current state, which by then holds the changes of both clusters.
  The used single-use records of the same key wait behind them, so a removal never overtakes its approval.
  A change of the same user or session that the serving cluster made in the meantime, and that waited in the spill, still applies after it, as the last write wins. <!-- L-41 -->

The wait does not count towards `outbox-max-retry-time`, so these changes don't become dead letters while the cluster catches up.
They stay in the cluster's outbox, so a restart of the controller does not lose them.

So don't change users or sessions on a cluster directly while it is behind its spill, for example through its admin console or its admin API, and wait until `behindSpill` is `false`: the change reaches the serving cluster only after the catch-up.
Resyncing it by hand doesn't help, as the resync is a change like any other and waits too.

The controller refuses to start a switch with `409 BACKLOG_SPILLED` until no cluster has batches in its spill; `"force": true` does not skip this check.

In a planned upgrade, nothing writes to the unserved cluster, so none of this happens.
Before you clone the database, pause Keycloak's workflows on the cluster you build, and keep clients and scripts from calling it directly until the cutover.
A workflow that deletes users it finds inactive, run on a cluster that is hours behind, deletes users who logged in meanwhile on the serving cluster too, and a deleted user cannot be restored.
To find the cause of such writes, read `switchyard_behind_spill_items_total` by item type and action, and the alerts `SwitchyardItemsBehindSpill` and `SwitchyardUserDeleteBehindSpill`; the controller logs an `ERROR` line with the realm and the user for each deleted user it forwards.

### Force a cutover

Add `"force": true` to the body when a batch queued for the new cluster blocks a switch that you need now, for example a rollback while the cluster you leave is failing and the batches it queued for the other cluster cannot be delivered:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"mode":"BLUE","drain":"0s","force":true}' "$MANAGEMENT_URL/q/switchyard/cutover"
```

A forced request skips only the waits for pending batches and outbox entries: the entry step's wait and refusals for the queued batches, the backlog limit and the wait for the outbox entries the controller has not accepted when it starts the switch, and the closing step's wait for the new cluster's queue.
It still refuses a cluster that is not ready, does not record or does not answer, and unacknowledged failures, and the closing step still applies the bounded wait for requests in flight, the proxy acknowledgement barrier described above and the check of the cluster the switch leaves.
The drain lasts the request's drain time, and the controller keeps delivering the queue in the background.
A forced request for the same mode during a drain or the closing step makes that switch forced; a later request without `force` makes it wait again.

The controller logs an `ERROR` with the number of pending batches and one `ERROR` per cluster, realm and recording epoch with the IDs of their users, sessions and outbox entries, logs a `WARN` with the IDs of the outbox entries it passed, by cluster and realm, keeps both in `forcedCutover` of the [status](reference.md#the-status-json), and records the pending count in the timeline.
It lists up to 1,000 outbox entries and counts the rest.
The status page shows none of it.
Once the queue is empty, check the listed users and sessions on the new cluster: a batch that failed, or one that overwrote a newer change, leaves them wrong there or on the other cluster.
Correct them on the new cluster, and the correction replicates as usual.
The listed entries stay in the outbox of the cluster that recorded them until the new cluster has applied them, and that cluster sends them again if the delivery fails or the controller restarts.
To keep them from being sent again, for example after you purged the queue, remove exactly the listed entries from that outbox, as [Dead letters](#dead-letters) shows; a later change of the same user has an entry of its own and stays.

A batch that is still delivered after the switch can overwrite a change that the new cluster made to the same user since. <!-- L-32 -->
Force a cutover only when that is better than waiting.

### The hold

While the proxy is draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy then holds the request until no batch queued for that cluster names the request's user or session, and forwards it.
This covers:

- browser requests with a Keycloak SSO cookie;
- requests to the token, revocation, introspection and logout endpoints with a refresh token, token or ID token hint;
- requests with a bearer token, such as user info, the Account Console or your own REST endpoints, by the token's user and session;
- requests to the admin API, the Admin Console's extensions, the admin API v2 and SCIM whose path names a user or a session, so an administrator who opens or changes a user sees the changes already queued for it;
- a device poll, until the batch with its device code's record is applied;
- a CIBA poll, until no batch with a single-use record of its realm is queued, as the poll does not tell which record it reads.

- `switchyard.hold.timeout` bounds each hold; after it, the proxy forwards the request anyway, which may then fail as if the session did not exist.
  The controller's value also bounds its closing-step wait for reported in-flight requests; configure each proxy and the controller separately.
- `switchyard.hold.max-requests` bounds the requests held at once per target; further requests are forwarded at once.
- Requests that name neither a user nor a session in one of these ways, such as the steps of a login, and form bodies larger than `switchyard.token-body-limit`, are not held.
- The proxy does not verify the IDs it holds by, so a request that names someone else's user only waits, at most the hold timeout, and is answered as without the hold.
- In `BLUE` and `GREEN`, the proxy holds nothing.
- A held request whose hold times out or whose client disconnects frees its place at once, but the controller keeps a few dozen bytes for it until the batch it waited for is delivered, fails after `switchyard.delivery.max-retry-time` or is purged.
  While draining, a batch toward a cluster that is down waits until the cluster returns, as the retry time counts only while the cluster is ready, so clients that retry and disconnect meanwhile add to this.
  If the cluster stays down, roll back to end the drain: the proxy then holds no new requests, and you can purge the queue of the cluster that is not ready. <!-- L-42 -->

A hold adds at most the hold timeout to a request.
Raise the timeout if the status shows `holdTimeouts`, for example while the drained-to cluster applies slowly; raise the limit if it shows `holdOverflows`.

### While draining

While draining, the proxy sends a login that started on the drained-from cluster back to it, by a marker on the `AUTH_SESSION_ID` cookie or on the authorization code.
While Switchyard sleeps, the proxy adds no markers and still strips them, so once the logins started while it recorded have ended, you can take the proxy out of the traffic path without breaking a login.
The proxy closes each connection to a cluster after `switchyard.connection.max-lifetime`, 2 minutes by default, once its requests have finished, so a node that restarts or joins behind a Kubernetes Service or another load balancer gets requests again.
The proxy also sends a logout that started on the drained-from cluster back to it, by the same cookie marker: the confirmation of a logout without an ID token hint, and each application's answer in a SAML single logout, so they reach the cluster that runs the logout.
Every other step goes to the drained-to cluster, where it works because Switchyard replicated the state it needs: refreshes, user info and logouts, device and CIBA polls, pushed authorization requests, SAML artifact resolution and action token links from emails.
The architecture guide lists [each protocol step](architecture.md#protocol-steps-while-draining) with how it is routed.

A sign-out on one cluster can race with a session update that the other cluster read before the sign-out reached it.
The controller drops such session updates from the queue, which the status counts as `droppedItems`, and while draining it also sends each sign-out and revoked grant back to the cluster it came from, counted as `echoedLogouts`.
A session that the user starts at the same moment as a sign-out of all of the user's sessions, or as a revoked grant, may be signed out as well, as if the sign-out had come a moment later.

## After the upgrade

Once the new version serves and you no longer need the rollback, the administrator puts Switchyard to sleep, stops the old cluster, and either hands the proxy over or removes Switchyard.

### Decide when to give up the rollback

No fixed time fits every deployment: keep the rollback until the new version has served the traffic that matters to you, and weigh that against the cost of the window.
Signs that you may give it up:

- The new version has gone through a full cycle of your own traffic: the peak hours, and the scheduled jobs and batch runs of your applications that log in, such as nightly or month-end runs.
- Each important client has logged in, refreshed its tokens and logged out on the new version, including rarely used clients and those that use offline tokens.
- Login failures, error responses and latency on the new version look like they did on the old one, in Keycloak's events, logs and metrics.
- The status shows no failed batches, so the old cluster holds every change, and a rollback would lose nothing.

Each day of the window keeps the freeze on clients and realm settings, and the latency that recording adds.
A rollback stays as safe on the last day as on the first, because Switchyard keeps replicating until you put it to sleep.

### Sleep after an upgrade

1. Set the capture state `SLEEPING` while the mode is steady, here `GREEN`.
2. Stop `BLUE`, and wait until the status shows it as not ready.

The sleep ends the recording epoch, and the clusters clear what they still had to send in it.
The controller then discards the batches it still queued in that epoch for either cluster, in memory and in its spill, with their failed batches, and logs one `INFO` line per cluster with their number and `seqId` range; a batch being delivered finishes first.
So `pending` reaches `0` on its own, and you need not [purge](#purge-the-queue-of-a-cluster-that-will-not-return) the queue of the cluster you stopped.

Until the next upgrade starts a cluster named `BLUE`, the status shows it as not ready and unreachable, and the controller keeps trying to send it the capture state, which does no harm.

For the next upgrade, the roles swap: `GREEN` runs the current version, and the new version starts as `BLUE` on a clone of `GREEN`'s database.
The clone starts in `GREEN`'s capture state, so it records as soon as `GREEN` does.

### Purge the queue of a cluster that will not return

After a sleep you need no purge: the controller discards the batches of the recording epoch that the sleep ended, see [Sleep after an upgrade](#sleep-after-an-upgrade).
While Switchyard records, the controller keeps the batches queued for a cluster that is gone, so that they reach it when it returns.

Purge a cluster's queue while Switchyard records only when the cluster will not return and its queue fills up: stop the cluster, wait until the status shows it as not ready, and purge.
A purge loses no change: each one stays in the outbox of the cluster that recorded it, which sends it again, so the queue fills again while that cluster records.
To purge `BLUE`'s queue:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"target":"BLUE"}' "$MANAGEMENT_URL/q/switchyard/queue/purge"
```

The controller removes every batch queued for that cluster that is not being delivered, in memory and in its spill, empties the cluster's list of failed batches, logs an `INFO` line with the number of batches, their `seqId` range and the number of failed batches cleared, and answers with the same.
A purge does not clear a [spill fault](#an-unreadable-spill): the controller delivers nothing to the cluster until it restarts.
It answers `409` while the mode is draining, for the cluster that the mode routes to, and for a cluster that is ready, so stop the cluster first and wait until the status shows it as not ready.
The proxy cannot tell a cluster that is down for good from one that is starting or briefly not ready, so it cannot apply this rule for you.

### Hand over the proxy

The proxy stays in the traffic path after the upgrade, every request to Keycloak passes through it, until you remove Switchyard.
From the handover, the team that operates Keycloak owns the proxies and controller, as it owns the Keycloak clusters.

- **Monitoring**: each proxy's public and management ports, the controller's status JSON and management port, and both roles' logs, see the [runbook](#runbook).
- **Restarts**: public proxies can roll independently; replace the controller with the same state volume, see [Replace the proxy](#replace-the-proxy).
  A controller restart loses its queue, and the clusters send its changes again, see [After a controller restart](#after-a-controller-restart).
- **Removal**: when the team no longer wants Switchyard, it [removes it](#remove-switchyard).

Hand over the shared secret, the encryption key, the state volume, the certificates and the trust store with it, and this guide.

### Remove Switchyard

To remove Switchyard for good:

1. [Put Switchyard to sleep](#sleep-after-an-upgrade) and stop the old cluster, so the status shows both the desired capture state and the running cluster as `SLEEPING`, with no pending batches.
2. Point your public load balancer or DNS name at the running cluster instead of at the proxies, and stop the proxies and controller.
3. Take the extension and its options out of every node of the running cluster, set `--proxy-headers` to match the load balancer now in front of it, and restart its nodes one at a time; a sleeping node captures nothing, so nodes with and without the extension can run side by side during the restart.
4. Remove the rule that [blocks the extension's endpoints](#block-the-extensions-endpoints) once no node runs the extension.

A sleeping cluster sends nothing, so there is nothing left to deliver.

Removing the extension leaves its tables in Keycloak's database, which Keycloak ignores; neither sleep nor removal drops them.
To remove them, once no node runs the extension, drop the tables `SWITCHYARD_CUT_MEMBER`, `SWITCHYARD_CUT`, `SWITCHYARD_OWNER`, `SWITCHYARD_RECEIPT`, `SWITCHYARD_DISPATCH`, `SWITCHYARD_OUTBOX`, `SWITCHYARD_EPOCH_GUARD`, `SWITCHYARD_DECISION_FENCE`, `SWITCHYARD_STATE` and `DATABASECHANGELOG_SWITCHYARD`, for example with `DROP TABLE` in your database's tool.
Installing the extension again later creates them again, empty.

## Between upgrades

Switchyard can stay installed asleep between upgrades; the team that operates Keycloak upgrades and restarts it only then.

### Upgrade Switchyard

Both clusters run the same Switchyard version, so upgrade Switchyard only while it sleeps, between two Keycloak upgrades, and never while it records.
Read the section Upgrading in the release notes of each release you skip first.

1. Check that the status shows both the desired capture state and every running cluster as `SLEEPING`, with no pending or in-flight batches.
2. Replace the extension JAR in the `providers` directory of every node of the running cluster, and restart its nodes one at a time, as when you [installed it](#install-asleep); Keycloak loads providers only at startup.
   A sleeping node captures and sends nothing, so nodes with the old and the new version can run side by side during the restart.
   The first node to start with the new version updates the extension's tables, as at [installation](#start-keycloak-with-the-extension), and with `manual` or `validate` you apply the update as there.
   An update can replace the tables that hold changes still to be delivered without keeping their rows; that is why Switchyard must sleep, as a recording cycle's changes would be lost, while the sleeping state and the cluster that serves users are kept.
3. Stop the old controller before starting the new version on the same state volume, and update the public proxies, as [Replace the proxy](#replace-the-proxy) describes.
   The new version writes a state file that the old version cannot read.
   A controller from before 0.6.0 that drains when you stop it leaves a file that the new version refuses, so upgrade it only while no drain runs.

The next Keycloak upgrade then installs the new extension version on the new cluster too.

### Replace the proxy

Public proxies can restart or roll one at a time while Switchyard records; each needs its own stable instance ID and applies the controller's state before it becomes ready.
Ensure the remaining proxies can carry the traffic.
A proxy that loses contact can still serve, so restore it or [fence it](#a-proxy-that-lost-contact) before excluding it from a switch.

The controller's restart loses its queue, and the clusters send the changes again from their outboxes, which delays them; plan its replacement while the queues are short, ideally while Switchyard sleeps or uses the [direct route](#the-route-of-replication) in a steady mode. <!-- L-4 -->
Start the replacement with the same state volume, and first ensure the old controller cannot run or write it, especially after a partition or forced deletion. <!-- L-33 -->

To return to an earlier Switchyard version after this version has written its state file, first put Switchyard to sleep and wait for empty queues.
Stop this version, start the earlier controller with an empty state directory and `switchyard.initial-mode` set to the cluster serving users, and select the direct route again if needed.
The earlier version cannot read this version's state file, so save its timeline separately if you need it.

### Rotate the encryption key

Rotate the key between upgrades, while Switchyard sleeps and the status shows no pending batches, because a cluster accepts only batches of its own key:

1. [Put Switchyard to sleep](#sleep-after-an-upgrade) and wait until the status shows no pending batches.
2. Configure the new key on every node of every running cluster, and restart the nodes.
3. Wake Switchyard for the next upgrade as usual.

## TLS

Use TLS for every call between the components; the administrator sets up these certificates, and these settings have to agree.
The proxy and the extension log a `WARN` line at startup for each of their URLs that uses `http`:

| Call | Server side | Client side | Must agree because |
|---|---|---|---|
| Browsers and applications to the proxy's public port | The proxy's certificate, `quarkus.http.ssl.certificate.files` and `quarkus.http.ssl.certificate.key-files`, and `quarkus.http.insecure-requests=disabled` for HTTPS only | The clients' usual trust in public authorities | Its name is the host of `--hostname`, which both clusters share, so the token issuer and the cookies are the same on both, and a client checks the proxy's certificate against it. |
| The proxy to each cluster's URL | Keycloak's `--https-certificate-file` and `--https-certificate-key-file`, or the certificate of the cluster's load balancer | The proxy's trust store, through `JAVA_TOOL_OPTIONS` | The certificate names the host of `switchyard.clusters.<cluster>.url`, and the proxy's trust store holds its authority. |
| The extension to the controller's ingestion endpoint | The controller's certificate, `quarkus.http.ssl.certificate.files` and `quarkus.http.ssl.certificate.key-files` | Keycloak's `--truststore-paths` | The certificate names the host of `--spi-events-listener--switchyard--controller-url`, an `https` URL, and Keycloak's trust store holds its authority. |
| Each proxy to the controller | The controller's regular-port certificate | The proxy's trust store, through `JAVA_TOOL_OPTIONS` | The certificate names the host of `switchyard.controller.url`, and the proxy trusts its authority. |
| You to the controller's regular port | The same certificate as the regular port | `curl --cacert` for a private authority | Your status, cutover and capture requests use `https` as well. |
| The extension to the other cluster's URL, for the direct route | The other cluster's Keycloak certificate, or the certificate of its load balancer | Keycloak's `--truststore-paths` | The certificate names the host of `--spi-events-listener--switchyard--peer-url`, an `https` URL, and Keycloak's trust store holds its authority. |

The proxy's trust store is JVM-wide: give the JVM a PKCS12 trust store with `-Djavax.net.ssl.trustStore=/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=…` in `JAVA_TOOL_OPTIONS`.
The image's entry point starts Java directly, so it does not read `JAVA_OPTS`; every JVM reads `JAVA_TOOL_OPTIONS`.
The trust store replaces the JVM's default authorities for all of the proxy's outgoing calls, so add the authority of anything else it calls over TLS, such as a tracing collector.
The JVM prints `JAVA_TOOL_OPTIONS`, with the trust store's password, to its log at startup; the password guards only the integrity of public certificates, so don't reuse a password that guards anything else.
A trust store with one authority, for example:

```shell
openssl pkcs12 -export -nokeys -jdktrust anyExtendedKeyUsage -in ca.pem -out truststore.p12 -passout pass:changeit
```

The [Compose example](../examples/compose/README.md#what-the-example-sets) sets each of these and says how to check them, for example with `openssl s_client`; Switchyard's end-to-end tests and the sandbox use plain HTTP.

### Protect the replicated data

The batches between the clusters carry credential material, which the extension [encrypts end to end](#the-encryption-key), so the proxy can neither read nor change it:

- password hashes;
- recovery codes, hashed with a weaker algorithm than passwords;
- OTP secrets, which Keycloak stores and sends without hashing, so whoever reads them can generate valid codes;
- WebAuthn credential data;
- tokens stored for identity provider links;
- session data;
- single-use records, whose keys can be bearer secrets, such as device codes, user codes, the `request_uri` of a pushed authorization request and SAML artifacts, and whose notes can hold pending device, CIBA and pushed authorization requests;
- the IDs and expiry times of revoked tokens;
- with event storage enabled, the stored user and admin events, with IP addresses, event details and, where the realm includes them, the representations of admin changes.

Each batch also carries in the clear what the proxy needs to order, hold and drop changes and to log what it discards: the IDs of users, sessions and clients, whether a session is offline, the hashes and expiry times of single-use keys, the IDs and expiry times of revoked tokens, and the IDs, types and times of stored events.
TLS protects these and the shared secret, so configure it for every call in the table above.

## Kubernetes notes

These notes are for the administrator who runs Keycloak on Kubernetes, for example with the Keycloak Operator; they cover only what is specific to Switchyard, each with a small snippet.
The [Kubernetes example](../examples/kubernetes/README.md) holds complete manifests that CI applies on a minikube cluster.

**The Keycloak image** adds the extension with the same pinned line as [above](#add-the-extension-to-the-keycloak-image):

```dockerfile
FROM quay.io/keycloak/keycloak:26.6.4
ADD --checksum=sha256:<sum> https://github.com/ahus1/switchyard-for-keycloak/releases/download/v<version>/switchyard-spi-<version>.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true
```

**The extension's options** go into the Keycloak custom resource as `additionalOptions`, the secret and the key from a Kubernetes Secret; turn off the Operator's Ingress, because clients reach Keycloak only through the proxy:

```yaml
apiVersion: k8s.keycloak.org/v2beta1
kind: Keycloak
metadata:
  name: keycloak-blue
spec:
  image: registry.example.com/keycloak-switchyard:26.6.4
  startOptimized: true
  hostname:
    hostname: https://keycloak.example.com
  proxy:
    headers: forwarded
  ingress:
    enabled: false
  additionalOptions:
    - name: spi-events-listener--switchyard--cluster
      value: BLUE
    - name: spi-events-listener--switchyard--controller-url
      value: https://switchyard-controller:8080
    - name: spi-events-listener--switchyard--secret
      secret: {name: switchyard-keycloak, key: secret}
    - name: spi-events-listener--switchyard--encryption-key
      secret: {name: switchyard-keycloak, key: encryption-key}
```

**`GREEN` is a second custom resource**, `keycloak-green`, with the new version's image, the cluster name `GREEN`, the same hostname, and the database settings of the clone; clean the clone before it starts, as step 2 of the [cutover](#cutover) describes.
The Operator gives each resource its own discovery Service, so `GREEN`'s pods don't find `BLUE`'s through DNS; block the cluster traffic between them as well, for example with a NetworkPolicy that lets only a cluster's own pods reach its JGroups port:

```yaml
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: keycloak-blue-jgroups
spec:
  podSelector:
    matchLabels: {app.kubernetes.io/instance: keycloak-blue}
  policyTypes: [Ingress]
  ingress:
    - from:
        - podSelector:
            matchLabels: {app.kubernetes.io/instance: keycloak-blue}
      ports: [{port: 7800}, {port: 57800}]
    - ports: [{port: 8443}, {port: 9000}]
```

The policy lets any pod reach port 8443, which the proxy calls and, on the [direct route](#the-route-of-replication), the other cluster's pods; a stricter policy allows both.

**Each cluster's URL** for the proxy is the Service that the Operator creates for the resource, such as `https://keycloak-blue-service:8443`; it routes only to ready pods, as the [load balancer prerequisite](#a-load-balancer-in-front-of-each-cluster) asks.
The host name in that URL must be in the cluster's certificate; to use a shorter name, add a Service of your own with the selector `app: keycloak` and `app.kubernetes.io/instance: keycloak-blue`.
A Service balances per connection, not per request, and the proxy keeps its connections open, so a Keycloak pod that restarts gets few requests until the proxy opens new connections.
For balancing per request, point each cluster's URL at the Ingress or Gateway in front of that cluster instead, at the cost of another hop.
Set the extension's `peer-url` of each cluster to the other cluster's URL, such as `https://keycloak-green-service:8443` on `BLUE`, so the nodes can use the [direct route](#the-route-of-replication).

**The public Service points at the proxy**, and your Ingress, Route or Gateway points at that Service with TLS passthrough or re-encryption, because the proxy terminates TLS itself:

```yaml
apiVersion: v1
kind: Service
metadata:
  name: switchyard-proxy
spec:
  selector: {app: switchyard-proxy}
  ports:
    - {name: https, port: 8443}
    - {name: management, port: 9000}
```

**Run several public proxies and one controller.**
The [Kubernetes example](../examples/kubernetes/README.md) provides both Deployments, their Services, the probes and TLS settings.
Each proxy has a distinct instance ID and no state volume; its readiness admits traffic only after it applies the controller's state.
The controller uses `Recreate` and a `ReadWriteOnce` state volume so normal rollouts do not overlap state writers.
These settings do not fence a controller on a partitioned node: before forcing a replacement, ensure the old controller cannot run or write the state volume. <!-- L-33 -->

The controller Deployment's relevant fields are:

```yaml
spec:
  replicas: 1
  strategy: {type: Recreate}
  template:
    spec:
      containers:
        - name: controller
          env:
            - {name: SWITCHYARD_ROLE, value: controller}
          volumeMounts:
            - {name: state, mountPath: /home/build/data}
            - {name: spill, mountPath: /home/build/spill}
      volumes:
        - name: state
          persistentVolumeClaim: {claimName: controller-state}
        - name: spill
          emptyDir: {sizeLimit: 2Gi}
```

Size the controller's [spill](#memory-and-disk) volume from `switchyard.queue.max-size`, and put it on local disk, not in memory.
Protect the controller's regular port with an internal Service and an internal ingress with network access controls or ingress authentication, or use port forwarding.
Add the TLS settings of [TLS](#tls) as environment variables, with the certificates and the trust store from Secrets.
The controller and proxies need the shared secret, while only Keycloak nodes need the encryption key.

## Runbook

The on-call SRE reads the status page, the [status JSON](reference.md#the-status-json) and the logs, and decides whether to wait, roll back, purge or resync.
Most symptoms are a delay that heals itself; a change that the other cluster refused waits as a dead letter in its cluster's outbox until you fix the cause and requeue it, and a resync from the active cluster heals what no outbox holds.

### A proxy that lost contact

A proxy that lost contact with the controller may still serve with old routing or write rules.
The controller keeps waiting for it during operations that need every proxy to apply a state; a timeout alone does not remove it, and `"force": true` on a cutover does not skip this barrier.
During a drain, it uses the last known deadline to stop sending new requests to the old cluster, and bypasses holds while it knows the controller is unreachable, so a request may miss a change still on its way.
Restore its connection if you can.

Otherwise, first make sure it cannot serve or resume serving, for example by powering off or isolating its node.
Only after that, use the proxy's `instanceId`, `incarnationId` and `registrationCounter` from `controller.proxies` in the status to report it as fenced.
Set `CONTROLLER_URL` to the controller's regular base URL, then send the request:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"instanceId":"<instance>","incarnationId":"<incarnation>","registrationCounter":123,"externallyFenced":true}' \
  "$CONTROLLER_URL/q/switchyard/proxies/fence"
```

The controller checks that the report names the same registration, so a delayed report cannot fence a replacement.
The Compose example provides `bin/fence.sh` for this request.
See the [endpoint reference](reference.md#for-operators) for its answers.

### Symptoms and actions

| Symptom | Meaning | Action |
|---|---|---|
| Page `Attention`; `pending` above `0` on a ready cluster and falling | The cluster catches up. | Wait; switch only when `pending` is `0`. |
| Page `Problem`; `ready` `false` on a cluster that should run, `pending` growing | The controller cannot reach the cluster's capture report; the status names the cause. | Fix the cluster or its URL, see [the reasons](reference.md#refusals); if the cluster will not return, stop it and [purge](#purge-the-queue-of-a-cluster-that-will-not-return) its queue, or put Switchyard to sleep, which discards it. |
| Page `Problem`; the cluster that the mode routes to is not `ready` | Users get errors from that cluster. | Fix it as any Keycloak outage; if the new version is at fault and the other cluster is ready with `pending` `0`, [roll back](#cutover). |
| Page `Problem`; `failed` above `0`, `failedBatches` with a reason; controller log `Cluster … rejected batch …` | The other cluster refused a batch; its changes are lost there. | Fix the cause, usually a broken freeze or another encryption key, and [requeue](#failed-dispatches-and-resync) the outbox entries that `failedBatches` names. |
| Page `Problem`; `failedBatches` with a reason `gave up after …`; controller log `Gave up delivering batch …` | The cluster failed every delivery of a batch for the maximum retry time while it was ready, and the controller dropped the batch; the cluster that sent it keeps its changes as dead letters in its outbox. | Fix the cluster, then requeue the source cluster's [dead letters](#dead-letters) and clear the failed batches. |
| `rejected` above `0`; controller log `The queue for … is full` | The queue for that cluster was full and refused batches; their changes wait in the [outbox](#the-outbox) of the cluster that recorded them. | Make the cluster ready, or purge the queue of a cluster that will not return; the nodes send the changes again. |
| Users get an error when they change something while Switchyard records; Keycloak log names a failed write of a Switchyard table | A node could not keep the change in its cluster's outbox, so Keycloak rolled the change back. | Fix the database, for example its free space or the extension's tables; see [The outbox](#the-outbox). |
| Page `Attention`; `OUTBOX_PENDING` | The other cluster is ready, but the cluster's oldest pending entry is older than a minute, or no entry was confirmed in the last minute, for example because the controller's queue toward the other cluster does not deliver, or a node of the cluster cannot reach the controller. | Check the controller's log and `targets.<other cluster>` in the status for failed batches or a spill fault, and the cluster's log for failed sends; the entries go once the cause is fixed. |
| Page `Problem`; `OUTBOX_DEAD_LETTERS`; Keycloak log `The dispatch groups … are dead letters` | A change failed for good, so the clusters differ and a switch is refused. | Fix the cause, then requeue or remove the entry, see [Dead letters](#dead-letters). |
| `holdTimeouts` growing while draining | Requests waited the whole hold timeout for their batches. | Wait for `pending` to fall; raise `switchyard.hold.timeout` if the cluster applies slowly, see [The hold](#the-hold). |
| `holdOverflows` above `0` | Too many requests waited at once. | Raise `switchyard.hold.max-requests`. |
| Page `Attention`; a cluster's capture `state` differs from `capture` | A node has not followed the capture state yet. | Wait one capture refresh interval; if it stays, check that the cluster is reachable. |
| Page `Problem`; `switchyardVersion` differs from `proxyVersion` | The cluster runs an extension of another release. | Install the same release on the cluster and the proxy, see [Upgrade Switchyard](#upgrade-switchyard). |
| Cutover, capture or route answers `409` | The controller refused the change; nothing changed. | Follow the fix in [Refusals](reference.md#refusals). |
| A user or an administrator reports an error with a reference, such as `(reference 3f9a2c1d)`; `counters.refused` of a proxy above `0` | The proxy refused a write while Switchyard records, see [The freeze](#the-freeze). | Search the proxy's log for the reference to find the rule; make the edit after Switchyard sleeps, or [on both clusters](#an-urgent-edit-while-switchyard-records) if it is urgent. |
| Proxy log `Refused an unknown write …` or `Forwarded an unknown write …`; `writes.unknown` not empty | A write to an endpoint that no rule classifies, such as one of your extensions. | Add a rule for it to the [rules file](#the-rules-file) and reload it. |
| Cutover or capture answers `503`; controller log reports a state write failure | The controller cannot write its state file. | See [A full state volume](#a-full-state-volume). |
| The status shows a mode that names a cluster your users have not been working on | The controller lost its state file, or started in the wrong initial mode. | See [A controller that points at the wrong cluster](#a-controller-that-points-at-the-wrong-cluster). |
| `delivered` and the other counters back at `0`, or the controller's log starts anew | The controller restarted and lost its queue; the clusters send its changes again. | See [After a controller restart](#after-a-controller-restart). |
| A Keycloak node of the recording cluster crashed | The changes of its last transactions wait in the outbox; the other nodes send them. | Nothing to do; see [A Keycloak node that dies](#a-keycloak-node-that-dies). |

The reference lists [all log messages](reference.md#log-messages) that ask for an action.

### Lost, delayed or superseded

The counters of the status JSON fall into three kinds:

- **Missing until you act**: `failed`, batches the other cluster refused or the controller gave up, listed in `failedBatches`, the latest 100 of them, whose changes wait as dead letters in the outbox of the cluster that recorded them; and an outbox's dead letters.
  The other cluster misses these changes until you fix the cause and [requeue the dead letters](#dead-letters), or [resync](#failed-dispatches-and-resync) them from the active cluster.
- **Delayed**: `pending` and `inFlight`, batches on their way; the controller delivers them once the cluster is ready, in order; `rejected`, batches the controller refused because the queue was full; batches that the controller lost when it restarted; and an outbox's pending entries, which its nodes send, or send again, until the other cluster has applied them.
- **Superseded on purpose**: `droppedItems`, session updates that a later sign-out replaced; nothing to do.

The controller keeps these counters and its list of failed batches in memory, with its queue, so they all reset when it restarts, and clearing the list resets the list only: after a restart, `failed` at `0` does not mean that nothing failed before it, so read the previous run's log for `rejected batch` lines.

### After a proxy restart

A public proxy restart does not lose the controller's queue; a controller restart does.

### After a controller restart

The controller keeps the mode in its [state file](#the-state-file) and the queue in memory and its [spill](#memory-and-disk).
After a restart, it keeps its mode, but its queue is empty: a restart loses the batches still queued or being delivered, and the controller deletes the spill files when it starts. <!-- L-4 -->
The clusters keep each change in their [outbox](#the-outbox) until the other cluster has applied it, so they send the lost changes again, in order, once the new controller answers their nodes' reports; the changes arrive later, and nothing needs a clone or a resync.
With the [direct route](#the-route-of-replication) in mode `BLUE` or `GREEN`, the nodes send their changes to each other while the controller is down, so a restart does not even delay them.
The timeline records whether the last stop was graceful.
Established proxies keep serving their last applied state while the controller is unavailable; a new proxy waits until it receives its first state.
During a drain, and on the proxy route, the rest of this section applies.
On a graceful stop, the controller logs one `INFO` line for each cluster whose queue holds batches, with the number of batches in memory, how many of them were being delivered, the number and bytes of the spilled batches, their `seqId` range, the time the oldest was queued:

```text
INFO  [org.keycloak.switchyard.proxy.queue.ShutdownReport] (main) Shutdown discards the queue of GREEN: 120 batches in memory, 3 of them in delivery, and 40 spilled batches, of 52428800 bytes, seqId 4711 to 4870, the oldest queued at 2026-11-28T12:01:07Z; the clusters keep these changes in their outboxes and send them again to the next controller
```

The line names no batch, user or resync body, as a queue can hold more batches than a log can carry, and the controller does not read the spill files.
Nothing it counts is lost, and nothing needs a clone or a resync: each recorded change, an administrator's [resync](#resync-users-and-sessions) included, stays in its source's outbox until the source learns the outcome.
The controller also queues some sign-outs and deletions back to the cluster that made them, as echoes; when the queue holds such echoes, the line ends `apart from … echoes of sign-outs and deletions that GREEN already holds`.
An echo repeats what its target already holds, so losing it costs nothing. <!-- L-56 -->
While Switchyard records or a drain is open, the [timeline](reference.md#the-status-json) records each stop with the counters of each cluster's queue, and each start with whether the last stop was graceful.
A crash or a forced kill logs nothing; the clusters send the recorded changes again all the same.

### An unreadable spill

When the controller cannot read, decrypt or parse a record of a cluster's [spill](#memory-and-disk), for example because the disk of the spill directory fails, it stops delivering to that cluster.
It logs an `ERROR` line that names the cluster, the cause and the number of unread batches:

```text
ERROR [org.keycloak.switchyard.proxy.queue.InMemoryEventStore] (switchyard-spill-reader-GREEN) The spill of cluster GREEN cannot be read (…); delivery to GREEN stops with 40 unread batches until the controller restarts. Correct the cause, such as the disk of the spill directory, then restart the controller and follow its shutdown line
```

The status shows the fault in `targets.<cluster>.spill.fault`, the metric `switchyard_spill_fault` is `1`, and the controller refuses to start a switch with `409 SPILL_FAULT`, even a forced one.
The controller keeps the batches it holds for the cluster and still accepts new ones up to the queue's limit; the other cluster is not affected.
Neither a [purge](#purge-the-queue-of-a-cluster-that-will-not-return) nor a sleep clears the fault, as only a restart replaces the spill.

1. Read the controller's log for the cause, and correct it, for example by freeing or replacing the disk of the spill directory.
2. Restart the controller gracefully.
   Its shutdown line for the cluster, see [After a controller restart](#after-a-controller-restart), counts the batches that the clusters send again to the restarted controller.
3. Watch the status of both clusters until their queues are empty again.

### A controller that cannot be restarted

Established proxies keep serving when the controller is unavailable, but keep their last routing and rules; a proxy that starts during the outage cannot serve until it receives its first configuration.
During a drain, requests can bypass the hold if the controller cannot answer, and a request may reach a cluster before a change it needs.
The controller's queue and switch coordination remain unavailable.

Meanwhile, the clusters keep every change in their [outbox](#the-outbox), so nothing is lost; on the proxy route, the changes wait there until a controller answers again.
Restore the controller with its state volume if possible, after ensuring the old controller cannot run or write it.
Then watch it catch up as [After a controller restart](#after-a-controller-restart) describes; the outboxes send the changes again by themselves.
If the state volume is lost, the replacement may not know established proxies that still serve, including isolated ones.
Before relying on it, check every proxy and restore its connection, or ensure it cannot serve or resume serving; do not assume the replacement knows about an absent proxy.
Recover the correct mode as described below.

If no public proxy can serve, bypass them at the load balancer or DNS name and send traffic to the active cluster. <!-- R-DOC-36 -->
Logins in progress must start again, and the other cluster is not a safe switch or rollback target until a controller runs again and both clusters' outboxes have sent what they hold.

### A controller that points at the wrong cluster

If the controller's mode names a cluster that is not the one your users have been working on, for example after it lost its state file and started in the default initial mode, do not switch with a cutover.
A cutover is refused while a cluster sleeps or a node does not record, also with `force`, because users would land on a cluster that lacks their changes. <!-- R-CAP-11 -->
Instead, decide which cluster holds the current state of your users:

1. Stop the controller safely, and check or fence every established proxy so none can keep serving stale routing; a controller without its state file may not know all of them.
2. Remove the controller's [state file](#the-state-file), or use a new state directory, and start one controller with `switchyard.initial-mode` set to `BLUE` or `GREEN`, the cluster that holds the current state.
3. Reconnect or start the proxies, check their applied state in the status, and continue as after a [controller restart](#after-a-controller-restart): the clusters send the changes that the lost queue held again from their outboxes.

### A full state volume

When the controller cannot write its [state file](#the-state-file), for example because the volume is full, routing keeps working in the current mode, and the controller keeps delivering batches.
It refuses every cutover and capture change with `503` and the cause, and logs `Cutover to … failed, the previous mode … stays` or `Capture change to … failed, the previous state stays`.
Free space on the volume, or make the directory writable again, and request the change again.

### A Keycloak node that dies

A Keycloak node keeps each change it records in its cluster's [outbox](#the-outbox) and sends it right away.
A node that dies, for example by a crash, a kill or an out-of-memory error, before the other cluster applied a change, leaves the change in the outbox, and the cluster's other nodes, or the node when it starts again, send it once its send can no longer arrive, a few seconds later. <!-- L-31 -->
Nothing needs a resync.

### Log categories

Raise the log level of Switchyard's categories when something goes wrong; the extension, controller and public proxies log under `org.keycloak.switchyard`.

- The extension, in Keycloak: `--log-level=INFO,org.keycloak.switchyard:debug`, or `KC_LOG_LEVEL=INFO,org.keycloak.switchyard:debug`.
- The controller or a public proxy: `QUARKUS_LOG_CATEGORY__ORG_KEYCLOAK_SWITCHYARD__LEVEL=DEBUG`.

At `DEBUG`, the controller logs each failed delivery with its retry and each failed read of a capture report with its cause, such as a failed TLS handshake, and the extension logs the provider each wrapper delegates to and the batches without a stored row to lock.
`INFO` records lifecycle transitions, successful operator actions and important diagnostic context.
`WARN` records a handled problem or advisory risk, such as a failed delivery that will retry or an expected compatibility omission.
`ERROR` records a failure that requires administrator attention, such as manual resync, dead-letter cleanup, unusable storage or an unconfirmed proxy departure, and names the action.
Preflight findings and alert severities are separate from log levels and retain their existing meanings.

## The outbox

While Switchyard records, a node keeps each change it records in its cluster's outbox, the tables `SWITCHYARD_OUTBOX` and `SWITCHYARD_DISPATCH` in the cluster's database. <!-- R-SPI-101, R-SPI-112 -->
It keeps the change there until the other cluster has applied it, so neither a failed send, nor a restart of a node or of the controller, nor a full queue loses it.
If a node cannot write the entry, for example because the database is full, Keycloak rolls the whole change back and the user's request fails, so no change happens without its entry. <!-- R-SPI-108 -->

Right after the change, the node sends the change to the destination of the [route](#the-route-of-replication), the proxy or the other cluster.
The entry stays after the send until the controller reports that the other cluster applied the change, or the other cluster answers so on the direct route.
A node sends an entry again when:

- the send fails, times out or is refused, for example by a full queue;
- the [race guard](#the-race-guard)'s lock is not taken within the dispatch timeout;
- the node died before the send, or before it learned the answer, once the send can no longer arrive, `direct-apply-window` plus 5 seconds after it started;
- the controller restarted and lost the queue that held the change.

The user's request succeeds in each case.
An entry names a user or a session, not its data; when a node sends it again, it reads the current state, so the other cluster gets the latest state, not the one of the failed send.
A sign-out, a removed user, a revoked token, a used single-use record and a stored event cannot be read again, so the entry keeps them, encrypted with the [encryption key](#the-encryption-key).
The other cluster remembers which entries it applied, as receipts in `SWITCHYARD_RECEIPT`, so an entry that arrives twice is applied once.

Each node of the cluster looks for entries due to be sent again and sends them, at most 16 per attempt.
It retries a failed send after 100 milliseconds, doubling the wait up to one minute, and sends nothing while the destination is not ready; a send may take `outbox-send-timeout`, `5s` by default.

The status shows each cluster's entries that the other cluster has not applied yet as pending, its dead letters and the age of the oldest entry under `targets.<cluster>.capture.outbox`, and the cluster's verdict is `PROBLEM` with `OUTBOX_DEAD_LETTERS` while it has dead letters.
As every change has an entry until it is applied, a busy cluster always shows some pending entries, and a cluster whose peer does not run yet, such as `BLUE` before `GREEN` starts, shows all the changes since the wake; neither changes the verdict, as the peer that is not ready is its own condition.
The verdict is `ATTENTION` with `OUTBOX_PENDING` only when the entries stall while the peer is ready: the oldest pending entry is older than the observation interval of the progress in the [replication route](#the-route-of-replication), the longer of one minute and four refresh intervals, or no entry was confirmed in that interval.
The [metrics](#metrics) and the [alerts](#the-alerts) show the same, with the counts capped at one more than `switchyard.drain.max-backlog`.
A pending entry is only delayed: it is sent once its destination is ready.
A switch waits only until the controller has accepted the entries, and refuses with `OUTBOX_NOT_ACCEPTED` if one remains after 10 seconds, or at once with `BACKLOG_TOO_LARGE` when a cluster has more than `switchyard.drain.max-backlog` entries, see [Cutover](#cutover).
The outbox only grows while the other cluster does not take its entries; plan the database's space as [Size the outbox](#size-the-outbox) shows.

When Switchyard sleeps, the nodes delete the entries of the recording cycle that ended, dead letters included, so the next wake starts with an empty outbox.

A sign-out of all of a user's sessions that waits in the outbox can reach the other cluster after the user signed in again there, and then also ends the user's new sessions, so the user signs in again. <!-- L-46 -->
It happens rarely: on the other cluster, when the race guard's lock was not taken in time, and on the cluster that made the sign-out, while the controller drains.
It never leaves a session open that should be closed.

### Dead letters

An entry becomes a dead letter when the destination refuses it as not applicable, with `422`, when the controller reports that the other cluster refused it or that it gave up its delivery, or when it keeps failing for `outbox-max-retry-time`, `1h` by default, counting only the time while its destination is ready.
The node logs it at `ERROR` with the dispatch group and the reason, for example `The dispatch groups [7c1e…] are dead letters after PT1H of failures: HTTP 500; fix the cause, then requeue or remove them`; the [admin endpoint](reference.md#endpoints-of-the-extension) lists each entry with its type, its user or session and its reason.
A dead letter stays until you requeue or remove it, and it does not hold back later changes of its user or session, which may repair it.
A destination that becomes ready and not ready again, without end, restarts the retry time each time, so its entries never become dead letters; they stay pending, and the status, the metrics and the cutover's refusal show them. <!-- L-49 -->

To handle a dead letter, read the reason in the node's log line, fix the cause, usually a structural change that broke the [freeze](#the-freeze) or another [encryption key](#the-encryption-key), as for a [rejected batch](#failed-dispatches-and-resync), and requeue it.
Remove it only when the other cluster no longer needs the change, for example after you resynced its user, because a removed entry is never sent.

The calls go to the URL of the cluster that holds the entry, on the internal network, as an administrator with the `manage-users` role of the realm, with the variables of [Failed dispatches and resync](#failed-dispatches-and-resync); in the sandbox, `dev/outbox.sh` makes them:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox"
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox/requeue?id=7c1e…"
curl -sS --fail-with-body -X DELETE -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/switchyard/switchyard/outbox?id=7c1e…"
```

The list shows the pending entries and the dead letters of the realm, oldest first, with the user or session, the attempts, the last error and the times, never the data.
Repeat `id` for more than one entry, or use `all=true` for every dead letter of the realm.
A requeued entry is sent again with its retry time restarted.
Each requeue and removal is logged at `INFO` with the number of entries, and the reference lists [the answers](reference.md#endpoints-of-the-extension).

## Failed dispatches and resync

When a change did not reach the other cluster, the cluster that recorded it keeps it in its outbox; the on-call SRE fixes the cause and requeues it, or resyncs the users and sessions from the active cluster, which sends their current state.

After each Keycloak transaction that changed users or sessions, the extension sends the changes to the controller, or on the [direct route](#the-route-of-replication) to the other cluster, and waits up to the dispatch timeout.
Outside a switch the controller answers once it has queued the batch and delivers it in the background, so the dispatch timeout covers only the way to the controller, and a slow or busy cluster costs no change.
While a switch drains, in its closing step and in its entry step, the controller delivers a batch before it answers, up to the forward timeout, then answers `queued` and goes on delivering.
In normal operation the status can therefore show a few pending batches for a moment.
<!-- R-DLV-8 -->
If that fails, the user's request still succeeds: the node keeps the change in its cluster's [outbox](#the-outbox), sends it later, and logs the failure only at `DEBUG`.
This holds as well when the controller refuses the batch because the queue for the other cluster is full (`switchyard.queue.max-size`); the controller then logs only when the queue becomes full and when it accepts batches again, and counts the refused batches as `rejected` in the status.
You resync only the changes that end as [dead letters](#dead-letters) and that you cannot requeue.

The controller retries a batch whose delivery fails with an error or a status other than `204` and `422`, with growing waits, and holds back the later batches of the same users and sessions.
When the batch has failed for longer than `switchyard.delivery.max-retry-time`, counting only the time while the other cluster is ready, it drops the batch, counts it as `failed`, lists it in `failedBatches` among the latest 100, and logs it without its content:

```text
ERROR [org.keycloak.switchyard.proxy.queue.Deliverer] (vert.x-eventloop-thread-1) Gave up delivering batch 6f1c… (seqId 42) to cluster GREEN: gave up after PT5M of failing deliveries: HTTP 500; the source's outbox keeps its entries as dead letters (outbox of BLUE, entries 7c1e…, 8d2f…, trace 4bf92f3577b34da6a3ce929d0e0e4736)
```

The controller reports the failure to the cluster that sent the batch, which keeps its changes as dead letters in its outbox.
The line names the batch's outbox entries by the IDs of the outbox's [admin list](#dead-letters), up to 100, and the trace ID if the batch carries one; the status JSON lists them in `failedBatches[].entries`.
Neither names a user or session or shows the changes.
[Requeue them](#dead-letters) once the cluster applies batches again; the later batches of the same users then proceed, and a switch in its closing step no longer waits for the batch.

Here the mode is `BLUE`.
The commands need `jq` and the variables `BLUE_URL`, `ADMIN_USERNAME` and `ADMIN_PASSWORD`; set `BLUE_URL` to `BLUE`'s URL, such as `https://keycloak-blue.internal:8443`.
In the sandbox, `BLUE_URL` is `BLUE_ADMIN_URL` without the trailing `/admin/`, and `dev/.generated/sandbox.env` sets the other two.
Collect the outbox entries of the batches from `BLUE` that `GREEN` could not apply, one line per realm and entry, from the controller's status:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status" \
  | jq -r '.targets.GREEN.failedBatches[] | select(.sourceCluster == "BLUE") | .realm as $realm | .entries[] | "\($realm) \(.)"' > entries.txt
```

Get an admin token and requeue each entry on `BLUE`, on the internal network, as an administrator with the `manage-users` role of the realm:

```shell
TOKEN=$(curl -sS --fail-with-body -d grant_type=password -d client_id=admin-cli \
  --data-urlencode "username=$ADMIN_USERNAME" --data-urlencode "password=$ADMIN_PASSWORD" \
  "$BLUE_URL/realms/master/protocol/openid-connect/token" | jq -r .access_token)
while read -r realm id; do
  curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" "$BLUE_URL/admin/realms/$realm/switchyard/outbox/requeue?id=$id"
  echo
done < entries.txt
```

The `admin-cli` token is valid for one minute by default; for a long list, get a new token in the loop.
A requeue takes every entry of the same Keycloak transaction, and requeueing an entry that is already pending only restarts its retry time.

### Resync users and sessions

A resync makes the extension record the users and sessions in its cluster's [outbox](#the-outbox), which sends their current state to the other cluster like any other change.
Use it for a change that no outbox holds any more, such as one whose dead letter you removed, or when you prefer the current state over the recorded change.

Its body names users, sessions, revoked tokens and stored events by ID only, without credentials or other personal data, for example `{"users":["1b2c…"],"sessions":[],"revokedTokens":[{"id":"9a7d…","expiresAt":1794778570466}],"events":[{"id":"4e5f…","time":1794778510466}]}`; admin events are listed as `adminEvents` in the same form.
The outbox reads users and sessions when it sends them, so it sends a user that no longer exists by then as a removal, and a session that no longer exists as a sign-out.
It sends a revoked token only while the source still has it, and a stored event as stored, only while the source's event store still holds it.
The other cluster stores an event that it already has only once.

Take the IDs from the outbox's [admin list](#dead-letters), which names the user or session of each entry, or from the controller's `ERROR` lines of a forced cutover; neither the logs nor the status hold resync bodies.
A resync cannot send single-use records; <!-- L-17 --> they are short-lived, and a user whose device authorization or pushed request was lost starts it again.

Send each resync to the URL of the cluster that serves your users, on the internal network, not through the public port, which answers `404` for the endpoint, as an administrator with the `manage-users` role of the realm.
A resync on the other cluster sends its older state over newer changes, so after a switch, resync on the cluster you switched to.
Write one line per realm and body to `resync.txt`, for example `switchyard {"users":["<user ID>"],"sessions":[{"id":"<session ID>","userId":"<user ID>"}]}`, and send each line with the token from above:

```shell
while read -r realm body; do
  curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    --data "$body" "$BLUE_URL/admin/realms/$realm/switchyard/resync"
  echo
done < resync.txt
```

The extension answers `202` with the number of outbox entries it `recorded`, such as `{"recorded":2}` for a user and the list of the user's sessions, without waiting for the other cluster or the controller; the reference lists [the other answers](reference.md#endpoints-of-the-extension).
The outbox sends the entries in order behind the earlier changes of the same users and sessions, retries them, and keeps them as [dead letters](#dead-letters) if the other cluster cannot apply them, like every other change; a controller restart loses none of them.

A resync sends the current state, so it heals lost changes but would overwrite a newer change on the other cluster.
It also makes the other cluster's sessions match: a user's resync sends all the user's sessions and removes the user's other sessions there, and a session's resync removes the client sessions that this cluster no longer has.
This heals a lost sign-out and a lost consent revocation as well.

Batches that the other cluster rejected as not applicable, for example because a role that the change names doesn't exist there, count as failed in the status, the controller logs an `ERROR` line `Cluster … rejected batch …` with the reason and the batch's outbox entries, and the status JSON lists the entries as `entries`; the cluster that sent the batch keeps its changes as dead letters.
Fix the cause, usually a structural change that broke the freeze or a different [encryption key](#the-encryption-key), and requeue the entries as above.

The status keeps the latest 100 failed batches of each cluster in `failedBatches`, in the order they failed, and counts the earlier ones in `failedBatchesOmitted`; the controller's log has a line for every failure.
While either one is not empty, the cluster's verdict is `PROBLEM` with `FAILED_BATCHES`, the advice asks for a resync, and a switch to that cluster is blocked, as the status page's note shows; `failed` keeps counting every failure since the controller started.
After you requeued or resynced the changes of the failed batches, clear the list so that the verdict, the advice and the switch no longer wait for it:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"target":"GREEN"}' "$MANAGEMENT_URL/q/switchyard/queue/failed/clear"
```

The controller answers `200` with the number of failed batches it cleared, logs an `INFO` line with that number and the address that asked, and keeps `failed`; clearing never refuses, whatever the mode or the cluster's readiness, and a purge of the cluster's queue clears the list as well.
Clear the list only after you requeued or resynced every failed batch, those beyond the latest 100 included: their changes are dead letters in the outbox of the cluster that sent them, as the status lists only the latest 100.

## The race guard

A Keycloak cluster with several nodes can change the same user or session on two nodes at the same moment.
To keep the other cluster from ending up with the older change, the extension sends each batch under a database lock on the batch's users and sessions, the race guard; the [architecture guide](architecture.md#the-race-guard) describes how.
The guard is always on and has no option.

What you may notice:

- A Keycloak request can wait up to about twice the dispatch timeout after its commit, once for the lock and once for the proxy, or the other cluster on the direct route.
- Keycloak's own writes to a locked user or session wait as well, at most for the dispatch timeout.

If the lock stays taken for the whole dispatch timeout, for example during a long write to the same user or a send from the [outbox](#the-outbox), the node leaves the change in the outbox, which sends it later under the lock, and logs this only at `DEBUG`, with `the race guard's lock was not taken in time`.

For a user of a user federation without import, the guard locks the row that Keycloak keeps for the user's local data.
A batch without any stored row to lock, for example for such a user without local data, is sent without the lock.
If two nodes change such a user at the same moment, resync the user.
For the same reason, a node can send a change of such a user or session while another node writes an outbox entry for it, and the older state can arrive last, until the next change or the outbox sends it again. <!-- L-48 -->

A batch that holds only single-use records, revoked tokens or stored events needs no lock and is sent right after the commit.

Switchyard's tests run on PostgreSQL only; on MySQL, MariaDB, Oracle and SQL Server, the guard relies on Hibernate's support for row locks on that database.

## What Switchyard replicates

The administrator and the migration consultant check here whether a deployment's data reaches the other cluster: users with everything Keycloak stores for them, their sessions, and a few short-lived records.

### User changes

The extension sends a user to the other cluster when Keycloak writes a change to it, with or without a Keycloak event, with or without the user cache, and also with the `stateless` feature.
This covers changes that emit no event, such as a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a changed credential label or position, a periodic user federation sync, and an extension that changes users through Keycloak's API.
A removed user reaches the other cluster as a removal.

A login or a refresh sends only the session, not the user, because the user did not change.
So a user change that the other cluster missed, for example in a batch that a full queue rejected, does not heal with the user's next login; resync the user, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

Changes that bypass Keycloak's user API, for example directly in the database, are not captured, so the [preconditions](#preconditions) rule them out; a user changed this way reaches the other cluster only with a resync.
User-managed access (UMA) permissions, the resources that users own and the permissions they share and request, are not sent, because Keycloak keeps them in the authorization store, not with the user. <!-- L-26 -->
So the proxy refuses their writes while Switchyard records, see [The freeze](#the-freeze); only a permission request that a requesting party makes at the token endpoint passes, and is missing on the other cluster after a switch, so the party asks again.
An administrator's **Clear user cache** changes no user, so the extension sends nothing for it.
**Remove imported users** and **Unlink users** of a user federation change users in bulk, so they are frozen, see [Preconditions](#preconditions).

### Users of a user federation without import

A user federation without import, such as LDAP with import off, keeps its users in the federation, and Keycloak keeps no user row for them.
Keycloak stores what the federation does not hold locally: OTP, recovery code and WebAuthn credentials, required actions, role mappings, group memberships, identity provider links, consents, the time of an administrator's sign-out of all sessions, and attributes that the federation's mappers keep in Keycloak.
The extension sends these to the other cluster as for any other user, together with the user's sessions, so a user who set up OTP on one cluster logs in with it on the other, and a removed credential, role or consent holds on both.

The extension reads and writes this data in Keycloak's own storage and never calls the federation for it, so it adds no load to the directory.
What the federation itself stores, such as the password in LDAP, stays in the federation, which both clusters share, see [Preconditions](#preconditions).
When an administrator removes such a user, the other cluster removes the user's local data and sessions, also without calling the federation.

A resync of such a user sends the user's local data and sessions, as for any other user.

### Verifiable credentials

With the OID4VC feature enabled, Keycloak 26.7 and later store verifiable credentials for users, and the credentials issued from them.
The extension sends them with the user, and the other cluster stores them with the same IDs.
A cluster on a Keycloak version that does not store them, for example 26.6 after a rollback, applies the rest of the user and logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.VerifiableCredentialWriter] (executor-thread-1) User 1b2c… has verifiable credentials on the source's Keycloak 26.8.2, which this Keycloak version does not store
```

The cluster on the newer version keeps them, so they are back after the next switch to it. <!-- L-25 -->

### Single-use records

Keycloak keeps some short-lived records in its single-use store, outside the user and session data.
Switchyard replicates them, so a step that one cluster started can finish on the other, and a record that one cluster used up cannot be used again on the other:

- device and user codes of the device authorization flow, and their approval;
- CIBA requests and their results;
- pushed authorization requests, whose keys Switchyard translates between Keycloak 26.6 and 26.8;
- SAML artifacts;
- used action tokens, such as a password reset link, used OTP codes, DPoP proofs, and client assertions and JWT authorization grants, whose keys Switchyard translates between Keycloak 26.6 and 26.7 or later; <!-- R-APL-29 -->
- revoked tokens, also with the `stateless` feature, which keeps them in the database instead of the single-use store.

Authorization codes stay on the cluster that issued them, because the proxy routes their redemption there.
The records carry credential material, see [Protect the replicated data](#protect-the-replicated-data); the logs show only the hash of their keys.

### Service accounts

A client's service account gets its tokens with the client credentials grant.
By default, Keycloak stores no session for it, so there is nothing to replicate, and the client gets its next token from whichever cluster serves it.

If the client enables **Use refresh tokens for client credentials grant** in its advanced settings, Keycloak stores the session and issues a refresh token, and the extension replicates the session like a user's.
The refresh token then works on the other cluster after a switch, also before its first refresh.
RFC 6749 advises against refresh tokens for this grant, and Keycloak 26.8 deprecates the setting and logs a warning for each such token request.

### Stored events

With **Save events** enabled in a realm's user events settings or admin events settings, Keycloak stores its user or admin events, for example for an audit.
The extension sends each stored event to the other cluster, which stores it with the same ID and time, also when its own event settings would not save it.
So each cluster's event history covers the whole migration window, including the events of the cluster that was not active, and an audit after a switch or a rollback finds every event in one place.
The other cluster's listeners don't see these events, and each cluster expires its events with the realm's expiry settings.

Only stored events are replicated.
Events that Keycloak does not store, for example event types that the realm does not save, reach only the event listeners of the cluster where they happen.

A newer Keycloak version can add event types that the other cluster's version does not know.
The other cluster then skips such an event, applies the rest of the batch, and logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.StoredEventWriter] (executor-thread-1) Skipped the stored user event 4e5f… of the unknown type … from Keycloak 26.8.2
```

With Keycloak's metrics enabled (`--metrics-enabled=true`), the counter `switchyard_apply_skipped_events_total` on the management port's `/metrics` counts the skipped events, with the tag `kind` set to `user` or `admin`.
A skipped event is in the history of the cluster where it happened only.

## Custom extensions

This section is for teams that run Keycloak with their own providers, and for the migration consultant who checks a customer's deployment: which kinds of extension work with Switchyard, which need a test, and which don't work.
Test your providers with Switchyard before the upgrade, in the [Compose example](../examples/compose/README.md#choose-the-versions-and-the-realm), which loads the JARs of its `providers/` directory into both clusters.

| Kind of extension | With Switchyard |
|---|---|
| Authenticators, required actions, protocol mappers, themes, REST endpoints and other providers that change users and sessions through Keycloak's API | Work; their changes to users and sessions are captured. |
| Writes from scheduled tasks and background jobs through Keycloak's API | Work; they are captured like any other write while Switchyard records. |
| Event listeners, such as audit or provisioning listeners | Work, but see each event only on the cluster where it happens, see below. |
| User storage providers and user federations | Need a test: users with import are replicated like local users, users without import through Keycloak's local storage, see [Users of a user federation without import](#users-of-a-user-federation-without-import); the federation itself must be the same on both clusters. |
| Custom credential types | Need a test: credentials that Keycloak stores for a user are replicated with the user. |
| Your own user provider, user federated storage, event store, single-use store or revoked token store | Need a test, and the right order, see below. |
| A replaced user session provider | Needs a test: works if it keeps Keycloak's persistent sessions in the database, see below. |
| Custom JPA entities and their tables | Not replicated, see below. |
| Code that casts a user or the user provider to a concrete class | Fails, see below. |

**REST endpoints of your own** are unknown to the proxy's built-in rules, so it refuses their writes while Switchyard records until a rule of your rules file opens or freezes them; find them while Switchyard sleeps, see [Find unknown writes while Switchyard sleeps](#find-unknown-writes-while-switchyard-sleeps).
Open an endpoint only if its writes change users and sessions through Keycloak's API, which Switchyard replicates.

**Custom JPA entities and tables** are not replicated: Switchyard knows only Keycloak's own user and session data.
Treat them as part of the freeze, so nothing writes them during the migration window, or migrate their changes to the other cluster yourself.

**Casts to concrete classes fail.**
Switchyard wraps the user provider and the user models it returns in proxies that implement only interfaces, so a cast such as `(UserAdapter) user` or `(JpaUserProvider) session.users()` throws a `ClassCastException`.
Use the interfaces, such as `UserModel` and `UserProvider`, instead.

**Provider order.**
Switchyard wraps five provider types: the user provider, the user federated storage, the event store, the single-use store and the revoked token store.
Its wrapper has the order `100`, so Keycloak selects it, and it delegates to the provider with the highest order below it.
A provider of your own of these types needs an order below `100` and higher than, not equal to, the order of every other provider of its type, so Switchyard delegates to it and captures its writes.
Don't select your provider with an option such as `--spi-user--provider`, `--spi-user-federated-storage--provider`, `--spi-events-store--provider`, `--spi-single-use-object--provider` or `--spi-revoked-token--provider`: Keycloak then bypasses the wrapper, Switchyard does not see its writes, and the extension logs at startup:

```text
ERROR [org.keycloak.switchyard.spi.Wrapping] (main) Keycloak uses the SingleUseObjectProvider provider '…' instead of 'switchyard', so Switchyard does not see its writes; do not select a provider for this SPI
```

With a bypassed single-use store or revoked token store, the records it keeps, such as pushed authorization requests and revoked tokens, are not replicated.
Options of the wrapped providers themselves, such as `--spi-single-use-object--infinispan--…` or `--spi-events-store--jpa--…`, keep working, because the wrapper only delegates.

**Replaced session providers.**
Switchyard does not wrap the user session provider: it reads sessions through Keycloak's session API, writes the sessions it receives into Keycloak's persistent sessions in the database, and lets the session provider load them from there.
A replaced session provider works if it keeps Keycloak's persistent sessions in the database, as Keycloak's own provider does since Keycloak 26.0; one that keeps sessions elsewhere does not receive the replicated sessions.

**Event listeners** don't see the changes that Switchyard applies from the other cluster, because Switchyard applies them without user or admin events.
Each event reaches the listeners of the cluster where it happens, once; so a listener that audits or provisions sees every event as long as it runs on the active cluster, and the cluster that only receives changes stays silent.
Stored events are replicated to the other cluster's event store, see [Stored events](#stored-events).

## Metrics

The extension, controller and public proxies expose metrics in the Prometheus format: what each node captures, also what it would capture while Switchyard sleeps; the controller's queue, delivery and replication lag; and each proxy's holds and freeze.
The [reference](reference.md#metrics) lists every metric with its type, tags and meaning.
The folder `examples/metrics/` of the distribution holds a Grafana dashboard, example alerts and the Prometheus configuration that the [developer sandbox](sandbox.md) uses.

### Turn the metrics on

Enable Keycloak's metrics on both clusters; `--metrics-enabled` is a build option, and `--http-metrics-histograms-enabled` adds the latency histograms that the dashboard's heatmaps of logins and token requests need:

```shell
bin/kc.sh build --metrics-enabled=true
bin/kc.sh start --optimized --http-metrics-histograms-enabled=true
```

Keycloak serves its metrics and the extension's on the management port, `:9000/metrics`.
Without `--metrics-enabled=true`, the extension counts nothing and takes no time for its metrics.

The controller and each public proxy always serve their metrics on their management ports, `:9000/q/metrics`, without the shared secret and with each port's TLS settings.
They hold no secret and no ID, but can reveal the mode, queues, names of rules that refused writes and keys of unknown writes, which name the paths of extensions, so keep the ports on the internal network.
Each role also serves the JVM's metrics, such as the heap, the garbage collection and the uptime, and no metrics per request path.

### Scrape the controller, the proxies and the nodes

Each process reports only its own metrics, so Prometheus scrapes the controller, every public proxy and every Keycloak node, and a label tells which cluster each node belongs to.
The scrape configuration of [`examples/metrics/prometheus/prometheus.yaml`](../examples/metrics/prometheus/prometheus.yaml) does this for one proxy and one node per cluster; list all proxies and all nodes of a cluster as targets:

```yaml
scrape_configs:
  - job_name: switchyard-controller
    metrics_path: /q/metrics
    static_configs:
      - targets: ["switchyard-controller:9000"]
  - job_name: switchyard-proxy
    metrics_path: /q/metrics
    static_configs:
      - targets: ["switchyard-proxy-1:9000", "switchyard-proxy-2:9000"]
  - job_name: keycloak-blue
    metrics_path: /metrics
    static_configs:
      - targets: ["kc-blue-1:9000", "kc-blue-2:9000"]
        labels:
          cluster: BLUE
  - job_name: keycloak-green
    metrics_path: /metrics
    static_configs:
      - targets: ["kc-green-1:9000", "kc-green-2:9000"]
        labels:
          cluster: GREEN
```

Use `BLUE` and `GREEN` as the values of `cluster`, as the controller names the clusters, since the dashboard and the alerts compare the two.
The alerts of the controller and the proxies select their series by the job names `switchyard-controller` and `switchyard-proxy`, so keep them.
The dashboard shows "no controller data" when the controller is not scraped and "no proxy data" when no public proxy is scraped, not zero; neither detects an individual proxy that is missing from the scrape, which the controller's count of proxies without contact and its status show.
The alerts raise nothing for a series that is missing.
With TLS on a management port, add `scheme: https` and the `tls_config` that trusts its certificate authority, as the comments of the file show.
To get a cluster's total, sum over its nodes, for example the items that `BLUE` captures per second, by type:

```promql
sum by (type) (rate(switchyard_capture_items_total{cluster="BLUE"}[5m]))
```

### Size the queue from the metrics

While Switchyard sleeps and Keycloak's metrics are on, each node counts the items it would send if it recorded, with the tag `state="SLEEPING"`, without reading or sending anything.
Turn the metrics on some days before the upgrade, and read the rate at your busiest time:

```promql
sum by (type) (rate(switchyard_capture_items_total{cluster="BLUE", state="SLEEPING"}[5m]))
```

Multiply each type's rate by its size and add them up, to get the bytes per second that the queue for `GREEN` grows by while `GREEN` is not ready:

| Item type | Size | Sent for |
|---|---|---|
| `SESSION_SYNC` | 2.0 KB | each login (two items, see [Size the queue](#size-the-queue)), refresh and other change to a session |
| `USER_UPSERT` | 1.9 KB | each change to a user |
| `SESSION_LOGOUT` | 0.7 KB | each logout |
| `TOKEN_REVOKE` | 0.6 KB | each revoked token |

The sizes come from the end-to-end tests, with a session of one client and a user with a password and two realm roles, each item in a batch of its own; plan with a margin as [Size the queue](#size-the-queue) says.
Count the other types, such as single-use records and stored events, as a session, and more for stored admin events that include representations.
Divide `switchyard.queue.max-size` by the sum to get the time the queue bridges, and compare it to the time the clone and the start of `GREEN` take.
Once Switchyard records, `sum(rate(switchyard_capture_batch_bytes_sum{cluster="BLUE"}[5m]))` gives the bytes per second that the nodes send, and `switchyard_queue_bytes` the bytes that the controller holds.

### The dashboard

Import [`examples/metrics/grafana/switchyard.json`](../examples/metrics/grafana/switchyard.json) into Grafana; it has two variables:

- **Data source**: the Prometheus that scrapes the nodes, the controller and the public proxies.
- **Target cluster**: the cluster the controller delivers to, `GREEN` for an upgrade from `BLUE`; the panels of the queue, the delivery and the replication lag show the queue for this cluster, the panels of the capture show the other cluster's nodes, and the panel of the applies shows this cluster's nodes.
  Switch it to `BLUE` for a rollback.

The annotation **Draining** shades the time series while the proxy drains, so you see whether a peak in the lag, the held requests or the queue falls into a switch.
The top row shows the mode, each cluster's readiness, the queue for the target cluster and whether that queue spills to disk at a glance; it does not depend on the variable, except for the queue and the spill.

The row **Spill** shows, for the target cluster, the memory against its limit, the disk of the spill against its unread bytes, the mean and the maximum time of a write, and an estimate of the time until the spill is read back.
The estimate divides the unread bytes by the rate at which they fell over the last 5 minutes, and it appears only while they fall.
The row shows whether the spill has a fault, and the items that the target cluster wrote while it was behind its spill, by type and action.
The cluster behind its spill is the one whose queue spills, so that panel shows the target cluster's own writes.

The row **Outboxes and direct replication** shows both clusters side by side, whatever the target variable says.
It has the pending entries and the dead letters of each cluster's outbox, the age of the oldest pending entry and of the oldest entry of either status, the rates at which entries are written, confirmed as applied by the other cluster, dead-lettered and removed, and the rates of direct sends by origin and outcome.
The nodes count the entries only up to one more than `switchyard.drain.max-backlog`, so a count at that value means at least that many.
The panels of the queue, the delivery and the replication lag, and the oldest queued batch, name the proxy route in their titles: they measure replication through the proxy, not the direct route.

Read the row with these three caveats:

- **Maximum, not sum**: every node of a cluster reads the same outbox, so the counts and ages show the highest value that a cluster's nodes report, and summing them would count each entry once per node.
  Each node counts at its own pace, so a value can lag a change by a node's refresh.
  The rates of entries and of direct sends are per node, so they show the sum of the nodes' rates.
- **Zero is not always zero**: a node reports `0` before its first count, so a zero is a real count only on a cluster whose nodes have counted.
- **No data is not zero**: a cluster with no scraped node, or a metric that no node reports, shows no data in the panels; the pending entries and the dead letters have a panel for each cluster, so each cluster's missing data shows by itself, as a gray No data tile; green means a count of zero, and a gray tile never means healthy.
  Check the scrape targets of that cluster before you read it as an empty outbox.
  The alerts below never turn missing data into zero: a cluster without a value raises no alert, and an alert that was firing resolves once its series disappears, which does not mean that the outbox is empty or healthy.
  A node that stops reporting keeps its last value until its series goes stale, which can delay the end of an alert.

### The alerts

[`examples/metrics/prometheus/switchyard-rules.yaml`](../examples/metrics/prometheus/switchyard-rules.yaml) holds example alerts in three groups by their label `severity`; the file states each expression and threshold, which are starting points to tune.

| Alert | Severity | Means | What to do |
|---|---|---|---|
| `SwitchyardOldestBatchTooOld` | `page` | Changes for a cluster have waited for more than a minute. | Check that the target cluster is ready and applies, and the status for failed batches. |
| `SwitchyardQueueNearLimit` | `page` | A queue is over 80% of its limit, `switchyard.queue.max-size`, or `switchyard.queue.memory-size` for a queue that cannot spill; when it is full, the controller rejects batches. | Bring the target cluster back; a higher limit needs a restart of the controller, which loses the queue, so size it before the upgrade. |
| `SwitchyardBatchRejected` | `page` | A full queue rejected batches, so the clusters differ. | Free the queue as above; the outbox of the cluster that sent the batches sends them again. |
| `SwitchyardDeliveryFailed` | `page` | The controller gave up on a batch, so the clusters differ. | Find the batch and its outbox entries in the status and the controller's log, its reason in the target's log, fix the cause and [requeue](#failed-dispatches-and-resync) the entries. |
| `SwitchyardSpillFault` | `page` | The controller could not read a record of a spill, so it delivers nothing to the cluster until it restarts. | Follow [An unreadable spill](#an-unreadable-spill). |
| `SwitchyardOutboxDeadLetter` | `page` | A cluster's outbox holds a dead letter, a change that it gave up sending, so the clusters differ and a cutover is refused. The alert uses the maximum of the cluster's nodes and has no delay. | List the entries with the [outbox calls](reference.md#for-operators-1), find the reason in the Keycloak log, then requeue or remove them. |
| `SwitchyardOutboxPendingTooOld` | `warning` | The oldest pending entry in a cluster's outbox has waited more than a minute for 5 minutes, so its destination does not accept changes. | Check that the controller, or the other cluster on the direct route, is ready, and the nodes' log for failed sends. |
| `SwitchyardSendTimeouts` | `warning` | More than 1% of a cluster's sends time out, so those changes wait in the outbox or need a resync. | Check the destination's load and the network; the extension's `dispatch-timeout` sets the limit. |
| `SwitchyardAppliesRejected` | `warning` | A cluster's nodes refuse batches from the controller or the peer cluster. | Read the reason in the Keycloak log, such as a wrong secret, key or version. |
| `SwitchyardDrainingTooLong` | `warning` | The controller has drained for 15 minutes. | Check the status for the pending and in-flight batches and the target's readiness, or [finish the switch](#while-draining). |
| `SwitchyardDeliverySaturated` | `warning` | All delivery slots are busy and the queue grows. | Check how fast the target applies, or raise `switchyard.delivery.concurrency`. |
| `SwitchyardClusterNotReady` | `warning` | A cluster that the mode needs is not ready. | Check its nodes and the readiness probe. |
| `SwitchyardItemsBehindSpill` | `warning` | A cluster wrote while the controller still held its changes in a spill. | Look for a workflow or a client that calls that cluster directly while the other cluster is served. |
| `SwitchyardUserDeleteBehindSpill` | `warning` | The controller forwarded the deletion of a user that a cluster behind its spill sent; it cannot be undone. | Find the user in the controller's log, and the workflow or client that deleted it. |
| `SwitchyardSpillWriteSlow` | `warning` | A write to a spill took more than 150 ms, which shows a disk that stalls or too little room for the cache in the controller's memory limit. | Check the disk and the memory limit of the controller. |
| `SwitchyardProxiesWithoutContact` | `warning` | The controller has lost contact with a known public proxy for 5 minutes; that does not mean the proxy is gone, and a switch waits for it, also with `force`. | Restore the proxy's connection, or first make sure it cannot serve or resume serving, for example by powering off or isolating its node, and only then [report it as fenced](#a-proxy-that-lost-contact). |
| `SwitchyardProxyIsolated` | `warning` | A public proxy has lost the controller for 2 minutes and serves with its last applied state. | Check the controller and the network between them. |
| `SwitchyardControllerRestarted` | `info` | The controller restarted in the last 5 minutes, which loses the queue; the clusters send its changes again. | See [After a controller restart](#after-a-controller-restart). |
| `SwitchyardProxyRestarted` | `info` | A public proxy restarted in the last 5 minutes; it has no replication queue to lose, but requests in flight at the restart may have failed. | Check that it serves again once it has applied the controller's state. |
| `SwitchyardMixedVersionsInCluster` | `info` | The nodes of a cluster have run different extension versions for 30 minutes. | Finish the rolling update, or find the node that did not restart. |
| `SwitchyardWritesRefused` | `info` | The freeze refused writes. | Expected during a switch; otherwise find who sends them, see [What callers see](#what-callers-see). |

## Tracing

With OpenTelemetry tracing enabled in Keycloak and in the controller, one trace follows each batch from the Keycloak request that changed a user or session, through the controller's queue, to the apply on the other cluster, and shows the latency each hop adds.
Tracing is off by default.

Enable it in Keycloak on both clusters; `--tracing-enabled` is a build option, so build with it or don't start with `--optimized`:

```shell
bin/kc.sh build --tracing-enabled=true
bin/kc.sh start --optimized --tracing-endpoint=http://otel-collector:4317 --tracing-service-name=keycloak-blue
```

The extension uses Keycloak's tracing and has no option of its own.
Enable it in the controller and in each public proxy with Quarkus' properties, and give each role its own service name, so a trace shows where each span ran:

| Property | Environment variable | Value |
|---|---|---|
| `quarkus.otel.sdk.disabled` | `QUARKUS_OTEL_SDK_DISABLED` | `false` to enable tracing; Switchyard sets `true`. |
| `quarkus.otel.exporter.otlp.endpoint` | `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` | The OTLP endpoint of your collector, for example `http://otel-collector:4317`. |
| `quarkus.otel.service.name` | `QUARKUS_OTEL_SERVICE_NAME` | The service name, for example `switchyard-controller` and `switchyard-proxy`. |

The other [Quarkus OpenTelemetry options](https://quarkus.io/guides/opentelemetry), such as sampling and TLS to the collector, apply as well.
Sample all traces while you measure: with a ratio below one, each component samples on its own, and a trace can miss a hop.

The controller and public proxy include `traceId` in their default console logs when a span is current; it is empty outside a span or when tracing is off.
To change the format, set `QUARKUS_LOG_CONSOLE_FORMAT` on each role.
With HTTP tracing enabled, a public proxy propagates the request's trace to Keycloak as a child of its own outbound span.
With tracing off, it passes the incoming tracing headers through unchanged.

A trace of a batch has these spans:

| Span | Recorded by | Covers |
|---|---|---|
| `switchyard dispatch` | the extension on the source, as a child of the Keycloak request's span | the race guard's lock, the read of the batch and the call to the controller, which the Keycloak request waits for after its commit; the guard's retries and timeout are events on it |
| `switchyard ingest` | the controller | the ingestion, including the immediate delivery when the target is ready |
| `switchyard deliver` | the controller, one per attempt | the delivery to the target; a later attempt continues the trace of the batch |
| `switchyard apply` | the extension on the target | the apply in Keycloak's transaction |

Each span carries the batch ID (`switchyard.batch.id`), the realm, the source and target cluster, the source's Keycloak version, the item types with their counts, such as `USER_UPSERT=1,SESSION_SYNC=1`, whether the race guard's lock was held, and the outcome; the controller's spans also carry the `seqId`.
They carry no user ID, session ID, single-use key or credential material.
While draining, a public proxy records [the hold](#the-hold) of a public request as a child span `switchyard hold` of the request's span, with the target, the number of keys it waited for and the outcome (`released`, `cancelled`, `timeout` or `overflow`; the last two are errors; `cancelled` means the client disconnected and its slot was freed), and links to the ingest spans of up to 10 batches it waited for.

With tracing and metrics on, Keycloak and the proxy attach a recent sampled trace to their histograms as an exemplar, such as a delivery's trace on the proxy's `switchyard_replication_lag_seconds`, so a dashboard can lead from a slow request or delivery to its trace.
To see the exemplars, follow Keycloak's guide [Analyzing outliers and errors with exemplars](https://www.keycloak.org/observability/exemplars) for the nodes and the proxy alike: enable exemplar storage in Prometheus, scrape with the protocol `OpenMetricsText1.0.0` only, as the proxy, like Keycloak, answers with the plain text format, which has no exemplars, whenever Prometheus also offers that, link the Prometheus data source to your traces, and turn on exemplars in the dashboard's queries.
The files of `examples/metrics/` leave exemplars off.
Grafana's link from an exemplar to a data source asks for a TraceQL query, which a Jaeger data source does not answer, so with Jaeger give the destination a URL to the trace in the Jaeger UI instead, such as `https://jaeger.example.com/trace/${__value.raw}`, written with `$${__value.raw}` in a provisioning file, which Grafana would otherwise read as an environment variable.

The [developer sandbox](sandbox.md) runs Jaeger and enables tracing by default, and its Prometheus and Grafana show the exemplars.

## What users and operators may notice

These are the limitations of this release that users and operators may notice, what causes each, and what to do about it.

Delivery and switching:

- One user's changes are applied on the other cluster one at a time, in order, so a user that changes very often, or a slow target, makes that user's batches wait in the queue and arrive later. <!-- L-1 -->
  The total throughput is bounded by the [concurrent deliveries](reference.md#options-of-the-proxy) per target.
  Outside a switch, the controller answers the extension once a batch is queued; while a switch drains, a batch that exceeds the forward timeout queues up and is delivered later, so the other cluster shows the change later.
- The controller keeps its queue in memory and its [spill](#memory-and-disk), so its restart loses queued changes, even when public proxies keep serving. <!-- L-4 -->
  A restart keeps the mode in the [state file](#the-state-file), and starts in the configured initial mode only without one, but loses the queued changes, in memory and in the spill files, which the controller deletes when it starts.
  The clusters keep each change in their [outbox](#the-outbox) until the other cluster has applied it, so they send the lost changes again, an administrator's resync included, and the other cluster applies each once.
  A graceful stop logs per cluster the number of the batches it discards, in memory, in delivery and spilled, their `seqId` range and the time the oldest was queued; a crash or a forced kill does not, see [After a controller restart](#after-a-controller-restart).
- If two controllers run against the same state file, each writes the whole file, so one can drop the other's timeline entry. <!-- L-33 -->
  Normal Kubernetes replacement uses `Recreate`, but before forcing a replacement after a partition or forced deletion, make sure the old controller cannot run or write the state volume.
- A Keycloak node that dies before it sent a change loses no change, as the change waits in the [outbox](#the-outbox), but the other cluster gets the change only when another node of the cluster sends it again, `direct-apply-window` plus 5 seconds after the dispatch started at the earliest, see [A Keycloak node that dies](#a-keycloak-node-that-dies). <!-- L-31 -->
  Until then, a request on the other cluster can miss the change.
- A node that misses a change of the capture state, and every refresh after it, for example because its database is unreachable, keeps capturing in its previous state until it can read the state again. <!-- L-23 -->
  Waiting one capture refresh interval before cloning covers a missed notification, not a longer outage, so clone a cluster's database only while all its nodes are healthy.
- One shared secret guards all Switchyard endpoints in both directions: the extension's deliveries, the applies on the other cluster, also the direct calls between the clusters, the capture state, the status, the cutover and the purge. <!-- L-15 -->
  The [encryption key](#the-encryption-key) keeps a holder of the secret alone from reading or forging changes, but whoever holds the secret can post a recorded change again, switch the traffic, put Switchyard to sleep and purge a queue.
  Changing the secret needs a restart of the controller, every proxy and every Keycloak node.
- While draining, a device poll or a CIBA poll is [held](#the-hold) until the change it depends on reaches the new cluster, but only for the hold timeout. <!-- R-PRX-64, R-PRX-65 -->
  When the hold times out during a long backlog, a poll that comes before the approval, or before the user session of an approved device code, gets `authorization_pending`, and the next poll succeeds.
  A poll that comes before the record of the device authorization or the CIBA request itself gets `invalid_grant`, which ends the flow for the client, and the user starts the flow again.
  A CIBA poll also waits, up to the hold timeout, while other logins of its realm are queued for the new cluster, as the proxy cannot tell which of their records it reads.
- While draining, when both clusters change the same user or session at the same moment, for example an administrator on the new cluster and a required action of a login that started on the old one, each cluster applies the other's change over its own, so each ends with the other's and they disagree. <!-- L-37 -->
  The [hold](#the-hold) narrows this to changes made within moments of each other: an administrator's request for a user, or a request with a user's bearer token, waits until the changes of that user already queued for its cluster are applied, but not for a change still on its way from the other cluster, and the steps of a login are not held.
  The next change of that user on the cluster that serves repairs it; if you notice it, for example after concurrent edits during the drain, [resync](#failed-dispatches-and-resync) the user from that cluster.
  To rule out the likely case, an administrator's edit, freeze the admin API's user writes for the drain only: add a frozen rule for `/admin/realms/{realm}/users/**` to the [rules file](#the-rules-file), reload it before you switch, and remove it and reload again once the drain has ended; logins go on as usual.
  If this matters in your deployment, tell us in an [issue](https://github.com/ahus1/switchyard-for-keycloak/issues) how often both clusters change the same user during a drain and what a disagreement costs you, so we can judge how far to go to prevent it.

- While the controller drains, a change that a node fails to send to the controller waits in the [outbox](#the-outbox), and the [hold](#the-hold) does not know of it until the outbox has sent it, so a request on the new cluster can miss that change until then. <!-- L-45 -->
  The status shows the cluster's pending entries; an entry that arises during the drain does not delay the switch, and a later switch is refused until the entry is sent or removed.
  A send to the controller can fail during a drain if it is overloaded or unreachable, even while public proxies keep serving.
- A change that waits in the outbox becomes a dead letter only after it failed for `outbox-max-retry-time` while its destination was ready, and that time starts again whenever a node finds the destination not ready. <!-- L-49 -->
  So a destination that becomes ready and not ready again without end never turns its entries into dead letters: they stay pending, the status and the metrics show their number and age, and a switch is refused while they exist.
  Fix the destination, or requeue or remove the entries, see [Dead letters](#dead-letters).
- While the nodes switch between the routes, a batch that the proxy cannot deliver within its forward timeout, `200ms`, is answered as queued and delivered later, so it can arrive after a newer direct send of the same user or session and undo it. <!-- L-50 -->
  The proxy then logs `Batch … for … was answered before it was applied while the nodes switch between the routes` with the source, the recording epoch, the trace and the IDs of the users, sessions and outbox entries; check those users and sessions on the cluster the line names and correct them there.
  This needs the other cluster to take longer than the forward timeout during the second or so until every node reports the new route.
- A switch takes the cut of the outbox, the set of changes that the switch waits for, with one database statement, so a change that commits at the same moment is either in the cut or after it. <!-- L-55 -->
  Switchyard's tests verify this on PostgreSQL only; on MySQL, MariaDB, Oracle and SQL Server, it relies on the database's isolation of that statement.
  If the clusters differ after a switch on such a database, [resync](#failed-dispatches-and-resync) the users who changed in the seconds before the switch.

Logins and email links:

- With online sessions kept only in memory, Switchyard does not replicate them, so their users sign in again after a switch, in either direction. <!-- L-54 -->
  Keep [sessions in the database](#keep-online-sessions-in-the-database); offline sessions and users replicate either way.
- With online sessions kept only in memory, a SAML single logout through the browser, the front channel, that is still open when draining ends fails at the next application, because only the cluster that started it knows how far it got. <!-- L-34 -->
  With [sessions in the database](#keep-online-sessions-in-the-database), Switchyard replicates the logout's progress, so the other cluster continues the logout and asks the applications not yet reached once more.
  While draining, the proxy sends each step of the logout to the cluster where it started, so only a logout that takes longer than the whole drain is affected.
  The user stays signed in to Keycloak on the new cluster, and the applications that the logout did not reach yet keep their sessions until the user signs out again.
  A back-channel logout, where Keycloak calls each application directly, completes within one request and is not affected; a chain with at least one front-channel application is.
- While draining, a user who signs out on one cluster at the moment the same session is refreshed on the other can stay signed in on the cluster where they signed out. <!-- L-56 -->
  This happens when the refresh's update reaches that cluster after the other cluster applied the sign-out, or when the sign-out ended all of the user's sessions or revoked a grant, and the controller then stops, restarts or keeps failing to send the sign-out back to that cluster before the drain ends.
  The session's refresh token keeps working on that cluster until the session expires; the sign-out itself reaches the other cluster.
  The user signs out again on that cluster; an administrator can also sign out the user's sessions there in the admin console.
- While draining, an email link of a login in progress, such as a password reset, an email verification or a required action, reaches the cluster where the login started only if the browser still carries that cluster's marker. <!-- L-16 -->
  It does not, for example, in another browser, after a newer login in the same browser, or after the draining ended.
  Then a password reset, an email verification or a required action starts a fresh flow on the other cluster and completes, and the user logs in again.
  An identity provider account link confirmed by email fails with "link already confirmed" and is not made; the user starts the login with the identity provider again.

Single-use records:

- Single-use records of a batch that could not be delivered, such as a used authorization code, a used DPoP proof or a device authorization, are not resynced, because their keys can be secrets, so the logs show only a hash of each key, and a resync cannot find a record by its hash. <!-- L-17 -->
  Until such a record's short lifespan ends, the other cluster accepts its token, code or proof once more, or lacks a device authorization or pushed authorization request that it held.

Users:

- A cluster on a Keycloak version that does not store verifiable credentials, for example 26.6 after a rollback, does not store those it receives, so users cannot use them there; the cluster on the newer version keeps them, and they are back after the next switch to it, see [Verifiable credentials](#verifiable-credentials). <!-- L-25 -->
- After a switch between different Keycloak versions, an Admin Console or Account Console that is open in a browser can show an error, because the other version's console loads different files, and it may not accept the tokens that the open page holds; for example, a security fix in Keycloak may make the admin API refuse the open page's tokens. <!-- L-30 -->
  This is one example of such differences between Keycloak versions, not a complete list.
  The administrator or user reloads the page, stays logged in and gets new tokens; applications are not affected.
- After a forced cutover, a batch that the controller delivers to the new cluster after the switch can overwrite a change that this cluster made to the same user since, see [Force a cutover](#force-a-cutover). <!-- L-32 -->
  The forced cutover logs the users, sessions and outbox entries of the pending batches, and the status keeps them, so you can purge the queue, remove those entries from the outbox and correct the users on the new cluster instead.
- User-managed access (UMA) is not replicated: the resources that users own, the permissions with which they share them, the permission requests they receive and the user-managed policies stay on the cluster where they were made. <!-- L-26 -->
  A share revoked on one cluster would still hold on the other, and a resource, share or request made on one cluster would be missing on the other, so the proxy refuses these writes while Switchyard records, see [The freeze](#the-freeze).
  An owner who revokes a share during the window gets an error, and the requesting party keeps access until Switchyard sleeps; to revoke it sooner, make the revoke on both clusters as an [urgent edit](#an-urgent-edit-while-switchyard-records).
  A resource server that creates resources or shares as part of normal use gets errors during the window.
  A permission request that a requesting party makes at the token endpoint during the window is not refused and is missing on the other cluster after a switch; this grants no access, and the party asks again.
- SSF's security event tokens are not replicated: each cluster keeps the tokens of its own changes in its outbox, from which it pushes them or answers a poll, see [Registered nodes and SSF](#registered-nodes-and-ssf). <!-- L-36 -->
  After a switch, a receiver that polls misses the tokens still pending on the other cluster, and a cluster stopped before its outbox is empty loses them; the preflight check warns about each stream that delivers by poll.
- Switchyard does not replicate the state of Keycloak's workflows, which are enabled by default: each running workflow's state, with the step that is due next and when, stays on the cluster where an event started it, and the scheduled task that runs due steps runs on both clusters. <!-- L-28 -->
  A step that is due may run twice, once on each cluster, such as an email sent twice or a user disabled on both clusters, or not at all after a switch, because the serving cluster lacks the workflow's state.
  Workflows that an event starts run once, on the serving cluster.
  The preflight check warns about each enabled workflow; disabling a workflow does not help, because a disabled workflow still lacks its state on the other cluster after a switch.
  Judge for each workflow what a step that runs twice or not at all means in your environment, and plan for it: for example, schedule the migration window so that no step falls due in it, accept a duplicate email, or check after the window which steps ran.
- Switchyard does not replicate brute-force detection: each cluster counts failed logins and keeps temporary lockouts and unlocks for itself. <!-- L-38 -->
  Keycloak 26.6 and 26.7 keep them only in memory, so `GREEN` starts without them and a switch loses them; Keycloak 26.8 and later keep them in the database by default, so the clone copies them, and the clusters differ from then on.
  After a switch, a user locked out temporarily can try again with a new count, and a user whom an administrator unlocked on one cluster may still be locked out on the other, for example after a rollback; unlock the user again on the serving cluster.
  A permanent lockout disables the user, which Switchyard replicates.

- A sign-out of all of a user's sessions that waits in the [outbox](#the-outbox) can reach the other cluster after newer changes of the user, and then also ends the sessions the user started since. <!-- L-46 -->
  It happens on the other cluster when the race guard's lock was not taken in time, and on the cluster that made the sign-out while the controller drains.
  Users are signed out of sessions they still use and sign in again; no session outlives the sign-out, so it does not weaken security.
- A user of a user federation without import and without local data has no stored row for the [race guard](#the-race-guard) to lock. <!-- L-48 -->
  So a node can send a change of such a user while another node writes an outbox entry for it, and the older state can arrive last on the other cluster, until the next change or the outbox sends it again; if you notice it, resync the user.

Changes that need a resync:

- A resync sends the current state of a user and their sessions, so it would overwrite a newer change on the other cluster and remove sessions that the source does not have; the proxy's checks allow a resync only where the other cluster cannot have a newer change, see [Failed dispatches and resync](#failed-dispatches-and-resync). <!-- L-6 -->
