# Operations guide

This guide is for operators who upgrade a Keycloak deployment with Switchyard.
It covers one upgrade: `BLUE` runs the current version, `GREEN` the new one on a clone of `BLUE`'s database, and the proxy in front of both switches traffic between them and back.
To try the procedure on your machine first, use the [developer sandbox](sandbox.md); its helper scripts make the same calls as the commands below.
The [architecture guide](architecture.md) explains how Switchyard works inside Keycloak and the proxy.

Switchyard aims at minor and major upgrades of Keycloak.
It supports upgrades from Keycloak 26.6 to 26.8, and from one 26.8 patch release to a later one, each with the rollback to the version you started from.
Between patch releases, Keycloak's own rolling update may already be enough: when `kc.sh update-compatibility check` allows a rolling update and you need no rollback with the sessions kept, you don't need Switchyard.

## Supported versions

Each Switchyard release supports upgrades between these Keycloak versions, with the rollback to the version you started from; its release notes list them too.

| Switchyard | Keycloak |
|---|---|
| 0.1 | 26.6, 26.7 and 26.8 |

CI tests these upgrade paths on every change, from the version `BLUE` runs to the version `GREEN` runs:

- 26.6.4 to 26.8.2, the default path of the tests;
- 26.6.4 to 26.7.5;
- 26.7.5 to 26.8.2;
- 26.8.0 to 26.8.2.

