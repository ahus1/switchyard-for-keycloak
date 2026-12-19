# 037 OpenSSF Scorecard: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The spec, plan and implementation are accepted.
Single-requirement decisions are folded into the [CI and release capability](../../capabilities/ci-and-release.md); decisions spanning requirements remain in [decisions.md](../../decisions.md).

## Manual-trigger amendment

This accepted amendment implements `R-CI-52` and supersedes `D-344`.

Add `workflow_dispatch` to the existing Scorecard workflow without inputs.
For both jobs, compare `github.ref` to `refs/heads/` followed by the repository's default branch, and retain the canonical-repository guard.
GitHub compares strings without case sensitivity, so the guard rejects a tag with the default branch's name and other branch names, but accepts a branch name that differs only in case.
This is an accidental-publication guard, not a security boundary.
GitHub executes the selected ref's workflow revision, so a separately modified workflow on another branch can remove its own guard; the guard is not a repository-wide policy for arbitrary branch revisions.

Keep the schedule, path-filtered push trigger, action allowlist, permissions, publication behavior and separate reporting unchanged.
Document how a maintainer selects `main` for a manual run and checks the run's scan and publication outcomes.
The pinned action labels `workflow_dispatch` experimental; a successful scan alone does not establish that the public service accepted its results.

**D-352**: Allow manual assessment of the canonical default branch alongside the existing scheduled and path-filtered push triggers.
Why: maintainers can assess dependency and settings changes on demand without waiting for the weekly schedule, while reducing accidental publication from another ref.
Alternatives rejected: waiting for the schedule, creating an unrelated commit to trigger a push, and treating an unpublished manual assessment as a refreshed public badge.
Revisit if upstream changes manual-trigger support or rejects a verified default-branch publication.

Verify `R-CI-52` with focused workflow checks for manual dispatch, full branch-ref and repository guards on both jobs, and rejection of other branches, same-named tags and forks.
Keep the existing outcome fixtures and run `dev/ci.sh lint docs`.
After the workflow is merged, a separately authorized hosted manual run on `main` must verify the assessed commit, scan, artifact, code-scanning upload and actual publication; record a rejection or unavailable service rather than claiming success.
Local checks cannot prove the public service accepts a manually dispatched result.
Any hosted off-branch check must use an authorized, unmodified workflow revision and must not publish.

## Spec changes

None.
Dependency review becomes part of the existing CI summary; Scorecard remains independent and non-blocking.

## Versions

No Java, Maven, Keycloak or Quarkus version changes.

- `ossf/scorecard-action` v2.6.0 and `actions/dependency-review-action` v5.0.1, pinned by verified full commit SHAs at implementation.
- Reuse the repository's supported checkout, artifact-upload and CodeQL SARIF-upload action pins, checking them against Scorecard's publishing allowlist.
- GitHub-managed CodeQL default setup, with Java and GitHub Actions and the default query suite; no separately maintained CodeQL build workflow.
- GitHub-hosted Ubuntu runners; dependency review v5 requires the hosted runner's Node.js 24 action runtime, not a change to `.nvmrc`.

## Design

### Module boundaries

No production module, runtime option, Maven dependency or replicated data changes.
`switchyard-common`, `switchyard-spi` and `switchyard-proxy` keep their boundaries under `C-1`.
All changes are repository controls, workflows, their checks and maintainer documentation.

### Scorecard reporting

Add `.github/workflows/scorecard.yml` as a standalone workflow.
Schedule it weekly at an off-peak UTC minute and also run it on pushes to `main` that change `.github/`, `README.md`, `SECURITY.md` or the baseline guide, so installation and remediation can be assessed without waiting a week.
Restrict analysis to `ahus1/switchyard-for-keycloak` on the default branch; do not use `pull_request` or `pull_request_target`.
Use workflow permissions `{}` and grant only the analysis job `contents: read`, `security-events: write` and `id-token: write`.

The analysis job uses only upstream-approved actions: checkout with `persist-credentials: false`, Scorecard, artifact upload and SARIF upload.
It has no shell steps, environment defaults, services, repository-code execution or cache restoration.
Set `publish_results: true` and `fail_on_publish_error: true`, write `results.sarif`, retain it for seven days and upload it under a distinct Scorecard category.
Attempt uploads after a failed analysis step when a report was produced, without presenting missing output as a completed assessment.

Expose scan outcome, `results_published` and `publication_status` to a separate reporting job that always runs with permissions `{}`.
Its summary distinguishes scan failure, configuration rejection, transient publication failure and successful publication, and links the analysis and report.
Do not add this workflow to the existing CI summary or required checks.

### Baseline setup and remediation

Before changing controls, obtain an initial hosted report and inspect current repository settings and workflows using the maintainer's existing GitHub access.
Record every check's applicability, evidence, proposed fix or exception, and prioritize dangerous workflows, excessive permissions, unpinned actions and missing protection ahead of the aggregate score.
The earlier settings snapshot is a starting point, not proof of current state.

