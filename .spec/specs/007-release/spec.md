# 007 Continuous integration and releases

Status: accepted; frozen.

The requirements now live in the [CI and release capability](../../capabilities/ci-and-release.md); this spec is history, with the review's decisions.

## Goal

Every commit on `main` is built and tested in CI, and a maintainer releases any commit whose CI passed, without testing it again.
Operators download a released Switchyard extension and proxy, as files or as a container image, and can verify with checksums that the files they run are the ones this repository published.
The first releases go to preview users while the repository is still private; everything here works for a private repository (`D-153`).
Contributors, who mostly contribute to the specifications, know how to report a bug, request a feature or propose a change.

## Scope

In scope:

- GitHub Actions workflows: CI on `main` and on pull requests, nightly snapshots, weekly runs of the extended tests, a test against Keycloak's nightly build that a maintainer starts, and a release workflow.
- Checks for pull requests that change only the docs and specifications, the sign-off check, and the hardening of the workflows.
- The test matrix of supported Keycloak versions, with Keycloak 26.7 as a new supported version.
- The artifacts of a release and of a snapshot, their checksums and their SBOMs.
- A contributing guide, issue templates and a pull request template, modelled on Keycloak's.
- Debug ports and startup progress in the developer sandbox, so a contributor can explore the extension and the proxy with a debugger.
- The user-facing docs that a release changes: download and verification, supported versions, changelog.

Out of scope:

- Publishing to Maven Central.
- Keycloak 26.4 as a source version, unless the community asks for it.
- Databases other than PostgreSQL in the test matrix, until someone asks for them.
- JDK 25 in CI; it is untested.
- Container images for `ppc64le` and `s390x`, which the hardened base image does not offer (`D-138`).
- A support policy for older Switchyard releases; it is too early for one.
- Build provenance attestations, which GitHub creates in a private repository only with Enterprise Cloud; they wait until the repository is public (`D-152`, [010](../010-public/spec.md)).
- The daily, automatic respin, because a private repository pays for each CI minute (`D-139`, [010](../010-public/spec.md)).
- Changes to the modules' code, beyond what packaging and the version properties need.

## Terms

- **CI**: the workflow that builds and tests a commit on `main` or a pull request.
- **Green commit**: a commit on `main` whose CI run passed.
- **Snapshot**: a build of the latest green commit, published under the name `nightly`, which the next snapshot replaces.
- **Maintainer**: anyone with write access to the repository, who can start the workflows by hand; no further approval applies.
- **Respin**: a new build of a released version's container image on a newer base image, with the same proxy JAR.

## Requirements

### CI

- **R-CI-1** WHEN a commit is pushed to `main` and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, or a maintainer starts the CI by hand, THE CI SHALL run the full verify (`./mvnw -B verify`) with JDK 21, including the end-to-end tests from Keycloak 26.6 to 26.8 with the rollback.
- **R-CI-2** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes `.github/supported-versions.json` or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL also run the end-to-end tests, with the rollback, for each other supported upgrade path as a test matrix: from Keycloak 26.6 to 26.7, from 26.7 to 26.8, and from the oldest supported 26.8 patch release to the latest (`C-2`).
- **R-CI-3** WHEN a pull request is opened or updated and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, THE CI SHALL run as for a commit on `main`; otherwise it SHALL not run.
- **R-CI-4** THE CI SHALL run the end-to-end tests against PostgreSQL only.
- **R-CI-5** THE build SHALL take each Keycloak version of the matrix from version properties, so a matrix job sets them on the command line, and the full verify on a developer's machine keeps testing from 26.6 to 26.8 only.
- **R-CI-6** THE end-to-end tests SHALL install on each cluster the test framework's remote providers, which shift a node's clock (`D-11`), in that cluster's Keycloak version.
- **R-CI-7** THE CI SHALL keep the test reports and the containers' logs of a failed run as workflow artifacts.
- **R-CI-8** THE build and the workflows SHALL take PostgreSQL, Jaeger and other community images from Docker Hub through `mirror.gcr.io`, never from Docker Hub directly, and keep the community images rather than hardened ones, so a later Compose setup shows the images operators know; images with a registry of their own, such as Keycloak's and the Red Hat Hardened Images, come from that registry (`D-137`).
- **R-CI-14** WHEN a pull request is opened or updated, THE CI SHALL check that every commit carries a `Signed-off-by` line (DCO), whatever files it changes.
- **R-CI-15** WHEN a commit is pushed to `main`, or a pull request is opened or updated, and it changes Markdown files, THE CI SHALL check them without building the code: their structure with `markdownlint-cli2`, one sentence per line with the rule `markdownlint-rule-max-one-sentence-per-line`, relative links and their anchors with `lychee` in offline mode, and with a small script that each ID such as `R-*`, `D-*` or `L-*` is defined only once; it SHALL not check external links, which fail for reasons outside the change.
- **R-CI-16** THE workflows SHALL pin each action by its commit SHA, give each job only the permissions it needs, with read-only as the default, and run code from pull requests without secrets and without a token that can write; WHEN a commit or a pull request changes a workflow or a shell script, THE CI SHALL check the workflows with `actionlint` and `zizmor` and the shell scripts, including the workflows' `run` steps, with ShellCheck, and fail on a finding.
- **R-CI-17** THE CI SHALL end each run with one summary check that always runs, passes only if every job that ran passed, and passes when the path filter of `R-CI-3` skipped the tests, so `main`'s branch protection requires this one check.
- **R-CI-18** THE repository SHALL let Dependabot propose updates of the pinned actions once a week, so the SHA pins of `R-CI-16` do not age without notice; Maven dependencies stay manual, because a Keycloak or Quarkus update is a decision of its own (`C-2`, `D-151`).