Both clusters run the same Switchyard version; to change it, see [Upgrade Switchyard](#upgrade-switchyard).

## Download

Each [release](https://github.com/ahus1/switchyard/releases) holds:

- the Switchyard extension, `switchyard-spi-<version>.jar`, for Keycloak's `providers` directory;
- the proxy as a single file, `switchyard-proxy-<version>-runner.jar`, which you start with Java 21 or later, for example `SWITCHYARD_SECRET=… java -jar switchyard-proxy-<version>-runner.jar`, with the [options](#the-proxy) as environment variables;
- `switchyard-<version>.zip` with both JARs, a short README, the licence and the licences of the libraries the JARs bundle;
- a CycloneDX SBOM, `.cdx.json`, for each JAR and the ZIP, and a SHA-256 checksum, `.sha256`, for each file.

While the repository is private, a release is visible to the preview users who have read access to it.
The pre-release [`nightly`](https://github.com/ahus1/switchyard/releases/tag/nightly) holds the same files built from the latest commit on `main` that passed CI; use it to check whether a bug is fixed, not in production.

Download the files with their checksums into one directory, and verify them before you install them:

```shell
sha256sum -c *.sha256
```

To build Switchyard from source, see the [contributing guide](../CONTRIBUTING.md#build-from-source).

### The container image

The proxy is also a container image, `quay.io/ahus1/switchyard`, public also while the repository is private, for `amd64` and `arm64`:

- `<version>`, such as `0.1.0`, the latest build of that release; it moves when a respin rebuilds the release on a newer base image;
- `<version>-<n>`, the `n`-th respin of that release, which never moves;
- `latest`, the highest release;
- `nightly`, the snapshot of the pre-release `nightly`.

The image runs the proxy JAR of the release on the Red Hat Hardened Image `registry.access.redhat.com/hi/openjdk:21-runtime`, as the user `65532`.
Its labels name the commit, the version and the digest of the base image it was built on.
Mount a persistent volume, writable by that user, at the [state directory](#the-state-file) `/home/build/data`, and set the options as environment variables:

```shell
docker run -d --name switchyard-proxy -p 8080:8080 -p 9000:9000 \
  -v switchyard-state:/home/build/data \
  -e SWITCHYARD_SECRET=… -e SWITCHYARD_CLUSTERS_BLUE_URL=… \
  -e SWITCHYARD_CLUSTERS_GREEN_URL=… \
  quay.io/ahus1/switchyard:<version>
```

A named volume takes the owner of the image's directory; a directory on the host must belong to the user `65532`.

## Deployment

```mermaid
flowchart LR
    clients["Browsers and applications"] --> lb["Load balancer<br/>(optional, a trusted proxy)"]
    lb -- "HTTPS" --> proxyPublic
    operator["Operator"] -- "status, cutover, capture" --> proxyManagement

    subgraph internal["Internal network"]
        subgraph proxy["Switchyard proxy, one instance"]
            proxyPublic["public port 8080"]
            proxyManagement["management port 9000<br/>/q/switchyard/…"]
            delivery["delivery"]
        end
        subgraph blue["BLUE cluster"]
            blueNodes["Keycloak nodes with the extension<br/>8080 public, 9000 management"]
            blueDb[("BLUE database")]
            blueNodes --- blueDb
        end
        subgraph green["GREEN cluster"]
            greenNodes["Keycloak nodes with the extension<br/>8080 public, 9000 management"]
            greenDb[("GREEN database, a clone of BLUE's")]
            greenNodes --- greenDb
        end
    end

    proxyPublic -- "traffic" --> blueNodes
    proxyPublic -- "traffic" --> greenNodes
    blueNodes -- "batches" --> proxyManagement
    greenNodes -- "batches" --> proxyManagement
    delivery -- "apply and capture report<br/>on the cluster's URL" --> blueNodes
    delivery -- "apply and capture report<br/>on the cluster's URL" --> greenNodes
    blueNodes -. "no cluster traffic" .- greenNodes
```

- Users, applications, administrators and the admin console reach Keycloak only through the proxy's public port.
- Each Keycloak node sends its changes to the proxy's management port, and the proxy applies them on the other cluster through that cluster's public URL, at `/realms/{realm}/switchyard/apply`.
- The proxy reads each cluster's capture report at `/realms/master/switchyard/capture` on the cluster's URL, and delivers to a cluster and switches to it only while the report answers `200`.
  Keycloak serves it only after startup and migration, and a wrong secret (`401`) or a cluster without the extension (`404`) shows as not ready.
  Make each cluster's URL a load balancer that routes only to ready nodes.
- Calls between the components carry the shared secret as a bearer token; use TLS for all of them, see [Protect the replicated data](#protect-the-replicated-data).
- `BLUE` and `GREEN` are separate Keycloak clusters, each with its own database and Infinispan; block the cluster traffic between them.
- The proxy runs as one instance while Switchyard records; it keeps its queue in memory, <!-- L-4 --> and its mode and the capture state in a [state file](#the-state-file).
  While Switchyard sleeps, you can run several instances, see [Replace the proxy](#replace-the-proxy).
- For a multi-site deployment, each of `BLUE` and `GREEN` spans the sites, and the proxy sits outside both sites, in front of them.
- Switchyard sleeps until you wake it: a cluster captures and sends changes only while it records, see [Sleeping and recording](#sleeping-and-recording).

## Components and options

### The Switchyard extension in Keycloak

Both clusters run the Switchyard extension, the provider JAR `switchyard-spi`, in Keycloak's `providers` directory, with these options:

| Option | Value |
|---|---|
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN`, the name of this cluster. |
| `--spi-events-listener--switchyard--ingestion-url` | The proxy's ingestion endpoint, `http://<proxy>:9000/q/switchyard/events`. |
| `--spi-events-listener--switchyard--secret` | The shared secret, the same as the proxy's. |
| `--spi-events-listener--switchyard--encryption-key` | The [encryption key](#the-encryption-key), a base64-encoded 256-bit key, the same on both clusters and unknown to the proxy. |
| `--spi-events-listener--switchyard--dispatch-timeout` | How long a Keycloak request waits after its commit for the lock of the [race guard](#the-race-guard), and then for the proxy; default `300ms`. |
| `--spi-events-listener--switchyard--resync-max-entries` | The maximum number of users, sessions, revoked tokens and stored events in one resync request; default `100`. |
| `--spi-events-listener--switchyard--default-capture-state` | `SLEEPING` (default) or `RECORDING`, the [capture state](#sleeping-and-recording) of a new installation until you set one through the proxy. |
| `--spi-events-listener--switchyard--capture-refresh-interval` | How often each node checks the capture state again, in case it missed a change; default `60s`. |

As environment variables, the options are `KC_SPI_EVENTS_LISTENER__SWITCHYARD__CLUSTER` and so on.
Without the cluster, the URL or the secret, the extension logs one `WARN` at startup, captures nothing and rejects every apply request.
Without a valid encryption key, it logs one `ERROR` that names the option, and does the same.

The event listener `switchyard` is global: it captures the changes of every realm, including `master`, as soon as the extension is configured, so you don't enable it per realm.
Don't add it to a realm's event listeners; Keycloak rejects a realm's events configuration that names a global listener.
Keycloak's `--proxy-headers forwarded` option makes Keycloak read the client address from the `Forwarded` header that the proxy sends.

The extension also wraps five Keycloak providers to see every change to users, single-use records and revoked tokens, also those without events, and the events that Keycloak stores: the single-use store, the store of revoked tokens (from Keycloak 26.7), the user provider, the user federated storage and the event store.
Keycloak selects the wrappers by default, also with the `stateless` feature.
Don't select a provider for these SPIs with `--spi-single-use-object--provider`, `--spi-revoked-token--provider`, `--spi-user--provider`, `--spi-user-federated-storage--provider` or `--spi-events-store--provider`: Keycloak then bypasses the wrapper, and the extension logs at startup:

```text
WARN  [org.keycloak.switchyard.spi.Wrapping] (main) Keycloak uses the SingleUseObjectProvider provider '…' instead of 'switchyard', so the SPI does not see its writes; do not select a provider for this SPI
```

Options of the wrapped providers themselves, such as `--spi-single-use-object--infinispan--…` or `--spi-events-store--jpa--…`, keep working, because the wrapper only delegates.
A custom user provider, user federated storage or event store is wrapped as well, as long as its factory has the highest order of its SPI after the wrapper's, as the wrapper delegates to that one.

### The proxy

The proxy is a Quarkus application; each option is a property or an environment variable:

| Property | Environment variable | Value |
|---|---|---|
| `switchyard.secret` | `SWITCHYARD_SECRET` | The shared secret; the proxy does not start without it. |
| `switchyard.clusters.blue.url` | `SWITCHYARD_CLUSTERS_BLUE_URL` | `BLUE`'s public base URL, for example `http://kc-blue:8080`. |
| `switchyard.clusters.green.url` | `SWITCHYARD_CLUSTERS_GREEN_URL` | `GREEN`'s public base URL. |
| `switchyard.initial-mode` | `SWITCHYARD_INITIAL_MODE` | The mode after a start; default `BLUE`. |
| `switchyard.forward-timeout` | `SWITCHYARD_FORWARD_TIMEOUT` | How long the proxy tries to apply a batch on the peer before it answers the extension; default `200ms`, shorter than the extension's dispatch timeout. |
| `switchyard.delivery.concurrency` | `SWITCHYARD_DELIVERY_CONCURRENCY` | Concurrent deliveries per target; default `8`. |
| `switchyard.delivery.request-timeout` | `SWITCHYARD_DELIVERY_REQUEST_TIMEOUT` | How long one delivery of a queued batch may take before the proxy retries it; default `30s`. |
| `switchyard.delivery.initial-backoff` | `SWITCHYARD_DELIVERY_INITIAL_BACKOFF` | The wait before the first retry of a batch whose delivery failed with an error, a timeout or a status other than `204` and `422`; it doubles with each attempt; default `100ms`. A rejected batch, with `422`, is not retried. |
| `switchyard.delivery.max-backoff` | `SWITCHYARD_DELIVERY_MAX_BACKOFF` | The longest wait between two retries of a batch; default `10s`. Until the batch applies, later batches of the same users and sessions wait too. |
| `switchyard.token-body-limit` | `SWITCHYARD_TOKEN_BODY_LIMIT` | The largest token request body the proxy reads to route a code, and while draining the largest token, revocation, introspection or logout request body it reads to [hold](#the-hold) a request; default `64K`. |
| `switchyard.hold.timeout` | `SWITCHYARD_HOLD_TIMEOUT` | How long the proxy holds a request while draining and a queued batch names its user or session, see [The hold](#the-hold); default `2s`. |
| `switchyard.hold.max-requests` | `SWITCHYARD_HOLD_MAX_REQUESTS` | The most requests held per target; further requests are forwarded without a hold; default `1000`. |
| `switchyard.trusted-proxies` | `SWITCHYARD_TRUSTED_PROXIES` | Upstream proxies whose forwarding headers name the client; none by default. |
| `switchyard.trusted-proxy-headers` | `SWITCHYARD_TRUSTED_PROXY_HEADERS` | `forwarded` (default) or `xforwarded`. |
| `switchyard.queue.max-size` | `SWITCHYARD_QUEUE_MAX_SIZE` | The largest size of the batches queued for one cluster, as their JSON bytes; default `64M`. A full queue rejects further batches, see [Failed dispatches and resync](#failed-dispatches-and-resync). |
| `switchyard.state.directory` | `SWITCHYARD_STATE_DIRECTORY` | The directory of the [state file](#the-state-file), relative to the working directory; default `data`. |
| `switchyard.state.enabled` | `SWITCHYARD_STATE_ENABLED` | Whether the proxy keeps its mode and capture state in the state file; default `true`, and `false` in the Quarkus `dev` and `test` profiles. |
| `quarkus.http.port` | `QUARKUS_HTTP_PORT` | The public port; default `8080`. |
| `quarkus.management.port` | `QUARKUS_MANAGEMENT_PORT` | The management port; default `9000`. |

The public port serves all traffic to Keycloak, except the extension's own paths: the proxy answers `404` for `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them, without contacting a cluster, in every form Keycloak resolves to them, such as percent-encoded characters, dot segments, repeated slashes and path parameters.
A path that does not decode as UTF-8 percent-encoding gets `400`.
The management port serves the ingestion endpoint for the extension and the status, cutover, capture and purge endpoints for you; each call needs the shared secret as a bearer token.
Open the management URL in a browser to see a read-only Switchyard page with the mode, the desired capture state and, for each cluster, its URLs, its readiness, its capture state and its pending batches; it needs no secret and has no controls.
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

- Start `GREEN` from a database clone of `BLUE` taken after every `BLUE` node records, see [Wake before an upgrade](#wake-before-an-upgrade).
- Don't rotate, add or reprioritize realm keys; the clone shares them, so tokens from one cluster are valid on the other.
- Give both clusters the same public hostname (`--hostname`), so the token issuer and the cookies are the same.
- Give both clusters the same user federation backends, for example the same LDAP directory, and keep them reachable from both; a user of a user federation is the same user on both clusters only if both see the same entry.
- Run periodic LDAP and user federation syncs only on the active cluster.
- Freeze structural changes: realm settings, clients, client scopes, protocol mappers, roles, groups, organizations (their settings, domains, identity provider links and groups), identity providers, authentication flows and keys.
  Switchyard replicates users, their memberships and their sessions, not the realm configuration.
- Don't use **Remove imported users** or **Unlink users** of a user federation; they change users in bulk, without naming them.
- Send all traffic through the proxy: browsers, applications on the back channel (token, introspection, userinfo, logout), the admin REST API and the admin console.
- Give each cluster a URL that is a load balancer routing only to ready nodes; the proxy delivers to a cluster and switches to it only while the extension's capture report on that URL answers `200`.
- Keep the proxy's management port and the Keycloak instances on the internal network.
- Use TLS between the components, see [Protect the replicated data](#protect-the-replicated-data).
- Keep `BLUE` and `GREEN` in separate Keycloak clusters: block the cluster traffic between them with network policies, and clean the clone as step 2 of the cutover describes.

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
TLS protects these and the shared secret.
Configure TLS for every call between the components:

- The extension: set `--spi-events-listener--switchyard--ingestion-url` to an `https` URL, and add the CA certificate of the proxy's management port to Keycloak's `--truststore-paths`, which the extension uses.
- The proxy's management port: set `quarkus.management.ssl.certificate.files` and `quarkus.management.ssl.certificate.key-files`.
  Your own calls to the status and cutover endpoints then use `https` as well.
- The proxy's calls to the clusters: set the cluster URLs and management URLs to `https` URLs, and give the proxy a trust store with the clusters' CA certificate through `JAVA_OPTS`, for example `-Djavax.net.ssl.trustStore=/opt/truststore.p12 -Djavax.net.ssl.trustStorePassword=…`.

Switchyard's tests and the sandbox use plain HTTP; TLS between the components is not tested yet.

### The encryption key

The extension encrypts the body of each change with AES-256-GCM under a key that both clusters share and the proxy never sees.
The proxy stores and forwards the encrypted bodies as it receives them, and the other cluster decrypts them before it applies anything.
An altered body, or a change moved to another batch or realm, fails to decrypt there, and the other cluster applies none of the batch.

Generate a key, for example with `openssl rand -base64 32`, and give the same key to every node of both clusters as `--spi-events-listener--switchyard--encryption-key`, or as `KC_SPI_EVENTS_LISTENER__SWITCHYARD__ENCRYPTION_KEY`.
Keep it like the shared secret, in your secret store; Switchyard writes it nowhere, not to the database, the logs or the status.
Each batch names its key by a key ID, the first 16 hex characters of an HMAC-SHA256 of the text `switchyard-key-id` with the key, which reveals nothing about the key:

```shell
printf %s switchyard-key-id | openssl dgst -sha256 -mac HMAC -macopt hexkey:$(printf %s "$KEY" | base64 -d | od -An -tx1 | tr -d ' \n') | sed 's/.* //' | cut -c1-16
```

If the clusters have different keys, every batch fails on the other cluster.
The proxy counts them as failed in the status and logs `Cluster … rejected batch …` with the reason, and the other cluster logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.ApplyResource] (executor-thread-1) Rejected batch 6f1c… from BLUE for realm switchyard with keyId 999b9b677e9863fd at item 0: the batch is encrypted with key 999b9b677e9863fd, not with key 2a41c0e8d7b35f60
```

Give both clusters the same key, restart the nodes with the wrong one, and resync the users and sessions of the failed batches, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.
A rejection at an item other than the key check, for example `the item's type or clear fields do not match its body`, means that something between the clusters changed the batch.

Rotate the key between upgrades, while Switchyard sleeps and the status shows no pending batches, because a cluster accepts only batches of its own key:

1. [Put Switchyard to sleep](#sleep-after-an-upgrade) and wait until the status shows no pending batches.
2. Configure the new key on every node of every running cluster, and restart the nodes.
3. Wake Switchyard for the next upgrade as usual.

## Recommendations

### Keep online sessions in the database

Keycloak 26 stores online user sessions in its database by default (the `persistent-user-sessions` feature).
Keep it that way during the migration window.
With sessions only in memory, an administrator's removal of a single session and its resync request don't name the session's user, so the removal can reach the other cluster before that user's earlier changes, and the [race guard](#the-race-guard) does not protect the session.

### Refresh token rotation

Refresh token rotation (**Revoke Refresh Token** in the realm's token settings) can stay on.
Switchyard copies its state with the session to the other cluster, so it behaves as on a single cluster.
If an update is lost, the other cluster accepts the previous refresh token once more until the next refresh of that client session reaches it, or until you resync the session.

### Size the queue

The proxy queues the changes for `GREEN` from the moment you clone `BLUE`'s database until `GREEN` is ready and has caught up, so the queue must hold at least the changes made while you clone the database and start `GREEN`.
A full queue rejects further changes, which you then resync (see [Failed dispatches and resync](#failed-dispatches-and-resync)).

`switchyard.queue.max-size` counts the JSON size of the queued changes.
One MB of queue holds about:

| Change | Size | Per MB |
|---|---|---|
| Login (two batches: login and code exchange) | 4.0 KB | 250 logins |
| Token refresh | 2.0 KB | 500 refreshes |
| Logout | 0.7 KB | 1,400 logouts |
| Change to a user, such as a new password | 1.9 KB | 520 changes |

These sizes come from a session with one client and a user with a password and two realm roles.
Logins and refreshes carry only the session; a change to the user adds a batch with the user.
Attributes, more credentials, groups, client roles and sessions with several clients make the batches larger, so plan with a margin, for example half these numbers.

To estimate the time the queue can bridge, divide the limit by the rate of changes.
For example, 10 logins and 100 refreshes per second need 10 × 4.0 KB + 100 × 2.0 KB = 240 KB per second, so the default `64M` lasts about 4 minutes, or 2 minutes with the margin.
If your clone takes longer, raise the limit.

Single-use records and revoked tokens add small batches, for example for a device authorization, a used action token or a revoked token.
The proxy keeps the queued batches as Java objects with the encrypted bodies as bytes, which take about as much memory as their JSON plus the overhead of the objects, so give the proxy a heap well above the limit.

## Sleeping and recording

Switchyard can stay installed between upgrades.
While it sleeps, the extension captures nothing, sends no batches and takes no lock, so it adds no overhead; it still applies the batches it receives.
While it records, it captures every change and sends it to the proxy, as the rest of this guide describes.
A proxy that stays in place can run as several instances while Switchyard sleeps, so it adds no single point of failure between upgrades; see [Replace the proxy](#replace-the-proxy).

You set one capture state for both clusters through the proxy.
Every running node follows it within seconds, and at the latest within the capture refresh interval.
A cluster keeps its capture state across restarts, and a cluster started on a clone of another cluster's database starts in that cluster's capture state, so it records from its first request if the other cluster recorded.
A new installation sleeps, unless you set `--spi-events-listener--switchyard--default-capture-state` to `RECORDING`.

The commands below use the variables `MANAGEMENT_URL` and `SWITCHYARD_SECRET` of [Cutover](#cutover).

Set the capture state:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"state":"RECORDING"}' "$MANAGEMENT_URL/q/switchyard/capture"
```

The proxy writes the state to its [state file](#the-state-file), sends it to both clusters, and answers `200` with what each cluster reports.
A cluster that is not running gets the state when it starts, because the proxy keeps sending it until the cluster confirms it.
The proxy answers `409` while the mode is draining, and `503` if it cannot write its state file, in which case nothing changes.
The [status](#cutover) shows the desired capture state as `capture`, and for each cluster what it reports, under `targets.<cluster>.capture`: whether it is `reachable`, and only while it answers, its `state`, whether the cluster has `stored` a capture state or still uses its default, how long ago it was set in `ageMillis`, and the cluster's `refreshIntervalMillis`.
Each node logs `Switchyard on this node of BLUE is now RECORDING` when its state changes.

### Install asleep

1. Install and configure the extension on every node of the running cluster, here `BLUE`, and restart its nodes one at a time, as for any rolling update; Keycloak loads providers only at startup.
   The nodes sleep, as on every new installation.
2. Start the proxy with a [state file](#the-state-file) on a persistent volume, in mode `BLUE`, and point your load balancer at it instead of at `BLUE`'s nodes.
   The load balancer stays in front, so clients keep their address, and the proxy forwards each request to `BLUE` as before.

Neither step interrupts users.

The proxy can now stay in place; `GREEN` does not exist yet, so its status shows it as not ready and unreachable.

Only the proxy blocks the extension's paths on the public port.
If Keycloak with the extension is reachable without the proxy, for example after you remove the proxy between upgrades or while you install the extension before you add the proxy, block `/realms/*/switchyard` and `/admin/realms/*/switchyard` and everything below them in your own load balancer or reverse proxy in front of Keycloak, matching the path after percent-decoding and normalization, and expose Keycloak only through it.

### Wake before an upgrade

1. Set the capture state `RECORDING` while only the current cluster, here `BLUE`, runs.
2. Wait until the status shows `BLUE`'s capture `state` as `RECORDING` with an `ageMillis` larger than its `refreshIntervalMillis`.
   By then, every healthy node of `BLUE` records, also one that missed the change.
   The wait also lets requests and background tasks that started while `BLUE` slept finish, because a node captures only the changes it makes while it records.
   Don't run long tasks, such as a large partial import or a user federation sync, while you wake Switchyard, or wait until they finish before you clone.
3. Clone `BLUE`'s database and start `GREEN` on it, as step 2 of the [cutover procedure](#cutover) describes.
   `GREEN` starts in `BLUE`'s capture state and records from its first request.
   The batches that the proxy queued for `GREEN` since you woke Switchyard bring `GREEN` up to date with the changes the clone does not hold, so don't purge them.

The proxy refuses a switch to a draining mode while either cluster does not report `RECORDING`.

### Sleep after an upgrade

1. When you no longer need a rollback, set the capture state `SLEEPING` while the mode is steady, here `GREEN`.
2. Stop `BLUE`, and wait until the status shows it as not ready.
3. [Purge](#purge-the-queue-of-a-cluster-that-will-not-return) the batches still queued for `BLUE`.

Until the next upgrade starts a cluster named `BLUE`, the status shows it as not ready and unreachable, and the proxy keeps trying to send it the capture state, which does no harm.

For the next upgrade, the roles swap: `GREEN` runs the current version, and the new version starts as `BLUE` on a clone of `GREEN`'s database.
The clone starts in `GREEN`'s capture state, so it records as soon as `GREEN` does.

### Upgrade Switchyard

Both clusters run the same Switchyard version, so upgrade Switchyard only while it sleeps, between two Keycloak upgrades, and never while it records.
Read the section Upgrading in the release notes of each release you skip first.

1. Check that the status shows both the desired capture state and every running cluster as `SLEEPING`, with no pending or in-flight batches.
2. Replace the extension JAR in the `providers` directory of every node of the running cluster, and restart its nodes one at a time, as when you [installed it](#install-asleep); Keycloak loads providers only at startup.
   A sleeping node captures and sends nothing, so nodes with the old and the new version can run side by side during the restart.
3. Replace the proxy with the new version on the same state volume, as [Replace the proxy](#replace-the-proxy) describes.

The next Keycloak upgrade then installs the new extension version on the new cluster too.

### Purge the queue of a cluster that will not return

The proxy never discards queued batches by itself, not when Switchyard sleeps and not while their cluster is gone.
Batches left for a cluster that you stopped would reach the next cluster you start under that name, and overwrite its newer state with an older one.
Purge them before you start a new cluster under that name:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" -H 'Content-Type: application/json' \
  --data '{"target":"BLUE"}' "$MANAGEMENT_URL/q/switchyard/queue/purge"
```

The proxy removes every batch queued for that cluster that is not being delivered, logs a `WARN` line with their number and `seqId` range, and answers with the same.
It answers `409` while the mode is draining, for the cluster that the mode routes to, and for a cluster that is ready, so stop the cluster first and wait until the status shows it as not ready.
The purge is an escape hatch, for example when the queue of a stopped cluster fills up before you start cloning its successor.
The proxy cannot tell a cluster that is down for good from one that is starting or briefly not ready, so purge only the queue of a cluster that you will replace with a fresh clone.

### The state file

The proxy keeps its mode and the desired capture state in `switchyard-state.json` in `switchyard.state.directory`, `data` relative to its working directory by default.
The file holds a format version, the mode, the capture state, and the time and source of the last change; it holds no queue, no `seqId` and no secret.
The directory holds only this file and its temporary file, so mount it from a persistent volume, writable by the proxy's user only.

- The proxy writes the file before it acts on a cutover or a capture change; if it cannot, it logs a `WARN`, keeps its state, and answers the request with `503` and the cause.
- At startup, the proxy creates the directory if needed, and refuses to start with an `ERROR` if it cannot write there, or if the file cannot be read or has an unknown format version.
- Without a file, as on the first start, the proxy starts in `switchyard.initial-mode`, and takes the capture state from what the clusters report: `RECORDING` if any cluster records.
- The Quarkus `dev` and `test` profiles keep the state only in memory, unless `switchyard.state.enabled` is set to `true`.

### Replace the proxy

Replace or restart the proxy only while Switchyard sleeps and the status shows no pending batches, because the queue is in memory. <!-- L-4 -->
Start the new proxy with the same state volume: it takes the mode and the capture state from the file.

While Switchyard sleeps, you can run several proxy instances, for example one per site or behind a load balancer, because a sleeping proxy holds no queue and only routes to the active cluster.
Give all instances the same mode and capture state, for example from a copy of the same state file.
Before you wake Switchyard, scale down to one instance, and keep one until both clusters sleep again with no pending batches: each instance tells the clusters its own capture state, so a second, sleeping instance would put a woken cluster back to sleep.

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

It shows the proxy's version (`proxyVersion`), the mode, the desired capture state and, for each cluster, whether it is ready, its capture state, its pending, in-flight, delivered, failed and rejected batches, and its Keycloak version.
It also counts, for each cluster, the items that a logout superseded (`droppedItems`) and the logouts sent back to the cluster they came from (`echoedLogouts`), see [Sign-outs while draining](#sign-outs-while-draining), and the requests that [the hold](#the-hold) delayed (`held`), that it forwarded after the hold timeout (`holdTimeouts`), and that it forwarded without a hold because the limit was reached (`holdOverflows`).

The management interface also serves a status page at `/`, which needs no secret and refreshes itself.
It shows the mode, the desired capture state and, for each cluster, whether it is ready, its capture state, its pending batches and a verdict:
`OK`, `Attention` for pending batches or a capture state that differs from the desired one, or `Problem` for a cluster that is not ready while it is needed, or for batches it could not apply.
The page names no causes, IDs or versions; the status JSON and the proxy's log do.

Request a mode:

```shell
curl -sS --fail-with-body -X POST -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/cutover?mode=DRAINING_TO_GREEN"
```

The proxy answers `200` with the new mode, `401` for a wrong secret, `409` with the reason when it refuses, and `503` if it cannot write its [state file](#the-state-file).
It refuses a transition it doesn't allow, one that would send regular traffic to a cluster that is not ready or has pending batches, and a switch to a draining mode while either cluster does not report `RECORDING`.

The procedure:

1. [Install Switchyard](#install-asleep) if it is not in place yet, and [wake it](#wake-before-an-upgrade): set the capture state `RECORDING` and wait one capture refresh interval.
2. Clone `BLUE`'s database and start `GREEN`, the new version, on the clone, with the extension and the cluster name `GREEN`.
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
8. When you no longer need the rollback, [put Switchyard to sleep](#sleep-after-an-upgrade), stop the old cluster, wait until the status shows it as not ready, and purge its queue.
   Leave the proxy in place for the next upgrade, or remove it from the traffic path.

Sessions, tokens and cookies stay valid across each switch, because both clusters share the keys, the hostname and the replicated sessions.

The proxy keeps the mode in its [state file](#the-state-file) and the queue in memory.
After a restart, it keeps its mode, but its queue is empty: a restart loses the batches still queued or being delivered.
On a graceful stop, the proxy logs a `WARN` line for each of them, in the form of the extension's failed-dispatch line, so resync them as the next section describes.
A crash or a forced kill logs nothing.
While `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone, as in steps 2 and 3 of the procedure.
While `GREEN` is active, Keycloak cannot downgrade a database, so resync the users who changed since the last time the status showed no pending batches.

### The hold

While the proxy is draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy then holds the request until no batch queued for that cluster names the request's user or session, and forwards it.
This covers browser requests with a Keycloak SSO cookie, and requests to the token, revocation, introspection and logout endpoints with a refresh token, token or ID token hint.

- `switchyard.hold.timeout` bounds each hold; after it, the proxy forwards the request anyway, which may then fail as if the session did not exist.
- `switchyard.hold.max-requests` bounds the requests held at once per target; further requests are forwarded at once.
- Requests that name neither a user nor a session, such as a device poll or a CIBA poll, and form bodies larger than `switchyard.token-body-limit`, are not held.
- In `BLUE` and `GREEN`, the proxy holds nothing.

A hold adds at most the hold timeout to a request.
Raise the timeout if the status shows `holdTimeouts`, for example while the drained-to cluster applies slowly; raise the limit if it shows `holdOverflows`.

### Protocol steps while draining

While draining, the proxy sends a login that started on the drained-from cluster back to it, by the marker on the `AUTH_SESSION_ID` cookie or on the authorization code.
Every other step goes to the drained-to cluster, where it works because Switchyard replicated the state it needs:

| Step | Routed by | Works on the drained-to cluster because |
|---|---|---|
| Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker | routed to where it started |
| Authorization code redemption | code marker | routed to where it started |
| Refresh, revocation, introspection, user info, logout | mode | sessions are replicated |
| Device authorization: verification and polling | mode | the device and user code records are replicated |
| CIBA: callback and polling | mode | the request and result records are replicated |
| Pushed authorization request, then authorization | mode | the request record is replicated; the authorization request starts a browser flow on the drained-to cluster |
| SAML artifact resolution | mode | the artifact record and the client session note that holds the response are replicated |
| Action token link from an email | `AUTH_SESSION_ID` marker if the browser has one, otherwise mode | routed to where it started, or the token is signed with the shared keys and its single-use record is replicated; a token bound to a login that only the other cluster has starts a new flow, or fails for an identity provider account link <!-- L-16 --> |

### Sign-outs while draining

A sign-out on one cluster can race with a session update that the other cluster read before the sign-out reached it.
The proxy drops such session updates from the queue (`droppedItems`), and while draining it also sends each sign-out and revoked grant back to the cluster it came from, after every batch for that cluster that names the session or the user (`echoedLogouts`).
A session that the user starts at the same moment as a sign-out of all of the user's sessions, or as a revoked grant, may be signed out as well, as if the sign-out had come a moment later.

## Failed dispatches and resync

After each Keycloak transaction that changed users or sessions, the extension sends the changes to the proxy and waits up to the dispatch timeout.
If that fails, the user's request still succeeds, and the extension logs a `WARN` line with the request body of a resync that covers every user and session of the change:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Dispatch failed for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]: HttpTimeoutException: request timed out; to resync, send {"users":["1b2c…"],"sessions":[]}
```

The extension logs this line also when the proxy rejects the batch because the queue for the other cluster is full (`switchyard.queue.max-size`), with the reason `the proxy responded 503`.
The proxy then logs only when the queue becomes full and when it accepts batches again, and counts the rejected batches as `rejected` in the status; the Keycloak log is the one place to find them.
A full queue usually means the other cluster has not been ready for a long time; resync once its queue drains.

The body names users, sessions, revoked tokens and stored events by ID only, without credentials or other personal data, for example `{"users":["1b2c…"],"sessions":[],"revokedTokens":[{"id":"9a7d…","expiresAt":1794778570466}],"events":[{"id":"4e5f…","time":1794778510466}]}`; admin events are listed as `adminEvents` in the same form.
A resync makes the extension read the current state of these users and sessions and send it to the other cluster.
It sends a user that no longer exists as a removal, and a session that no longer exists as a sign-out.
It sends a revoked token only while the source still has it, and a stored event as stored, only while the source's event store still holds it.
The other cluster stores an event that it already has only once.

The line names single-use records only by the hash of their key and their expiry time, as `SINGLE_USE_PUT <hash> expires <time>` or `SINGLE_USE_REMOVE <hash>`, because a key can be a bearer secret.
A resync cannot send them; <!-- L-17 --> they are short-lived, and a user whose device authorization or pushed request was lost starts it again.

A proxy shutdown logs the batches it discards in the same form, naming the cluster that sent each one:

```text
WARN  [org.keycloak.switchyard.proxy.ShutdownReport] (main) Shutdown discarded queued batch 42 from BLUE for GREEN: batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…]; to resync, send {"users":["1b2c…"],"sessions":[]}
```

A batch that was being delivered may have arrived; resyncing it again does no harm.

The [race guard](#the-race-guard) logs a line in the same form for a batch it sent without the lock; resync it as well.

Send each resync to the URL of the cluster that sent the batch, on the internal network, not through the public port, which answers `404` for the endpoint.
Send them while the mode is the steady mode of that cluster, `BLUE` or `GREEN`, as an administrator with the `manage-users` role of the realm.
The commands need `jq` and the variables `BLUE_URL`, `ADMIN_USERNAME` and `ADMIN_PASSWORD`; set `BLUE_URL` to the base URL of one `BLUE` node, such as `http://kc-blue:8080`.
In the sandbox, `BLUE_URL` is `BLUE_ADMIN_URL` without the trailing `/admin/`, and `dev/.generated/sandbox.env` sets the other two.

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
  "$BLUE_URL/realms/master/protocol/openid-connect/token" | jq -r .access_token)
while read -r realm body; do
  curl -sS --fail-with-body -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    --data "$body" "$BLUE_URL/admin/realms/$realm/switchyard/resync"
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
| `409` | The proxy refused it: the mode is draining, or the active cluster is not the one that sent it; or, with the error `sleeping`, Switchyard sleeps on this node. |
| `502` | The extension could not reach the proxy; try again. |
| `503` | The extension is not configured on this cluster, or, with the error `locked`, the rows of the users or sessions stayed locked for the dispatch timeout; try again. |

A resync sends the current state, so it heals lost changes but would overwrite a newer change on the other cluster.
It also makes the other cluster's sessions match: a user's resync sends all the user's sessions and removes the user's other sessions there, and a session's resync removes the client sessions that this cluster no longer has.
This heals a lost sign-out and a lost consent revocation as well.
That is why the proxy accepts it only in a steady mode and only from the active cluster, where the other cluster cannot have a newer change.
After a switch, the resync from the log of the previous cluster no longer applies: check those users on the now active cluster, correct them there if needed, and the correction replicates as usual.

A `WARN` line that starts with `Capture failed in realm` means the extension could not read the changes at all; it names the realm and the users or sessions, and has no resync body.
Resync those users and sessions with a body you write yourself, for example `{"users":["<user ID>"],"sessions":[{"id":"<session ID>","userId":"<user ID>"}]}`.

Batches that the other cluster rejected as not applicable, for example because a role that the change names doesn't exist there, count as failed in the status, and the proxy logs a `WARN` line `Cluster … rejected batch …` with the reason.
Fix the cause, usually a structural change that broke the freeze or a different [encryption key](#the-encryption-key), and resync the users.

## The race guard

A Keycloak cluster with several nodes can change the same user or session on two nodes at the same moment.
To keep the other cluster from ending up with the older change, the extension sends each batch under a database lock on the batch's users and sessions, the race guard; the [architecture guide](architecture.md#the-race-guard) describes how.
The guard is always on and has no option.

What you may notice:

- A Keycloak request can wait up to about twice the dispatch timeout after its commit, once for the lock and once for the proxy.
- Keycloak's own writes to a locked user or session wait as well, at most for the dispatch timeout.

If the lock stays taken for the whole dispatch timeout, for example during a long write to the same user, the extension reads and sends the batch without it, marks it unguarded, and logs:

```text
WARN  [org.keycloak.switchyard.spi.capture.Dispatcher] (executor-thread-1) Guard timed out for batch 6f1c… of realm switchyard with [USER_UPSERT 1b2c…], sending it unguarded; to resync, send {"users":["1b2c…"],"sessions":[]}
```

Such a batch can overtake an older one and deliver the older state last.
Resync it once the queue has drained, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

For a user of a user federation without import, the guard locks the row that Keycloak keeps for the user's local data.
A batch without any stored row to lock, for example for such a user without local data whose sessions are kept only in memory, is sent without the lock, and logs only at `DEBUG`, with `No stored rows to lock for batch …`.
If two nodes change such a user at the same moment, resync the user.

A batch that holds only single-use records, revoked tokens or stored events needs no lock and is sent right after the commit.

Switchyard's tests run on PostgreSQL only; on MySQL, MariaDB, Oracle and SQL Server, the guard relies on Hibernate's support for row locks on that database.

## Single-use records

Keycloak keeps some short-lived records in its single-use store, outside the user and session data.
Switchyard replicates them, so a step that one cluster started can finish on the other, and a record that one cluster used up cannot be used again on the other:

- device and user codes of the device authorization flow, and their approval;
- CIBA requests and their results;
- pushed authorization requests, whose keys Switchyard translates between Keycloak 26.6 and 26.8;
- SAML artifacts;
- used action tokens, such as a password reset link, used OTP codes, client assertions and DPoP proofs; between Keycloak 26.6 and 26.7 or later, client assertions are the exception; <!-- L-29 -->
- revoked tokens, also with the `stateless` feature, which keeps them in the database instead of the single-use store.

Authorization codes stay on the cluster that issued them, because the proxy routes their redemption there.
The records carry credential material, see [Protect the replicated data](#protect-the-replicated-data); the logs show only the hash of their keys.

## Service accounts

A client's service account gets its tokens with the client credentials grant.
By default, Keycloak stores no session for it, so there is nothing to replicate, and the client gets its next token from whichever cluster serves it.

If the client enables **Use refresh tokens for client credentials grant** in its advanced settings, Keycloak stores the session and issues a refresh token, and the extension replicates the session like a user's.
The refresh token then works on the other cluster after a switch, also before its first refresh.
RFC 6749 advises against refresh tokens for this grant, and Keycloak 26.8 deprecates the setting and logs a warning for each such token request.

## Stored events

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

## User changes

The extension sends a user to the other cluster when Keycloak writes a change to it, with or without a Keycloak event, with or without the user cache, and also with the `stateless` feature.
This covers changes that emit no event, such as a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a changed credential label or position, a periodic user federation sync, and an extension that changes users through Keycloak's API.
A removed user reaches the other cluster as a removal.

A login or a refresh sends only the session, not the user, because the user did not change.
So a user change that the other cluster missed, for example in a batch that a full queue rejected, does not heal with the user's next login; resync the user, as [Failed dispatches and resync](#failed-dispatches-and-resync) describes.

Changes that bypass Keycloak's user API, for example directly in the database, reach the other cluster only with a resync. <!-- L-21 -->
User-managed access (UMA) permissions, the resources that users own and the permissions they share and request, are not sent, because Keycloak keeps them in the authorization store, not with the user. <!-- L-26 -->
Applications change them as they run, so a share that its owner revokes during the migration window still grants access on the other cluster after a switch; realms that rely on UMA keep the window short.
An administrator's **Clear user cache** changes no user, so the extension sends nothing for it.
**Remove imported users** and **Unlink users** of a user federation change users in bulk, so they are frozen, see [Preconditions](#preconditions).

## Users of a user federation without import

A user federation without import, such as LDAP with import off, keeps its users in the federation, and Keycloak keeps no user row for them.
Keycloak stores what the federation does not hold locally: OTP, recovery code and WebAuthn credentials, required actions, role mappings, group memberships, identity provider links, consents, the time of an administrator's sign-out of all sessions, and attributes that the federation's mappers keep in Keycloak.
The extension sends these to the other cluster as for any other user, together with the user's sessions, so a user who set up OTP on one cluster logs in with it on the other, and a removed credential, role or consent holds on both.

The extension reads and writes this data in Keycloak's own storage and never calls the federation for it, so it adds no load to the directory.
What the federation itself stores, such as the password in LDAP, stays in the federation, which both clusters share, see [Preconditions](#preconditions).
When an administrator removes such a user, the other cluster removes the user's local data and sessions, also without calling the federation.

A resync of such a user sends the user's local data and sessions, as for any other user.

## Verifiable credentials

With the OID4VC feature enabled, Keycloak 26.7 and later store verifiable credentials for users, and the credentials issued from them.
The extension sends them with the user, and the other cluster stores them with the same IDs.
A cluster on a Keycloak version that does not store them, for example 26.6 after a rollback, applies the rest of the user and logs:

```text
WARN  [org.keycloak.switchyard.spi.apply.VerifiableCredentialWriter] (executor-thread-1) User 1b2c… has verifiable credentials on the source's Keycloak 26.8.2, which this Keycloak version does not store
```

The cluster on the newer version keeps them, so they are back after the next switch to it. <!-- L-25 -->

## Tracing

With OpenTelemetry tracing enabled in Keycloak and in the proxy, one trace follows each batch from the Keycloak request that changed a user or session, through the proxy's queue, to the apply on the other cluster, and shows the latency each hop adds.
Tracing is off by default.

Enable it in Keycloak on both clusters; `--tracing-enabled` is a build option, so build with it or don't start with `--optimized`:

```shell
bin/kc.sh build --tracing-enabled=true
bin/kc.sh start --optimized --tracing-endpoint=http://otel-collector:4317 --tracing-service-name=keycloak-blue
```

The extension uses Keycloak's tracing and has no option of its own.
Enable it in the proxy with Quarkus' properties:

| Property | Environment variable | Value |
|---|---|---|
| `quarkus.otel.sdk.disabled` | `QUARKUS_OTEL_SDK_DISABLED` | `false` to enable tracing; the proxy sets `true`. |
| `quarkus.otel.exporter.otlp.endpoint` | `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` | The OTLP endpoint of your collector, for example `http://otel-collector:4317`. |
| `quarkus.otel.service.name` | `QUARKUS_OTEL_SERVICE_NAME` | The service name, for example `switchyard-proxy`. |

The other [Quarkus OpenTelemetry options](https://quarkus.io/guides/opentelemetry), such as sampling and TLS to the collector, apply as well.
Sample all traces while you measure: with a ratio below one, each component samples on its own, and a trace can miss a hop.

A trace of a batch has these spans:

| Span | Recorded by | Covers |
|---|---|---|
| `switchyard dispatch` | the extension on the source, as a child of the Keycloak request's span | the race guard's lock, the read of the batch and the call to the proxy, which the Keycloak request waits for after its commit; the guard's retries and timeout are events on it |
| `switchyard ingest` | the proxy | the ingestion, including the immediate delivery when the target is ready |
| `switchyard deliver` | the proxy, one per attempt | the delivery to the target; a later attempt continues the trace of the batch |
| `switchyard apply` | the extension on the target | the apply in Keycloak's transaction |

Each span carries the batch ID (`switchyard.batch.id`), the realm, the source and target cluster, the source's Keycloak version, the item types with their counts, such as `USER_UPSERT=1,SESSION_SYNC=1`, whether the race guard's lock was held, and the outcome; the proxy's spans also carry the `seqId`.
They carry no user ID, session ID, single-use key or credential material.
While draining, the proxy adds the duration and outcome of [the hold](#the-hold) to the span of the public request, as `switchyard.hold.millis` and `switchyard.hold.outcome`.

The [developer sandbox](sandbox.md) runs Jaeger and enables tracing by default.

## What users and operators may notice

These are the open entries of the [known limitations](../.spec/known-limitations.md), with the improvement in Switchyard or Keycloak that would remove each.
The [Keycloak follow-ups](../.spec/keycloak-follow-ups.md) describe the Keycloak improvements.

Delivery and switching:

- One user's changes are applied on the other cluster one at a time, so a user that changes very often, or a slow target, makes batches wait in the queue and arrive later. <!-- L-1 -->
  Inherent in the per-user order.
- The proxy runs as a single instance and keeps the queue in memory; a restart keeps the mode in the [state file](#the-state-file) but loses the queue, and only a graceful stop logs what it lost. <!-- L-4 -->
  After a crash while `BLUE` is active, stop `GREEN`, clone `BLUE`'s database again and start `GREEN` on the new clone; while `GREEN` is active, resync the users who changed since the crash, because Keycloak cannot downgrade a database.
  A planned spill of the queue to files keeps it across a graceful stop, but not a crash; several proxy instances run only while Switchyard sleeps, and you [replace the proxy](#replace-the-proxy) only then.
- A node that misses a capture change, for example because its database is unreachable, keeps its previous capture state until it can check again. <!-- L-23 -->
  Waiting one capture refresh interval before cloning covers a missed change, not a longer outage, so clone a cluster's database only while all its nodes are healthy.
  Accepted; not planned.
- One shared secret guards all Switchyard endpoints in both directions; whoever holds it can switch the traffic, put Switchyard to sleep and purge a queue. <!-- L-15 -->
  The [encryption key](#the-encryption-key) keeps a holder of the secret alone from reading or forging changes.
  Changing the secret needs a restart of the proxy and of every Keycloak node.
  Accepted; not planned.
- While draining, a request that names neither a user nor a session, such as a device poll or a CIBA poll, is not held, so during a backlog it can reach a cluster before the change it depends on and fail. <!-- L-19 -->
  The user starts the step again.
  Not planned.

Logins and email links:

- While draining, an email link of a login in progress, such as a password reset or an email verification, reaches the cluster where the login started only if the browser still carries that cluster's marker. <!-- L-16 -->
  Otherwise, the link starts a fresh flow on the other cluster, and the user logs in again; an identity provider account link confirmed by email fails, and the user starts the login with the identity provider again.
  Not planned.

Single-use records:

- Single-use records of a batch that could not be delivered are not resynced, because the logs show only the hash of their keys. <!-- L-17 -->
  Until such a record expires, the other cluster accepts its token, code or proof once more, or lacks a device authorization or pushed request that it held.
  Not planned.
- Between Keycloak 26.6 and 26.7 or later, a signed client assertion or JWT authorization grant used on one cluster is accepted once more on the other until it expires, because the two versions store its token ID under different keys. <!-- L-29 -->

Users:

- A cluster on a Keycloak version that does not store verifiable credentials, for example 26.6 after a rollback, does not store those it receives, so users cannot use them there until the next switch to the newer version, see [Verifiable credentials](#verifiable-credentials). <!-- L-25 -->
  Accepted.
- After a switch between different Keycloak versions, an Admin Console or Account Console that is open in a browser can show an error, because the other version's console may not accept what the open page loaded; for example, a security fix in Keycloak may make the admin API refuse the open page's tokens. <!-- L-30 -->
  The administrator or user reloads the page and stays logged in; applications are not affected.
  Accepted.
- User-managed access (UMA) permissions, such as a resource a user owns and the permissions the user shares, stay on the cluster where they were made, see [User changes](#user-changes). <!-- L-26 -->
  A share that the owner revokes on one cluster still grants access on the other after a switch.
  Replicating them is planned.
- Switchyard does not enforce the freeze on structural changes, see [Preconditions](#preconditions); an edit on one cluster, such as a disabled client or a rotated client secret, does not reach the other. <!-- L-27 -->
  A proxy that refuses such edits through the admin API and dynamic client registration while Switchyard records is planned.
- Switchyard does not replicate the state of Keycloak's workflows, and their scheduled steps run on both clusters: a step that is due, such as an email or disabling an inactive user, may run twice or, after a switch, not at all. <!-- L-28 -->
  Workflows that an event starts run once, on the serving cluster; avoid scheduled workflow steps during the migration window.

Changes that need a resync:

- A resync overwrites a newer change on the other cluster; the proxy's checks prevent that case, see above. <!-- L-6 -->
- Changes to users that bypass Keycloak's user API, for example directly in the database, reach the other cluster only with a resync, see [User changes](#user-changes). <!-- L-21 -->
  Accepted.
