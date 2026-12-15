# 035 Automatic security respin: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `035 T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
Do not push a test branch, create hosted test resources or publish a production release, snapshot or respin as a test without the maintainer's agreement.

## Handover

T-359 verified both Hummingbird RPM databases and representative RPM ordering on a hosted Ubuntu 24.04 runner; the [plan](plan.md#hosted-rpm-evidence) records the results and Docker's platform-digest constraint.
T-360 selects the stable release through the paginated GitHub API, pins the images and compares both RPM inventories without starting a container.
The helper leaves the shared Docker image cache intact and removes only containers it created.
T-361 matches changed packages against Red Hat's advisory and CVE data, with the pre-filter and epoch handling of `DV-3`.
The real PAM advisory reports its Important CVE on both architectures.
T-362 adds the daily and manual check and dispatches the existing respin from a separate least-privilege job; failures appear in the workflow runs.
T-363 exercised token dispatch, serialization, pending-run cancellation and failure reporting on an isolated hosted branch; the [plan](plan.md#hosted-dispatch-evidence) records its limitations.
The full verify passed in 10:02, above the 7:30 budget, after regenerating a stale Quarkus test model and downloading missing dependencies.
The maintainer accepted the feature.
T-365 folded the requirements, assumptions and `D-331` into [CI and release](../../capabilities/ci-and-release.md), updated the remaining 010 respin idea and reviewed the living documents.
The release notes, operations guide, threat model and roadmap reflect the feature; the README, PRFAQ, architecture, reference, slides, limitations, personas, feedback, developer guide and agent instructions need no change.
All tasks are complete; the feature is frozen.

## Phase A: automatic security respin

- [x] **T-359 The hosted runner reads and compares hardened RPMs.**
  On an isolated hosted Ubuntu runner, verify the installed RPM reads a real Hummingbird SQLite database without starting the image and compares versions, including epochs, numeric segments, tilde and caret (`D-331`).
  Check both supported architectures and record the runner image, tool versions, commands and results in the plan.
  Obtain the maintainer's agreement before pushing the isolated test branch or creating its hosted resources.
  Done when: both inventories are readable and nonempty, representative version comparisons match RPM ordering, and the evidence is recorded.
  If the runner cannot perform these checks, stop for a plan change rather than treating an unreadable database as empty.

- [x] **T-360 Both image inventories are compared without running image code.**
  Add the plan's image-inspection and inventory helpers to select the highest stable release, pin both image indexes, validate the released image's base labels and compare the two platforms' installed RPMs (`R-REL-27` to `R-REL-29`, `R-REL-33`, `R-REL-34`).
  Extract only the needed files without starting either image, clean up only resources the run creates, and compare `noarch` packages for each platform.
  Done when: focused tests cover release selection and failure, unchanged digests, changed packages, additions and removals, both architectures, missing or duplicate platforms, unexpected labels, invalid or unreadable databases and cleanup on failure; workflow and shell linters pass.
  Prerequisites: T-359.

- [x] **T-361 Red Hat advisory data identifies available fixes.**
  Add batched, paginated Red Hat API queries, CSAF product and package matching, per-CVE severity and native RPM EVR comparison as described in the plan (`R-REL-29` to `R-REL-31`, `R-REL-33`, `R-REL-34`, `D-329`).
  Report the qualifying package, architecture, old and new versions, advisory, CVE and severity, without a persistent index.
  Done when: focused offline fixtures cover the `pam-libs` example, both architectures and `noarch`, Moderate, Important, Critical and Low severities, unrelated products, fixed-version boundaries, malformed product links, missing CVEs, API and pagination failures, non-security updates and repeated stateless runs; representative EVRs are checked against real RPM.
  Prerequisites: T-360.

- [x] **T-362 A qualifying fix starts the existing respin.**
  Add the daily and maintainer-started workflow and the separate least-privilege dispatch job, passing the selected version to the existing respin on `main` and recording the dispatched run's URL (`R-REL-10`, `R-REL-27` to `R-REL-36`, `D-330`).
  Preserve the shared release lock, existing publication checks and credentials; a test or non-production branch must not dispatch the production workflow.
  Add the focused checks to `.github/scripts/ci-lint.sh`.
  Update the operations guide, next release notes and threat model for the changed behavior and trust path in this task.
  Done when: fixtures cover scheduled and manual paths, a qualifying fix dispatching once, no-fix paths, failed dispatch, the selected version, credential boundaries and unchanged respin publication gates; workflow, shell and documentation checks pass.
  Prerequisites: T-361.

- [x] **T-363 Hosted checks exercise dispatch without production publication.**
  Exercise the real hosted runner and an isolated test-only workflow destination with `GITHUB_TOKEN`, the production-shaped concurrency group, selected-version dispatch and a deliberately failed respin (`R-REL-10`, `R-REL-30`, `R-REL-32`, `R-REL-35`, `R-REL-36`).
  Obtain the maintainer's agreement before pushing the test branch or creating hosted resources; do not merge test-only adaptations or change production tags.
  Record run links, results and what the test cannot establish about production dispatch or Quay credentials in the plan.
  Run the workflow and documentation checks and `./mvnw -B verify`, reporting its runtime and raising a budget overrun with the maintainer.
  Done when: the isolated dispatch and failure scenarios pass, each applicable requirement has evidence, the full verify passes and its runtime and hosted limitations are recorded.
  If a safe hosted destination is unavailable, report the blocker instead of publishing to production.
  Prerequisites: T-362.

- [x] **T-364 The maintainer accepts the feature.**
  The maintainer reviews the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [x] **T-365 Fold into the capability file.**
  Move the new and restated requirements and verification into the CI and release capability, and fold single-requirement decisions into their requirements.
  Update the relevant 010 idea without changing a frozen feature.
  Review the PRFAQ, README, operations guide, release notes, threat model and other living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: documentation checks and `CheckIds.java` pass, every requirement is in the capability file, the phase's full verify has passed with its runtime reported, and the spec, plan and tasks are frozen.
  Prerequisites: all other tasks.