Enable and verify the dependency graph, Dependabot vulnerability alerts and security updates, secret scanning and push protection on the canonical repository.
Keep the existing GitHub Actions and Maven schedules, cooldowns, platform exclusions and maintainer merge policy.
Add weekly npm updates for the root and `docs/slides` manifests with a seven-day default cooldown, without changing those existing rules.
Enable GitHub-managed CodeQL default setup for Java and GitHub Actions after checking for existing custom analysis; verify successful analyses for both languages, not just the setup flag.

Retain the active `main` ruleset's required CI summary, DCO enforcement, linear history and protection against force pushes and deletion.
Require changes to `main` through pull requests, with zero required approvals for the current single-maintainer model, and limit the existing repository-role bypass to pull requests only.
This prevents direct pushes while keeping a sole maintainer able to merge a PR; GitHub does not allow PR authors to approve their own changes.
Revisit the approval requirement when a second maintainer joins.
Change only settings and workflow defects necessary for the accepted baseline.
Repository settings are applied deliberately by a maintainer, not by a privileged scheduled workflow.

### Dependency review

Add a `dependency-review` job to `.github/workflows/ci.yml` for pull requests, independently of the code-change filter.
Use the SHA-pinned action with `contents: read`, no secrets, no PR-comment permissions and no project build.
Configure `fail-on-severity: low` and include runtime, development and unknown scopes, so build dependencies are not silently excluded.
Keep vulnerability review separate from the existing bundled-license policy.

Include the job in `summary.needs`: failure or cancellation fails the existing summary, while its intentional skip on a push is permitted.
Do not add a second required branch-protection check, weaken the existing summary, or include Scorecard in it.
Give missing dependency-graph data an actionable diagnostic; document the distinction between graph coverage and a complete dependency vulnerability assessment.

### Evidence and documentation

Add `docs/development/security-baseline.md` for maintainers: initial assessment, settings verification, remediation, repeat assessment, results locations and exception handling.
Record the approved baseline's run and commit, before-and-after scores, individual findings and exception reasons and follow-ups without copying sensitive scanner output into public prose.
Use workflow artifacts for raw reports and the public viewer for the latest assessment.

After remediation, verify fresh scanner results, settings and a newly published Scorecard result.
Add the README badge using the canonical public endpoint and viewer link, with the accepted limitation statement.
Treat eight out of ten as an improvement target, not a reason to hide a check or waive an important finding.

## Decisions

- **D-344** Run Scorecard in a separate weekly workflow with trusted, path-filtered default-branch pushes for initial and follow-up evidence.
  Why: settings can change without commits, and Scorecard must not become a release gate.
  Alternatives rejected: integration into the required CI summary, privileged PR triggers and reliance on the experimental manual trigger for publication.
  Revisit: upstream changes its supported publication triggers.
  Superseded by `D-352`.

- **D-345** Keep analysis within the publishing allowlist and move additional outcome reporting to an unprivileged job.
  Why: arbitrary shell steps in the analysis job can cause the public API to reject otherwise valid results.
  Alternatives rejected: a PAT, workflow-wide write permissions, custom analysis-job shell steps and treating a green scan as proof of publication.
  Revisit: upstream changes its publication restrictions or outputs.

- **D-346** Make baseline settings changes through maintainer-reviewed operations and verify them with fresh settings and scanner evidence.
  Why: a scheduled assessment does not need authority to rewrite the repository's security policy.
  Alternatives rejected: automatic remediation and completion based on enabled flags or the aggregate score alone.
  Revisit: maintaining controls across several repositories needs a separately approved policy-management feature.

- **D-347** Use GitHub-managed CodeQL default setup for Java and GitHub Actions, without duplicate custom analysis.
  Why: it provides the accepted baseline without adding another maintained build pipeline.
  Alternatives rejected: a bespoke advanced CodeQL workflow before default setup has proved insufficient.
  Revisit: analysis misses required generated sources, cannot complete, or needs approved custom queries.

- **D-348** Gate introduced known dependency vulnerabilities through the existing CI summary, covering all dependency scopes.
  Why: the accepted spec requires dependency review to fail on new vulnerabilities, while existing policy keeps one required summary check.
  Alternatives rejected: a standalone optional review, runtime-only review, PR comments requiring write permissions and a Scorecard score gate.
  Revisit: dependency-graph coverage or platform constraints require an approved exception or different scanner.

- **D-349** Keep branch protections and existing release and dependency-update policies, documenting residual risks that need a separate feature or maintainer-model change.
  Why: a green aggregate score must not justify unsafe bypasses or unrelated changes to release signing, fuzzing or governance.
  Alternatives rejected: changing every practice to score ten or weakening existing controls to make a check pass.
  Revisit: maintainership, the threat model or upstream checks change.

- **D-350** Add weekly Dependabot npm updates for `/` and `/docs/slides` with a seven-day default cooldown, preserving the existing GitHub Actions and Maven update rules.
  Why: the reviewed npm vulnerabilities need a remediation path and ongoing update coverage, while the existing schedules and exclusions remain stable.
  Alternatives rejected: relying only on security-update PRs, which does not provide routine updates, or using a daily cadence, which adds noise for documentation and development dependencies.
  Revisit: package manifests move, the update volume becomes disruptive or the dependency-update policy changes.

