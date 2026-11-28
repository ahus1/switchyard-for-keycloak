# 007 Continuous integration and releases: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [006 plan](../006-federated-users/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-140` and are collected in [decisions.md](../../decisions.md) once accepted.
Facts marked "verified" were checked against the registries, Maven Central and the base image with Podman.

## Spec changes

For review with this plan; they go into [spec.md](spec.md) once the plan is approved:

- New `R-CI-18`: THE repository SHALL let Dependabot propose updates of the pinned actions once a week, so the SHA pins of `R-CI-16` do not age without notice (`D-151`).
  Maven dependencies stay as they are, because a Keycloak or Quarkus update is a decision of its own (`C-2`).

## Versions

- The SPI still compiles against 26.6.4, and the proxy still uses Quarkus 3.40.1.2.
- The matrix of `R-CI-2`, with the latest patch release of each minor version, verified on `quay.io` and Maven Central:
  - from 26.6.4 to 26.7.5;
  - from 26.7.5 to 26.8.2;
  - from 26.8.0 to 26.8.2;
  - and, as the full verify of `R-CI-1`, from 26.6.4 to 26.8.2.
- The run of `R-CI-11` goes from 26.8.2 to `quay.io/keycloak/keycloak:nightly`, with the remote providers `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (verified, both exist).
- The version on `main` becomes `999.0.0-SNAPSHOT` (`R-REL-12`); the first release is `0.1.0`.
- Verified on `registry.access.redhat.com/hi/openjdk:21-runtime`: user `65532`, working directory `/home/build`, no shell and no entrypoint, `amd64` and `arm64` only; a directory added with `COPY --chown=65532:0` is writable by the proxy's user, so the image needs no `RUN` and `A-56` holds.

## Build

### Keycloak versions in tests

- New properties `keycloak.blue.version` and `keycloak.green.version`, defaulting to `keycloak.baseline.version` and `keycloak.latest.version`, set the clusters of the end-to-end tests only, so a matrix job overrides them without changing the SPI's compile version (`R-CI-5`, `D-140`).
- `E2eSettings` replaces `keycloakBaselineVersion` and `keycloakLatestVersion` with `blueVersion` and `greenVersion`; the paths that start a cluster on the newer version use `greenVersion`.
- The `maven-dependency-plugin` copies the remote providers in both versions (`R-CI-6`).
- `SwitchyardEnvironment` maps the version `999.0.0-SNAPSHOT` to the image tag `nightly`; the profile `keycloak-nightly` adds the snapshot repository and sets `keycloak.green.version` to `999.0.0-SNAPSHOT` (`R-CI-11`).
- Tests that need a Keycloak feature newer than a path offers, such as the endpoint that ends an application's sessions, verifiable credentials or Keycloak 26.8's realm ID in the PAR key, ask `E2eSettings` whether the cluster's version has it, and are skipped on that path with an assumption that names the version; the default run from 26.6.4 to 26.8.2 skips none (`D-141`).
- Hardcoded versions in assertions, such as `26.8.2` in the warning of `FederatedUsersIT`, take the version from `E2eSettings`; the `sourceVersion` of hand-built batches stays `26.6.4`, since it is test data.

### The proxy as a standalone JAR

- The proxy builds an uber-JAR (`quarkus.package.jar.type=uber-jar`), `switchyard-proxy-<version>-runner.jar`, instead of the fast-jar layout, so the tests, the sandbox, the image and the release run the same file (`R-REL-3`, `R-REL-5`, `D-142`).
- `switchyard-e2e.properties` names the JAR instead of `target/quarkus-app`.

### One image definition

- `switchyard-proxy/src/main/docker/Dockerfile` is the only image definition (`R-REL-5`, `D-143`):
  - `FROM registry.access.redhat.com/hi/openjdk:21-runtime`, with the base image as a build argument so a respin can pin the digest it read;
  - the JAR at `/opt/switchyard/switchyard-proxy.jar`, owned by root and read-only for the proxy;
  - the list of third-party licences at `/licenses/THIRD-PARTY.txt` (`R-REL-17`);
  - the state directory `/home/build/data`, added from an empty directory of the build context with `COPY --chown=65532:0`, and `SWITCHYARD_STATE_DIRECTORY` set to it;
  - `ENTRYPOINT ["java", "-jar", "/opt/switchyard/switchyard-proxy.jar"]`;
  - the static OCI labels (title, licence, source); the workflows add the commit, version, creation time and base image digest with `--label` (`R-REL-16`).
- The `package` phase of `switchyard-proxy` assembles the build context in `target/image/`: the Dockerfile, the JAR, the licence list and the empty `data/`.
- `SwitchyardEnvironment` builds its image from `target/image/` with `ImageFromDockerfile`, instead of the inline definition on `ubi9/openjdk-21-runtime`, and writes injected state to `/home/build/data/switchyard-state.json`.

### Distribution, SBOMs and licences

- New module `switchyard-dist`, built last, assembles `switchyard-<version>.zip` with both JARs, a short `README.md` with the install steps, `LICENSE` and the licence lists (`R-REL-3`, `D-144`).
- `license-maven-plugin` (`add-third-party`) writes `THIRD-PARTY.txt` for the proxy and the SPI; the SPI's list holds only what it shades (`R-REL-17`).
- `cyclonedx-maven-plugin` writes a CycloneDX SBOM for each JAR and for the ZIP (`R-REL-6`); the image carries the licence list of `R-REL-17`, and its own SBOM waits for the attestations (`D-152`).

### Supported versions

- `.github/supported-versions.json` lists the upgrade paths of the matrix and the supported minor versions; the CI reads the matrix from it, and the release notes take the supported versions from it (`D-145`).
- Its default path equals the POM's default properties; the ID check script (below) also checks that they match, so the full verify and the matrix cannot drift apart.

## Workflows

All workflows live in `.github/workflows/`; scripts live in `.github/scripts/`, as Bash checked with ShellCheck, except the ID check (`D-147`).
Every action is pinned by its commit SHA with the version as a comment; the default permission is `contents: read`, and a job asks for more only where it writes (`R-CI-16`).
JDK 21 comes from `actions/setup-java` (Temurin) with its Maven cache.

### `ci.yml`

On `push` to `main`, on `pull_request`, on `workflow_dispatch`, and as a reusable workflow called by `nightly.yml` with the input `all`; a newer run of the same workflow, event and branch or pull request cancels the older one (`D-154`).

- `changes`: compares the pull request with its base, or a push with the head of the newest successful run on the branch that is still in its history, read from the Actions API with `actions: read`, through `git diff --name-only` in a script, and sets the outputs `code`, `markdown`, `workflows`, `compose`, `kubernetes` and `matrix`; a push to `main` uses the same filter as a pull request, and a Markdown file inside a module, such as the README of the ZIP, counts as code, the tools and settings of the Markdown checks count as Markdown, and the POM and `supported-versions.json` count as both, since the ID check compares them, and a run by hand or the input `all` sets all of them to true; on a pull request it reads the labels from the API with `pull-requests: read`, and the label `full-ci` sets `compose`, `kubernetes` and `matrix` to true (`R-CI-1`, `R-CI-3`, `D-146`, `D-154`, `D-169`).
- `verify`, if `code`: `./mvnw -B verify` (`R-CI-1`, `R-CI-4`).
- `upgrade-paths`, if `matrix`: one job per path of `supported-versions.json`, which builds the modules without their unit tests and runs the end-to-end tests with `-Dkeycloak.blue.version` and `-Dkeycloak.green.version` (`R-CI-2`, `R-CI-5`).
- Both test jobs upload `**/target/surefire-reports` and `**/target/failsafe-reports`, which hold the containers' logs, as an artifact when they fail (`R-CI-7`).
- `docs`, if `markdown`: `markdownlint-cli2` with `markdownlint-rule-max-one-sentence-per-line`, pinned in `package.json` and run with `npm ci`; `lychee --offline --include-fragments`; `java .github/scripts/CheckIds.java` (`R-CI-15`).
- `lint`, if `workflows`, which a change to `dependabot.yml` sets too: `actionlint` from its release with a pinned checksum, which runs ShellCheck on the `run` steps, `zizmor` with the job's read-only token for its online audits, and ShellCheck on `.github/scripts/*.sh`, `dev/*.sh` and the LDAP start script (`R-CI-16`).
- `dco`, on pull requests: a script fails on any commit between base and head without a `Signed-off-by` line (`R-CI-14`).
- `summary`, with `if: always()` and all other jobs as needs: fails if any of them failed or was cancelled, and passes when they passed or were skipped (`R-CI-17`).

`.markdownlint-cli2.jsonc` ignores `attic/`, turns off the line-length rule and the table style, which would ask for spaces in the delimiter rows, allows a repeated heading under different parents and the centred logo of the README; it loads the sentence rule through `.github/markdownlint/max-one-sentence-per-line.cjs`, which passes `undefined` for the rule's `null` detail, as markdownlint 0.40 otherwise throws instead of reporting the line, until the rule is fixed.
`docs/release-notes/.markdownlint-cli2.jsonc` lets the notes start with a section rather than a title, as they become the body of a GitHub Release under its title.
`lychee.toml` checks offline, with anchors, and includes the hidden `.spec/`.
A task fixes the existing Markdown findings before the check becomes required.

### `nightly.yml`

On a daily schedule and `workflow_dispatch`; it costs nothing on a day without a new commit on `main`, even after a failed night.

- `find`, with `actions: read`: the head of `main`; it stops if the tag `nightly` already points to it, or, on the schedule, if the previous completed and not cancelled `nightly.yml` run had the same head, so an unchanged `main` costs nothing after a failed night; a run by hand tests it again (`R-CI-9`, `D-148`).
- `test`: calls `ci.yml` with `all`, so every job runs, with every upgrade path and both examples (`R-CI-2`, `D-169`).
- `snapshot`, with `contents: write`, once `test` passed: builds that commit with `-DskipTests`, recreates the pre-release `nightly` and its tag with the files, checksums and SBOMs of a release, and hands the image's build context to `image` as an artifact (`R-REL-9`).
  Its body is the newest file in `docs/release-notes/` without a tag `v<version>`.
- `image`, in the environment `quay`: `.github/scripts/build-image.sh`, which the release and the respin share, builds the image with Buildx for `linux/amd64` and `linux/arm64` on the digest of the current base image, labels it with the commit, the version, the creation time and the base image, and pushes it with the tag `nightly` (`R-REL-4`, `R-REL-15`, `R-REL-16`).
- `report`, with `issues: write`, if a job failed, also in a run by hand, so the failure report can be tried: runs `.github/scripts/report-failure.sh`, which opens an issue with the label `ci-failure` and the title `<workflow>: <job> fails`, or comments on the open one with the link to the run (`R-CI-12`, `D-150`).

### `weekly.yml`

On a weekly schedule and `workflow_dispatch`, while the repository is private (`D-153`); a failure blocks neither a snapshot nor a release.

- `extended`: `./mvnw -B verify -Pextended` on the head of `main` (`R-CI-10`).
- `report`: as in `nightly.yml`, if `extended` failed on the schedule.

### `keycloak-nightly.yml`

On `workflow_dispatch` only, while the repository is private (`D-153`): the end-to-end tests with `-Pkeycloak-nightly`, which block nothing (`R-CI-11`, `R-CI-13`); the maintainer who starts it reads the result, so it opens no issue.

### `release.yml`

On `workflow_dispatch` with the inputs `commit` and `version` (`D-149`).

- `check`, with `actions: read`: refuses the release unless the version matches `<major>.<minor>.<patch>`, the commit is an ancestor of `origin/main`, the newest `ci.yml` run on a push of that commit succeeded, the tag `v<version>` does not exist, and the commit holds `docs/release-notes/<version>.md` (`R-REL-1`, `R-REL-8`).
- `build`, with `contents: write` and `issues: read`, without the Maven cache, so no other run can change what a release ships: creates the branch `release/<version>` from the commit, runs `versions:set` of the `versions-maven-plugin` pinned in the POM, commits as the GitHub Actions bot with a sign-off, tags `v<version>`, pushes both, builds with `-DskipTests`, writes a `.sha256` file per file, and creates the GitHub Release (`R-REL-2`, `R-REL-3`, `R-REL-6`, `R-REL-8`).
  `.github/scripts/release-notes.sh` writes its body: the notes file, the supported versions and upgrade paths from `supported-versions.json`, and the issues closed as completed since the previous release, the highest lower tag, without those labelled `ci-failure`.
  The release is GitHub's latest release only if its version is the highest.
- `image`, in the environment `quay`: `build-image.sh` builds the image from the tag's build context, labelled with the tagged commit, and pushes it with the tag `<version>`, and with `latest` if the version is the highest, so a patch of an older minor version does not move it (`R-REL-4`, `R-REL-15`, `R-REL-16`).
- `cleanup`, with `if: always()` once `check` passed: deletes the branch `release/<version>`; the tag keeps the commit.

The pushes with the workflow's token start no other workflow, and `ci.yml` runs on pushes to `main` only.

### `respin.yml`

On `workflow_dispatch` with the input `version` only; the daily check waits for [010](../010-public/spec.md) (`R-REL-10`).

- `respin`, in the environment `quay`: downloads the proxy JAR and the ZIP from the GitHub Release, checks them against their checksums, takes the licence list from the ZIP and the Dockerfile from the tag, and builds and pushes with `build-image.sh`, labelled with the tag's commit and the version `<version>-<n>`, where `<n>` is one more than the highest `<version>-<n>` tag that Quay's tag API lists; it moves `<version>` and, if the version is the highest release, `latest`.

### Other files

- `.github/dependabot.yml`: the `github-actions` ecosystem, weekly, with a cooldown of seven days, so a compromised release is likely found before it is proposed (`R-CI-18`, `D-151`).
- `.github/scripts/CheckIds.java`: a single-file Java program that finds the definitions of `C-*`, `R-*`, `D-*`, `DV-*`, `CA-*`, `A-*`, `L-*`, `KF-*` and `TM-*` in `.spec/` and `docs/`, without `attic/`, and fails on an ID defined twice in its scope (`D-155`), so it needs no runtime beyond the JDK (`R-CI-15`, `D-147`).

## Contributing and documentation

- `CONTRIBUTING.md`: issues, the spec flow, the build from source moved from the operations guide, the full verify, one test, the extended tests, debugging the extension and the proxy in the sandbox and the test containers, and the sign-off (`R-DOC-7`, `R-DOC-12`).
- `CODE_OF_CONDUCT.md`: the CNCF Code of Conduct, reports and appeals to the maintainers, linked from `CONTRIBUTING.md` and the README (`R-DOC-42`).
- `SwitchyardEnvironment` opens Keycloak's debug port in each Keycloak container, without suspending, when the system property `switchyard.debug` is `true`, and logs the port it maps to, so a contributor can attach a debugger to the extension in the test containers (`R-DOC-7`).
- With `switchyard.debug`, the proxy's container also opens a debug port, through `JAVA_TOOL_OPTIONS` with the JDWP agent, as its image runs `java` directly.
  `dev/sandbox.sh --debug` passes the property to `exec:java`, which runs in Maven's JVM; the sandbox binds the debug ports of `BLUE`, `GREEN` and the proxy to the sixth, seventh and eighth port after the public port, 8086 to 8088 by default, and prints them with its URLs (`R-SBX-13`, `D-156`).
- `SwitchyardEnvironment.startSandbox` takes a consumer to which each started component reports, and `SandboxMain` prints each line with the seconds since the start (`R-SBX-14`).
- `docs/sandbox.md` gets a section Debug, and the contributing guide points to it for exploring by hand.
- `.github/ISSUE_TEMPLATE/`: `bug.yml`, `feature.yml`, `task.yml` as forms modelled on Keycloak's, with the labels `bug`, `enhancement` and `task`, as issue types need an organization, and `config.yml` with blank issues off and links to `SECURITY.md` and Discussions (`R-DOC-8`, `R-DOC-9`); a change to them alone runs no checks.
- `.github/pull_request_template.md` (`R-DOC-10`).
- `docs/release-notes/0.1.0.md` with the three sections (`R-REL-8`).
- `README.md`: the link to `MAINTAINERS.md`, how Switchyard relates to Keycloak, the trademark notice, the download section (`R-DOC-11`).
- `docs/operations.md`: the supported paths and versions (`R-REL-13`), the download and the verification with the checksums (`R-DOC-12`), the image with its state directory to mount, and the upgrade of Switchyard while it sleeps (`R-REL-14`).
- `docs/threat-model.md`: new `TM-21`, a compromised build or release path, with the mitigations of `R-CI-16`, the environment `quay`, the checksums and the robot account, and the missing attestations as a gap until the repository is public.
- `AGENTS.md`: the version properties, `999.0.0-SNAPSHOT`, and that CI runs JDK 21 while developers may build with JDK 25.

## Decisions

- `D-140` The clusters' versions in tests are properties of their own, separate from the SPI's compile baseline, because a matrix job must not compile the SPI against a newer Keycloak than the oldest it supports; one property for both was rejected for that reason; revisit when the baseline moves to 26.7.
- `D-141` A test that needs a newer Keycloak feature is skipped on a path without it, with an assumption naming the version, because the default run covers it and a failure on an older path would say nothing about Switchyard; a separate test set per path was rejected as hard to keep in step; revisit if skips grow beyond a few tests.
- `D-142` The proxy is built as an uber-JAR only, because operators get one file and the tests must run what ships; keeping fast-jar for tests was rejected, since CI would then test a different layout; revisit if startup time of the uber-JAR matters.
- `D-143` One Dockerfile serves the tests, the sandbox, the release and the respin, and the state directory comes from `COPY --chown`, because the base image has no shell; the inline Testcontainers definition was rejected because it drifts from the release; Jib and Quarkus's container extensions were rejected because the respin must rebuild from a released JAR without Maven; revisit if the base image gains a shell or the proxy moves to a native image.
- `D-144` A module `switchyard-dist` builds the ZIP, because Maven then builds every file that a release publishes and the workflow only uploads; zipping in the workflow was rejected as untested locally; revisit never, unless the ZIP goes away.
- `D-145` `.github/supported-versions.json` is the one list of supported paths, because the matrix, the release notes and the check against the POM read it; a matrix inline in the workflow was rejected, since the release notes would repeat it; revisit when Maven reads the versions from it.
- `D-146` The path filter is a script on `git diff`, because each third-party action is a supply-chain risk (`R-CI-16`); `dorny/paths-filter` was rejected for that reason; revisit if the filter grows complex.
- `D-147` Scripts are Bash, checked by ShellCheck, and the ID check is a single-file Java program, so CI needs no runtime beyond the JDK and Node for the Markdown rules; Python was rejected as one more runtime; revisit if a script grows past a page.
- `D-148` The snapshot is the pre-release and tag `nightly`, recreated, and its commit is the head of the newest successful CI run on `main` that is still in its history, because GitHub keeps that record; a branch tracking green commits was rejected as state to maintain; revisit if GitHub's run retention drops below a day.
- `D-149` The release creates the branch `release/<version>` for the commit of `versions:set`, tags it and deletes the branch, as `R-REL-2` requires, and commits as the Actions bot with a sign-off, so the DCO holds; a release without a version commit was rejected, since the JARs would carry `999.0.0-SNAPSHOT`; revisit never.
- `D-150` A failed scheduled job opens one issue per job with the label `ci-failure` and then comments on it, so repeated failures do not flood the tracker; one issue per run was rejected for that reason; revisit never.
- `D-151` Dependabot proposes updates of the pinned actions weekly, because SHA pins otherwise keep old versions with known issues; updating them by hand was rejected as forgotten; Maven updates stay manual, since each Keycloak or Quarkus update is a decision (`C-2`); revisit when Renovate or Dependabot covers Maven safely.
- `D-154` A push compares with the head of the newest successful run on the branch that is still in its history, not with the previous commit, so the changes of a failed or cancelled run are tested again until a run passes, and a documentation commit after a failed one cannot turn `main` green; a newer push to `main` therefore cancels the older run, as on a pull request, and a push that changes only Markdown files outside the modules, `.spec/` and `docs/` skips the build and tests; a run by hand always builds and tests; the full pipeline for every push was rejected for its cost, as small documentation commits are frequent and each run takes about ten minutes, and a tag on the last green commit was rejected, as moving it needs a token that can write; revisit if a documentation change can break the build.
- `D-155` The ID check counts a definition once per group: the decision log, the registers, the specs and plans, and the user docs, because the log repeats the plans' decisions, the registers repeat what the specs introduce and the operations guide repeats the limitations; a requirement counts once per file, because a later spec restates the requirements it changes; a list item that starts with an ID and a colon only summarises; marking each restatement was rejected, as the older specs do not; revisit if two specs define the same new requirement by mistake.
- `D-156` The sandbox binds the debug ports to fixed host ports after its other ports, while the tests keep random ports and log them, because a contributor keeps one remote debug configuration per component in the IDE, and a test environment runs next to other things; the components never wait for a debugger, so the sandbox starts as usual.
- `D-169` Pushes and pull requests run the matrix and the examples only on changes to them or with the label `full-ci`, and the nightly workflow runs every job before it publishes, because a full run costs about 49 of the 3,000 billed minutes a month; every job on every change was rejected for its cost; revisit when the repository is public or a break only they catch reaches `main` twice.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-CI-5`, `R-CI-6`, `D-141` | the full verify locally, and one matrix path locally with the overrides |
| `R-REL-5`, `R-REL-16`, `R-REL-17`, `A-56` | the full verify with the image from the shared Dockerfile; `SandboxIT`; `podman inspect` of the labels and `/licenses` |
| `R-REL-3`, `R-REL-6` | `./mvnw -B package` and a review of the ZIP and the SBOMs |
| `R-CI-1` … `R-CI-4`, `R-CI-7`, `R-CI-8`, `R-CI-14` … `R-CI-17` | a pull request on the repository: one changing code, one changing only Markdown, one with an unsigned commit, one with a failing test (`A-57`) |
| `R-CI-9` … `R-CI-13` | `workflow_dispatch` of `nightly.yml`, `weekly.yml` and `keycloak-nightly.yml`, once with a forced failure |
| `R-REL-1`, `R-REL-2`, `R-REL-4`, `R-REL-7` … `R-REL-9`, `R-REL-15` | the release workflow on a fork with its own registry repository, then the release of `0.1.0`; `sha256sum -c` of each file |
| `R-REL-10` | `workflow_dispatch` of `respin.yml` on the fork |
| `R-REL-12` … `R-REL-14`, `R-DOC-7` … `R-DOC-12`, `R-DOC-42`, `R-CI-18` | review |
| `R-SBX-13`, `R-SBX-14` | `SandboxIT` for the progress lines; `dev/sandbox.sh --debug` by hand, with `jdb` attached to each of the three ports |

## Risks

- Tests may assume more about the newer cluster than `D-141` gates; the first matrix runs show them, and a path that needs a change in the extension stops the task for a report, since code changes are out of scope.
- The repository is private, so each CI minute counts against the account's monthly minutes; the weekly and on-demand runs and the path filter keep the use down, and the CI task reports the minutes of a week.
- GitHub's runners have 4 CPUs and 16 GB of memory; the full verify takes about 5 minutes locally and may take much longer there, and the matrix triples it; the CI task reports the runtimes.
- Testcontainers builds the image with Docker on the runners and with Podman locally; the Dockerfile uses only instructions that both support without BuildKit.
- The uber-JAR changes how Quarkus loads classes; the full verify runs it.
- The first run of the docs check finds existing violations; fixing them is a task of its own.
