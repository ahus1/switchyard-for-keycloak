# 039 Unpinned Keycloak nightly: technical plan

Status: accepted; not frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).

## Spec changes

None.

## Versions

None; the profile `keycloak-nightly` resolves `999.0.0-SNAPSHOT` instead of timestamped snapshots.

## Design

No module of Switchyard changes; only the end-to-end tests, the build and the workflows do.

- `pom.xml`: the `keycloak.nightly.*` pin properties go.
  The profile `keycloak-nightly` keeps `keycloak.green.version` at `999.0.0-SNAPSHOT`, and the green providers follow it, as for a release.
- `switchyard-e2e-nightly-providers/pom.xml`: the private API and services resolve `999.0.0-SNAPSHOT`.
- `switchyard-e2e`: `NightlyPin` and `NightlyPinTest` go; `E2eSettings` drops the pin and its evidence file, and `keycloakImage` returns `quay.io/keycloak/keycloak:<tag>`, which is `nightly` for the snapshot.
  `switchyard-e2e.properties` drops the pin lines.
- `.github/workflows/keycloak-nightly.yml`: a daily schedule at 14:23 UTC, after Keycloak's nightly build, and `workflow_dispatch`; two jobs, `default` and `extended`, each running `./mvnw -B -U verify -pl switchyard-e2e -am -Pkeycloak-nightly`, with `-Pextended` for the second; `-U` takes the latest snapshots despite the Maven cache.
  After its tests, each job writes the repository digest of the local `nightly` image to the run's summary (`R-TST-25`).
  A `report` job with `issues: write` runs `report-failure.sh` on a scheduled failure (`R-CI-12`); the workflow itself has `contents: read`.
  `workflow_call` and its inputs go, as no other workflow calls it.
- `.github/workflows/ci.yml`: the `nightly` output of `changes`, the `nightly` job and the summary's gate on it go.
- `keycloak-nightly-update.yml`, `nightly-pin.sh`, `nightly-update.sh` and `test-nightly-update.sh` go; `test-keycloak-nightly.sh` shrinks to checks of the new workflow; `ci-lint.sh` drops the removed test.

## Decisions

- **D-385** Test the moving tag `nightly` and `999.0.0-SNAPSHOT` daily in the workflow Keycloak nightly, without a pin, and report a scheduled failure as an issue.
  Why: quay.io keeps a nightly image only until the next one replaces it, so a pin stops resolving within a day; the two suites of a run may rarely see different builds when Keycloak publishes between them, which the digest in the run's summary shows (user decision).
  Alternatives rejected: resolving the tag once per run to a digest that both suites share, which adds the machinery of the pin for a rare case; running it only when a maintainer starts it, or inside the weekly workflow, as a separate daily workflow shows a change in Keycloak soonest.
  Revisit: if Keycloak keeps its nightly images longer.
  Supersedes `D-335` and `D-336`.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-CI-11`, `R-CI-12`, `R-TST-25` | `test-keycloak-nightly.sh` in `ci-lint.sh`: the schedule and the dispatch, read-only jobs, both suites on the profile with `-U`, the digest in the summary, the report only on a schedule; a dispatched run of the workflow on `main` |
| `R-CI-21` … `R-CI-26` (withdrawn) | the update workflow, its scripts and CI's gate are gone; `actionlint` and `zizmor` in `ci-lint.sh` |

## Documents to update

- The testing guide's section on the Keycloak nightly, `CONTRIBUTING.md`, the architecture guide's tests line, the security baseline and the threat model.
- The capability files of CI and release and of sandbox and tests, the decision log, the persona of the Keycloak maintainer and the roadmap.
- The release notes of 0.6.0: none, as the change is internal to the project's CI.

## Risks

- A daily run of both suites costs CI minutes every day, also when Keycloak's nightly has not changed; the pin's update ran the suites only on a change.
