# 008 Adoption: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [007 plan](../007-release/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-158` and are collected in [decisions.md](../../decisions.md).
Facts marked "verified" were checked against the code or the Keycloak sources of 26.6.4 and 26.8.2.

## Spec changes

Applied with the plan's approval:

- `R-DLV-1` of [001](../001-walking-skeleton/spec.md) reads "WHILE a target cluster is not ready (`R-DLV-11`)" instead of naming `/health/ready`, and `R-PRX-38` of [004](../004-operating/spec.md) likewise.
- `R-REL-3` of [007](../007-release/spec.md): the distribution ZIP also holds `examples/`, with the Compose example ready to run from it, the helper scripts, and the user docs of that release (`D-165`, `D-167`).
- `R-SBX-20` (withdrawn): no helper script waits for the drain, since the proxy's refusal of a switch to a cluster with pending batches already guards it, and [009](../009-hardening/spec.md) ends the drain on its own after a drain time; the problem "No helper waits for a condition" goes with it.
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
- The logo (`R-STA-5`): the proxy's build copies `docs/logo/switchyard.svg` into its JAR, and `ManagementRoutes` serves it at `/switchyard.svg` with `Cache-Control: public, max-age=86400`; the page floats it to the right inside a link to `https://github.com/ahus1/switchyard-for-keycloak`, ends with the line "Switchyard on GitHub", and is sent with `Cache-Control: no-store`.
- The Content Security Policy adds `img-src 'self'` for the logo.
- The version (`R-STA-6`): `ApplyResource` adds `Switchyard-Keycloak-Version` to its capture answers, as to its apply answers, and `CaptureMonitor` records it in `ClusterVersions` on each answer it reads.
- The proxy's version (`R-STA-7`): `ManagementRoutes` reads `quarkus.application.version`, which Quarkus takes from the POM's version, into `StatusResponse.proxyVersion`.
- The extension's version (`R-STA-9`, `D-168`): a filtered resource `switchyard.properties` holds the POM's version as `Switchyard.VERSION`; `Dispatcher` and `ApplyResource.versioned` send it next to the Keycloak version, and `ClusterVersions` records both from each batch, apply answer and capture answer.
- The verdict (`R-STA-8`, `R-STA-9`): `ManagementRoutes.verdict` checks, in this order, a Switchyard version that differs from the proxy's, readiness, batches it could not apply, the capture state and the pending batches; a cluster that the mode does not route to is not needed while Switchyard sleeps.
- The reason (`R-APL-28`): `UserWriter.checkOwner` names the item's user ID and the owner's ID.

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
- The distribution ZIP of each release holds `examples/`, so the example runs from a release without Git, a JDK or a build, with the extension JAR next to it in the ZIP and the public proxy image `quay.io/ahus1/switchyard:<version>` of the same release (`D-165`).
  The assembly adds `compose.dist.yaml` with the version filtered in, which takes the extension JAR from the ZIP and the published proxy image, and a `.env` with `COMPOSE_FILE=compose.yaml:compose.dist.yaml`, which Compose reads, so the commands stay the same in the ZIP and in a checkout.
- The guide starts with a quick start, which needs only Docker Compose v2 or Podman Compose (`D-166`):
  download and unpack the ZIP of the latest release, `cd switchyard-<version>/examples/compose`, `docker compose run --rm setup`, `docker compose up -d`, and open `https://switchyard.localhost:8443/realms/demo/account`, accept the browser's warning for the generated authority, and log in as `test` with the password `password`.
  While the repository is private, the download takes `gh release download`; the image is public already.
  The walkthrough of `R-CMP-3` and the explanations of `R-CMP-2` follow it with `curl` on the host, which macOS, Windows and Linux ship; the README's "Try it" links this quick start first and the sandbox second, for those with a JDK who change Switchyard.
- A developer mode runs the example from a checkout with the extension and the proxy built from it, for those who change Switchyard or try a commit that has no release; it needs Java 21 or later, and the Maven wrapper brings Maven (`D-166`).
  The checkout has no `.env`, so Compose reads `compose.yaml` alone, which builds the Keycloak images with the extension JAR from `switchyard-spi/target/` and the proxy image from `switchyard-proxy/target/image/`.
  The guide's section "Developer mode", after the quick start, says: build with `./mvnw -B -pl switchyard-spi,switchyard-proxy -am package -DskipTests`, then the same `setup` and `up` as the quick start, and after a change, the same build and `docker compose up -d --build`.
  If the JARs are missing, the build of the images fails with a message that names the Maven command.
  In both modes, the proxy and the extension come from the same release or commit.
