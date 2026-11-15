# Operations guide

This guide is for operators who upgrade a Keycloak 26.x deployment with keycloak-switchyard.
It covers one upgrade: `BLUE` runs the current version, `GREEN` the new one on a clone of `BLUE`'s database, and the proxy in front of both switches traffic between them and back.
To try the procedure on your machine first, use the [developer sandbox](sandbox.md); its helper scripts make the same calls as the commands below.

## Components and options

### The SPI in Keycloak

Both clusters run the `switchyard-spi` provider JAR in Keycloak's `providers` directory, with these options:

| Option | Value |
|---|---|
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN`, the name of this cluster. |
| `--spi-events-listener--switchyard--ingestion-url` | The proxy's ingestion endpoint, `http://<proxy>:9000/q/switchyard/events`. |
| `--spi-events-listener--switchyard--secret` | The shared secret, the same as the proxy's. |
| `--spi-events-listener--switchyard--dispatch-timeout` | How long a Keycloak request waits for the proxy after its commit; default `300ms`. |
| `--spi-events-listener--switchyard--resync-max-entries` | The maximum number of users and sessions in one resync request; default `100`. |

As environment variables, the options are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.
Without the cluster, the URL or the secret, the SPI logs one `WARN` at startup, captures nothing and rejects every apply request.

The event listener `switchyard` is global: it captures the changes of every realm, including `master`, as soon as the SPI is configured, so you don't enable it per realm.
Don't add it to a realm's event listeners; Keycloak rejects a realm's events configuration that names a global listener.
Keycloak's `--proxy-headers forwarded` option makes Keycloak read the client address from the `Forwarded` header that the proxy sends.

### The proxy

The proxy is a Quarkus application; each option is a property or an environment variable:

| Property | Environment variable | Value |
|---|---|---|
| `switchyard.secret` | `SWITCHYARD_SECRET` | The shared secret; the proxy does not start without it. |
| `switchyard.clusters.blue.url` | `SWITCHYARD_CLUSTERS_BLUE_URL` | `BLUE`'s public base URL, for example `http://kc-blue:8080`. |
| `switchyard.clusters.blue.management-url` | `SWITCHYARD_CLUSTERS_BLUE_MANAGEMENT_URL` | `BLUE`'s management base URL, where `/health/ready` is, for example `http://kc-blue:9000`. |
| `switchyard.clusters.green.url` | `SWITCHYARD_CLUSTERS_GREEN_URL` | `GREEN`'s public base URL. |
| `switchyard.clusters.green.management-url` | `SWITCHYARD_CLUSTERS_GREEN_MANAGEMENT_URL` | `GREEN`'s management base URL. |
| `switchyard.initial-mode` | `SWITCHYARD_INITIAL_MODE` | The mode after a start; default `BLUE`. |
| `switchyard.forward-timeout` | `SWITCHYARD_FORWARD_TIMEOUT` | How long the proxy tries to apply a batch on the peer before it answers the SPI; default `200ms`, shorter than the SPI's dispatch timeout. |
| `switchyard.delivery.concurrency` | `SWITCHYARD_DELIVERY_CONCURRENCY` | Concurrent deliveries per target; default `8`. |
| `switchyard.token-body-limit` | `SWITCHYARD_TOKEN_BODY_LIMIT` | The largest token request body the proxy reads to route a code; default `64K`. |
| `switchyard.hold.timeout` | `SWITCHYARD_HOLD_TIMEOUT` | How long the proxy holds a request while a queued batch names its user or session; default `2s`. |
| `switchyard.hold.max-requests` | `SWITCHYARD_HOLD_MAX_REQUESTS` | The most requests held per target; further requests are forwarded without a hold; default `1000`. |
| `switchyard.trusted-proxies` | `SWITCHYARD_TRUSTED_PROXIES` | Upstream proxies whose forwarding headers name the client; none by default. |
| `switchyard.trusted-proxy-headers` | `SWITCHYARD_TRUSTED_PROXY_HEADERS` | `forwarded` (default) or `xforwarded`. |
| `switchyard.queue.max-size` | `SWITCHYARD_QUEUE_MAX_SIZE` | The largest size of the batches queued for one cluster, as their JSON bytes; default `64M`. A full queue rejects further batches, see [Failed dispatches and resync](#failed-dispatches-and-resync). |
| `quarkus.http.port` | `QUARKUS_HTTP_PORT` | The public port; default `8080`. |
| `quarkus.management.port` | `QUARKUS_MANAGEMENT_PORT` | The management port; default `9000`. |

The public port serves all traffic to Keycloak.
The management port serves the ingestion endpoint for the SPI and the status and cutover endpoints for you; each call needs the shared secret as a bearer token.
Expose the management port and the Keycloak instances only on the internal network.

### Trusted proxies

The proxy sends each cluster a `Forwarded` header with the client's address, protocol and host, and removes the forwarding headers it receives.
By default, the client is the peer of the connection.
When a load balancer or an ingress controller in front of the proxy terminates the connection, list it as a trusted proxy, so that Keycloak sees the user's address and not the load balancer's:

```properties
switchyard.trusted-proxies=10.0.0.0/24,192.168.10.5
switchyard.trusted-proxy-headers=xforwarded
```

This example is for a load balancer that sends `X-Forwarded-*` headers.
The default, `forwarded`, reads the standard `Forwarded` header instead; then `switchyard.trusted-proxies` alone is enough.

The proxy then takes the client from the headers of the configured type, walking the `for` or `X-Forwarded-For` values from right to left to the first address that is not a trusted proxy.
It takes the protocol and host from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values.
If the headers are missing or malformed, it uses the peer, as for an untrusted one.
List only proxies that overwrite or append these headers, because a client can send them itself.

## Preconditions

During the migration window, from cloning `BLUE`'s database until you stop the cluster you no longer need, keep these:

- Start `GREEN` from a database clone of `BLUE` taken after you installed and configured the SPI on every `BLUE` node.
- Don't rotate, add or reprioritize realm keys; the clone shares them, so tokens from one cluster are valid on the other.
- Give both clusters the same public hostname (`--hostname`), so the token issuer and the cookies are the same.
- Run periodic LDAP and user federation syncs only on the active cluster.
- Freeze structural changes: realm settings, clients, client scopes, protocol mappers, roles, groups, organizations (their settings, domains, identity provider links and groups), identity providers, authentication flows and keys.
  switchyard replicates users, their memberships and their sessions, not the realm configuration.
- Send all traffic through the proxy: browsers, applications on the back channel (token, introspection, userinfo, logout), the admin REST API and the admin console.
- Expose `/health/ready` on both clusters' management port; the proxy delivers to a cluster and switches to it only while it is ready.
- Keep the proxy's management port and the Keycloak instances on the internal network.
- Use TLS between the components, see [Protect the replicated data](#protect-the-replicated-data).
- Keep `BLUE` and `GREEN` in separate Keycloak clusters: block the cluster traffic between them with network policies, and clean the clone as step 2 of the cutover describes.

### Protect the replicated data

The batches between the clusters carry credential material:

- password hashes;
- recovery codes, hashed with a weaker algorithm than passwords;
- OTP secrets, which Keycloak stores and sends without hashing, so whoever reads them can generate valid codes;
- WebAuthn credential data;
- tokens stored for identity provider links;
- session data.

Configure TLS for every call between the components:

- The SPI: set `--spi-events-listener--switchyard--ingestion-url` to an `https` URL, and add the CA certificate of the proxy's management port to Keycloak's `--truststore-paths`; Keycloak makes it the JVM's trust store, which the SPI uses.
- The proxy's management port: set `quarkus.management.ssl.certificate.files` and `quarkus.management.ssl.certificate.key-files`.
  Your own calls to the status and cutover endpoints then use `https` as well.
- The proxy's calls to the clusters: set the cluster URLs and management URLs to `https` URLs, and give the proxy a trust store with the clusters' CA certificate through `JAVA_OPTS`, for example `-Djavax.net.ssl.trustStore=/opt/truststore.p12 -Djavax.net.ssl.trustStorePassword=…`.

switchyard's tests and the sandbox use plain HTTP; TLS between the components is not tested yet.

## Recommendations

### Keep online sessions in the database

Keycloak 26 stores online user sessions in its database by default (the `persistent-user-sessions` feature).
Keep it that way during the migration window.
When an administrator removes a single session, Keycloak's event names only the session ID, and the SPI reads the session's user from the database.
With sessions only in memory, the removal and its resync request name no user, so the proxy orders the removal by the session alone, not after that user's other changes.

### Consider turning off refresh token rotation

With refresh token rotation (**Revoke Refresh Token** in the realm's token settings) on, each refresh makes the previous refresh token unusable.
switchyard copies the rotation state with the session to the other cluster, usually before the refresh response reaches the client, so rotation keeps working across a switch.
It fails in one case: when a client sends an older refresh token after a newer one to the other cluster, for example two concurrent refreshes of the same session while the proxy is draining.
That is the same reuse that fails on a single cluster with the maximum reuse count 0; the user then logs in again.
Keycloak detaches the client session only on the cluster that rejected the token, so the client's newest refresh token still works on the other cluster (`L-9` below).

Turning rotation off avoids this, at a cost: an older refresh token stays valid until the session ends.
With rotation on, the cost is smaller: after a lost or late update, the previous refresh token may still work on the other cluster until the update arrives.

### Size the queue

The proxy queues the changes for `GREEN` from the moment you clone `BLUE`'s database until `GREEN` is ready and has caught up, so the queue must hold at least the changes made while you clone the database and start `GREEN`.
A full queue rejects further changes, which you then resync (see [Failed dispatches and resync](#failed-dispatches-and-resync)).

`switchyard.queue.max-size` counts the JSON size of the queued changes.
One MB of queue holds about:

| Change | Size | Per MB |
|---|---|---|
| Login (two batches: login and code exchange) | 4.7 KB | 220 logins |
| Token refresh | 1.3 KB | 780 refreshes |
| Logout | 0.4 KB | 2,700 logouts |

These sizes come from a user with a password, two realm roles and one client.
Attributes, more credentials, groups, client roles and sessions with several clients make the batches larger, so plan with a margin, for example half these numbers.

To estimate the time the queue can bridge, divide the limit by the rate of changes.
For example, 10 logins and 100 refreshes per second need 10 × 4.7 KB + 100 × 1.3 KB ≈ 180 KB per second, so the default `64M` lasts about 6 minutes, or 3 minutes with the margin.
If your clone takes longer, raise the limit.
The proxy keeps the queued batches as Java objects, which take more memory than their JSON, so give the proxy a heap well above the limit.

## Cutover

The proxy has four modes:

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The commands below use these variables; the sandbox's `dev/.generated/sandbox.env` sets them:

- `MANAGEMENT_URL`, the proxy's management base URL, for example `http://switchyard-proxy:9000`;
- `SWITCHYARD_SECRET`, the shared secret.

Show the status:

```shell
curl -sS --fail-with-body -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status"
```

It shows the mode and, for each cluster, whether it is ready, its pending, in-flight, delivered and failed batches, and its Keycloak version.

Request a mode:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/cutover?mode=DRAINING_TO_GREEN"
```

The proxy answers `200` with the new mode, `401` for a wrong secret, and `409` with the reason when it refuses: a transition it doesn't allow, or one that would send regular traffic to a cluster that is not ready or has pending batches.

The procedure:

1. Install and configure the SPI on every `BLUE` node, and route all traffic through the proxy in mode `BLUE`.
2. Clone `BLUE`'s database and start `GREEN`, the new version, on the clone, with the SPI and the cluster name `GREEN`.
   Before `GREEN` starts, remove `BLUE`'s JGroups discovery rows and certificate from the clone:

   ```sql
   DELETE FROM jgroups_ping;
   DELETE FROM server_config WHERE server_config_key = 'crt_jgroups';
   ```

   Otherwise `GREEN` finds `BLUE`'s nodes, holds the certificate they trust, and may join their Infinispan cluster when both versions' JGroups are compatible.
   Clearing the discovery rows also makes `GREEN` start faster and with fewer warnings.
   `GREEN` creates a certificate of its own.
   Network policies should still block the cluster traffic between `BLUE` and `GREEN`; the cleanup is defence in depth.
   `GREEN` migrates the database when it starts.
   The proxy queues the changes on `BLUE` for `GREEN` and delivers them once `GREEN` is ready.
3. Wait until the status shows `GREEN` ready with no pending and no failed batches.
4. Request `DRAINING_TO_GREEN`.
   New requests go to `GREEN`; a login that a user started on `BLUE` finishes there.
5. When the logins started on `BLUE` have finished, request `GREEN`.
   Most users finish a login within a few minutes; one that is still open afterwards starts again on `GREEN`.
6. Watch `GREEN`.
   Changes on `GREEN` now flow to `BLUE`, so `BLUE` stays ready for a rollback.
7. To roll back, request `DRAINING_TO_BLUE` and then `BLUE`, the same way.
   From `DRAINING_TO_GREEN` or `DRAINING_TO_BLUE`, you can also return to the mode you came from.
8. When you no longer need the rollback, stop the old cluster and remove the proxy from the traffic path.

Sessions, tokens and cookies stay valid across each switch, because both clusters share the keys, the hostname and the replicated sessions.

The proxy keeps the mode and the queue in memory.
After a restart, it starts in `switchyard.initial-mode` with an empty queue, so set the initial mode to the current mode before restarting it.
A restart loses the batches still queued or being delivered.
On a graceful stop, the proxy logs a `WARN` line for each of them, in the form of the SPI's failed-dispatch line, so resync them as the next section describes.
A crash or a forced kill logs nothing.
While `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as in steps 2 and 3 of the procedure.
While `GREEN` is active, Keycloak cannot downgrade a database, so resync the users who changed since the last time the status showed no pending batches.

## Failed dispatches and resync

After each Keycloak transaction that changed users or sessions, the SPI sends the changes to the proxy and waits up to the dispatch timeout.
If that fails, the user's request still succeeds, and the SPI logs a `WARN` line with the request body of a resync that covers every user and session of the change:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Dispatch failed for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]: HttpTimeoutException: request timed out; to resync, send {"users":["1b2c…"],"sessions":[]}
```

The SPI logs this line also when the proxy rejects the batch because the queue for the other cluster is full (`switchyard.queue.max-size`), with the reason `the proxy responded 503`.
The proxy then logs only when the queue becomes full and when it accepts batches again, and counts the rejected batches as `rejected` in the status; the Keycloak log is the one place to find them.
A full queue usually means the other cluster has not been ready for a long time; resync once its queue drains.

The body names users and sessions by ID only, without credentials or other personal data.
A resync makes the SPI read the current state of these users and sessions and send it to the other cluster.
It sends a user that no longer exists as a removal, and a session that no longer exists as a sign-out.

A proxy shutdown logs the batches it discards in the same form, naming the cluster that sent each one:

```text
WARN  [org.keycloak.switchyard.proxy.ShutdownReport] (main) Shutdown discarded queued batch 42 from BLUE for GREEN: batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]; to resync, send {"users":["1b2c…"],"sessions":[]}
```

A batch that was being delivered may have arrived; resyncing it again does no harm.

Send the resyncs through the proxy while the mode is the steady mode of the cluster that sent the batch, `BLUE` or `GREEN`, as an administrator with the `manage-users` role of the realm.
The commands need `jq` and the variables `PUBLIC_URL`, `ADMIN_USERNAME` and `ADMIN_PASSWORD`; the sandbox's `dev/.generated/sandbox.env` sets them.

Here the mode is `BLUE`.
Collect the lines from the Keycloak log of each `BLUE` node, here `keycloak.log` in Keycloak's plain-text format, and the proxy's lines for batches from `BLUE`, here from `proxy.log`:

```shell
grep -h -E 'Dispatch failed for batch|Shutdown discarded .* from BLUE ' keycloak.log proxy.log \
  | sed -E 's/.* of realm ([^ ]+) with .*; to resync, send (\{.*\})$/\1 \2/' > resync.txt
```

Get an admin token and send each line:

```shell
TOKEN=$(curl -sS --fail-with-body -d grant_type=password -d client_id=admin-cli \
  --data-urlencode "username=$ADMIN_USERNAME" --data-urlencode "password=$ADMIN_PASSWORD" \
  "$PUBLIC_URL/realms/master/protocol/openid-connect/token" | jq -r .access_token)
while read -r realm body; do
  curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    --data "$body" "$PUBLIC_URL/admin/realms/$realm/switchyard/resync"
  echo
done < resync.txt
```

The `admin-cli` token is valid for one minute by default; for a long list, get a new token in the loop.

| Response | Meaning |
|---|---|
| `202` | The proxy accepted the resync; the body shows its `seqId` and its `outcome`: `applied` on the other cluster, `queued` for later delivery, or `failed` as not applicable there. |
| `400` | The body is not a valid resync request. |
| `401`, `403` | The token is missing or expired, or the administrator lacks `manage-users` in the realm. |
| `409` | The proxy refused it: the mode is draining, or the active cluster is not the one that sent it. |
| `502` | The SPI could not reach the proxy; try again. |
| `503` | The SPI is not configured on this cluster. |

A resync sends the current state, so it heals lost changes but would overwrite a newer change on the other cluster.
It also makes the other cluster's sessions match: a user's resync sends all the user's sessions and removes the user's other sessions there, and a session's resync removes the client sessions that this cluster no longer has.
This heals a lost sign-out and a lost consent revocation as well.
That is why the proxy accepts it only in a steady mode and only from the active cluster, where the other cluster cannot have a newer change.
After a switch, the resync from the log of the previous cluster no longer applies: check those users on the now active cluster, correct them there if needed, and the correction replicates as usual.

A `WARN` line that starts with `Capture failed in realm` means the SPI could not read the changes at all; it names the realm and the users or sessions, and has no resync body.
Resync those users and sessions with a body you write yourself, for example `{"users":["<user ID>"],"sessions":[{"id":"<session ID>","userId":"<user ID>"}]}`.

Batches that the other cluster rejected as not applicable, for example because a role that the change names doesn't exist there, count as failed in the status, and the proxy logs a `WARN` line `Cluster … rejected batch …` with the reason.
Fix the cause, usually a structural change that broke the freeze, and resync the users.

## What users and operators may notice

These are the open entries of the [known limitations](../.spec/known-limitations.md), with the improvement in switchyard or Keycloak that would remove each.
The [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) describe the Keycloak improvements.

Delivery and switching:

- **L-1** One user's changes are applied on the other cluster one at a time, so a user that changes very often, or a slow target, makes batches wait in the queue and arrive later.
  Inherent in the per-user order.
- **L-2** A request that reaches a cluster before a change it depends on arrived, for example a refresh right after a switch while batches were still queued, fails as if the session did not exist, and the user logs in again.
  The proxy refuses a switch to a cluster with pending batches, so this happens only when a batch was late or the target was down.
  Milestone 2b holds such requests until the change arrives.
- **L-4** The proxy runs as a single instance and keeps the mode and the queue in memory; a restart loses the queue, and only a graceful stop logs what it lost.
  After a crash while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone; while `GREEN` is active, resync the users who changed since the crash, because Keycloak cannot downgrade a database.
  Milestone 3 adds a persistent queue and several proxy instances.
- **L-15** One shared secret guards all switchyard endpoints in both directions, and the batches are not signed; whoever holds the secret can change users and sessions on either cluster.
  Changing the secret needs a restart of the proxy and of every Keycloak node.
  Accepted; not planned.

Events and history:

- **L-3** With stored events enabled, each cluster's event history shows only what happened on it; after a switch, the history of the window is split between both.
  Milestone 2d mirrors the stored events.

Sign-outs and revocations:

- **L-5** An administrator's **Sign out** of a user removes all of the user's online sessions on the other cluster, including one the user started there a moment later while the proxy was draining.
  Keycloak follow-up `KF-5` would name the removed sessions.
- **L-9** When Keycloak rejects a reused refresh token, it detaches the client session only on the cluster that rejected it, so the client's newest refresh token still works on the other cluster.
  This matters only with refresh token rotation on.
  Milestone 2b replicates the detached client session; Keycloak follow-up `KF-12` would make that simpler.
- **L-10** In Keycloak 26.8, ending a user's sessions of one application in the account console keeps that application's client session on the other cluster in a session that other applications still use, until the session ends.
  Milestone 2b fixes it with `L-9`; Keycloak follow-up `KF-11` would make that simpler.
- **L-11** Revoking one application's refresh token in a session that other applications share keeps that application's client session on the other cluster until the session ends.
  Milestone 2b fixes it with `L-9`.
- **L-12** Single-use records stay on the cluster that wrote them: on the other cluster, a revoked access token stays valid until it expires, a used action token such as a password reset link works once more, a used OTP code works once more within its 30 seconds, and a client assertion or DPoP proof can be replayed within its short lifespan.
  Milestone 2b replicates them.

Changes that need a resync:

- **L-6** A resync overwrites a newer change on the other cluster; the proxy's checks prevent that case, see above.
- **L-7** Until Milestone 2b, two nodes of one cluster that change the same user at the same moment can deliver their changes in the opposite order, so the other cluster may keep the older one; a resync of the user heals it.
- **L-8** Changing a credential's label or order, or disabling a credential type of a federated user, emits no event, so the other cluster gets the change with the user's next change or a resync.
  Keycloak follow-up `KF-4` would emit events for them.
- **L-13** User changes without an event are not replicated: periodic user federation syncs and extensions that change users without events.
  Run syncs only on the active cluster, and resync users that such changes touched; Milestone 2b tracks these changes.
- **L-14** With an external Infinispan, Milestone 2b's tracking of `L-13` changes does not apply, so resync the users that such changes touched.
  Accepted; not planned.
