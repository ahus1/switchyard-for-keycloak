# 036 Maven dependency updates: tasks

Status: accepted.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `036 T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
When a risk of the plan becomes a problem, the simpler solution wins over the complete but complex one, and the gaps of the simple solution go to the maintainer for discussion.
Do not push a branch, open a pull request or change repository settings without the maintainer's agreement.

## Handover

T-377 ran the Dependabot CLI on a copy of the POMs; the [plan](plan.md#findings-of-t-377) records the entry that follows.
The 26.8 test target stays manual (`D-343`), so `R-CI-31` and the plan were reduced.
T-378 found no gate on Dependabot's findings or runs.

## Phase A: Dependabot proposes Maven updates

- [x] **T-377 What Dependabot sees of the POMs is known.**
  Run the Dependabot CLI on a copy of the repository in `dev/.generated/`, with the planned entry, and record in the plan which of `quarkus.platform.version`, `keycloak.baseline.version` and `keycloak.latest.version` it proposes updates for, whether the `ignore` rules tell the baseline from the target apart, and whether a fourth-part Quarkus change counts as a patch (`D-338`, `D-340`).
  Done when: the plan records the results and the entry that follows from them.
  If a result differs from the plan, keep the simple entry that works, state the gap in the plan and stop for the maintainer.

- [x] **T-378 No gate turns on Dependabot.**
  Read the workflows and, with `gh`, the rulesets and required checks, and record that none fails a pull request, release or snapshot on a Dependabot alert or a failed Dependabot run (`R-CI-35`, `D-341`).
  Done when: the plan records what was read and the result; a gate that exists is removed or reported to the maintainer.

- [ ] **T-379 Dependabot proposes Maven updates.**
  Add the `maven` entry from T-377 to `.github/dependabot.yml`, and replace its header comment that says Maven updates stay manual, and the comment in `.github/workflows/tool-updates.yml` that says Dependabot updates only the pinned actions.
  Add the line for the release to `docs/release-notes/0.6.0.md`.
  Done when: `dev/ci.sh lint docs` passes, `java .github/scripts/CheckIds.java` passes, and the entry has the daily interval, the cooldown, no `target-branch` and no automerge setting (`R-CI-27`, `R-CI-28`, `R-CI-34`).
  Hosted behaviour is shown by Dependabot's log after the maintainer merges to `main`; ask the maintainer to report it.
  Prerequisites: T-377, T-378.

- [ ] **T-380 Contributors know how to handle Dependabot's results.**
  Add `docs/development/recipes/dependency-updates.md` with the contents of the plan's "The contributor page", link it from the developer guide, and add its row to `AGENTS.md` within the size check (`R-CI-30`, `R-DEV-13`).
  Show on a copy that a changed `keycloak.latest.version` fails `CheckIds.java` until `--fix` is run, and record it in the page's checks (`R-CI-29`).
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass.
  Prerequisites: T-377.

- [ ] **T-381 The maintainer accepts the feature.**
  The maintainer reviews the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [ ] **T-382 Fold into the capability file.**
  Move the new and restated requirements and verification into the CI and release capability, remove "Maven dependencies stay manual" from `R-CI-18`, and fold single-requirement decisions into their requirements.
  Review the PRFAQ, README, operations guide, release notes, threat model and other living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: documentation checks and `CheckIds.java` pass, every requirement is in the capability file, the phase's full verify has passed with its runtime reported, and the spec, plan and tasks are frozen.
  Prerequisites: all other tasks.
