# 037 OpenSSF Scorecard: tasks

Status: accepted; all tasks done; frozen.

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
The maintainer approved R-CI-50 for weekly npm updates and D-350 for the matching Dependabot policy; both the amended spec and plan are accepted.
T-393's trusted-ref guards and default-branch SHA selection, T-394's per-workload AES-GCM keys, T-395's patched npm resolutions, and T-396's weekly npm updates are implemented.
The maintainer approved R-CI-51 and D-351 to require PRs without self-approval and restrict bypass to PRs only, and approved T-397 below.
After separate authorization, T-397's ruleset change was applied and verified through the GitHub API; no direct push was attempted.
No custom CodeQL workflow was added, and the required branch check remains `summary`.
The maintainer accepted R-CI-52 and D-352 for manual assessment, and T-398 implements the trigger and full-ref guard.
T-389 verified the manual assessment and publication on the merged commit, the public badge and viewer, scanner results and repository controls; the evidence and remaining limits are in the maintainer baseline.
The merged commit's main CI failed on one Kubernetes rollout-probe timeout, while its PR CI passed; the cause remains unconfirmed.
T-390 links the live Scorecard and maintainer baseline from the project guidance, documents the review procedure and assessment trust boundaries, and explains the controls and their limits.
The maintainer accepted the feature and the documented remaining baseline limitations on 2026-12-19.
T-392 folds the requirements and single-requirement decisions into the CI/release and docs capabilities, reviews the living documents, and freezes the feature.
The [CI and release capability](../../capabilities/ci-and-release.md) and [docs capability](../../capabilities/docs.md) hold the current requirements.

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

- [x] **T-388 Remaining baseline findings have maintainer-reviewed dispositions.**
  Reconcile the initial findings with the verified controls and inspect any dangerous workflows, excessive token permissions, unpinned actions or missing branch protections (`R-CI-44`, `R-CI-45`, `R-CI-48`).
  Preserve summary/DCO enforcement and protection against force pushes and deletion; review bypass and approval policies against the maintainer model.
  For each remaining finding, record a verified correction, an inapplicability reason or a maintainer-approved exception with its risk and follow-up.
  If a further code, workflow or settings correction is needed, propose a separate atomic task before T-389 and obtain approval before implementing it.
  Done when: every finding has a disposition and every required correction has an approved task or is already verified; unresolved fixes block T-389.
  Prerequisites: T-387.

## Phase C: approved remediation

- [x] **T-393 Privileged workflow dispatches execute trusted main-branch code only.**
  Restrict the Nightly and Release workflows so a dispatch from a non-main ref cannot reach any publisher with write permissions or registry credentials (`R-CI-9`, `R-REL-21`, `R-REL-24`).
  Ensure a manual Nightly run uses the latest eligible `main` commit rather than the dispatch ref.
  Add focused regression checks for off-main dispatch and run `dev/ci.sh lint docs`.
  Done when: neither workflow can publish from a non-main workflow revision, Nightly follows `R-CI-9`, and the focused checks pass.
  Prerequisites: T-388.

- [x] **T-394 SpillWriteBench gives each run a fresh AES-GCM key.**
  Prevent the benchmark from reusing a key with a reset nonce counter; leave production `SpillCipher` unchanged because its shared-counter design follows D-225.
  Done when: each benchmark run has an independent key and a reduced-record benchmark smoke test completes.
  Prerequisites: T-388.

- [x] **T-395 Npm vulnerability findings are remediated.**
  Update the root and `docs/slides` dependency trees for all ten Scorecard findings, including the eight open and two auto-dismissed Dependabot alerts, to patched compatible versions without unrelated dependency churn.
  Run the relevant npm and documentation or slide checks, plus `dev/ci.sh lint docs`.
  Done when: the affected lockfiles resolve patched versions, the findings are resolved or explicitly dispositioned, and all focused checks pass.
  Prerequisites: T-388.

- [x] **T-396 Dependabot proposes weekly npm updates.**
  Add npm updates for `/` and `/docs/slides` with the seven-day default cooldown, preserving the existing GitHub Actions and Maven rules (`R-CI-50`, `D-350`).
  Add or extend a focused configuration check and run `dev/ci.sh lint docs`.
  Done when: the configuration covers both npm manifests with the approved cadence and cooldown, the existing rules are unchanged, and the focused check passes.
  Prerequisites: T-388.

