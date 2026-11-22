# Switchyard Compose example

<!-- R-CMP-1, R-CMP-2, R-CMP-3, D-160, D-165, D-166 -->

This example is for administrators who want to try an upgrade and a rollback by hand before they install Switchyard, and who want a starting point for their own deployment.
It runs a minimal deployment of Switchyard with Docker Compose or Podman Compose, with TLS everywhere:

- one PostgreSQL server with a database for each cluster, `blue` and `green`,
- `BLUE` and `GREEN` Keycloak, one node each, with the Switchyard extension,
- the Switchyard proxy, with TLS on its public port 8443 and on its management port 9000,
- a realm `demo` with one client and one test user, and a minimal theme that shows which cluster serves the account console.

The ports are published on `127.0.0.1` only, and the passwords you type in a browser are fixed: `admin` with the password `admin` for the admin console, and `test` with the password `password` for the realm `demo`.
The shared secret, the encryption key, the client secret and the database password are generated.
Don't expose the example to a network, and don't reuse its settings in production without reading the [operations guide](../../docs/operations.md).

## Quick start

You need Docker Compose v2 or Podman Compose, and nothing else.

1. Download and unpack the ZIP of the latest [release](https://github.com/ahus1/switchyard/releases), which holds this example with the extension and points to the published proxy image of the same release.
   While the repository is private, download it with the GitHub CLI:

   ```shell
   gh release download --repo ahus1/switchyard --pattern 'switchyard-*.zip'
   unzip switchyard-*.zip
   cd switchyard-*/examples/compose
   ```

2. Create the certificates and the secrets, and start the example:

   ```shell
   docker compose run --rm setup
   docker compose up -d
   ```

   The first start builds the images, which takes a few minutes.
   With Podman, use `podman compose` instead of `docker compose`.

3. Open <https://switchyard.localhost:8443/realms/demo/account>, accept the browser's warning for the generated certificate authority, and log in as `test` with the password `password`.
   The logo at the top shows the cluster that serves the page: `BLUE`.

The `setup` service creates a certificate authority, the certificates and the secrets in `.generated/`, which is ignored by Git, and keeps them when you run it again.
`docker compose run --rm setup --force` starts over; run `docker compose down -v` before, because the databases hold the old secrets.

Keycloak needs a minute to start.
Check that both the proxy and `BLUE` are ready:

```shell
. .generated/sandbox.env
curl -sS --cacert "$SANDBOX_CACERT" -H "Authorization: Bearer $SWITCHYARD_SECRET" "$MANAGEMENT_URL/q/switchyard/status"
```

`targets.BLUE.ready` is `true` once Keycloak runs.
The management interface also serves a status page for a browser at `$MANAGEMENT_URL/`, which needs no secret.

Stop the example with `docker compose --profile '*' down`; add `-v` to delete the databases and the proxy's state as well.

## Developer mode

In a checkout, the example builds the extension and the proxy from the checkout, so you can try a change, or a commit that has no release.
It needs Java 21 or later and the same Docker or Podman; the Maven wrapper brings Maven.
The checkout has no `.env` file, so Compose reads `compose.yaml` alone, which builds the Keycloak images with the extension from `switchyard-spi/target/` and the proxy image from `switchyard-proxy/target/image/`.

From the repository root:

```shell
./mvnw -B -pl switchyard-spi,switchyard-proxy -am package -DskipTests
cd examples/compose
docker compose run --rm setup
docker compose up -d
```

After a change, build again and run `docker compose up -d --build`; after a change to `setup/`, run `docker compose run --rm --build setup --force`; to replace only `GREEN`, see [Rebuild GREEN](#rebuild-green).
If the JAR of the extension is missing, the build of the Keycloak images fails with a message that names the Maven command above.
The proxy and the extension always come from the same release or the same commit.

## Choose the versions and the realm

`.env` in this directory, or the environment, sets the variables below; the ZIP's `.env` also sets `COMPOSE_FILE`, which adds `compose.dist.yaml`, so keep that line.

| Variable | Default | Meaning |
|---|---|---|
| `BLUE_VERSION` | `26.6.4` | The Keycloak version of `BLUE`. |
| `GREEN_VERSION` | `26.8.2` | The Keycloak version of `GREEN`. |
| `REALM_FILE` | `realm-demo.json` | The realm that `BLUE` imports, a file in `realm/`. Use your own to rehearse an upgrade with it. |
| `SWITCHYARD_HOST` | `switchyard.localhost` | The public host name; `setup` puts it in the certificate, and both clusters use it as their `--hostname`. Run `setup --force` after you change it. |

The defaults are the default upgrade path of the supported versions, and a check in the repository keeps them equal.
`GREEN` imports no realm, because it starts on a clone of the database of `BLUE`.

To add your own providers, such as a custom authenticator or a user storage provider, copy their JARs to [`providers/`](providers/README.md) and build again.
Both clusters get them.

## What the example sets

### Keycloak

Both clusters are built from `keycloak/Dockerfile`, which copies the extension, the JARs of `providers/` and the theme into the image and runs `kc.sh build`.
The theme sets the logo of the account console to the colour and the name of the cluster, nothing else.

| Option | Value | Must match, and why |
|---|---|---|
| `--hostname` (`KC_HOSTNAME`) | `https://switchyard.localhost:8443` | The same on both clusters, and the proxy's public URL: tokens carry it as their issuer, so a token from one cluster is valid on the other only with the same one. |
| `--proxy-headers` | `forwarded` | The proxy sends a `Forwarded` header, which Keycloak trusts to build its URLs. |
| `--https-certificate-file` and `--https-certificate-key-file` | `kc-blue.pem` and `kc-green.pem`, with their keys | The certificate of each cluster names the host that the proxy calls, `kc-blue` or `kc-green`, and the proxy trusts its authority. |
| `--truststore-paths` | `ca.pem` | The extension calls the proxy's management port over TLS, so Keycloak has to trust the authority that signed the proxy's certificate. |
| `--spi-events-listener--switchyard--cluster` | `BLUE` or `GREEN` | The name of the cluster; the proxy uses it to route batches to the other cluster. |
| `--spi-events-listener--switchyard--ingestion-url` | `https://proxy:9000/q/switchyard/events` | The proxy's URL for the extension, on the management port. The host has to be in the proxy's certificate. |
| `--spi-events-listener--switchyard--secret` | the generated secret | The same as the proxy's `SWITCHYARD_SECRET` and on both clusters, because the calls between the components carry it as a bearer token. |
| `--spi-events-listener--switchyard--encryption-key` | the generated key | The same on both clusters, and unknown to the proxy, which only carries the encrypted bodies. |
| `--db`, `--health-enabled`, `--metrics-enabled` | `postgres`, `true`, `true` | Build options, set in the Dockerfile. |

The [reference](../../docs/reference.md) lists every option of the extension and the proxy.

### The proxy

| Option | Value | Must match, and why |
|---|---|---|
| `SWITCHYARD_SECRET` | the generated secret | The same as the extension's `secret`; a different one makes every call answer `401`. |
| `SWITCHYARD_CLUSTERS_BLUE_URL`, `SWITCHYARD_CLUSTERS_GREEN_URL` | `https://kc-blue:8443`, `https://kc-green:8443` | Each cluster's URL for the proxy, which it uses to forward requests, to read the capture state and to deliver batches. |
| `SWITCHYARD_INITIAL_MODE` | `BLUE` | The mode of a first start; the proxy keeps its mode in a state file on a volume after that. |
| `QUARKUS_HTTP_SSL_CERTIFICATE_FILES` and `…_KEY_FILES` | `proxy.pem` with its key | The certificate of the public port, valid for `switchyard.localhost`, which the browser checks. |
| `QUARKUS_HTTP_INSECURE_REQUESTS` | `disabled` | The proxy answers on HTTPS only. |
| `QUARKUS_MANAGEMENT_SSL_CERTIFICATE_FILES` and `…_KEY_FILES` | `proxy.pem` with its key | The certificate of the management port, valid for `proxy`, the host in the extension's ingestion URL. |
| `JAVA_TOOL_OPTIONS` | `-Djavax.net.ssl.trustStore=/certs/truststore.p12 …` | The trust store of the whole JVM, with the generated authority, so the proxy trusts the certificates of the clusters. |

The proxy's image has no shell and its entry point does not read `JAVA_OPTS`, so the example passes the trust store through `JAVA_TOOL_OPTIONS`, which every JVM reads.

### The secrets, the key and the URLs

`.generated/keycloak.env`, `.generated/proxy.env` and `.generated/postgres.env` hold the generated values under the variable names that each service reads with `env_file`, and each file holds only what its service needs.
The proxy never gets the encryption key: it only queues the encrypted bodies of the batches and cannot read them, so a compromised proxy still does not expose the replicated data.
Only the Keycloak nodes hold the key.
`.generated/sandbox.env` holds the same for the helper scripts of the repository, with the URLs and the path of the authority.

| What | Where |
|---|---|
| The shared secret | `SWITCHYARD_SECRET` in `.generated/sandbox.env` |
| The encryption key, a base64 256-bit key | `ENCRYPTION_KEY` in `.generated/sandbox.env` |
| The client secret of the client `demo-app` | `CLIENT_SECRET` in `.generated/sandbox.env` |
| The public URL, which users and the `--hostname` use | `https://switchyard.localhost:8443` |
| The proxy's management URL, for you: status, capture and cutover | `https://switchyard.localhost:9000` |
| The proxy's URL for the extension | `https://proxy:9000/q/switchyard/events`, inside the Compose network only |
| Each cluster's URL for the proxy | `https://kc-blue:8443` and `https://kc-green:8443`, inside the Compose network only |

### Verify the setup

- The certificate of the management port, and that it chains to the generated authority:

  ```shell
  echo | openssl s_client -connect localhost:9000 -servername switchyard.localhost -CAfile .generated/certs/ca.pem 2>&1 | grep 'Verification'
  ```

  The answer is `Verification: OK`.
- The status JSON, shown in the quick start: for each running cluster `ready` is `true`, `keycloakVersion` is the version you chose, `switchyardVersion` equals `proxyVersion`, and `failed` is `0`.
- The capture report of a cluster, which the proxy reads and which is only reachable inside the network: `targets.<cluster>.capture` in the status JSON shows `reachable`, the `state` and whether it is `stored`.
- A login whose session the other cluster receives, which the walkthrough shows: after the switch, a refresh token from before it still works.

### First-run errors

| What you see | Cause and fix |
|---|---|
| The status shows a cluster `ready: false`, or a switch is refused with a reason that says the capture endpoint answers `401`. | The extension and the proxy have different secrets. Run `setup --force` and `docker compose down -v`, or set the same secret on both. |
| The same, with `capture` not `reachable` and no `401`; or the extension's log shows a failed TLS handshake when it calls the proxy; or the proxy's debug log shows an `SSLHandshakeException`. | A side does not trust the authority that signed the other's certificate: check `JAVA_TOOL_OPTIONS` of the proxy and `--truststore-paths` of Keycloak, and that the certificate names the host in the URL. |
| A batch is `failed` in the status, with `failedBatches` showing a reason the receiving cluster gave with `422`. | The clusters have different encryption keys. The proxy cannot tell, and the receiving cluster cannot decrypt the batch and rejects it. Give both the same key, and resync. |
| The browser shows a warning. | The browser does not know the generated authority. Accept it for this example, or import `.generated/certs/ca.pem` into your browser or your system. |
| `switchyard.localhost` does not resolve. | Most systems resolve `*.localhost` to the loopback interface; if yours does not, add `127.0.0.1 switchyard.localhost` to your hosts file. |

## Walkthrough: an upgrade and a rollback

The walkthrough follows the [checklist of the operations guide](../../docs/operations.md#checklist), with `curl`, which macOS, Windows and Linux ship.
Every request carries the secret as a bearer token and the generated authority, so start with:

```shell
cd examples/compose
. .generated/sandbox.env
H="Authorization: Bearer $SWITCHYARD_SECRET"
```

The helper scripts in [`dev/`](../../dev/) wrap these requests: `status.sh`, `wake.sh`, `cutover.sh`, `sleep.sh`, `capture.sh` and `purge.sh`.
In the distribution ZIP they are in `bin/` next to this README, and they find the example's settings on their own; in a checkout, run them from `dev/` with `SANDBOX_ENV_FILE=examples/compose/.generated/sandbox.env`.
Each prints the `curl` command it runs.
In the walkthrough, `status` stands for this request:

```shell
curl -sS --cacert "$SANDBOX_CACERT" -H "$H" "$MANAGEMENT_URL/q/switchyard/status"
```

In production, you promote a read replica of the database instead of the dump and restore that the clone service uses here.

1. **Install asleep.**
   `docker compose up -d` started `BLUE` and the proxy with Switchyard asleep: the extension records nothing.
   `status` shows `BLUE` ready and `GREEN` not ready, which is fine, because `GREEN` does not exist yet.
   Log in as `test` and keep a token, which you refresh later:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -d grant_type=password -d client_id="$CLIENT_ID" -d client_secret="$CLIENT_SECRET" \
     -d username="$TEST_USERNAME" -d password="$TEST_PASSWORD" -d scope=openid "$PUBLIC_URL/realms/demo/protocol/openid-connect/token" > .generated/token.json
   ```

2. **Wake.**
   Set the capture state `RECORDING` on both clusters, and wait one capture refresh interval, 60 seconds, so every node knows:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -X POST -H "$H" -H 'Content-Type: application/json' -d '{"state":"RECORDING"}' "$MANAGEMENT_URL/q/switchyard/capture"
   ```

   Log in as `test` again, so a session exists that the extension records.

3. **Clone.**
   Copy the database of `BLUE` to `GREEN`, with the discovery rows and the certificate of `BLUE`'s JGroups nodes removed, so `GREEN` does not join `BLUE`'s Infinispan cluster:

   ```shell
   docker compose run --rm clone
   ```

4. **Start GREEN.**
   `GREEN` is in the profile `green`, so `docker compose up` does not start it:

   ```shell
   docker compose up -d --build kc-green
   ```

   `GREEN` migrates the database, which takes a minute.
   The proxy queues the changes on `BLUE` and delivers them once `GREEN` is ready.
   Run `status` until both clusters are `ready`, with `pending` `0` and `failed` `0`, and each `keycloakVersion` is the one you chose.

5. **Drain.**
   New requests go to `GREEN`; a login that a user started on `BLUE` finishes there:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -X POST -H "$H" "$MANAGEMENT_URL/q/switchyard/cutover?mode=DRAINING_TO_GREEN"
   ```

6. **Switch.**
   When the logins started on `BLUE` have finished, which takes a few minutes in practice and no time here, request `GREEN`:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -X POST -H "$H" "$MANAGEMENT_URL/q/switchyard/cutover?mode=GREEN"
   ```

   Refresh the token from step 1, which `GREEN` serves with the session it received, and see which cluster serves the account console:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -d grant_type=refresh_token -d client_id="$CLIENT_ID" -d client_secret="$CLIENT_SECRET" \
     -d refresh_token="$(sed -n 's/.*"refresh_token":"\([^"]*\)".*/\1/p' .generated/token.json)" "$PUBLIC_URL/realms/demo/protocol/openid-connect/token"
   resources="$(curl -sS --cacert "$SANDBOX_CACERT" "$PUBLIC_URL/realms/demo/account/" | sed -n 's/.*"resourceUrl": "\([^"]*\)".*/\1/p')"
   curl -sS --cacert "$SANDBOX_CACERT" "$PUBLIC_URL$resources/switchyard-cluster.svg"
   ```

   The refresh returns new tokens, and the image names `GREEN`.
   In the browser, reload the account console: you are still logged in, and the logo is green.
   Changes on `GREEN` now flow to `BLUE`.

7. **Roll back.**
   Request `DRAINING_TO_BLUE`, and then `BLUE`, the same way as the two steps before.
   The session is on `BLUE` again, and the logo is blue.

8. **Sleep.**
   When you don't need the rollback any more, put Switchyard to sleep:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -X POST -H "$H" -H 'Content-Type: application/json' -d '{"state":"SLEEPING"}' "$MANAGEMENT_URL/q/switchyard/capture"
   ```

   Then stop `GREEN` with `docker compose rm -sf kc-green`, or keep running on it after a switch and stop `BLUE`, wait until the status shows the stopped cluster as not ready, and [purge its queue](../../docs/operations.md#purge-the-queue-of-a-cluster-that-will-not-return), here `GREEN`'s:

   ```shell
   curl -sS --cacert "$SANDBOX_CACERT" -X POST -H "$H" -H 'Content-Type: application/json' -d '{"target":"GREEN"}' "$MANAGEMENT_URL/q/switchyard/queue/purge"
   ```

   `purge.sh GREEN` does the same.
   The [operations guide](../../docs/operations.md) has the details of each step, and the [reference](../../docs/reference.md) the answers and refusals of the endpoints.

A request the proxy refuses answers `409` with the reason, for example when `GREEN` has pending batches or does not record yet; wait and ask again.

### Smoke test

[`../smoke-test.sh`](../smoke-test.sh) runs the walkthrough's switch automatically, with `curl` and `sed` only: it logs in as the test user through the proxy over TLS with the authorization code flow, refreshes the token, switches to `GREEN` through `DRAINING_TO_GREEN`, refreshes the token on `GREEN`, switches back through `DRAINING_TO_BLUE`, and refreshes once more.
It stops with a message that names the failed step and a non-zero exit code, and it leaves the proxy in mode `BLUE`.

It needs what steps 1 to 4 of the walkthrough create: Switchyard awake, and `BLUE` and `GREEN` running and ready, with `GREEN` on a clone of `BLUE`.
It reads the settings from `.generated/sandbox.env`, or from `SANDBOX_ENV_FILE`, or from the environment: `PUBLIC_URL`, `MANAGEMENT_URL`, `SWITCHYARD_SECRET`, `CLIENT_ID`, `CLIENT_SECRET`, `TEST_USERNAME`, `TEST_PASSWORD`, and optionally `SANDBOX_CACERT`.

```shell
../smoke-test.sh
```

### Rebuild GREEN

While the mode is `BLUE`, rebuild `GREEN` from a fresh clone, for example after a change to the extension or to try another version:

```shell
docker compose rm -sf kc-green
docker compose run --rm clone
docker compose up -d --build kc-green
```

`BLUE` and the proxy keep running.
If `status` shows `pending` batches for `GREEN` once it is not ready, they were queued for the old `GREEN`: [purge](../../docs/operations.md#purge-the-queue-of-a-cluster-that-will-not-return) them as in step 8, before the clone, not after it.
If Switchyard sleeps, for example after step 8, wake it as in step 2 before the clone: the clone then records too, and the proxy refuses a switch to `DRAINING_TO_GREEN` unless both clusters record.
For another version, set `GREEN_VERSION` in `.env` before the last command.
Once `GREEN` is the active cluster, Keycloak cannot downgrade its database, so don't clone over it; see the operations guide.

## Files

| Path | Purpose |
|---|---|
| `../smoke-test.sh` | The smoke test, see [Smoke test](#smoke-test). |
| `compose.yaml` | The services: `postgres`, `kc-blue`, `kc-green` (profile `green`), `proxy`, `clone` (profile `clone`) and `setup` (profile `setup`). |
| `compose.dist.yaml`, `.env` | In the distribution ZIP only: replace the proxy's build with the published image of the release, and make Compose read both files. |
| `setup/` | The helper container: a Red Hat UBI image with `openssl`, and `setup.sh`, which creates `.generated/`. |
| `keycloak/` | The Dockerfile of both clusters and the theme. |
| `realm/realm-demo.json` | The realm `demo` with the client `demo-app` and the user `test`. |
| `clone/clone.sh` | The clone of `blue` into `green`. |
| `providers/` | Your own provider JARs. |
| `.generated/` | The certificates and the secrets; ignored by Git. |
