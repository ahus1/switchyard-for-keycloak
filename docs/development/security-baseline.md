# Switchyard for Keycloak security baseline

The maintainer accepted the assessed baseline and its documented limitations on 2026-12-19.
This guide does not claim that every finding is fixed or that future findings are accepted.
The [public Scorecard viewer](https://securityscorecards.dev/viewer/?uri=github.com/ahus1/switchyard-for-keycloak) shows the latest published score and individual checks.
The score assesses repository practices, not the security of a release, and is neither certification nor a CI gate.

## Find and review results

- [Scorecard viewer](https://securityscorecards.dev/viewer/?uri=github.com/ahus1/switchyard-for-keycloak) and [public API](https://api.securityscorecards.dev/projects/github.com/ahus1/switchyard-for-keycloak): check the assessed commit, date, scores and findings.
- [Scorecard workflow runs](https://github.com/ahus1/switchyard-for-keycloak/actions/workflows/scorecard.yml): inspect the scan and publication outcomes, logs and `scorecard-results` artifact.
- [Code scanning](https://github.com/ahus1/switchyard-for-keycloak/security/code-scanning): review CodeQL and uploaded Scorecard findings, including their dispositions.
- [Dependabot alerts](https://github.com/ahus1/switchyard-for-keycloak/security/dependabot) and [secret scanning](https://github.com/ahus1/switchyard-for-keycloak/security/secret-scanning): review current alerts with the required repository access.

Check the commit and publication outcome rather than assuming that a green workflow means the public result was refreshed.
The report artifact contains JSON and SARIF and is retained for seven days.
The public API or viewer can lag or be unavailable; distinguish that from a failed scan or rejected publication.
Do not copy sensitive alert details or credentials into this public guide.

## Review the baseline

1. Check the latest assessed commit and date in the viewer, then inspect each check and its evidence.
   Compare them with the relevant workflow run, including scan, report upload and publication; a completed scan alone does not refresh the public result.
2. Review CodeQL and Scorecard findings in code scanning, and Dependabot and secret-scanning alerts in GitHub Security.
   Check dispositions against the underlying analysis, including dismissed findings, rather than assuming a badge or an empty list proves there are no vulnerabilities.
3. In repository settings, verify the `main` ruleset, dependency graph, Dependabot alerts and security updates, secret scanning and push protection, and CodeQL's default setup for Java and Actions.
   Inspect the dependency-review job and required CI summary on a pull request; its failure or unexpected skip fails the summary.
4. Compare the results and settings with the controls and limitations below.
   Record a maintainer-approved exception with its risk, reason and follow-up without publishing sensitive scanner details; revisit it when its conditions change.

## Request an assessment

The workflow also runs weekly and on relevant changes to `main`; its [definition](../../.github/workflows/scorecard.yml) lists the triggers.
Open **Actions > OpenSSF Scorecard > Run workflow**, select `main` and start the run.
Alternatively, run:

```shell
gh workflow run scorecard.yml --repo ahus1/switchyard-for-keycloak --ref main
```

Manual dispatch is experimental upstream; check the run summary for both scan completion and successful publication.
The guard skips assessment and reporting for other refs and forks, except branch names differing only in case, because GitHub compares expression strings without case sensitivity.
It prevents accidental selection, not execution of a modified workflow from another branch.

## Controls and decisions

GitHub-managed CodeQL assesses Java and GitHub Actions with the default query suite.
Dependency review runs on pull requests and makes the required CI `summary` fail for newly introduced known vulnerabilities at low severity or above, across runtime, development and unknown scopes.
The dependency graph does not necessarily see every dependency or advisory, so a passing review does not prove that dependencies are free of vulnerabilities.
Scorecard reports practices independently and does not enforce the dependency-review result or gate a pull request or release.
Dependabot alerts and security updates, secret scanning and push protection are enabled; review their current state and alerts in the repository's security settings.
The schedules, cooldowns and platform exclusions for dependency updates are in [`.github/dependabot.yml`](../../.github/dependabot.yml).

The `main` ruleset requires pull requests, the CI `summary` and linear history, and prevents deletion and force pushes.
It requires no independent approval for the single-maintainer model and does not require the branch to be up to date; a stale pull request can therefore merge without testing against the newest `main`.
The authorized repository-role bypass is limited to pull requests, but can bypass their rules.
This keeps a sole maintainer able to merge after the required checks (D-351); revisit the approval requirement when another maintainer can review changes.

Nightly and Release restrict publication to the canonical repository's `main` workflow revision.
Nightly rejects a stale starting commit and uses that commit for testing, build and publication; Release accepts a CI-tested ancestor and rechecks it against the fetched `main` before use.
Keycloak nightly tests the latest commit of its branch with read access only; its report job may only write issues.
Pull-request caches use merge-ref scope and cannot be restored by the base branch, while caches from other branches cannot be restored by `main`.
These guards and GitHub's [cache-access rules](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching#restrictions-for-accessing-a-cache) do not replace review of workflow changes.

## Known limitations and follow-up

- The production base image uses a mutable vendor tag so respins can receive vendor updates (D-136); example images follow supported Keycloak and UBI tags.
  Tags can change what a later build pulls, so revisit pinning if the patch-update process changes.
  Scorecard can also report incomplete shell parsing, so its pinning score is not proof that every dependency was examined.
- Scorecard's Packaging check does not recognize this repository's `gh release create` publication; [ossf/scorecard#5188](https://github.com/ossf/scorecard/issues/5188) tracks the detection gap.
- Fuzzing, release signing and provenance, and the OpenSSF Best Practices programme are outside this feature's scope (D-349).
  Unsigned artifacts and checksums published alongside them cannot independently prove their origin.
- Scorecard samples historical commits for SAST and pull requests for review and CI checks.
  Inspect its current report and the underlying analyses rather than assuming a score applies to every commit.
- The Maintained check depends in part on repository age.
  Reassess an age-based finding as the repository matures rather than treating it as a fixable defect.

Recheck the live findings and controls before accepting the baseline or changing a disposition.
Record any maintainer-approved exception with its risk, reason and follow-up; do not suppress a check or override a badge color to improve the score.

## Assessment snapshot

The [initial run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/50387583837) assessed commit `f1b8e2afc7cd087ac34fc67236ef84e20d95ac9c` and published 5.1 on 2026-12-18.
The [manual run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/50495398448) assessed commit `dd7bcf68204676ad8bf89b9fa1f1721401007472` and published 6.3 on 2026-12-19, with HTTP 201 and three Scorecard code-scanning categories.
Vulnerabilities rose from 0 to 10 and SAST from 0 to 8; the other check scores did not change.
At that assessment the badge and rendered viewer showed 6.3, the report found zero existing vulnerabilities, and GitHub had no open CodeQL or Dependabot alerts.
The five workflow CodeQL alerts were fixed, and the maintainer dismissed the two Java alerts as false positives.
This dated snapshot is evidence of that assessment, not a statement about current findings; use the live links above.
