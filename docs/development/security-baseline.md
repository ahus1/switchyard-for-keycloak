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
| Code-Review | 0 | Scorecard found 0 of 13 approved changesets, and the assessed ruleset did not require pull requests or approvals. | T-397 now requires PRs with zero approvals and limits the bypass actor to PRs. |
| Packaging | -1 | Scorecard v5.7.0 scans workflow YAML for recognized publishing steps, including `setup-java` plus `mvn ... deploy` and Docker publishing actions, but not the repository's `gh release create` script ([matcher source](https://github.com/ossf/scorecard/blob/d7552fb3cdc05e9f6426177d3328887304fce554/checks/fileparser/github_workflow.go#L453-L622)). | The check does not use workflow names, so renaming would not help; open upstream issue [ossf/scorecard#5188](https://github.com/ossf/scorecard/issues/5188) describes this false negative. |
| Binary-Artifacts | 10 | Scorecard found no binaries in the source repository. | No baseline action identified. |
| Dangerous-Workflow | 10 | Scorecard detected no dangerous workflow patterns. | Keep the current workflow review and lint checks. |
| Token-Permissions | 10 | Write permissions are limited to update, publish and dispatch jobs; the nightly-update and security-respin write jobs are restricted to `main`. | Nightly and Release dispatches also need a trusted-ref guard; approved task T-393 addresses them. |
| CII-Best-Practices | 0 | No OpenSSF Best Practices badge was detected. | This governance program is outside the approved scope; do not pursue a badge solely to raise the score. |
| SAST | 0 | Scorecard reported that SAST did not run on all commits. | Enable and verify GitHub-managed CodeQL for Java and GitHub Actions under T-386. |
| Pinned-Dependencies | 8 | All 99 GitHub-owned and 10 third-party GitHub Actions were pinned; four container images used vendor or version tags, and Scorecard reported incomplete parsing in test scripts. | The mutable production base-image tag lets respins receive vendor updates (D-136); example images follow supported Keycloak and UBI tags. No digest-pinning change is proposed; revisit if the patch-update process changes. |
| Signed-Releases | 0 | Scorecard found no signed releases, immutable release artifacts or provenance. | This is excluded from the approved scope under D-349; the existing release decision is recorded in D-152, and any change needs a separate task. |
| License | 10 | Scorecard detected the Apache License 2.0. | No baseline action identified. |
| Fuzzing | 0 | Scorecard did not detect fuzzing. | Fuzzing is outside the approved scope under D-349; do not add a program solely to raise the score. |
| Branch-Protection | 3 | The assessed `main` ruleset prevented deletion and non-fast-forward updates, required linear history and the `summary` check, but had an always-bypass repository-role actor and no pull-request rule. | T-397 added a pull-request rule with zero required approvals and restricted bypass to PRs while preserving the existing protections. |
| Vulnerabilities | 0 | Scorecard reported 10 findings; GitHub had eight open Dependabot alerts (one high, one moderate and six low) plus two auto-dismissed high-severity development-dependency alerts. | The counts reconcile; the two auto-dismissed findings still matched vulnerable versions in the assessed lockfile and are included in T-395. Keep advisory and package details out of this guide. |
| Contributors | 10 | Scorecard detected contributions from three organizations. | No baseline action identified. |
| CI-Tests | 10 | Scorecard found CI tests for all 10 of the sampled merged pull requests. | No baseline action identified. |

Scorecard also reported incomplete shell parsing in three test scripts while evaluating pinned dependencies.
These parser diagnostics are recorded for review; they are not treated as confirmed dependency findings.

## Read-only repository inventory

The repository is public and its default branch is `main`.
At the initial inventory, the active repository ruleset `main` targeted the default branch and required the `summary` status check.
It also prevents deletion and non-fast-forward updates and requires linear history.
Its required-status-check policy does not require the branch to be up to date.
Its repository-role bypass actor was configured with `always`.
The branch-protection REST endpoint returned 404 because this repository uses a ruleset rather than classic branch protection.
The ruleset had no pull-request rule.
The maintainer later approved and separately authorized the T-397 change documented below.

The dependency graph is available; its SBOM endpoint returned 868 packages.
Dependabot vulnerability alerts and Dependabot security updates are enabled.
Secret scanning was enabled, while secret-scanning push protection was disabled at the initial inventory.
GitHub-managed CodeQL default setup is not configured for the available `actions` and `java-kotlin` languages.
No CodeQL analyses were present; the three code-scanning analyses were produced by Scorecard.

At the initial inventory, the Dependabot policy proposed GitHub Actions updates weekly and Maven updates daily.
Both ecosystems used a seven-day default cooldown.
The Maven configuration excludes `io.quarkus.platform:*` from the cooldown and ignores its minor and major updates, along with the documented Keycloak, Jackson, Micrometer and Infinispan groups.
No dependency-update schedule or policy was changed during this inventory.