- [x] **T-397 Main changes go through pull requests without self-approval.**
  With separate explicit settings-change permission, add a `pull_request` rule with zero required approvals to the active `main` ruleset and change the existing bypass mode from `always` to `pull_request` (`R-CI-45`, `R-CI-51`, `D-351`).
  Preserve the required `summary` check, linear history and protections against force pushes and deletion.
  Verify the exact ruleset and effective branch rules through the GitHub API; do not test by attempting a direct push to `main`.
  Done when: the ruleset requires PRs, has zero required approvals, restricts bypass to PRs, preserves existing protections and is confirmed by a fresh API read.
  Prerequisites: T-388 and separate explicit settings-change permission.

- [x] **T-398 Maintainers can request a trusted Scorecard assessment.**
  Add manual dispatch to the Scorecard workflow and use full default-branch ref and canonical-repository guards for both jobs (`R-CI-52`, `D-352`).
  Preserve the existing schedule, path-filtered push trigger, permissions, action allowlist and separate outcome reporting.
  Add focused checks for the manual trigger and guards, including non-default branches, same-named tags and forks.
  Document how to start a run on `main` and verify whether it published.
  Done when: the focused checks and `dev/ci.sh lint docs` pass; hosted publication remains for T-389 after the workflow is merged.
  Prerequisites: T-397 and approval of this task.

## Phase D: evidence, maintainer acceptance and living requirements

- [x] **T-389 The remediated baseline has a fresh published assessment.**
  After every approved correction, obtain a fresh hosted scan and publication and recheck actual settings and CodeQL results (`R-CI-40` to `R-CI-43`, `R-CI-48`, `R-CI-49`).
  Record before-and-after scores, tested commits and runs, remaining findings and approved exceptions.
  After the manual-trigger workflow is merged, run it manually on `main` and verify the assessed commit, scan, artifact, code-scanning upload and actual publication (`R-CI-52`).
  Report a rejection or unavailable publication service rather than treating a completed scan as a refreshed public result.
  Check the real public badge and viewer without overriding colors, hiding checks or treating eight out of ten as a mandatory gate.
  Done when: fresh publication and controls are verified, required evidence is retained, and no important finding remains without a verified fix or explicit acceptance.
  Prerequisites: T-388, T-393 through T-398, and maintainer permission to push and merge the workflow.

- [x] **T-390 Maintainers and reviewers can find the baseline and its limits.**
  Add the linked README badge and limitation statement, and complete `docs/development/security-baseline.md` with the review procedure, results locations and accepted baseline evidence (`R-DOC-63`, `R-DOC-64`).
  Update `SECURITY.md`, contributor guidance, the next release notes and the threat model as the accepted plan requires.
  State the dependency graph's coverage limits and the distinction between Scorecard reporting and dependency-review enforcement.
  Done when: a maintainer walkthrough finds every control, report and exception, public prose contains no sensitive scanner contents, and `dev/ci.sh lint docs` passes.
  Prerequisites: T-389.

- [x] **T-391 The maintainer accepts the verified baseline.**
  Present the hosted evidence, remaining risks and before-and-after assessment for explicit feature acceptance.
  Any requested correction becomes an approved task before this one is completed.
  Done when: the maintainer accepts the feature and any remaining exceptions, rather than only approving its design or badge.
  Prerequisites: every earlier task and any added remediation task.

- [x] **T-392 The living requirements describe the delivered baseline.**
  Fold the accepted requirements, including R-CI-50 through R-CI-52, into the CI/release and docs capability files, moving single-requirement decisions including D-350 through D-352 into their requirements and removing those rows from the decision log.
  Review the personas, roadmap, 010 references and other living documents under [Keeping the documents current](../../../docs/development/keeping-docs-current.md).
  Freeze the spec, plan and task list only after all delivery and acceptance requirements hold.
  Done when: `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java` pass, every requirement resolves in its capability file, and all tasks are complete.
  Prerequisites: T-391.
