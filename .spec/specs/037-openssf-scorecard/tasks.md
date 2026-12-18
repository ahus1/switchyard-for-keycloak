# 037 OpenSSF Scorecard: tasks

Status: in progress; tasks approved.

Tasks implement the accepted [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
Workflow and documentation changes use `dev/ci.sh lint docs`; the accepted plan requires no local Maven full verify unless a remediation changes code or build behavior.
If a full verify runs, report its runtime against the testing budget.
The coordinator ticks the box, updates this handover and commits with a first line `037 T-n: what now holds`.
Stop when a verified fact contradicts the spec or plan; obtain approval for any needed change before continuing.
Do not push, merge, change GitHub settings or accept security exceptions without the maintainer's agreement.

## Handover

The spec and plan are accepted, and the task list is approved.
T-383 is complete and merged.
T-384 verified the successful hosted scan and publication, downloaded the report, checked the public API, badge and viewer, inspected code-scanning uploads, and recorded the initial score and all check dispositions in [the maintainer baseline](../../../docs/development/security-baseline.md).
With the maintainer's approval, T-385 enabled secret-scanning push protection and verified it alongside the already enabled alerts, security updates, secret scanning and dependency graph.
The existing Dependabot schedules, cooldowns and exclusions remain unchanged.
With separate approval, T-386 configured GitHub-managed CodeQL for `actions` and `java-kotlin`; both hosted analyses succeeded and reported seven open high-severity alerts for later triage.
T-387 added the PR-only dependency-review job to the existing summary and added fixtures for its success, failure, skip and missing-graph behavior; `dev/ci.sh lint docs` passes.
No custom CodeQL workflow was added, and the required branch check remains `summary`.
Next: T-388, reconcile the CodeQL and dependency findings, review workflow permissions and branch rules, and obtain maintainer dispositions before any further correction.

## Phase A: assessment and initial evidence

- [x] **T-383 Scorecard reports scan and publication outcomes independently.**
  Add `.github/workflows/scorecard.yml` with the accepted weekly and trusted-push triggers, canonical/default-branch guards, SHA-pinned allowlisted actions and narrow job permissions (`R-CI-36` to `R-CI-43`).
  Publish results, retain a produced SARIF report for seven days and upload it under a distinct category.
  Put additional outcome reporting in the unprivileged job and add focused fixtures for failed analysis, rejected publication, transient publication failure and completed low scores.
  Wire the fixtures into `ci-lint.sh`, verifying that Scorecard is absent from the existing required summary.
  Done when: `dev/ci.sh lint docs` passes and fixtures exercise the outcome and upload paths without requiring upstream services.
  Prerequisites: task-list approval.

- [x] **T-384 The initial repository assessment has inspectable evidence.**
  Obtain approval to push and merge T-383's workflow, then run it on the canonical default branch; a PR or local lint result is not sufficient (`R-CI-36` to `R-CI-42`, `R-CI-44`).
  Inspect the hosted result, report artifact, code-scanning upload, public API, badge and viewer.
  Using the maintainer's authorized access, inventory current rulesets, scanning and update settings and existing workflows.
  Record the assessed commit, run, initial score and every check's evidence and applicability in the baseline record that becomes the maintainer guide.
  Done when: the initial hosted scan and publication are verified and every check has a reviewed disposition or an identified baseline action.
  Prerequisites: T-383 and explicit permission to push and merge.

## Phase B: verified baseline controls

- [x] **T-385 Dependency and secret protections are enabled and verified.**
  Obtain permission for the planned settings changes; enable the dependency graph, Dependabot vulnerability alerts and security updates, secret scanning and push protection (`R-CI-46`).
  Preserve existing update schedules, cooldowns, platform exclusions and maintainer merge policy.
  Record fresh settings evidence without posting credentials, secret examples or sensitive alert contents.
  Done when: each required control is verified as enabled and the existing update policy is unchanged; unavailable access or service support is reported rather than assumed.
  Prerequisites: T-384 and explicit settings-change permission.

- [x] **T-386 CodeQL successfully assesses Java and GitHub Actions.**
  Check for existing custom analysis and, with permission, configure GitHub-managed default setup for both languages and the default query suite (`R-CI-47`).
  Inspect completed analyses and their results, not just the setup status.
  Done when: both languages have successful hosted analyses with inspectable results and no duplicate custom analysis was introduced.
  Prerequisites: T-385 and explicit settings-change permission.

- [x] **T-387 Dependency review fails the existing summary on introduced vulnerabilities.**
  Add the read-only, SHA-pinned `dependency-review` PR job to `.github/workflows/ci.yml`, independent of the code filter (`R-CI-45`, `R-CI-47`).
  Review runtime, development and unknown scopes at the low-or-higher severity threshold, without PR-comment permissions or a project build.
  Include the job in `summary.needs`; a failed, cancelled or unexpectedly skipped review on a PR must not pass the summary, while its intentional skip off PRs is allowed.
  Add focused fixtures for those outcomes, a successful review and a missing-data diagnostic; do not merge deliberately vulnerable test dependencies.
  Done when: fixtures and `dev/ci.sh lint docs` pass, and the required check remains the existing summary without a Scorecard dependency.
  Prerequisites: T-386.

- [ ] **T-388 Remaining baseline findings have maintainer-reviewed dispositions.**
  Reconcile the initial findings with the verified controls and inspect any dangerous workflows, excessive token permissions, unpinned actions or missing branch protections (`R-CI-44`, `R-CI-45`, `R-CI-48`).
  Preserve summary/DCO enforcement and protection against force pushes and deletion; review bypass and approval policies against the maintainer model.
  For each remaining finding, record a verified correction, an inapplicability reason or a maintainer-approved exception with its risk and follow-up.
  If a further code, workflow or settings correction is needed, propose a separate atomic task before T-389 and obtain approval before implementing it.
  Done when: every finding has a disposition and every required correction has an approved task or is already verified; unresolved fixes block T-389.
  Prerequisites: T-387.

## Phase C: evidence, maintainer acceptance and living requirements

- [ ] **T-389 The remediated baseline has a fresh published assessment.**
  After every approved correction, obtain a fresh hosted scan and publication and recheck actual settings and CodeQL results (`R-CI-40` to `R-CI-43`, `R-CI-48`, `R-CI-49`).
  Record before-and-after scores, tested commits and runs, remaining findings and approved exceptions.
  Check the real public badge and viewer without overriding colors, hiding checks or treating eight out of ten as a mandatory gate.
  Done when: fresh publication and controls are verified, required evidence is retained, and no important finding remains without a verified fix or explicit acceptance.
  Prerequisites: T-388 and every approved remediation task.

- [ ] **T-390 Maintainers and reviewers can find the baseline and its limits.**
  Add the linked README badge and limitation statement, and complete `docs/development/security-baseline.md` with the review procedure, results locations and accepted baseline evidence (`R-DOC-63`, `R-DOC-64`).
  Update `SECURITY.md`, contributor guidance, the next release notes and the threat model as the accepted plan requires.
  State the dependency graph's coverage limits and the distinction between Scorecard reporting and dependency-review enforcement.
  Done when: a maintainer walkthrough finds every control, report and exception, public prose contains no sensitive scanner contents, and `dev/ci.sh lint docs` passes.
  Prerequisites: T-389.

- [ ] **T-391 The maintainer accepts the verified baseline.**
  Present the hosted evidence, remaining risks and before-and-after assessment for explicit feature acceptance.
  Any requested correction becomes an approved task before this one is completed.
  Done when: the maintainer accepts the feature and any remaining exceptions, rather than only approving its design or badge.
  Prerequisites: every earlier task and any added remediation task.

- [ ] **T-392 The living requirements describe the delivered baseline.**
  Fold the accepted requirements into the CI/release and docs capability files, moving single-requirement decisions into their requirements and removing those rows from the decision log.
  Review the personas, roadmap, 010 references and other living documents under [Keeping the documents current](../../../docs/development/keeping-docs-current.md).
  Freeze the spec, plan and task list only after all delivery and acceptance requirements hold.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass, every requirement resolves in its capability file, and all tasks are complete.
  Prerequisites: T-391.
