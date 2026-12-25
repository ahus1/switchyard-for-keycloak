# 039 Unpinned Keycloak nightly: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and the checks appropriate to its complexity pass.
The coordinator then ticks the box, updates the handover, and commits with a first line `039 T-n: what now holds`.

## Handover

Done: the feature is frozen; its requirements live in [CI and release](../../capabilities/ci-and-release.md) and [Sandbox and tests](../../capabilities/sandbox-and-tests.md).

## Phase 1: the unpinned nightly

- [x] **T-452 Test the moving Keycloak nightly daily.**
  Remove the pin from `pom.xml`, the nightly providers and the end-to-end settings; rewrite `keycloak-nightly.yml` for the schedule, the digest in the summary and the failure report; remove the update workflow, its scripts, CI's gate and their tests (`R-CI-11`, `R-CI-12`, `R-TST-25`, withdrawn `R-CI-21` to `R-CI-26`).
  Done when: `dev/ci.sh lint docs` passes, `./mvnw -B -o test-compile -DskipTests` passes, and `./mvnw -B verify -pl switchyard-e2e -am -Pkeycloak-nightly -Dit.test=NightlyEventsIT` passes against the current nightly.
  Prerequisites: none.
  Outcome: the pin, its update workflow and CI's gate are gone; `keycloak-nightly-digest.sh` writes the tested digest to the run summary; `NightlyEventsIT` passed in 1m49s against `quay.io/keycloak/keycloak@sha256:e54e9ec0552d289473e822b95d8f81828291f251f9a908daecb0758ec3c9847f` and `999.0.0-SNAPSHOT`.

- [x] **T-453 Fold into the capability files.**
  The restated and withdrawn requirements move into their capability files; `D-335` and `D-336` move to the superseded decisions; the testing guide, `CONTRIBUTING.md`, the architecture guide, the security baseline, the threat model, the persona and the roadmap are current.
  Done when: `java .github/scripts/CheckIds.java` passes and the spec, plan and tasks are `frozen`.
  Prerequisites: T-452.
  Outcome: the capability files hold the restated and withdrawn requirements, `D-335` and `D-336` are superseded, the guides, the threat model, the persona and the roadmap are current; the release notes need no line, as the change is internal to CI.