## T-396 npm update coverage

The Dependabot policy now proposes npm updates weekly for `/` and `/docs/slides`, each with the seven-day default cooldown.
The existing GitHub Actions weekly and Maven daily rules remain unchanged.
The focused configuration fixture verifies both npm entries and the preserved rules, and `dev/ci.sh lint docs` passes.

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

## T-388 vulnerability reconciliation

The ten vulnerabilities reported by the initial Scorecard scan reconcile with eight open Dependabot alerts and two auto-dismissed alerts.
The two auto-dismissed alerts concerned development dependencies still present at vulnerable versions in the assessed lockfile, so auto-dismissal was not treated as remediation.
The root lockfile now resolves KaTeX 0.18.2, and the slide lockfile resolves DOMPurify 3.5.0 and image-size 2.0.3 for all dependency paths.
`npm audit` reports zero vulnerabilities for both lockfiles, and `dev/ci.sh slides lint docs` passes.
The hosted alert states and a fresh Scorecard assessment remain to be verified in T-389; advisory identifiers and package details stay in the private maintainer workflow.

## T-388 workflow and code findings

The five CodeQL cache findings were reviewed against [GitHub's cache-access rules](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching#restrictions-for-accessing-a-cache).
Pull-request caches use merge-ref scope and cannot be restored by the base branch, while caches from other branches cannot be restored by `main`.
The cache findings do not establish a cross-branch route into `main`; the Keycloak nightly workflow also has no repository-content write permission.
Separately, GitHub permits a maintainer to select a branch for [manual workflow dispatch](https://docs.github.com/actions/how-tos/manage-workflow-runs/manually-run-a-workflow).
The Nightly and Release workflows now gate their first jobs on the repository's `main` ref, so off-main dispatches skip the jobs that lead to publishers.
Nightly now compares the run's `GITHUB_SHA` with the current `main` head before testing, then uses that same run commit for the test, build and publication even if `main` advances.
The local `test-nightly.sh` and `test-release.sh` fixtures cover these guards and the Nightly SHA selection; no hosted off-main dispatch was run.
The CodeQL 2.27.7 Actions cache-poisoning query reproduced the Nightly finding before this change and did not report it afterward; the hosted result remains to be verified.
Keycloak nightly now checks out the triggering pull request head or dispatch commit in every job rather than selecting a checkout from an input or a job output; it still verifies the requested head and digest.
The same local CodeQL query no longer reports its three cache-poisoning findings; the hosted result remains to be verified.
Release still permits a CI-tested ancestor of `main`, but its build and notes jobs now check that the commit is on their own fetched `main` before switching to it, and both publishers wait for the notes job.
The same local CodeQL query no longer reports the Release finding; the query result does not verify the shell guard, and the hosted result remains to be verified.

The production spill design follows D-225, using a shared nonce counter under its in-memory key.
The development-only benchmark now generates a fresh AES-256 key for every size/reader workload before its nonce counter resets.
The reduced-record benchmark smoke test passed locally; resolution of the hosted CodeQL alert remains to be verified.
Do not treat the initial CodeQL severity or a false-positive cache finding as a complete disposition of the affected workflows.

The active ruleset still requires `summary` and linear history and prevents force pushes and deletion.
T-397's PR requirement, zero-approval count and PR-only bypass are verified below.

## T-397 branch ruleset verification

After separate maintainer authorization, the active `main` ruleset gained a pull-request rule with zero required approvals.
Its repository-role bypass actor is now limited to pull requests.
The rule's allowed merge methods match the repository settings: squash and rebase.
Fresh reads of the ruleset and effective `main` branch rules confirm these changes and preservation of the `summary` check, linear history, deletion protection and non-fast-forward protection.
No direct push was attempted.

## Results and follow-up

To request an assessment, open **Actions > OpenSSF Scorecard > Run workflow**, select `main` and start the run.
Alternatively, run `gh workflow run scorecard.yml --repo ahus1/switchyard-for-keycloak --ref main`.
The guard skips assessment and reporting for other refs and forks, except branch names differing only in case, because GitHub compares expression strings without case sensitivity.
It prevents accidental selection, not execution of a modified workflow from another branch.
Manual dispatch is experimental upstream; check the run summary for both scan completion and successful publication.
The first hosted manual run and its publication remain to be verified.

The workflow run contains the analysis logs, report artifact and publication summary.
The public Scorecard viewer shows the latest published assessment; the public API is useful for checking its commit and score.
The repository's Code scanning page shows the uploaded SARIF findings.
Do not treat a successful workflow, public badge or aggregate score as evidence that individual alerts have been resolved.

Before the baseline is accepted, review every open finding, verify required settings and CodeQL results after remediation, record any maintainer-approved exceptions with their risks and follow-ups, and publish a fresh assessment.
The review procedure and final before-and-after evidence will be completed after the remaining approved tasks.
