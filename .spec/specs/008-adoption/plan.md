# 008 Adoption: technical plan

Status: draft for review.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [007 plan](../007-release/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-158` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked against the code or the Keycloak sources of 26.6.4 and 26.8.2.

## Spec changes

For review with this plan; they go into [spec.md](spec.md) once the plan is approved:

- `R-DLV-1` of [001](../001-walking-skeleton/spec.md) reads "WHILE a target cluster is not ready (`R-DLV-11`)" instead of naming `/health/ready`, and `R-PRX-38` of [004](../004-operating/spec.md) likewise.
- `R-REL-3` of [007](../007-release/spec.md): the distribution ZIP also holds `examples/`, with the Compose example ready to run from the ZIP (`D-165`).
- The constitution amendment `CA-21`: `C-8` gates delivery on the cluster's readiness as the proxy observes it on the extension's capture report, and `C-14` no longer asks for a reachable `/health/ready` on each cluster; it asks for a load balancer in front of each cluster's nodes that routes only to ready nodes.

## Readiness through the capture report

- Verified: on 26.6.4 and 26.8.2, Keycloak's `BootstrapFilter`, a pre-matching JAX-RS filter, answers `503` to every request until `KeycloakApplication.runBootstrap` sets `bootstrapCompleted`, which happens after the session factory's `init()`, where Liquibase migrates the database, and after the import and the `PostMigrationEvent`; with the asynchronous bootstrap off, the bootstrap runs before Quarkus serves requests.
  So the capture report, a realm resource at `/realms/master/switchyard/capture`, answers `200` only after startup and migration, which confirms `A-60`; 26.7 lies between the two and gets the same check by its upgrade-path run.
- `CaptureMonitor` already reads each cluster's capture report on each readiness tick, with the readiness interval and timeout, and with the secret.
  It now reports each result to `ReadinessMonitor`: a parsed report with `200` makes the cluster ready, anything else makes it not ready (`D-158`).
- `ReadinessMonitor` keeps its ready flags, `isReady` and `onReady` for `DeliveryWorker`, `Ingestion` and `ManagementRoutes`, and drops its own probe and its `WebClient`.
- The option `switchyard.clusters.<cluster>.management-url`, which `0.1.0` shipped, is deprecated: the proxy still accepts it, ignores it and logs a `WARN` line at startup that names the option and says it is no longer used; the notes of the next release say so under Upgrading, and a later release removes it, after 009's refusal of unknown options, which then names it.
  Verified: `v0.1.0` documents the option in the operations guide and in its `podman run` example.
- A wrong secret (`401`) or a cluster without the extension (`404`) now shows as not ready; the existing `INFO` line "does not answer on its capture endpoint" names the status, and the runbook names both causes.
- The status page shows each cluster's URL instead of its management URL.
- The end-to-end environment stops setting the management URL; Keycloak's management port stays for Testcontainers' own wait strategy.
- Tests: a unit test of `CaptureMonitor` and `ReadinessMonitor` with a Vert.x stub for `200`, `401`, `503` and a timeout; the existing end-to-end tests cover a `GREEN` that starts late, since delivery waits for its readiness.

## Status page refresh

- `ManagementRoutes.statusPage` adds `<meta http-equiv="refresh" content="2">` while the mode is a draining mode and `10` otherwise, a line "Read at 2026-11-22T17:05:03Z", and a link to `/?refresh=off`; with `refresh=off`, the page has no `meta` refresh and links to `/` to turn it on again.
- The Content Security Policy stays; a `meta` refresh is not a script.
- Tests: the existing status page test checks the interval in both modes, the time line and the link.

## Reference page and its check

- `docs/reference.md` holds sections for the extension's options, the proxy's options, the endpoints, the status JSON and the log messages; each option is a table row whose first cell is the option name in backticks.
- The proxy's test `ReferencePageTest` reads `../docs/reference.md`, takes the option names of `SwitchyardConfig` from SmallRye Config's mapping metadata (`ConfigMappingInterface.getConfigurationInterface`), and fails, naming the option, when one is missing from the page or the page's proxy section names one that does not exist (`D-159`).
- The extension's `SwitchyardConfig` gets a list `OPTIONS` of its option names, which `from` reads, and its test `ReferencePageTest` compares it with the page's extension section the same way.
- `.github/scripts/changes.sh` treats `docs/reference.md` as code, so a change to the page alone runs the build and the check.

## IDs in the user docs

- `CheckIds.java` also fails when `README.md`, `SECURITY.md` or a file in `docs/`, apart from `docs/spike-*.md` and `docs/release-notes/`, names an ID such as `C-14` outside an HTML comment; `TM-*` stays allowed in `docs/threat-model.md` (`R-DOC-15`).
- The existing IDs in these files become hidden comments, or words, in the docs tasks.
- `CheckIds.java` also fails when the defaults of `BLUE_VERSION` and `GREEN_VERSION` in `examples/compose/compose.yaml` differ from the default upgrade path in `.github/supported-versions.json`, so the example moves with the supported versions.

## Docker Compose example

- Directory `examples/compose/`, with its guide in `examples/compose/README.md` (`D-160`).
- The distribution ZIP of each release holds `examples/`, so the example runs from a release without Git, a JDK or a build, with the extension JAR next to it in the ZIP and the proxy image `quay.io/ahus1/switchyard:<version>` of the same release (`D-165`).
  The assembly adds `compose.dist.yaml` with the version filtered in, which takes the extension JAR from the ZIP and the published proxy image; `setup.sh` selects it with `COMPOSE_FILE=compose.yaml:compose.dist.yaml` in `.env`, which Compose reads, so the commands stay the same in both places.
- The guide starts with a quick start, which needs only Docker Compose v2 or Podman Compose, `openssl` and `curl`:
  download and unpack the ZIP of the latest release, `cd switchyard-<version>/examples/compose`, `./setup.sh`, `docker compose up -d`, and open `https://switchyard.localhost:8443/realms/demo/account`, accept the browser's warning for the generated authority, and log in as `test` with the password `password`.
  While the repository and the image are private, the download takes `gh release download` and the image a `docker login quay.io`; once they are public, neither.
  The walkthrough of `R-CMP-3` and the explanations of `R-CMP-2` follow it; the README's "Try it" links this quick start first and the sandbox second, for those with a JDK who change Switchyard.
- In a checkout, the same commands run the example with the extension and the proxy of that checkout, for contributors and for a team that tries a change; the guide names this in a short section after the quick start.
- The ports are published on `127.0.0.1` only, so the logins typed in the browser have fixed passwords, as in the sandbox (`R-SBX-17`): `admin` for the admin console and `password` for the test user; the shared secret, the encryption key, the client secret and the database password stay generated.
- `setup.sh` creates a certificate authority and certificates with `openssl` for `switchyard.localhost`, `kc-blue` and `kc-green`, a shared secret, an encryption key, a client secret and the database password, into the git-ignored `examples/compose/.generated/`, with `.env` for Compose.
  In a checkout, it builds the extension and the proxy with Docker, without a JDK on the host: `docker run` of `mirror.gcr.io/library/eclipse-temurin:21-jdk` with the repository mounted, running `./mvnw -B -pl switchyard-spi,switchyard-proxy -am package -DskipTests` with the host user's ID and a Maven repository in `.generated/m2`, so `target/` belongs to the user and the next run is fast; with `--skip-build`, it uses the JARs already in `target/`, as after a build on the host or in CI.
  In both places, the proxy and the extension come from the same release or commit.
  It also writes `.generated/sandbox.env` with the URLs, the secret and `SANDBOX_CACERT`, so the helper scripts work against the example with `SANDBOX_ENV_FILE=examples/compose/.generated/sandbox.env`; the guide shows each request with `curl` and names the scripts as the shortcut.
  Running it again keeps what exists, and `--force` starts over.
- `compose.yaml` has:
  - `postgres` from `mirror.gcr.io/library/postgres`, with the databases `blue` and `green`;
  - `kc-blue` and `kc-green`, built from one `Dockerfile` with the build argument `KEYCLOAK_VERSION`, which copies the extension JAR from `switchyard-spi/target/`, or from the ZIP with `compose.dist.yaml`, and any JARs in `examples/compose/providers/`, and runs `kc.sh build`; HTTPS with the generated certificates, `--hostname https://switchyard.localhost:8443`, `--proxy-headers forwarded`, the truststore with the generated authority, `--import-realm` for `BLUE` with the realm from `realm/`, and the extension's options;
  - `proxy` built from `switchyard-proxy/target/image/` with the proxy's own Dockerfile, as the release builds it (`D-143`), or the published image with `compose.dist.yaml`, with TLS on its public port 8443 and on its management port 9000, where the extension posts its batches, the authority in its JVM trust store, and its state file on a volume;
  - `clone`, a one-shot service in the profile `clone` that dumps `blue`, restores it into `green` and removes the JGroups discovery rows and certificate, as the operations guide says;
  - `kc-green` in the profile `green`, so `docker compose up` starts the rest.
- `BLUE_VERSION`, `GREEN_VERSION` and `REALM_FILE` in `.env` choose the Keycloak versions and the realm, so an operator rehearses with their own.
  `compose.yaml` has defaults for the Keycloak versions, from the default upgrade path in `.github/supported-versions.json`, `26.6.4` and `26.8.2` today, which `CheckIds.java` compares as it does the POM's, and for the realm, the example's own realm `demo`.
- A team adds its own provider JARs to `providers/`.
- The theme shows the cluster's colour only, as a static logo per cluster from a build argument.
- Rebuilding `GREEN`: `docker compose rm -sf kc-green`, `docker compose run --rm clone`, `docker compose up -d --build kc-green`.
- The smoke test is `examples/smoke-test.sh`, Bash with `curl` and `sed`, without `jq`, so the Kubernetes Job can run it in `registry.access.redhat.com/ubi9/ubi-minimal`: an authorization code flow through the proxy with the test user, a token refresh, a switch to `DRAINING_TO_GREEN` and `GREEN` once `GREEN` has no pending batches, a token refresh once the status JSON shows the mode `GREEN`, and the switch back with another refresh; that the proxy then routes to `GREEN` is covered by the end-to-end tests, so the script needs no marker of the serving cluster (`D-161`).
- CI job `compose` in `ci.yml`, when `code` changed: builds the modules and the ZIP with Maven as the other jobs do, builds the proxy image and tags it as the published image of the ZIP's version, so nothing is pulled, unpacks the ZIP and runs, there, `setup.sh`, `docker compose up`, clone, `GREEN`, and the smoke test, and uploads the logs on failure; it runs in parallel with `verify`.
  It tests the ZIP, which users run; the build of a checkout by `setup.sh` is checked by hand, as the sandbox is.
- `changes.sh` already counts `examples/` as code, so a change to the example runs the job; the ZIP's `README.md` points to `examples/compose/README.md`.

## Kubernetes manifests

- Directory `examples/kubernetes/`, with plain manifests and a `kustomization.yaml` (`D-162`):
  - the Keycloak Operator from its release manifests at the version of `GREEN`, one Operator for both clusters (`A-61`);
  - PostgreSQL as a single-replica StatefulSet with the databases `blue` and `green`;
  - `Keycloak` custom resources `blue` and `green`, each with `spec.image` set to a Keycloak image with the extension, built by `ADD --checksum` in the docs and by `COPY` from the current build in CI, and `additionalOptions` for the extension; `green` is applied only after the clone;
  - a Job `clone` that dumps `blue` into `green` and removes the discovery rows and certificate;
  - the proxy as a Deployment with one replica, its state file on a PersistentVolumeClaim, its TLS from a Secret, and a Service.
- The Operator's discovery Service per custom resource keeps the cache clusters apart; the clone's cleanup is defence in depth, as in the operations guide.
- CI job `kubernetes` in `ci.yml`, when `code` changed: creates a kind cluster with `kind` from its release binary, pinned by checksum, loads the images built in the job with `kind load docker-image`, creates the certificates with the Compose example's `setup.sh`, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate, applies the manifests, waits for both clusters, and runs `examples/smoke-test.sh` as a Job with the in-cluster names; it uploads `kubectl` logs and events on failure, and runs in parallel with `verify`.
- If one Operator cannot run both versions, the fallback of `A-61` puts each cluster in its own namespace with its own Operator; the task reports it.

## Sandbox and helper scripts

- `SandboxMain`: `rebuild-green` replaces `green`; `stop`, `exit` and `quit` stop; `help`, an empty line and an unknown command list the commands; the start banner lists them.
- `rebuild-green` rebuilds `GREEN`'s image from the extension JAR in `switchyard-spi/target/` at that moment, with a new image tag so Testcontainers does not reuse the old one, then clones and starts `GREEN` as today; the sandbox guide says to run `./mvnw -B -pl switchyard-spi -am package -DskipTests` first.
- `Secrets` gets a variant for the sandbox on the loopback interface with fixed passwords for every login typed in the browser, `admin` for the admin and `password` for all users in the realms and in LDAP, which share one password today, and a separate generated secret for the bootstrap admin client, which today reuses the admin password; the end-to-end tests and a sandbox on another address keep `Secrets.generate()` (`D-163`).
- The sandbox's cluster logo takes the cluster's Keycloak version from `E2eSettings` and shows it under the colour.
- `dev/lib.sh`, sourced by every helper script, has `request`, which prints the `curl` command with the secret as `$SWITCHYARD_SECRET` to standard error and runs it, and adds `--cacert "$SANDBOX_CACERT"` when that is set.
- `dev/status.sh` pipes the answer through `jq .`; `dev/wait.sh <cluster> [timeout-seconds]`, default 600, polls the status every 2 seconds until the cluster is ready with no pending and no in-flight batches, and exits `1` on timeout; both need `jq`, which the sandbox guide lists (`D-164`).
- Tests: `SandboxIT` covers the commands through the console's input; ShellCheck covers the scripts; `dev/wait.sh` runs by hand against the sandbox.

## Custom extensions

`R-DOC-30` asks what the code says about replaced providers; verified in the extension:

- Single-use objects: Switchyard's factory for `SingleUseObjectProvider`, and the one for `RevokedTokenProvider`, have order `100` and wrap the factory with the highest order below them (`Wrapping.delegate`), so a team's own provider with an order below 100 works and is wrapped.
  A team that selects its provider by option, for example `--spi-single-use-object--provider=…`, bypasses the wrapper: Keycloak logs a `WARN` line at startup, and pushed authorization requests and revoked tokens are not replicated.
- User sessions: Switchyard does not wrap the session provider; it reads sessions through `session.sessions()`, writes replicated ones through `UserSessionPersisterProvider` and lets the session provider load them from the database, and its race guard locks rows of `PersistentUserSessionEntity`.
  So a replaced session provider works if it keeps Keycloak's persistent sessions in the database, as Keycloak's own provider does since 26.0; one that keeps sessions elsewhere does not receive the replicated sessions.
- The compatibility section says this in operators' terms, without class names apart from the provider types.

## Documentation

- The guides follow the personas (`R-DOC-13`):
  - `README.md` for the evaluator and the Keycloak maintainer: what Switchyard is, the five most important limitations, the Maven group and the logo note, and one link per persona;
  - `docs/operations.md` for the administrator, the on-call SRE and the migration consultant: the mental model first, then the checklist, the tasks in their order, TLS, Kubernetes notes, the runbook and the compatibility section for custom extensions; option tables, status fields and log messages move to `docs/reference.md`;
  - `docs/applications.md` for application owners;
  - `docs/sandbox.md` for first-time users and presenters;
  - `examples/compose/README.md` for the administrator who builds a first deployment;
  - `docs/architecture.md` for contributors and Keycloak maintainers, with the list of Keycloak internals;
  - `SECURITY.md` for the security reviewer, with the supported release.
- The operations guide links the threat model where it introduces the apply endpoint and the status page.
- A last task reviews each page against its persona with a sub-agent on Opus, and fixes what it finds.

## Decisions

- `D-158` The proxy derives readiness from the capture report it already reads on each tick, because one request then answers both questions and no management URL is needed; a separate readiness request to the extension was rejected as a second request for the same answer, and keeping `/health/ready` when a management URL is set was rejected as two ways to document and test; revisit if a load balancer in front of a cluster cannot exclude unready nodes.
- `D-159` The reference page is checked by a unit test in each module, from the option names the code defines, because the build then fails where the option changes; a script that parses the Java sources was rejected as fragile; revisit if the options move to a generated list.
- `D-160` The Compose example lives in `examples/compose/` with its guide next to it, because an administrator copies the directory as a whole; a guide in `docs/` was rejected, since its file references would point elsewhere; revisit if the docs move to Antora (010).
- `D-161` One smoke test in Bash with `curl` serves Compose and Kubernetes, because a Job runs it in a minimal image without a JDK; reusing the Java login code of the end-to-end tests was rejected, since the Job would need a JDK image and the test classes; revisit if the script grows past a page.
- `D-162` The Kubernetes manifests are plain YAML with Kustomize, because `kubectl` applies them without another tool; a Helm chart was rejected as a product to maintain; revisit when operators ask for a chart.
- `D-163` The sandbox's fixed passwords are `admin` and `password`, which presenters type without looking up, and only on the loopback interface; a generated password per run was rejected, since presenters would look it up each time; revisit if a sandbox on the loopback interface becomes reachable from elsewhere, for example in a remote development environment.
- `D-164` The helper scripts use `jq` to format and to read the status, because parsing JSON in Bash is fragile; printing raw JSON was rejected, since an operator reads one long line badly; revisit if a reader without `jq` asks.
- `D-165` The Compose example is the first thing to try, from the distribution ZIP of the latest release with three commands and fixed browser passwords on the loopback interface, because an evaluator or an administrator then needs neither Git, a JDK nor a build, and runs the extension and the proxy of one release, the same they would deploy; in a checkout, `setup.sh` builds both in a container instead, so contributors use the same commands; the sandbox first was rejected, since it needs a JDK; building from a checkout for everyone was rejected, since a checkout of a release commit is rare and users would run unreleased code; downloading the release's JARs into a checkout was rejected, since the example's files would then come from another commit than the JARs; a Maven stage in the Compose build was rejected, since the proxy's image would need a second Dockerfile next to `D-143`'s; revisit if the ZIP grows too large to download for the example.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-DLV-11`, `A-60` | unit tests of `CaptureMonitor` and `ReadinessMonitor`, and of the `WARN` line for the deprecated `management-url`; the full verify, whose clusters start without a management URL |
| `R-STA-4` | the status page test |
| `R-CI-19` | `ReferencePageTest` in both modules, and once with an option removed from the page |
| `R-DOC-15` | `CheckIds.java`, and once with an ID put into the operations guide |
| `R-CMP-1` … `R-CMP-4` | the `compose` job on a pull request, and the guide's steps by hand |
| `R-K8S-1`, `R-K8S-2`, `A-61` | the `kubernetes` job on a pull request |
| `R-SBX-15` … `R-SBX-17` | `SandboxIT`; `rebuild-green` by hand after a change to the extension |
| `R-SBX-18` | the sandbox by hand |
| `R-SBX-19`, `R-SBX-20` | ShellCheck; the scripts by hand against the sandbox, once with `SANDBOX_CACERT` against the Compose example |
| `R-DOC-30` | the findings in "Custom extensions" |
| `R-DOC-13` … `R-DOC-34`, `R-SBX-21`, `A-62` | the review of each page against its persona |

## Risks

- kind on GitHub's runners with PostgreSQL, the Operator, two Keycloak clusters and the proxy may exceed the runner's memory or take long; the task reports the runtime, and the job runs only when code changes.
- The Keycloak Operator may refuse or mishandle a custom resource whose image is older than the Operator; `A-61`'s fallback covers it.
- `switchyard.localhost` resolves to the loopback address in browsers and `curl`, but not in every tool; the guide says so, and the example also takes another host name.
- The docs restructuring touches every guide at once; the tasks split it by page, and each keeps the links that the specs and the threat model use.
