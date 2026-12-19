# 037 OpenSSF Scorecard for Switchyard for Keycloak

Status: accepted; frozen.

## Goal

Assess the public repository's supply-chain practices once a week with OpenSSF Scorecard and show its latest published score in the README.
Establish a verified repository-security baseline, addressing actionable findings rather than merely displaying a badge.
Aim for a green badge, currently a score of at least 8 out of 10, without treating the aggregate score as certification or a release gate.
Readers can inspect the findings behind the score, and maintainers can distinguish a low score from a scan or publication failure.
This extracts the Scorecard idea from [010](../010-public/spec.md); it does not wait for the other public-launch ideas.

Personas: the [security reviewer](../../personas.md#security-reviewer) needs evidence of the repository's supply-chain practices; maintainers own reviewing and addressing findings, maintaining the security baseline and accepting any remaining risks, with a scheduled assessment that does not become a release gate.

## Scope

In scope:

- A weekly GitHub Actions workflow that assesses the latest commit on the public repository's default branch.
- A maintainer-requested assessment of the default branch without waiting for the weekly schedule.
- Published Scorecard results, a downloadable report, GitHub code-scanning findings and a linked README badge.
- Least-privilege credentials, action pins and visible scan and publication outcomes.
- Reviewing the initial findings and correcting repository settings and workflows needed for the security baseline.
- Default-branch protection requiring pull requests, safe workflow permissions, pinned actions, Dependabot alerts and security updates, secret scanning with push protection, CodeQL and dependency review.
- Scheduled npm dependency updates for the root and `docs/slides` manifests, including remediation of reviewed npm vulnerability findings.
- Evidence of enabled controls, a repeat assessment after remediation, and documented exceptions for checks that are inapplicable or need a separate feature.

Out of scope:

- Automatically applying remediation, merging changes or opening issues for each finding.
- A mandatory minimum score, required Scorecard pull-request check or Scorecard release gate.
- New provenance or signing mechanisms, a fuzzing programme and the OpenSSF Best Practices badge; these need separate scope rather than being added only to increase a score.
- Assessing private repositories or forks, or changing Switchyard's runtime behavior.

## Terms

- **Scorecard**: OpenSSF's automated assessment of repository supply-chain practices, not a security certification or proof that software has no vulnerabilities.
- **Published results**: results accepted by the public Scorecard service, from which its badge and viewer obtain the repository's latest assessment.
- **Scan failure**: an assessment that cannot complete, distinct from completed checks that receive low scores.
- **Publication failure**: completed results that the public service did not accept or could not receive.
- **Security baseline**: verified repository controls and reviewed findings, not a promise that every Scorecard check scores ten.

## Requirements

### [CI and release](../../capabilities/ci-and-release.md)

- **R-CI-36** WHEN scheduled once a week, THE Scorecard workflow SHALL assess the latest commit on the repository's default branch, independently of the build and test workflows.
  Why: repository settings and maintenance activity can change without a source commit.

- **R-CI-37** WHEN the Scorecard workflow runs, THE workflow SHALL run only for the canonical public repository's default branch, without executing pull-request code or building and running the project.
  Why: publishing needs a trusted workflow, not a privileged check of an untrusted contribution.

- **R-CI-38** WHEN the Scorecard workflow authenticates, THE workflow SHALL use the repository's `GITHUB_TOKEN` and short-lived OIDC identity with only the job permissions needed to read repository metadata, publish results and upload code-scanning findings, with no workflow-level write permissions, personal access token or release credentials.
  Why: the badge does not justify a maintainer credential; inaccessible settings must remain visible as an assessment limitation rather than be presented as verified.

- **R-CI-39** WHEN the Scorecard workflow uses an action, THE workflow SHALL pin it by its full commit SHA, permit Dependabot to propose updates under the existing action-update policy, and comply with the public service's workflow restrictions.
  Why: Scorecard's publishing job permits only approved actions and does not permit arbitrary `run` steps.

- **R-CI-40** WHEN a scan produces a report, THE workflow SHALL retain its SARIF file as a downloadable artifact for at least seven days, associate it with the assessed commit and workflow run, and upload its findings to GitHub code scanning, including when publication fails.
  Why: maintainers need the individual findings and evidence even when the badge cannot be refreshed.

- **R-CI-41** WHEN a scan completes, THE workflow SHALL attempt to publish its results to the public Scorecard service and report scan completion and publication success separately.
  Why: a successful scan alone does not mean the badge reflects it.

- **R-CI-42** WHEN a scan fails or publication does not succeed, THE workflow SHALL identify the failed stage and available diagnostic in its run output, fail on a rejected publication caused by invalid workflow configuration, and distinguish a transient service failure from a completed assessment with low scores.
  Why: the upstream action can report publication failures as warnings; maintainers must not mistake a green job for an updated badge.

- **R-CI-43** WHEN Scorecard reports findings, a low score, a scan failure or a publication failure, THE result SHALL NOT block pull requests, snapshots or releases or alter their required CI summary.
  Why: Scorecard supplies evidence for maintainer review rather than certifying releases or imposing a score threshold.

### Repository-security baseline

- **R-CI-44** WHEN the initial assessment completes, THE maintainer SHALL review every check, record its evidence and applicability, and identify the repository-setting or workflow changes needed for the baseline.
  Why: a low aggregate score alone does not identify the most important risks, and unavailable evidence is not a verified control.

- **R-CI-45** WHEN baseline changes affect default-branch protection or workflow execution, THE repository SHALL retain the required CI summary and DCO checks, protection against force pushes and branch deletion, SHA-pinned actions and least-privilege job credentials, without weakening existing checks to improve the score.
  Why: this feature builds on the existing protections rather than replacing them with a badge.

- **R-CI-46** WHEN the baseline is delivered, THE canonical repository SHALL have GitHub Dependabot vulnerability alerts and security updates, secret scanning and secret-scanning push protection enabled and verified, with dependency-update handling consistent with the existing policy.
  Why: weekly assessment complements these controls; it does not detect and prevent every vulnerable dependency or accidentally committed secret itself.

- **R-CI-47** WHEN the baseline is delivered, THE repository SHALL assess Java and GitHub Actions with CodeQL and review dependency changes in pull requests, failing dependency review on newly introduced known vulnerabilities, with actionable results and credentials consistent with the existing workflow-security requirements.
  Why: Scorecard measures the presence of scanning practices, whereas these controls assess source and dependency changes directly.

- **R-CI-48** WHEN a baseline finding identifies a dangerous workflow, excessive token permissions, an unpinned action or missing branch protection, THE maintainer SHALL correct it or approve a documented exception with its risk, reason and follow-up before declaring the baseline complete.
  Why: an aggregate green score can hide an important individual weakness.

- **R-CI-49** WHEN baseline remediation is complete, THE maintainer SHALL rerun the assessment, verify the enabled settings and scanner results, and record the before-and-after scores, remaining findings and approved exceptions without overriding badge colors or suppressing checks solely to reach the green target.
  Why: the target guides improvement, but evidence and explicit risk acceptance determine whether the baseline is adequate.

- **R-CI-50** WHEN the canonical repository has npm manifests at `/` and `/docs/slides`, THE Dependabot configuration SHALL propose npm dependency updates for both directories weekly with a seven-day default cooldown, while preserving the existing GitHub Actions and Maven update rules.
  Why: reviewed npm vulnerabilities need a remediation path and ongoing update coverage without changing the existing update policies.

- **R-CI-51** WHEN a change targets `main`, THE ruleset SHALL require a pull request without requiring reviewer approvals for the single-maintainer model, and SHALL limit the repository-role bypass to pull requests only while preserving the required summary, linear history and protection against force pushes and deletion.
  Why: GitHub does not allow PR authors to approve their own changes, but direct pushes to `main` should still be prevented.

- **R-CI-52** WHEN a maintainer manually requests a Scorecard assessment on the canonical repository's default branch, THE workflow SHALL assess that branch at the requested run's commit, attempt publication and report the scan and publication outcomes independently.
  WHEN a manual request runs this workflow revision on a ref other than the default branch's full ref, compared without case sensitivity, or on a fork, THE workflow SHALL NOT run the assessment or publish results.
  Why: maintainers need a fresh assessment after changes that do not trigger the path-filtered workflow, without waiting for the weekly schedule or weakening the trusted-branch boundary.
  The pinned Scorecard action labels manual dispatch experimental, so publication must be verified with a hosted run rather than assumed.
  The branch guard prevents accidental publication from another ref; it is not a security boundary against a modified workflow.

### [Docs](../../capabilities/docs.md)

- **R-DOC-63** WHEN the feature is delivered, THE README SHALL display one badge labelled "OpenSSF Scorecard" for `ahus1/switchyard-for-keycloak`, link it to that repository's public Scorecard viewer, and explain that it assesses repository practices rather than certifying the software.
  Why: the score is useful only when readers can inspect its findings and understand its limits.

- **R-DOC-64** WHEN the baseline is delivered, THE security and contributor guidance SHALL explain the enabled controls, where maintainers review their results, and the remaining limitations without claiming that a badge certifies Switchyard.

## Restated and withdrawn from earlier specs

The unnumbered Scorecard, CodeQL, dependency-review and secret-scanning ideas in [010](../010-public/spec.md) move here.
No accepted requirement is restated or withdrawn.

## Assumptions

- **A-96** The canonical repository is public and uses GitHub-hosted Actions, so the public Scorecard action, API and badge can be used without private-repository Advanced Security support.
  Verified by: the repository's public visibility on 2026-12-18 and the upstream action's documentation.

## Ideas for the plan

- Start with upstream's public-repository workflow example, a dedicated workflow and an Ubuntu-hosted runner, rather than integrating Scorecard into the required CI workflow.
- Use `publish_results: true` and `fail_on_publish_error: true`; retain any produced report even when the publishing step fails.
- Keep any additional reporting in a separate job without write permissions, because the publishing job's action allowlist excludes shell steps.
- Use checkout without persisted credentials and document checks that cannot inspect a setting with the default token.
- Verify the actual first published result, badge and viewer before declaring implementation complete; static workflow checks cannot prove publication.
- The technical plan maps each requirement to workflow checks or hosted verification and chooses the weekly schedule, exact permission set and first-run trigger.
- Establish the baseline through maintainer-reviewed changes, not a workflow that rewrites settings automatically.
- Reuse existing security controls where effective; do not add duplicate scanning or weaken the existing build and release policies.
  Preserve existing dependency-update rules while adding the npm coverage of `R-CI-50`.
- The initial settings inspection on 2026-12-18 found an active `main` ruleset, but Dependabot vulnerability alerts and security updates, secret scanning and push protection were disabled, and CodeQL default setup was not configured.
  The later T-384 inventory corrected this preliminary snapshot: Dependabot alerts and security updates and secret scanning were already enabled; push protection and CodeQL default setup were not.

## Open questions

None.

## Sources

- [Scorecard action: installation, publishing, badge and workflow restrictions](https://github.com/ossf/scorecard-action#readme).
- [Upstream public-repository workflow](https://github.com/ossf/scorecard-action/blob/main/examples/scorecard.yml).
- [Scorecard checks and their risk levels](https://github.com/ossf/scorecard/blob/main/docs/checks.md).
- [Current badge color thresholds](https://github.com/badges/shields/blob/master/services/ossf-scorecard/ossf-scorecard.service.js).
