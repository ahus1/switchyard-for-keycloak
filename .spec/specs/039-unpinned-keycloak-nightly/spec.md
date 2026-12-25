# 039 Unpinned Keycloak nightly

Status: accepted; not frozen.

## Goal

The end-to-end tests against Keycloak's nightly build run every day on the moving tag `nightly` and the matching `999.0.0-SNAPSHOT` artifacts, without a pin in `pom.xml` and without the daily pull requests that proposed a new pin.
quay.io keeps a nightly image only until the next one replaces it, so a committed pin stops resolving within a day, and the update pull requests could not keep it current (user input).
It is the first remaining item of Milestone 2 in the [roadmap](../../roadmap.md).

Personas: the [Keycloak maintainer](../../personas.md#keycloak-maintainer) wants a nightly run against Keycloak's next version that shows a change in the internals that Switchyard uses before Keycloak releases it; maintainers want no pull requests to review for it, and an issue when it fails.

## Scope

In scope:

- The workflow Keycloak nightly runs on a daily schedule and when a maintainer starts it, on the moving tag and the latest snapshots, with an issue on a scheduled failure.
- Removing the pin, the update workflow, their scripts and tests, and CI's check of a pull request that changes the pin.

Out of scope:

- Switchyard's own nightly snapshot (`nightly.yml`, `R-CI-9`), which is built from Switchyard's commits and is not affected.
- Declaring the Keycloak nightly supported (`R-CI-13`).

## Terms

- **Keycloak nightly**: the image `quay.io/keycloak/keycloak:nightly` and the Maven artifacts of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository, which Keycloak publishes once a day.

## Requirements

### [CI and release](../../capabilities/ci-and-release.md)

None new; see the restated requirements below.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

None new; see the restated requirements below.

## Restated and withdrawn from earlier specs

- **R-CI-11** (restated) WHEN scheduled daily or started by a maintainer, THE Keycloak nightly workflow SHALL run the default and the extended end-to-end tests from the latest supported Keycloak version to `quay.io/keycloak/keycloak:nightly` and back, on the latest commit of the branch it runs on.
  It SHALL use the test framework's remote providers and the other Keycloak artifacts of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`), which only this run adds to the build, and it SHALL have no write permission other than the failure report of `R-CI-12`.
- **R-CI-12** (restated) WHEN a job of the nightly, the weekly or the Keycloak nightly workflow fails on a schedule, and no open issue for that job exists, THE workflow SHALL open an issue that names the job and links the run; WHEN such an issue is open, it SHALL add a comment with the link instead.
- **R-TST-25** (restated) WHEN a suite of the Keycloak nightly workflow ends, THE workflow SHALL record in the run's summary the image digest that the suite tested, so a result identifies the build even after the tag has moved.
- **R-CI-21** (withdrawn) the pin is gone, so nothing compares a stored digest with the current one.
- **R-CI-22** (withdrawn) no pull request proposes a pin.
- **R-CI-23** (withdrawn) the scheduled run of `R-CI-11` tests each new nightly instead of a pull request.
- **R-CI-24** (withdrawn) no pull request proposes a pin.
- **R-CI-25** (withdrawn) a failure of the scheduled run is reported by `R-CI-12`.
- **R-CI-26** (withdrawn) no pull request proposes a pin.
- `A-93` (restated) A Keycloak nightly image is available under the tag `nightly`, and its snapshot artifacts are published from the same build, but its version and contents can change before the release, and quay.io keeps only the latest image.
  Verified by: the pin of 030 stopped resolving within a day (user input).

## Assumptions

None new; `A-93` is restated above.

## Ideas for the plan

None.

## Open questions

None.
