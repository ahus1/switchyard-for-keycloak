# Switchyard for Keycloak security baseline

This maintainer record is in progress; it does not claim that every finding is fixed or accepted.
It records the initial hosted assessment and read-only inventory for feature 037.
Do not copy sensitive alert details or credentials into this public guide.

## Initial hosted assessment

- Assessed commit: `f1b8e2afc7cd087ac34fc67236ef84e20d95ac9c` on `main`.
- Workflow run: [50387583837](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/50387583837), triggered by the T-383 merge on 2026-12-18.
- The workflow completed successfully; its report recorded a completed scan and publication with HTTP 201.
- The Scorecard public API returned score 5.1/10 for the same commit at `2026-12-18T21:01:59Z`.
- The [public viewer](https://securityscorecards.dev/viewer/?uri=github.com/ahus1/switchyard-for-keycloak) and [badge endpoint](https://api.securityscorecards.dev/projects/github.com/ahus1/switchyard-for-keycloak/badge) returned HTTP 200.
- Artifact `scorecard-results` contains `results.sarif` and `results.json` and is retained until 2026-12-25.
- GitHub code scanning has three Scorecard analyses for this commit under the `supply-chain/online-scm`, `supply-chain/local` and `supply-chain/branch-protection` categories.
- The score is a baseline, not a security certification or a CI gate; eight out of ten remains an improvement target, not a required threshold.

## Scorecard checks and initial dispositions

| Check | Score | Initial evidence | Disposition or baseline action |
|---|---:|---|---|
| Dependency-Update-Tool | 10 | Scorecard detected `.github/dependabot.yml`. | Preserve the verified update schedules and cooldowns. |
| Maintained | 0 | The repository is less than 90 days old. | Recheck after the repository ages; do not treat this age-based result as a fixable defect. |
| Security-Policy | 10 | Scorecard detected `SECURITY.md`. | No baseline action identified. |
| Code-Review | 0 | Scorecard found 0 of 13 approved changesets. | Review actual maintainer review practice and whether the branch rules should require reviews; current rules do not require them. |
| Packaging | -1 | Scorecard did not detect a packaging workflow. | Review applicability to the published Maven and container artifacts before disposition. |
| Binary-Artifacts | 10 | Scorecard found no binaries in the source repository. | No baseline action identified. |
| Dangerous-Workflow | 10 | Scorecard detected no dangerous workflow patterns. | Keep the current workflow review and lint checks. |
| Token-Permissions | 10 | The overall score is high, but Scorecard reported write permissions in the nightly-update, nightly, release and security-respin workflows. | Review each write permission against its job's purpose and reduce only where safe; the aggregate score does not disposition these warnings. |
| CII-Best-Practices | 0 | No OpenSSF Best Practices badge was detected. | Decide whether this governance program is wanted; do not pursue a badge solely to raise the score. |
| SAST | 0 | Scorecard reported that SAST did not run on all commits. | Enable and verify GitHub-managed CodeQL for Java and GitHub Actions under T-386. |
| Pinned-Dependencies | 8 | All 99 GitHub-owned and 10 third-party GitHub Actions were pinned; four container images were not pinned by digest. | Review container-image pinning and the parser's incomplete-shell findings before deciding on a correction. |
| Signed-Releases | 0 | Scorecard found no signed releases, immutable release artifacts or provenance. | This is outside the approved implementation scope; obtain explicit risk acceptance or propose a separate task. |
| License | 10 | Scorecard detected the Apache License 2.0. | No baseline action identified. |
| Fuzzing | 0 | Scorecard did not detect fuzzing. | Review whether fuzzing is appropriate or should be explicitly handled as a separate task. |
| Branch-Protection | 3 | The active `main` ruleset prevents deletion and non-fast-forward updates, requires linear history and the `summary` check, but has an always-bypass repository-role actor and no required review or up-to-date-branch rule. | Review bypass and review requirements against the maintainer model before changing settings; preserve the required summary and existing protections. |
| Vulnerabilities | 0 | Scorecard reported 10 existing vulnerabilities; GitHub reported eight open Dependabot alerts: one high, one moderate and six low. | Reconcile the different scanner counts and triage the alerts without copying advisory or package details into this guide. |
| Contributors | 10 | Scorecard detected contributions from three organizations. | No baseline action identified. |
| CI-Tests | 10 | Scorecard found CI tests for all 10 of the sampled merged pull requests. | No baseline action identified. |

Scorecard also reported incomplete shell parsing in three test scripts while evaluating pinned dependencies.
These parser diagnostics are recorded for review; they are not treated as confirmed dependency findings.

## Read-only repository inventory

The repository is public and its default branch is `main`.
The active repository ruleset `main` targets the default branch and requires the `summary` status check.
It also prevents deletion and non-fast-forward updates and requires linear history.
Its required-status-check policy does not require the branch to be up to date.
The ruleset has one repository-role bypass actor configured with `always`; verify its effective roles before accepting any residual risk.
The branch-protection REST endpoint returned 404 because this repository uses a ruleset rather than classic branch protection.

The dependency graph is available; its SBOM endpoint returned 868 packages.
Dependabot vulnerability alerts and Dependabot security updates are enabled.
Secret scanning was enabled, while secret-scanning push protection was disabled at the initial inventory.
GitHub-managed CodeQL default setup is not configured for the available `actions` and `java-kotlin` languages.
No CodeQL analyses were present; the three code-scanning analyses were produced by Scorecard.

The existing Dependabot policy proposes GitHub Actions updates weekly and Maven updates daily.
Both ecosystems use a seven-day default cooldown.
The Maven configuration excludes `io.quarkus.platform:*` from the cooldown and ignores its minor and major updates, along with the documented Keycloak, Jackson, Micrometer and Infinispan groups.
No dependency-update schedule or policy was changed during this inventory.

The active workflows are CI, Keycloak nightly update, Keycloak nightly, Nightly, Release, Respin, Security respin, slides-media, Tool updates, Website, Weekly and OpenSSF Scorecard.
GitHub also lists the dynamic Dependabot Updates workflow.
This inventory makes no claim that every workflow permission has been reviewed; the write permissions noted above remain a baseline action.

## T-385 settings verification

On 2026-12-18, after maintainer approval, secret-scanning push protection was enabled.
A fresh repository-settings read confirmed that push protection, secret scanning, Dependabot vulnerability alerts and Dependabot security updates are enabled.
The dependency graph remains available and returned 868 packages.
The `.github/dependabot.yml` checksum is unchanged from the assessed default branch, so the existing schedules, cooldowns and exclusions remain intact.

## T-386 CodeQL verification

On 2026-12-18, GitHub-managed CodeQL default setup was configured for `actions` and `java-kotlin` with the default query suite.
The [CodeQL setup run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/50391295475) completed successfully for both languages on the assessed commit.
The `actions` analysis reported five results across 17 rules; the `java-kotlin` analysis reported two results across 76 rules.
The analyses used CodeQL 2.27.7, produced no analysis warnings or errors, and are visible in GitHub code scanning.
GitHub code scanning reports seven currently open high-severity CodeQL alerts; review their details in the private maintainer workflow and record dispositions without copying alert contents here.
No custom CodeQL workflow was added.

## T-387 dependency review

The CI workflow runs the SHA-pinned Dependency Review action on every pull request, independently of the code-change filter.
It blocks newly introduced vulnerabilities at low severity across runtime, development and unknown dependency scopes, and requests only `contents: read`.
It does not build the project or post pull-request comments.
The existing required `summary` fails for any unsuccessful or unexpectedly skipped review on a pull request; the intentional skip on non-pull-request runs is allowed.
If the action fails because dependency data is unavailable, its follow-up diagnostic directs maintainers to enable the dependency graph and allow dependency submissions to populate it.
Local fixtures cover the review and summary outcomes; the first hosted pull-request run will verify the action integration.

## Results and follow-up

The workflow run contains the analysis logs, report artifact and publication summary.
The public Scorecard viewer shows the latest published assessment; the public API is useful for checking its commit and score.
The repository's Code scanning page shows the uploaded SARIF findings.
Do not treat a successful workflow, public badge or aggregate score as evidence that individual alerts have been resolved.

Before the baseline is accepted, review every open finding, verify required settings and CodeQL results after remediation, record any maintainer-approved exceptions with their risks and follow-ups, and publish a fresh assessment.
The review procedure and final before-and-after evidence will be completed after the remaining approved tasks.
