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
| `--spi-events-listener--switchyard--dispatch-timeout` | How long a Keycloak request waits after its commit for the lock of the [race guard](#the-race-guard), and then for the proxy; default `300ms`. |
| `--spi-events-listener--switchyard--resync-max-entries` | The maximum number of users, sessions and revoked tokens in one resync request; default `100`. |

As environment variables, the options are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.
Without the cluster, the URL or the secret, the SPI logs one `WARN` at startup, captures nothing and rejects every apply request.

The event listener `switchyard` is global: it captures the changes of every realm, including `master`, as soon as the SPI is configured, so you don't enable it per realm.
Don't add it to a realm's event listeners; Keycloak rejects a realm's events configuration that names a global listener.
Keycloak's `--proxy-headers forwarded` option makes Keycloak read the client address from the `Forwarded` header that the proxy sends.

The SPI also wraps three Keycloak providers to see changes that emit no events: the single-use store, the store of revoked tokens (from Keycloak 26.7) and the cluster provider, which carries the user cache's invalidations.
Keycloak selects the wrappers by default, also with the `stateless` feature.
Don't select a provider for these SPIs with `--spi-single-use-object--provider`, `--spi-revoked-token--provider` or `--spi-cluster--provider`: Keycloak then bypasses the wrapper, and the SPI logs at startup:

```text
WARN  [org.keycloak.switchyard.spi.Wrapping] (main) Keycloak uses the SingleUseObjectProvider provider '…' instead of 'switchyard', so the SPI does not see its writes; do not select a provider for this SPI
```

Options of the wrapped providers themselves, such as `--spi-single-use-object--infinispan--…`, keep working, because the wrapper only delegates.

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
| `switchyard.token-body-limit` | `SWITCHYARD_TOKEN_BODY_LIMIT` | The largest token request body the proxy reads to route a code, and while draining the largest token, revocation, introspection or logout request body it reads to [hold](#the-hold) a request; default `64K`. |
| `switchyard.hold.timeout` | `SWITCHYARD_HOLD_TIMEOUT` | How long the proxy holds a request while draining and a queued batch names its user or session, see [The hold](#the-hold); default `2s`. |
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
- session data;
- single-use records, whose keys can be bearer secrets, such as device codes, user codes, the `request_uri` of a pushed authorization request and SAML artifacts, and whose notes can hold pending device, CIBA and pushed authorization requests;
- the IDs and expiry times of revoked tokens.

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
The [race guard](#the-race-guard) also locks the stored session rows; a session without a row is not locked.

### Consider turning off refresh token rotation

With refresh token rotation (**Revoke Refresh Token** in the realm's token settings) on, each refresh makes the previous refresh token unusable.
switchyard copies the rotation state with the session to the other cluster, usually before the refresh response reaches the client, so rotation keeps working across a switch.
It fails in one case: when a client sends an older refresh token after a newer one to the other cluster, for example two concurrent refreshes of the same session while the proxy is draining.
That is the same reuse that fails on a single cluster with the maximum reuse count 0; the user then logs in again.
Keycloak then detaches the client session, and switchyard replicates the detached client session to the other cluster, so the client's newest refresh token stops working on both.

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

Without Keycloak's user cache, which the `stateless` feature always disables, each refresh also carries the user, see [User changes without events](#user-changes-without-events).
A refresh then takes about as much space as one of the two batches of a login, about 2.4 KB, estimated from the sizes above.
In the example, the queue then needs about 290 KB per second, and the default `64M` lasts about 4 minutes, or 2 minutes with the margin.

Single-use records and revoked tokens add small batches, for example for a device authorization, a used action token or a revoked token.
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

It shows the mode and, for each cluster, whether it is ready, its pending, in-flight, delivered, failed and rejected batches, and its Keycloak version.
It also counts, for each cluster, the items that a logout superseded (`droppedItems`) and the logouts sent back to the cluster they came from (`echoedLogouts`), see [Sign-outs while draining](#sign-outs-while-draining), and the requests that [the hold](#the-hold) delayed (`held`), that it forwarded after the hold timeout (`holdTimeouts`), and that it forwarded without a hold because the limit was reached (`holdOverflows`).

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

### The hold

While the proxy is draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy then holds the request until no batch queued for that cluster names the request's user or session, and forwards it.
It reads the user (`sub`) and the session (`sid`) from the `KEYCLOAK_IDENTITY` cookie, and for the token, revocation, introspection and logout endpoints from the `refresh_token`, `token` or `id_token_hint` parameter.
It reads these without checking signatures, because they only delay the request.

- `switchyard.hold.timeout` bounds each hold; after it, the proxy forwards the request anyway, which may then fail as if the session did not exist.
- `switchyard.hold.max-requests` bounds the requests held at once per target; further requests are forwarded at once.
- Requests that name neither a user nor a session, such as a device poll or a CIBA poll, and form bodies larger than `switchyard.token-body-limit`, are not held.
- In `BLUE` and `GREEN`, the proxy holds nothing.

A hold adds at most the hold timeout to a request.
Raise the timeout if the status shows `holdTimeouts`, for example while the drained-to cluster applies slowly; raise the limit if it shows `holdOverflows`.

### Protocol steps while draining

While draining, the proxy sends a login that started on the drained-from cluster back to it, by the marker on the `AUTH_SESSION_ID` cookie or on the authorization code.
Every other step goes to the drained-to cluster, where it works because switchyard replicated the state it needs:

| Step | Routed by | Works on the drained-to cluster because |
|---|---|---|
| Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker | routed to where it started |
| Authorization code redemption | code marker | routed to where it started |
| Refresh, revocation, introspection, user info, logout | mode | sessions are replicated |
| Device authorization: verification and polling | mode | the device and user code records are replicated |
| CIBA: callback and polling | mode | the request and result records are replicated |
| Pushed authorization request, then authorization | mode | the request record is replicated, with its key translated between the Keycloak versions; the authorization request starts a browser flow on the drained-to cluster |
| SAML artifact resolution | mode | the artifact record and the client session note that holds the response are replicated |
| Action token link from an email | `AUTH_SESSION_ID` marker if the browser has one, otherwise mode | routed to where it started, or the token is signed with the shared keys and its single-use record is replicated; a token bound to a login that only the other cluster has starts a new flow, or fails for an identity provider account link (`L-16`) |

### Sign-outs while draining

A sign-out on one cluster can race with a session update that the other cluster read before the sign-out reached it.
The proxy drops such session updates from the queue (`droppedItems`), and while draining it also sends a single session's sign-out back to the cluster it came from, after every batch for that cluster that names the session (`echoedLogouts`).
A sign-out of all of a user's sessions, or a revoked offline grant, is not sent back, so a session can come back on one cluster in a narrow window (`L-22`); a resync of the session heals it.

## Failed dispatches and resync

After each Keycloak transaction that changed users or sessions, the SPI sends the changes to the proxy and waits up to the dispatch timeout.
If that fails, the user's request still succeeds, and the SPI logs a `WARN` line with the request body of a resync that covers every user and session of the change:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Dispatch failed for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]: HttpTimeoutException: request timed out; to resync, send {"users":["1b2c…"],"sessions":[]}
```

The SPI logs this line also when the proxy rejects the batch because the queue for the other cluster is full (`switchyard.queue.max-size`), with the reason `the proxy responded 503`.
The proxy then logs only when the queue becomes full and when it accepts batches again, and counts the rejected batches as `rejected` in the status; the Keycloak log is the one place to find them.
A full queue usually means the other cluster has not been ready for a long time; resync once its queue drains.

The body names users, sessions and revoked tokens by ID only, without credentials or other personal data, for example `{"users":["1b2c…"],"sessions":[],"revokedTokens":[{"id":"9a7d…","expiresAt":1794778570466}]}`.
A resync makes the SPI read the current state of these users and sessions and send it to the other cluster.
It sends a user that no longer exists as a removal, and a session that no longer exists as a sign-out.
It sends a revoked token only while the source still has it.

The line names single-use records only by the hash of their key and their expiry time, as `SINGLE_USE_PUT <hash> expires <time>` or `SINGLE_USE_REMOVE <hash>`, because a key can be a bearer secret.
A resync cannot send them (`L-17`); they are short-lived, and a user whose device authorization or pushed request was lost starts it again.

A proxy shutdown logs the batches it discards in the same form, naming the cluster that sent each one:

```text
WARN  [org.keycloak.switchyard.proxy.ShutdownReport] (main) Shutdown discarded queued batch 42 from BLUE for GREEN: batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]; to resync, send {"users":["1b2c…"],"sessions":[]}
```

A batch that was being delivered may have arrived; resyncing it again does no harm.

The [race guard](#the-race-guard) logs a line in the same form for a batch it sent without the lock; resync it as well.

Send the resyncs through the proxy while the mode is the steady mode of the cluster that sent the batch, `BLUE` or `GREEN`, as an administrator with the `manage-users` role of the realm.
The commands need `jq` and the variables `PUBLIC_URL`, `ADMIN_USERNAME` and `ADMIN_PASSWORD`; the sandbox's `dev/.generated/sandbox.env` sets them.

Here the mode is `BLUE`.
Collect the lines from the Keycloak log of each `BLUE` node, here `keycloak.log` in Keycloak's plain-text format, and the proxy's lines for batches from `BLUE`, here from `proxy.log`:

```shell
grep -h -E 'Dispatch failed for batch|Guard timed out for batch|Shutdown discarded .* from BLUE ' keycloak.log proxy.log \
  | grep -v '"users":\[\],"sessions":\[\]}$' \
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

The second `grep` skips the lines whose batch held only single-use records, which have nothing to resync.
The `admin-cli` token is valid for one minute by default; for a long list, get a new token in the loop.

| Response | Meaning |
|---|---|
| `202` | The proxy accepted the resync; the body shows its `seqId` and its `outcome`: `applied` on the other cluster, `queued` for later delivery, or `failed` as not applicable there. |
| `400` | The body is not a valid resync request. |
| `401`, `403` | The token is missing or expired, or the administrator lacks `manage-users` in the realm. |
| `409` | The proxy refused it: the mode is draining, or the active cluster is not the one that sent it. |
| `502` | The SPI could not reach the proxy; try again. |
| `503` | The SPI is not configured on this cluster, or, with the error `locked`, the rows of the users or sessions stayed locked for the dispatch timeout; try again. |

A resync sends the current state, so it heals lost changes but would overwrite a newer change on the other cluster.
It also makes the other cluster's sessions match: a user's resync sends all the user's sessions and removes the user's other sessions there, and a session's resync removes the client sessions that this cluster no longer has.
This heals a lost sign-out and a lost consent revocation as well.
That is why the proxy accepts it only in a steady mode and only from the active cluster, where the other cluster cannot have a newer change.
After a switch, the resync from the log of the previous cluster no longer applies: check those users on the now active cluster, correct them there if needed, and the correction replicates as usual.

A `WARN` line that starts with `Capture failed in realm` means the SPI could not read the changes at all; it names the realm and the users or sessions, and has no resync body.
Resync those users and sessions with a body you write yourself, for example `{"users":["<user ID>"],"sessions":[{"id":"<session ID>","userId":"<user ID>"}]}`.

Batches that the other cluster rejected as not applicable, for example because a role that the change names doesn't exist there, count as failed in the status, and the proxy logs a `WARN` line `Cluster … rejected batch …` with the reason.
Fix the cause, usually a structural change that broke the freeze, and resync the users.

## The race guard

A Keycloak cluster with several nodes can change the same user or session on two nodes at the same moment.
To keep the other cluster from ending up with the older change, the SPI sends each batch under a lock, the race guard:

1. After the Keycloak transaction has committed, the SPI starts a new transaction and locks the stored rows of the batch's users, in ID order, and then those of its online and offline sessions.
2. It reads the users and sessions under the lock, sends the batch to the proxy, and releases the lock once the proxy has answered or the dispatch timeout has passed.

A change on another node waits for the lock, so it reads its snapshot only after the earlier batch has its place in the proxy's queue.
Keycloak's own writes to these rows wait for the lock as well, at most for the dispatch timeout.
The lock never blocks a Keycloak thread: the SPI asks for it without waiting, and retries with a short random backoff until the dispatch timeout has passed since the commit.
So a Keycloak request can wait up to about twice the dispatch timeout after its commit, once for the lock and once for the proxy.
The guard is always on and has no option.

If the lock stays taken for the whole dispatch timeout, for example during a long write to the same user, the SPI reads and sends the batch without it, marks it unguarded, and logs:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Guard timed out for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…], sending it unguarded; to resync, send {"users":["1b2c…"],"sessions":[]}
```

Such a batch can overtake an older one and deliver the older state last (`L-18`).
Resync it once the queue has drained, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

The SPI also sends a batch without the lock when none of its users and sessions has a stored row.
This happens for users of a user federation without import, such as LDAP with import off, when the batch names none of their sessions with a stored row.
These batches log only at `DEBUG`, with `No stored rows to lock for batch …`, because they are expected.
If two nodes change such a user at the same moment, resync the user.

A batch that holds only single-use records or revoked tokens needs no lock and is sent right after the commit.

The lock is a pessimistic row lock without waiting, which Hibernate renders for each database.
switchyard's tests run on PostgreSQL only; on MySQL, MariaDB, Oracle and SQL Server, the guard relies on Hibernate's rendering for that database.

## Single-use records

Keycloak keeps some short-lived records in its single-use store, outside the user and session data.
switchyard replicates them, so a step that one cluster started can finish on the other, and a record that one cluster used up cannot be used again on the other:

- device and user codes of the device authorization flow, and their approval;
- CIBA requests and their results;
- pushed authorization requests, whose keys switchyard translates between Keycloak 26.6 and 26.8;
- SAML artifacts;
- used action tokens, such as a password reset link, used OTP codes, client assertions and DPoP proofs;
- revoked tokens, also with the `stateless` feature, which keeps them in the database instead of the single-use store.

Authorization codes and Keycloak's internal refresh locks stay on the cluster that wrote them, because the proxy routes a code's redemption to the cluster that issued it, and a refresh lock lasts seconds.

Some single-use writes take effect at once, so the SPI sends them even when the Keycloak transaction that wrote them rolls back.
The records carry credential material, see [Protect the replicated data](#protect-the-replicated-data).
The proxy orders the batches of one record by the hash of its key, and the logs show only that hash.

## User changes without events

Some changes to a user emit no Keycloak event: a login with a recovery code, a counter of an HOTP or a WebAuthn credential, a password rehash, a periodic user federation sync, or an extension that changes users.
Keycloak's user cache tells the other nodes of its cluster about each of these changes, and the SPI listens to these messages on the node that made the change.
It then sends the user's current state to the other cluster, or a removal if the user no longer exists.
This works with an embedded and an external Infinispan.

Some messages name no user, for example when an administrator clears the user cache, which Keycloak does for all realms.
The SPI cannot tell which users changed, and logs:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Keycloak invalidated the cached users of all realms, which names no user; resync the users changed without an event
```

For a single realm, the line names the realm's ID instead of `all realms`.
Resync the users that changed without an event around that time, for example the users of a federation sync that ran then.
Don't clear the user cache during the migration window.

When Keycloak's user cache is disabled, for example by the `stateless` feature, these messages don't exist, and the SPI logs at startup:

```text
INFO  [org.keycloak.switchyard.spi.capture.Dispatcher] (main) Keycloak's user cache is disabled, so user changes without events reach the other cluster only with the user's next login or refresh
```

Each refresh then also sends the user, which makes refresh batches larger, see [Size the queue](#size-the-queue).
A change to a user without an active session reaches the other cluster only with the user's next login, a later event, or a resync (`L-21`).

## What users and operators may notice

These are the open entries of the [known limitations](../.spec/known-limitations.md), with the improvement in switchyard or Keycloak that would remove each.
The [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) describe the Keycloak improvements.

Delivery and switching:

- **L-1** One user's changes are applied on the other cluster one at a time, so a user that changes very often, or a slow target, makes batches wait in the queue and arrive later.
  Inherent in the per-user order.
- **L-4** The proxy runs as a single instance and keeps the mode and the queue in memory; a restart loses the queue, and only a graceful stop logs what it lost.
  After a crash while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone; while `GREEN` is active, resync the users who changed since the crash, because Keycloak cannot downgrade a database.
  Milestone 3 adds a persistent queue and several proxy instances.
- **L-15** One shared secret guards all switchyard endpoints in both directions, and the batches are not signed; whoever holds the secret can change users and sessions on either cluster.
  Changing the secret needs a restart of the proxy and of every Keycloak node.
  Accepted; not planned.
- **L-19** While draining, a request that names neither a user nor a session, such as a device poll or a CIBA poll, is not held, so during a backlog it can reach a cluster before the change it depends on and fail.
  The user starts the step again.
  Not planned.

Logins and email links:

- **L-16** While draining, an email link of a login in progress, such as a password reset or an email verification, reaches the cluster where the login started only if the browser still carries that cluster's marker.
  Otherwise, the link starts a fresh flow on the other cluster, and the user logs in again; an identity provider account link confirmed by email fails, and the user starts the login with the identity provider again.
  Not planned.

Events and history:

- **L-3** With stored events enabled, each cluster's event history shows only what happened on it; after a switch, the history of the window is split between both.
  Milestone 2d mirrors the stored events.

Sign-outs, revocations and single-use records:

- **L-5** An administrator's **Sign out** of a user removes all of the user's online sessions on the other cluster, including one the user started there a moment later while the proxy was draining.
  Keycloak follow-up `KF-5` would name the removed sessions.
- **L-17** Single-use records of a batch that could not be delivered are not resynced, because the logs show only the hash of their keys.
  Until such a record expires, the other cluster accepts its token, code or proof once more, or lacks a device authorization or pushed request that it held.
  Not planned.
- **L-22** While draining, a sign-out of all of a user's sessions or a revoked offline grant on one cluster, at the moment that cluster applies an update of one of these sessions, can bring that session back there, see [Sign-outs while draining](#sign-outs-while-draining).
  The status counts the dropped and echoed items, and a resync of the session heals it.
  Not planned.

Changes that need a resync:

- **L-6** A resync overwrites a newer change on the other cluster; the proxy's checks prevent that case, see above.
- **L-8** Changing a credential's label or order, or disabling a credential type of a federated user, emits no event, so the other cluster gets the change with the user's next change or a resync.
  Keycloak follow-up `KF-4` would emit events for them.
- **L-18** A batch sent without the lock of the [race guard](#the-race-guard), mostly one for a user of a user federation without import, can deliver an older state after a newer one, including a session after its sign-out.
  Resync the users and sessions of the `Guard timed out` lines, and the users without a stored row that two nodes changed at the same moment.
  Not planned.
- **L-21** Without Keycloak's user cache, for example with the `stateless` feature, user changes without events reach the other cluster only with the user's next login or refresh, a later event, or a resync; for a user without an active session, this can be much later.
  Resync users that such changes touched, see [User changes without events](#user-changes-without-events).
  Not planned.
- An administrator's **Clear user cache** names no user, so the SPI logs a `WARN` line, and you resync the users changed without an event around that time (`R-SPI-39`).