- The ports are published on `127.0.0.1` only, so the logins typed in the browser have fixed passwords, as in the sandbox (`R-SBX-17`): `admin` for the admin console and `password` for the test user; the shared secret, the encryption key, the client secret and the database password stay generated.
- `setup`, a one-shot service in the profile `setup`, is a helper container built from `setup/Dockerfile`: `registry.access.redhat.com/ubi9/ubi-minimal` with `openssl` installed by `microdnf` (verified: OpenSSL 3.5), and `setup/setup.sh`, a shell script, as its entry point.
  Compose builds it on the first `docker compose run --rm setup`, so the helper's purpose shows in its name and its Dockerfile, and nothing in it is published.
  It creates a certificate authority and certificates for `switchyard.localhost`, `kc-blue` and `kc-green`, the shared secret, the encryption key, the client secret and the database password, into the git-ignored `.generated/`, mounted from the host, with the owner of that directory, so the files belong to the user also with rootful Docker.
  It writes one env file per service, `.generated/keycloak.env` (the extension's secret, the encryption key, the database password and the client secret), `.generated/proxy.env` (the shared secret only) and `.generated/postgres.env` (the database password), which each service reads with `env_file`, so the proxy never holds the encryption key that only the Keycloak nodes may hold (`D-97`, `TM-2`), and `.generated/sandbox.env` with the URLs, the secret and `SANDBOX_CACERT`, so the helper scripts work against the example with `SANDBOX_ENV_FILE=examples/compose/.generated/sandbox.env`; the guide shows each request with `curl` and names the scripts as the shortcut.
  Running it again keeps what exists; `docker compose run --rm setup --force` starts over.
  It takes the public host name from an environment variable, `switchyard.localhost` by default, so the Kubernetes job creates its certificates with the same script.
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
- CI job `compose` in `ci.yml`, when `compose` changed (`D-169`): builds the modules and the ZIP with Maven as the other jobs do, builds the proxy image and tags it as the published image of the ZIP's version, so nothing is pulled, unpacks the ZIP and runs, there, `setup`, `docker compose up`, clone, `GREEN`, and the smoke test, and uploads the logs on failure; it runs in parallel with `verify`.
  It tests the ZIP, which users run; a checkout differs only in where the JARs come from, which the guide's section is checked for by hand.
- `changes.sh` already counts `examples/` as code, so a change to the example runs the job; the ZIP's `README.md` points to `examples/compose/README.md`.

## Distribution ZIP

The ZIP of each release holds what an administrator, an on-call SRE or a migration consultant runs with that release, so its parts match (`D-167`):

- `switchyard-spi-<version>.jar`, `switchyard-proxy-<version>-runner.jar`, `LICENSE.txt` and `licenses/`, as today;
- `examples/`, with the Compose example, its `compose.dist.yaml` and `.env`, the Kubernetes manifests and `smoke-test.sh` (`D-165`);
- `examples/compose/bin/`, with the helper scripts of `R-SBX-19` and `lib.sh`, without `sandbox.sh`, which needs a checkout; they sit next to the Compose example they serve, as the operations guide shows `curl` for a production proxy; in the repository, `examples/compose/bin/` holds symbolic links to the scripts in `dev/`, which the ZIP replaces with copies, so the Compose walkthrough runs `bin/status.sh` and the other scripts in a checkout and in the ZIP alike; `lib.sh` finds its default environment file relative to the directory it is called from, `dev/.generated/sandbox.env` for the sandbox and `examples/compose/.generated/sandbox.env` for the Compose example, and `SANDBOX_ENV_FILE` still overrides it;
- `docs/`, with the operations guide, the architecture guide, the threat model, the reference page, the applications page and `release-notes/`, as Markdown; the PRFAQ, the sandbox guide, which needs a checkout, and the spike stay out;
  the assembly rewrites each link to a file the ZIP does not hold, such as those into `.spec/` or to the sandbox guide, to the same file at the release's tag, `https://github.com/ahus1/switchyard-for-keycloak/blob/v<version>/…`, and links to `examples/` point to the copy in the ZIP;
- `README.md`, which names these parts, starts with the Compose quick start, and links the guides in `docs/`.

The CI job `compose` runs lychee offline on the unpacked ZIP, so a link that the assembly leaves broken fails the build.

The assembly takes the scripts and examples from the repository as they are, apart from the two files it filters, the proxy image's tag in the Kubernetes example's `kustomization.yaml`, which it sets to the release's version, and the links it rewrites, so a change to them needs no change to the assembly; the `compose` job runs from the unpacked ZIP and so checks its layout.
A Java source program, `switchyard-dist/src/main/scripts/StageDist.java`, run by the build before the assembly, stages these parts, filters `compose.dist.yaml` and `dist.env` (shipped as `.env`) from `switchyard-dist/src/main/assembly/`, and rewrites the links; a link to a file that does not exist fails the build.

## Kubernetes manifests

- Directory `examples/kubernetes/`, with plain manifests and a `kustomization.yaml` (`D-162`):
  - the Keycloak Operator from its release manifests at the version of `GREEN`, one Operator for both clusters (`A-61`);
  - PostgreSQL as a single-replica StatefulSet with the databases `blue` and `green`;
  - `Keycloak` custom resources `blue` and `green`, each with `spec.image` set to a Keycloak image with the extension, built by `ADD --checksum` in the docs and by `COPY` from the current build in CI, and `additionalOptions` for the extension; `green` is applied only after the clone;
  - a Job `clone` that dumps `blue` into `green` and removes the discovery rows and certificate;
  - the proxy as a Deployment with one replica, its state file on a PersistentVolumeClaim, its TLS from a Secret, and a Service.
- The Operator's discovery Service per custom resource keeps the cache clusters apart; the clone's cleanup is defence in depth, as in the operations guide.
- CI job `kubernetes` in `ci.yml`, when `kubernetes` changed (`D-169`): creates a kind cluster with `kind` from its release binary, pinned by checksum, loads the images built in the job with `kind load docker-image`, creates the certificates with the Compose example's `setup/setup.sh` in a container, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate, applies the manifests, waits for both clusters, and runs `examples/smoke-test.sh` as a Job with the in-cluster names; it uploads `kubectl` logs and events on failure, and runs in parallel with `verify`.
- If one Operator cannot run both versions, the fallback of `A-61` puts each cluster in its own namespace with its own Operator; the task reports it.

## Sandbox and helper scripts

- `SandboxMain`: `rebuild-green` replaces `green`; `stop`, `exit` and `quit` stop; `help`, an empty line and an unknown command list the commands; the start banner lists them.
- `rebuild-green` rebuilds `GREEN`'s image from the extension JAR in `switchyard-spi/target/` at that moment, with a new image tag so Testcontainers does not reuse the old one, then clones and starts `GREEN` as today; the sandbox guide says to run `./mvnw -B -pl switchyard-spi -am package -DskipTests` first.
- `Secrets` gets a variant for the sandbox on the loopback interface with fixed passwords for every login typed in the browser, `admin` for the admin and `password` for all users in the realms and in LDAP, which share one password today, and a separate generated secret for the bootstrap admin client, which today reuses the admin password; the end-to-end tests and a sandbox on another address keep `Secrets.generate()` (`D-163`).
- The sandbox's cluster logo takes the cluster's Keycloak version from `E2eSettings` and shows it under the colour.
- `dev/lib.sh`, sourced by every helper script, has `request`, which prints the `curl` command with the secret as `$SWITCHYARD_SECRET` to standard error and runs it, and adds `--cacert "$SANDBOX_CACERT"` when that is set.
- `dev/status.sh` pipes the answer through `jq .` when `jq` is installed, and prints it as it comes otherwise, so no script needs `jq`, and the sandbox guide and the Compose guide list it as optional, for formatting (`D-164`).
  No script waits for the drain (`R-SBX-20`, withdrawn): the operator watches the status before the switch, and 009 ends the drain on its own.
- Tests: `SandboxIT` covers the commands through the console's input; ShellCheck covers the scripts.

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
- `D-164` `jq` is optional: `status.sh` formats the status with it when it is installed, because the quick start should need nothing beyond Docker Compose, `curl` and Bash; requiring `jq` was rejected as one more install for a first try; printing raw JSON only was rejected, since an operator reads one long line badly; a script that waits for the drain was dropped, since the proxy already refuses an early switch and 009 ends the drain on its own; revisit if a script needs to read the status.
- `D-165` The Compose example is the first thing to try, from the distribution ZIP of the latest release with three commands and fixed browser passwords on the loopback interface, because an evaluator or an administrator then needs neither Git, a JDK nor a build, and runs the extension and the proxy of one release, the same they would deploy; in a checkout, the developer mode builds both with Maven on the host and runs the same commands (`D-166`); the sandbox first was rejected, since it needs a JDK; building from a checkout for everyone was rejected, since a checkout of a release commit is rare and users would run unreleased code; downloading the release's JARs into a checkout was rejected, since the example's files would then come from another commit than the JARs; a Maven stage in the Compose build was rejected, since the proxy's image would need a second Dockerfile next to `D-143`'s; revisit if the ZIP grows too large to download for the example.
- `D-166` The certificates and secrets come from a one-shot Compose service in a helper container of its own, built from UBI minimal with `openssl`, so the quick start needs only Docker or Podman Compose and the helper's purpose is explicit; `openssl` on the host was rejected, since Windows lacks it and macOS ships LibreSSL with other options; running the script in the PostgreSQL image, which ships `openssl`, was rejected, since reusing a database image for certificates hides what the step does and ties it to that image's contents; a published tools image was rejected as one more artifact to release; generating them when `up` starts was rejected, since Compose reads `env_file` before the setup service runs; `curl` stays on the host for the walkthrough, since every common system ships it and a command wrapped in `docker compose run` hides the request the operator should learn; the developer mode builds the JARs on the host with Java, since those who change Switchyard have a JDK, and a Maven build in a container was rejected as slower, with a cache of its own and files owned by root with rootful Docker; revisit if UBI minimal no longer offers `openssl`.
- `D-167` The ZIP holds the examples, the helper scripts and the user docs of its release, because what an operator runs and reads then matches the JARs, also in a network without access to GitHub, and a security reviewer judges the version they review, while the docs on `main` may describe a later version; links only at the release's tag were rejected, since they need GitHub and the reader has to pick the right tag; a partial copy of `.spec/` for the links to files outside the ZIP was rejected for a rewrite of those links to the tag, one rule for all of them; HTML was left to the Antora site of 010; the proxy's Dockerfile was left out, since the published image covers containers; the sandbox was left out, since it needs a checkout and a JDK; revisit when the docs move to Antora.
- `D-168` The extension sends its Switchyard version in a header `Switchyard-Version` next to its Keycloak version, and the proxy, which sees both versions, reports a mismatch with its own in the status JSON and as `Problem` on the status page, because an operator can mix up releases once they exist and a mismatch otherwise shows only as batches that cannot be parsed or applied; the extension refusing the proxy was rejected, since only the proxy sees both sides; refusing right away was left to 009, with its refusal codes; a field in each batch was rejected, since the queue would carry it for nothing; revisit when 009 adds the refusals, or when a release supports mixed versions.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-DLV-11`, `A-60` | unit tests of `CaptureMonitor` and `ReadinessMonitor`, and of the `WARN` line for the deprecated `management-url`; the full verify, whose clusters start without a management URL |
| `R-STA-4` | the status page test |
| `R-STA-5` | the status page test |
| `R-STA-6` | `ReadinessTest`, `OperatingIT` |
| `R-STA-7` | `StatusTest` |
| `R-STA-8` | the status page test |
| `R-STA-9` | `ReadinessTest`, the status page test, `OperatingIT` |
| `R-APL-28` | review; the reason text is not asserted by a test |
| `R-CI-19` | `ReferencePageTest` in both modules, and once with an option removed from the page |
| `R-DOC-15` | `CheckIds.java`, and once with an ID put into the operations guide |
| `R-CMP-1` … `R-CMP-4` | the `compose` job, nightly and on a pull request that changes the example, and the guide's steps by hand |
| `R-K8S-1`, `R-K8S-2`, `A-61` | the `kubernetes` job, nightly and on a pull request that changes the example |
| `R-SBX-15` … `R-SBX-17` | `SandboxIT`; `rebuild-green` by hand after a change to the extension |
| `R-SBX-18` | the sandbox by hand |
| `R-SBX-19` | ShellCheck; the scripts by hand against the sandbox, once with `SANDBOX_CACERT` against the Compose example |
| `R-DOC-30` | the findings in "Custom extensions" |
| `R-DOC-13` … `R-DOC-34`, `R-SBX-21`, `A-62` | the review of each page against its persona |

## Risks

- kind on GitHub's runners with PostgreSQL, the Operator, two Keycloak clusters and the proxy may exceed the runner's memory or take long; the task reports the runtime, and the job runs only when code changes.
- The Keycloak Operator may refuse or mishandle a custom resource whose image is older than the Operator; `A-61`'s fallback covers it.
- `switchyard.localhost` resolves to the loopback address in browsers and `curl`, but not in every tool; the guide says so, and the example also takes another host name.
- The docs restructuring touches every guide at once; the tasks split it by page, and each keeps the links that the specs and the threat model use.