- **D-351** Require pull requests for changes to `main` without reviewer approvals while there is one maintainer, and limit the existing repository-role bypass to pull requests only.
  Why: this blocks direct pushes to `main` while allowing the sole maintainer to merge after the existing required checks; GitHub does not allow PR authors to approve their own changes.
  Alternatives rejected: requiring an approval that cannot be provided by the PR author, retaining an always-available bypass that permits direct pushes, or removing bypass access entirely and losing the emergency PR bypass.
  Revisit: a second maintainer joins or the required checks and bypass policy change.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-CI-36` | Workflow event checks; hosted run records the assessed default-branch commit. |
| `R-CI-37` | Trigger, canonical-repository and branch-guard checks; no project execution in the analysis job. |
| `R-CI-38` | Workflow permission and credential checks; hosted publication without a PAT. |
| `R-CI-39` | SHA-pin and allowlist checks, Dependabot discovery and `dev/ci.sh lint`. |
| `R-CI-40` | Hosted artifact and code-scanning inspection; failed-publication report-upload paths are checked. |
| `R-CI-41` | Hosted analysis outcome and API publication outputs agree with the public result. |
| `R-CI-42` | Reporting fixtures for scan failure, rejected publication, transient failure and completed low scores. |
| `R-CI-43` | Existing summary and required checks contain no Scorecard dependency. |
| `R-CI-44` | Maintainer review of the complete initial report and settings inventory. |
| `R-CI-45` | Ruleset inspection, workflow lint and regression checks of the existing summary and DCO. |
| `R-CI-46` | Fresh settings/API inspection confirms enabled controls and the existing dependency-update policy. |
| `R-CI-47` | Successful hosted CodeQL analyses for both languages; dependency-review failure reaches the existing summary, with a skip allowed only off PRs. |
| `R-CI-48` | Each prioritized finding has a verified fix or explicit maintainer-approved exception. |
| `R-CI-49` | Fresh published report, settings and scanner results, before-and-after comparison and exception review. |
| `R-CI-50` | Inspect the weekly npm entries, directories and seven-day cooldown in Dependabot configuration; verify both lockfiles and run the relevant npm/docs checks. |
| `R-CI-51` | Inspect the active `main` ruleset to confirm pull requests are required with zero approvals, bypass is limited to pull requests, and the existing status and branch protections remain enabled. |
| `R-CI-52` | Manual-dispatch and full-ref workflow fixtures; hosted default-branch run verifies the scan, report and publication. |
| `R-DOC-63` | README link and wording checks, plus the actual public badge and viewer. |
| `R-DOC-64` | Maintainer walkthrough of the security policy, contributor guidance and baseline guide. |

Extend the existing workflow-fixture approach with `.github/scripts/test-scorecard.sh` and focused dependency-review/summary cases, and run them from `ci-lint.sh`.
Test outcome handling and gating behavior rather than duplicating upstream scanner logic or asserting a particular score.
Use mocked failure outcomes for local regressions; never merge deliberately vulnerable dependency fixtures to exercise the gate.
Run `dev/ci.sh lint docs` for the implementation; no Maven full verify is needed for workflow-only changes unless the path filter or a remediation requires it.
Static checks cannot replace hosted publication, actual settings inspection or successful CodeQL analyses.

## Delivery gates

The task list will separate workflow installation, initial assessment, reviewed remediation and final evidence/documentation.
Installation needs maintainer authorization to push and merge the workflow before its first trusted default-branch run; a PR scan is not a substitute.
Settings changes and merge authority are not implied by approval of this plan.
Stop and report any missing permission, rejected publication or incomplete analysis rather than marking the baseline complete.
No implementation starts until this plan and the subsequent atomic tasks are approved.

## Documents to update

- `README.md`, `SECURITY.md`, `CONTRIBUTING.md` and the new maintainer baseline guide.
- The next release notes, as a repository-security improvement rather than a fixed vulnerability.
- `docs/threat-model.md` for the assessment publication and scanning trust boundaries.
- `.spec/capabilities/ci-and-release.md` and `.spec/capabilities/docs.md` in the feature's final task, with the accepted requirements and their reasons.
- `.spec/personas.md`, `.spec/roadmap.md` and the remaining references in 010 when the feature is delivered.

## Risks

- The public API or badge can lag or be unavailable; retain evidence and distinguish that from failed analysis.
- Default setup can be configured without successful analyses; require actual results for both languages.
- GitHub's dependency graph can omit dependencies or scopes; report coverage limitations instead of claiming complete vulnerability detection.
- npm updates can change documentation and slide tooling; verify the affected lockfiles with their relevant checks before merging.
- Scorecard may not observe every setting with the default token; use maintainer evidence without granting the assessment an administrative credential.
- New action inputs or workflow syntax may outpace pinned linters; resolve compatibility without weakening workflow lint.
- Raw code-scanning findings may need private handling under `SECURITY.md`; public baseline records contain only safe summaries and approved disclosures.