### Scheduled runs

- **R-CI-9** WHEN scheduled once a day, or started by a maintainer, THE nightly workflow SHALL run every job of the CI on the latest commit on `main`, with every upgrade path of `R-CI-2` and both examples, and publish a snapshot of that commit when they pass, unless the previous snapshot was built from the same commit, or, when scheduled, the previous nightly run tested the same commit, whatever its result.
- **R-CI-10** WHEN scheduled once a week, or started by a maintainer, THE weekly workflow SHALL run the extended tests (`-Pextended`, `C-15`) on the latest commit on `main`.
- **R-CI-11** WHEN started by a maintainer, THE Keycloak nightly workflow SHALL run the end-to-end tests from the latest supported Keycloak version to Keycloak's nightly build and back, so a change in the Keycloak internals that Switchyard uses, and the next major version, show up before Keycloak releases them; it SHALL take the nightly image from `quay.io/keycloak/keycloak:nightly`, and the test framework's remote providers of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`), which only this run adds to the build.
- **R-CI-12** WHEN a job of the nightly or the weekly workflow fails on a schedule, and no open issue for that job exists, THE workflow SHALL open an issue that names the job and links the run; WHEN such an issue is open, it SHALL add a comment with the link instead.
- **R-CI-13** A failure of the test against Keycloak's nightly build SHALL not block a snapshot or a release.

### Release

- **R-REL-1** WHEN a maintainer starts the release workflow with a commit ID and a version `<major>.<minor>.<patch>`, THE release workflow SHALL refuse the release, unless the commit is on `main`, its CI passed, and no tag for that version exists.
- **R-REL-2** WHEN the release workflow accepts a release, it SHALL create a temporary branch from the commit, set the version in all POMs in one commit there, create the tag `v<version>` on that commit, build the artifacts without running the tests, publish them, and delete the temporary branch; `main` stays unchanged.
- **R-REL-3** THE release SHALL publish a GitHub Release with the extension JAR, the proxy as a standalone JAR, and a distribution ZIP that holds both JARs, a short README with the steps to install them, the licence, the examples ready to run, the helper scripts and the user docs of that release (amended by [008](../008-adoption/spec.md)).
- **R-REL-4** THE release SHALL publish the proxy as a container image on `quay.io/ahus1/switchyard`, which is public also while the repository is private, tagged with the version, and move the tag `latest` to it; a snapshot publishes the image with the tag `nightly`.
- **R-REL-5** THE container image SHALL run the standalone proxy JAR on the Red Hat Hardened Image with the Java 21 runtime, the smallest of them (`registry.access.redhat.com/hi/openjdk:21-runtime`), and the end-to-end tests and the sandbox SHALL build the proxy image from the same image definition, on the same base image, so CI tests what a release ships; as the base image has no shell, the definition SHALL create the proxy's state directory without running a command in it.
- **R-REL-6** THE release and the snapshot SHALL attach a SHA-256 checksum and an SBOM for each file (`D-152`).
- **R-REL-7** THE release workflow SHALL need no secrets other than the repository's own token and the credentials of a robot account that can push only to `quay.io/ahus1/switchyard`, kept as the secrets `QUAY_USERNAME` and `QUAY_PASSWORD` of the GitHub environment `quay`, which only workflows running from `main` may use.
- **R-REL-8** THE repository SHALL hold the notes of each coming release in `docs/release-notes/<version>.md`, edited on `main` until the release, with the sections Highlights, Upgrading, for what operators must do or know, such as changed settings, and Known issues; WHEN a maintainer starts a release, THE release workflow SHALL refuse it unless that file exists, and use it as the body of the GitHub Release, followed by the supported Keycloak versions and the list of issues closed since the previous release.
- **R-REL-9** THE snapshot SHALL publish the same files and image as a release, as a GitHub pre-release named `nightly` with the version of `main`, which the next snapshot replaces, and whose body is the newest file in `docs/release-notes/` without a release.

- **R-REL-15** THE container image SHALL be built for `amd64` and `arm64`, the architectures of the base image, and published as one multi-architecture image under each tag (`D-138`).
- **R-REL-16** THE container image SHALL carry the OCI labels for its source repository, commit, version, creation time, licence, title, and base image name and digest.
- **R-REL-17** THE distribution ZIP and the container image SHALL hold the list of third-party dependencies that the JARs bundle, with their licences, generated by the build.

### Supported versions

- **R-REL-10** WHEN a maintainer starts the respin workflow with a released version, THE respin workflow SHALL build the container image again from that release's proxy JAR on the current base image, without building the JAR again, push it with the tag `<version>-<n>`, where `<n>` counts the respins of that version from 1, and move the tags `<version>` and, for the latest release, `latest` to it; a respin SHALL not change the GitHub Release, and the new tag and the image's labels (`R-REL-16`) are its only record.
- **R-REL-12** THE version on `main` SHALL be `999.0.0-SNAPSHOT`, as on Keycloak's `main`, so no release changes `main`.

- **R-REL-13** THE operations guide SHALL list the supported upgrade paths that the matrix of `R-CI-2` tests, from and to Keycloak 26.6, 26.7 and 26.8, and the Keycloak versions that each Switchyard release supports.
- **R-REL-14** THE operations guide SHALL say how to upgrade Switchyard itself while it sleeps, between two Keycloak upgrades, since both clusters run the same Switchyard version (`C-2`).

### Contributing

- **R-DOC-7** THE repository SHALL hold a contributing guide that says how to report a bug, request a feature and propose any other change as a task, how a change to the specifications flows from the constitution to the tasks, and what a code contribution needs: JDK 21, the full verify, running one test and the extended tests, debugging the extension inside the test containers, and the sign-off (DCO); `AGENTS.md` stays the guide for coding agents.
- **R-DOC-8** THE repository SHALL hold issue templates for a bug, a feature and a task, modelled on Keycloak's, where the bug template asks for the Switchyard version, the Keycloak versions of `BLUE` and `GREEN`, the database, the platform and the mode at the time, and asks to reproduce the bug on the latest release or snapshot.
- **R-DOC-9** THE issue chooser SHALL disable blank issues and link the security policy and GitHub Discussions, the place for questions and reports of upgrades that worked.
- **R-DOC-10** THE repository SHALL hold a pull request template that asks for the issue it closes and the specification it changes or implements, and whether the change needs a line in the coming release notes.
- **R-DOC-11** THE README SHALL link `MAINTAINERS.md`, say how Switchyard relates to the Keycloak project, and keep the notice that Keycloak is a trademark of The Linux Foundation.
- **R-DOC-42** THE repository SHALL hold a code of conduct that, as Keycloak's does, adopts the CNCF Code of Conduct and says how to report a violation and appeal a ban; reports go privately to the maintainers of `MAINTAINERS.md`, since Switchyard is a separate project from Keycloak (user decision); the contributing guide and the README SHALL link it.
- **R-DOC-12** THE operations guide SHALL say how to download and verify the artifacts, and the contributing guide SHALL take over how to build from source.
- **R-SBX-13** WHEN a contributor starts the sandbox with `--debug`, THE sandbox SHALL open a debug port without suspending in each Keycloak cluster and in the proxy, on fixed host ports after its other ports, `BLUE`, `GREEN`, then the proxy, bound like them, and print them with its URLs, so an IDE keeps one remote debug configuration per component across restarts and for each new `GREEN` (`D-156`).
- **R-SBX-14** WHILE the sandbox starts, THE sandbox SHALL print a line for each component that is ready, with the seconds since the start, and say that the first start downloads the images, so a contributor sees progress during the minutes before it prints its URLs.

## Assumptions

- **A-53** Releases and snapshots are rare and cheap to rebuild, so building them without the tests is safe, as long as the commit's CI passed with the same JDK and Maven wrapper.
- **A-54** A release built from a temporary branch differs from its green commit only in the POM versions, which no test depends on.
- **A-55** A run from the oldest to the latest 26.8 patch release covers the patch releases in between, and a switch between two clusters on the same Keycloak version, as for a database upgrade or a move to new infrastructure, is covered by the patch release run.
- **A-56** The standalone proxy JAR runs on the hardened image without a shell or a package manager; the plan verifies this, and falls back to `ubi9/openjdk-21-runtime` if it does not.
- **A-57** Workflows and templates are verified by running them, on a fork for the release workflow, not by automated tests (`C-15`).
- **A-58** The `arm64` image runs the same proxy JAR on the same base image as the `amd64` image that CI tests, so it needs no test run of its own.
- **A-59** Preview users get read access to the repository, so they can download the files of a release; the image needs no access (`D-153`).

## Open questions

None.

## Decisions from the review

- The image is published to `quay.io/ahus1/switchyard`.
- Tests run in CI only on `main` and on pull requests that change code; a release does not run them again, and `main` stays at `999.0.0-SNAPSHOT` (`D-134`).
- The matrix is as small as the supported paths allow: PostgreSQL, JDK 21, no same-version run and no run of the same patch release (`D-135`).
- The proxy ships as an image on a Red Hat Hardened Image, as a standalone JAR for operators who build their own image, and with the extension in a distribution ZIP (`D-136`).
- Docker Hub images come through `mirror.gcr.io`, because Docker Hub limits pulls (`D-137`).
- Release notes are a file per coming release, `docs/release-notes/<version>.md`, edited on `main`; the workflow adds the supported versions and the closed issues.
- Anyone with write access may start a release or a respin, without a further approval.
- A maintainer starts each respin; the daily, automatic respin when the base image's packages change waits until the repository is public, because a private repository pays for each CI minute (`D-139`, [010](../010-public/spec.md)).
- The image is built for `amd64` and `arm64`; Power and IBM Z wait until the hardened base image offers them (`D-138`).
- Pull requests that change only Markdown get a docs check without external links, which are flaky, and the sign-off check; the workflows are hardened against code from forks and checked with `actionlint`, `zizmor` and ShellCheck.
- A support policy for older releases waits until there are some.
- The first release goes to preview users from the private repository: they get read access to it, the image on `quay.io` is public, and, to save CI minutes, the extended tests run weekly and the test against Keycloak's nightly build only when a maintainer starts it; daily runs of both wait until the repository is public (`D-153`, [010](../010-public/spec.md)).
- Attestations wait until the repository is public, since the maintainer's plan does not create them for a private repository; checksums and SBOMs stay (`D-152`).

## Known limitations

None new.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-2` | `R-CI-1`, `R-CI-2`, `R-CI-5`, `R-CI-6`, `R-CI-11`, `R-REL-13`, `R-REL-14` |
| `C-15` | `R-CI-1` … `R-CI-3`, `R-CI-10`, `R-CI-15`, `R-REL-5`, `A-57` |

## Sources

The stakeholder walkthroughs after Milestone 2e: a security reviewer (supply chain), a new contributor, a Keycloak maintainer (nightly builds), a community evangelist (ownership, feedback channels, changelog) and a migration consultant (compatibility and support policy); the maintainer's review of this draft.
