# CI and release

Status: living; capability file of the living specs (`D-278`).

This is the current contract of how Switchyard is built, tested and released: the CI on `main` and on pull requests, the scheduled runs, the release, the snapshot and the respin, their artifacts, and what contributors find to report and propose a change.
It collects the requirements of [007](../specs/007-release/spec.md) (CI, releases, contributing, the sandbox's debug ports) and the reference page's check of [008](../specs/008-adoption/spec.md) (`R-CI-19`), as they hold now, with the one JAR and image for both roles of [027](../specs/027-proxy-high-availability/spec.md), the publication hardening of [034](../specs/034-container-pipeline-hardening/spec.md), the automatic security respin of [035](../specs/035-automatic-security-respin/spec.md), the pinned Keycloak nightly with its update proposals of [030](../specs/030-event-type-compatibility/spec.md), and the repository-security baseline of [037](../specs/037-openssf-scorecard/spec.md).
The 007 spec is frozen history; 008 keeps requirements of other capabilities and stays as it is, with a note that names what moved.
The code lives in `.github/` (the workflows, the scripts, `supported-versions.json`, the issue and pull request templates, Dependabot), `dev/ci.sh`, which runs CI's jobs locally, the module `switchyard-dist` and the Dockerfile of `switchyard-proxy`, which builds the image of both roles, `docs/release-notes/` and `CONTRIBUTING.md`.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-CI-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every commit on `main` is built and tested in CI, and a maintainer releases any commit whose CI passed, without testing it again (`D-134`).
Operators download a released Switchyard extension and proxy, as files or as a container image, and can verify with checksums that the files they run are the ones this repository published.
The CI and release controls also serve private repositories (`D-153`); the public Scorecard assessment needs a public repository (`A-96`).
Contributors, who mostly contribute to the specifications, know how to report a bug, request a feature or propose a change.

Personas: the [security reviewer](../personas.md#security-reviewer), who checks the supply chain; the [new contributor](../personas.md#new-contributor); the [Keycloak maintainer](../personas.md#keycloak-maintainer), who watches the test against Keycloak's nightly build; the [community evangelist](../personas.md#community-evangelist), for ownership, feedback channels and the changelog; and the [migration consultant](../personas.md#migration-consultant), for compatibility and support.

## Scope

In scope:

- GitHub Actions workflows: CI on `main` and on pull requests, nightly snapshots, weekly runs of the extended tests, a test against a pinned Keycloak nightly build that a maintainer or a pin update starts, a daily proposal of a new pin, a release workflow, a respin workflow and a daily security respin check.
- A public Scorecard assessment and verified repository-security controls, with a maintainer-reviewed baseline rather than a score gate ([037](../specs/037-openssf-scorecard/spec.md)).
- Checks for pull requests that change only the docs and specifications, the sign-off check, the check of the reference page, and the hardening of the workflows.
- The test matrix of supported Keycloak versions.
- The artifacts of a release and of a snapshot, their checksums and their SBOMs.
- A contributing guide, a code of conduct, issue templates and a pull request template, modelled on Keycloak's.
- Debug ports and startup progress in the developer sandbox, so a contributor can explore the extension and the proxy with a debugger.
- The user-facing docs that a release changes: download and verification, supported versions, release notes.

Out of scope:

- Publishing to Maven Central.
- Keycloak 26.4 as a source version, unless the community asks for it.
- Databases other than PostgreSQL in the test matrix, until someone asks for them.
- JDK 25 in CI; it is untested.
- Container images for `ppc64le` and `s390x`, which the hardened base image does not offer (`D-138`).
- A support policy for older Switchyard releases; it is too early for one.
- Build provenance attestations, which remain an idea for separate work now that the repository is public (`D-152`, [010](../specs/010-public/spec.md)).
- Automatic respins for the `nightly` image, older releases, non-security package changes and vulnerabilities in bundled JAR dependencies ([035](../specs/035-automatic-security-respin/spec.md)).
- The smoke tests of the Compose and Kubernetes examples, which CI runs as jobs of its own (`R-CMP-4`, `R-K8S-2` in [Sandbox and tests](sandbox-and-tests.md)).
- The local runner `dev/ci.sh` and the weekly check of the pinned tools, which belong to the developer guide ([014](../specs/014-developer-guide/spec.md)); this file names the jobs they run.

## Terms

- **CI**: the workflow that builds and tests a commit on `main` or a pull request.
- **Green commit**: a commit on `main` whose CI run passed.
- **Snapshot**: a build of the latest green commit, published under the name `nightly`, which the next snapshot replaces.
- **Maintainer**: anyone with write access to the repository, who can start the workflows by hand; no further approval applies.
- **Respin**: a new build of a released version's container image on a newer base image, with the same proxy JAR.
- **Current image**: the image under the latest stable Switchyard release's version tag.
- **Candidate base**: the current digest of the Red Hat Hardened Image used to build the released image.
- **Available fix**: a Red Hat security advisory identifies an installed package on a supported architecture, the candidate base contains a version that provides its fix, and the fix addresses a CVE of Moderate, Important or Critical Red Hat severity.

## Requirements

### CI

- **R-CI-1** WHEN a commit is pushed to `main` and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, or a maintainer starts the CI by hand, THE CI SHALL run the full verify (`./mvnw -B verify`) with JDK 21, including the end-to-end tests from Keycloak 26.6 to 26.8 with the rollback.
  Why: a push compares with the head of the newest successful CI run on the branch that is still in the branch's history, so the changes of a failed or cancelled run are tested again until a run passes, a documentation commit after a failed one cannot turn `main` green, and a force-push leaves no base that cannot be compared; a newer push to `main` cancels the older run, as on a pull request, and a run by hand always builds and tests (`D-154`).
  Small documentation commits are frequent and each run takes about ten minutes.
  Rejected: the full pipeline for every push, for its cost; the previous commit as the base, which misses failed and cancelled runs; a tag on the last green commit, as moving it needs a token that can write.
  Revisit: if a documentation change can break the build.
- **R-CI-2** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes `.github/supported-versions.json` or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL also run the end-to-end tests, with the rollback, for each other supported upgrade path as a test matrix: from Keycloak 26.6 to 26.7, from 26.7 to 26.8, and from the oldest supported 26.8 patch release to the latest (`C-2`).
  Why: a test that needs a Keycloak feature newer than a matrix path offers is skipped on that path with an assumption that names the version, and the default run from 26.6.4 to 26.8.2 skips none, because the default run covers the feature, and a failure on an older path says nothing about Switchyard (`D-141`).
  Rejected: a separate test set per path, hard to keep in step.
  Revisit: if the skips grow beyond a few tests.
- **R-CI-3** WHEN a pull request is opened or updated and changes files other than Markdown files outside the modules, `.spec/` and `docs/`, THE CI SHALL run as for a commit on `main`; otherwise it SHALL not run.
  Why: the path filter is a script on `git diff`, because each third-party action is a supply-chain risk (`R-CI-16`, `D-146`).
  Rejected: `dorny/paths-filter`.
  Revisit: if the filter grows complex.
- **R-CI-4** THE CI SHALL run the end-to-end tests against PostgreSQL only.
- **R-CI-5** THE build SHALL take each Keycloak version of the matrix from version properties, so a matrix job sets them on the command line, and the full verify on a developer's machine keeps testing from 26.6 to 26.8 only.
  Why: the Keycloak versions of the end-to-end clusters are the properties `keycloak.blue.version` and `keycloak.green.version`, defaulting to the baseline and the latest version, apart from the SPI's compile baseline, because a matrix job must not compile the SPI against a newer Keycloak than the oldest it supports (`D-140`).
  Rejected: one property for both.
  Revisit: when the baseline moves to 26.7.
- **R-CI-6** THE end-to-end tests SHALL install on each cluster the test framework's remote providers, which shift a node's clock (`D-11`), in that cluster's Keycloak version.
- **R-CI-7** THE CI SHALL keep the test reports and the containers' logs of a failed run as workflow artifacts.
- **R-CI-8** THE build and the workflows SHALL take PostgreSQL, Jaeger and other community images from Docker Hub through `mirror.gcr.io`, never from Docker Hub directly, and keep the community images rather than hardened ones, so a later Compose setup shows the images operators know; images with a registry of their own, such as Keycloak's and the Red Hat Hardened Images, come from that registry (`D-137`).
- **R-CI-14** WHEN a pull request is opened or updated, THE CI SHALL check that every commit carries a `Signed-off-by` line (DCO), whatever files it changes.
- **R-CI-15** WHEN a commit is pushed to `main`, or a pull request is opened or updated, and it changes Markdown files, THE CI SHALL check them without building the code: their structure with `markdownlint-cli2`, one sentence per line with the rule `markdownlint-rule-max-one-sentence-per-line`, relative links and their anchors with `lychee` in offline mode, and with a small script that each ID such as `R-*`, `D-*` or `L-*` is defined only once; it SHALL not check external links, which fail for reasons outside the change.
  Why: the ID check counts a definition once per group, the decision log, the registers, the specs and plans, and the user docs, and a requirement once per file, because the log repeats the plans' decisions, the registers repeat what the specs introduce, the operations guide repeats the limitations, and a later spec restates the requirements it changes; a list item that starts with an ID and a colon only summarises (`D-155`).
  Rejected: marking each restatement, which the older specs do not.
  Revisit: if two specs define the same new requirement by mistake.
- **R-CI-16** THE workflows SHALL pin each action by its commit SHA, give each job only the permissions it needs, with read-only as the default, and run code from pull requests without secrets and without a token that can write; WHEN a commit or a pull request changes a workflow or a shell script, THE CI SHALL check the workflows with `actionlint` and `zizmor` and the shell scripts, including the workflows' `run` steps, with ShellCheck, and fail on a finding.
- **R-CI-17** THE CI SHALL end each run with one summary check that always runs, passes only if every job that ran passed, and passes when the path filter of `R-CI-3` skipped the tests, so `main`'s branch protection requires this one check.
- **R-CI-18** THE repository SHALL let Dependabot propose updates of the pinned actions once a week, so the SHA pins of `R-CI-16` do not age without notice, with a cooldown of seven days except for security updates as `R-CI-34` requires; the Maven dependencies have their own entry (`R-CI-27` and `R-CI-28`).
  Why: SHA pins otherwise keep old versions with known issues; a cooldown of seven days lets a compromised release be found before it is proposed.
  Rejected: updating the pins by hand, which gets forgotten.
  Revisit: when Dependabot or Renovate covers Maven safely.
- **R-CI-19** WHEN an option of the extension or the proxy is missing from the reference page, or the page names an option that no longer exists, THE build SHALL fail, naming the option.
  Why: the page is only useful while it is complete, and options change with code that does not touch the docs; a unit test in each module checks the page against the option names the code defines, so the build fails where the option changes (`D-159`).
  Rejected: a script that parses the Java sources, which is fragile.
  Revisit: if the options move to a generated list.
- **R-CI-20** WHEN the full verify, the release or the nightly workflow builds the artifacts, THE build SHALL fail when a dependency that a JAR bundles has none of its licences on the CNCF's allowlist and no exception with a reason in `.github/license-exceptions.txt`, when an exception no longer matches a bundled dependency, or when the ZIP or a JAR lacks its license or `NOTICE` file.
  Why: Switchyard may join the CNCF, whose policy allows non-Apache dependencies only under allowlisted licenses or with an exception; a stale exception fails the check so the list stays honest.
  Rejected: Keycloak's Trivy policy, which is run by hand, not in CI; this check reads the build's SBOMs and needs no second tool.

### Scheduled runs

- **R-CI-9** WHEN scheduled once a day, or started by a maintainer, THE nightly workflow SHALL stop without testing or publishing if its run commit is no longer the head of `main` when it selects work.
  Otherwise it SHALL run every job of the CI on that run commit, with every upgrade path of `R-CI-2` and both examples, and publish a snapshot of that same commit when they pass, unless the previous snapshot was built from it, or, when scheduled, the previous nightly run tested it, whatever its result.
  A later advance of `main` SHALL NOT change the commit under test, build or publication.
  Why: the snapshot is the pre-release and tag `nightly`, recreated only after every CI job passed on the same commit that is built and published; the nightly run is the only one that runs every upgrade path and both examples on one commit (`D-148`, as amended by `D-169`).
  Rejected: the head of the newest successful CI run on a push to `main`, which no longer runs every job; a branch tracking green commits, which is state to maintain.
  Revisit: if pushes to `main` run every job again.
- **R-CI-10** WHEN scheduled once a week, or started by a maintainer, THE weekly workflow SHALL run the extended tests (`-Pextended`, `C-15`) on the latest commit on `main`.
- **R-CI-11** (restated, 030) WHEN started by a maintainer, THE Keycloak nightly workflow SHALL run the end-to-end tests from the latest supported Keycloak version to the pinned Keycloak nightly image and back.
  Every job SHALL use the dispatch commit or, for a pull request call, the triggering pull request head, even if the branch advances; a requested head that differs SHALL fail the check.
  It SHALL use the test framework's remote providers of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`), which only this run adds to the build.
  Why: a change in the Keycloak internals that Switchyard uses, and the next major version, show up before Keycloak releases them; the pin in `pom.xml` gives the default and extended results one image, as the tag `nightly` moves (`D-335`, which stays in the decision log because it shapes the tests and the pin's update too).
  Rejected: the moving tag across runs; declaring the nightly supported.
- **R-CI-12** WHEN a job of the nightly or the weekly workflow fails on a schedule, and no open issue for that job exists, THE workflow SHALL open an issue that names the job and links the run; WHEN such an issue is open, it SHALL add a comment with the link instead.
  Why: one issue per job with the label `ci-failure`, which later failures comment on, so repeated failures do not flood the tracker (`D-150`).
  Rejected: one issue per run.
  Revisit: never.
- **R-CI-13** A failure of the test against Keycloak's nightly build SHALL not block a snapshot or a release.
- **R-CI-21** (030) WHEN scheduled daily or started by a maintainer, THE CI SHALL compare the stored Keycloak nightly image digest with the current `quay.io/keycloak/keycloak:nightly` digest.
- **R-CI-22** (030) WHEN that digest has changed, THE CI SHALL propose the new immutable digest in a pull request; IF it has not changed, THEN THE CI SHALL NOT create an update pull request.
  Why: the workflow `keycloak-nightly-update.yml` updates its own pull request on the branch `automation/keycloak-nightly-pin` when it is still sealed as the automation's, after rereading the pull request and the branch, with pushes that are not forced, and it leaves a pull request that a person has edited alone; GitHub has no conditional `PATCH` of a pull request, so a person's edit between the last read and the update can still be lost, a race that the workflow narrows and the documents report, and the maintainer prefers automatic updates (`D-337`).
  Rejected: a maintainer updating every existing pull request by hand; claiming the check is atomic.
  Revisit: if GitHub supports conditional pull-request updates.
- **R-CI-23** (030) WHEN a nightly-image update pull request is proposed or updated, THE CI SHALL run the applicable default and extended Keycloak nightly compatibility tests against the proposed digest and record the tested image and results.
  Why: the update workflow dispatches `keycloak-nightly.yml` for the pull request's exact head and digest with a token scoped to that run, and the run publishes a read-only check on that head, as checks of a pull request that a workflow created may need approval (`D-336`, which stays in the decision log because it shapes `R-CI-23` to `R-CI-26`).
- **R-CI-24** (030) WHEN automatic merging is practical and the nightly-image update pull request's default and extended compatibility tests and required checks pass for its current head and repository protections permit the merge, THE CI SHALL merge it automatically.
  THE CI SHALL NOT bypass required checks, reviews or other branch protections.
- **R-CI-25** (030) IF the image cannot be resolved, the tests fail, or automatic merging cannot proceed, THEN THE CI SHALL report the failure or pending condition without merging an unverified digest.
- **R-CI-26** (030) IF automatic merging is impractical, THEN THE CI SHALL leave the pull request for a maintainer to merge after the compatibility tests and required checks pass, and SHALL document why automatic merging is not used.
  Why: the repository's rules do not require the nightly suites, so a merge on the general CI result could merge an untested pin; a maintainer merges after the nightly check passes, and the developer testing guide says why (`D-336`).
  Rejected: an automatic merge on the CI summary, bypassing protections, or another credential.
  Revisit: if the nightly checks can be enforced on the exact head without a bypass.

- **R-CI-27** (036) THE repository SHALL configure Dependabot to check for Maven version updates every weekday, by the interval `daily`, which Dependabot runs on weekdays only; its security updates follow its advisory-driven mechanism rather than a separate scheduled scanner.
- **R-CI-28** (036) THE repository SHALL configure Dependabot to propose available Maven dependency and plugin updates it supports in pull requests against `main`, including security updates for eligible alerts, without merging them automatically.
  Why: the entry has no `target-branch`, because Dependabot's security updates target only the default branch; the maintainer backports what a maintained branch needs (`D-342`).
  Rejected: a second entry for a maintained branch, which proposes version updates but not security updates, and a workflow that cherry-picks.
  Revisit: when a branch is maintained for more than a short time.
- **R-CI-29** (036) WHEN a proposed update changes Keycloak, Quarkus or a dependency whose version must match either platform, THE maintainer SHALL check compatibility and preserve the constraints of `C-2` before merging it.
- **R-CI-30** (036) THE contributor guidance SHALL explain where to find Dependabot update results and how to handle dependencies it cannot update; it is [Recipe: dependency updates](../../docs/development/recipes/dependency-updates.md).
- **R-CI-31** (036) THE repository SHALL keep the oldest supported Keycloak version as the SPI compile baseline and SHALL NOT let Dependabot propose changing it; the maintainer updates the Keycloak 26.8 test target manually, while retaining the oldest supported 26.8 patch as the source of the patch upgrade path.
  Why: Dependabot cannot see the test target's version, which only a plugin's `artifactItem` reads through the green properties, so the entry ignores `org.keycloak:*` and `org.keycloak.testframework:*` and the recipe says how to update the target by hand (`D-343`).
  Rejected: a test-scoped dependency that reads `keycloak.latest.version`, which makes the `ignore` rules tell two uses of the same artifacts apart, and a workflow like the nightly pin update.
  Revisit: if Dependabot resolves such properties or the manual updates are forgotten.
- **R-CI-32** (036) WHEN Dependabot can propose a new Quarkus patch release in the major and minor line required by `C-2`, THE repository SHALL let it propose updating Quarkus to that release without changing the major or minor version.
  Why: the entry ignores `semver-major` and `semver-minor` updates of `io.quarkus.platform:*`; the four-part `3.40.1.2` counts as a patch step to `3.40.2` (`D-338`).
  Rejected: ignoring every Quarkus update, which leaves the fixes to a manual check that nobody remembers (`D-151`); allowing every update, which proposes a minor that breaks `C-2`; and `groups` that merge libraries into one pull request.
  Revisit: when the Quarkus line changes.
- **R-CI-33** (036) WHEN Dependabot proposes Maven build dependency updates, THE maintainer SHALL choose versions supported by the selected Quarkus release without overriding platform compatibility constraints.
  Why: the entry ignores Jackson, Micrometer and Infinispan, which the SPI compiles against at the baseline's versions, and the proxy takes Vert.x from the Quarkus BOM, with no version of its own (`D-338`).
- **R-CI-34** (036) WHEN an update fixes a known security vulnerability, THE update proposal SHALL bypass any cooldown applied to other updates.
  Why: the entry has the seven-day cooldown of the actions entry, except for Quarkus patches, which carry fixes of its third-party dependencies that Dependabot's alerts do not see through the BOM; Dependabot's security updates ignore the cooldown, which the file does not set (`D-339`).
  Rejected: a cooldown for Quarkus, no cooldown for any Maven dependency, and a longer cooldown.
  Revisit: if Dependabot starts to apply a cooldown to security updates.
- **R-CI-35** (036) WHEN Dependabot reports a finding or cannot complete an update, THE result SHALL NOT block pull requests, releases or snapshots.
  Why: dependency updates are housekeeping rather than a quality gate; the ruleset `main` requires only `summary` and no workflow reads Dependabot's results (`D-341`).
  Dependency review of newly introduced known vulnerabilities remains a required part of that summary (`R-CI-47`).
  Rejected: a required check on the alerts, a scheduled scan that fails the build, and a promised review period.
  Revisit: if the maintainer wants a release to wait for a fix.

### Repository-security assessment and baseline

- **R-CI-36** (037) WHEN scheduled once a week, THE Scorecard workflow SHALL assess the latest commit on the repository's default branch, independently of the build and test workflows.
  WHEN a push to `main` changes `.github/`, `README.md`, `SECURITY.md` or the security baseline guide, THE workflow SHALL assess that push's commit.
  Why: repository settings and maintenance activity can change without a source commit.
- **R-CI-37** (037) WHEN the Scorecard workflow runs, THE workflow SHALL run only for the canonical public repository's default branch, without executing pull-request code or building and running the project.
  The full-ref comparison and its case-insensitive limitation are specified by `R-CI-52`.
  Why: publishing needs a trusted workflow, not a privileged check of an untrusted contribution.
- **R-CI-38** (037) WHEN the Scorecard workflow authenticates, THE workflow SHALL use the repository's `GITHUB_TOKEN` and short-lived OIDC identity with only the job permissions needed to read repository metadata, publish results and upload code-scanning findings, with no workflow-level write permissions, personal access token or release credentials.
  Why: inaccessible settings remain assessment limitations rather than verified controls, and the badge does not justify a maintainer credential.
- **R-CI-39** (037) WHEN the Scorecard workflow uses an action, THE workflow SHALL pin it by its full commit SHA, permit Dependabot to propose updates under the existing action-update policy, and comply with the public service's workflow restrictions.
  Why: Scorecard's publishing job permits only approved actions and does not permit arbitrary `run` steps.
- **R-CI-40** (037) WHEN a scan produces a report, THE workflow SHALL retain its SARIF file as a downloadable artifact for at least seven days, associate it with the assessed commit and workflow run, and upload its findings to GitHub code scanning, including when publication fails.
  Why: maintainers need the findings and evidence even when the badge cannot be refreshed.
- **R-CI-41** (037) WHEN a scan completes, THE workflow SHALL attempt to publish its results to the public Scorecard service and report scan completion and publication success separately.
  Why: a successful scan alone does not mean the badge reflects it.
- **R-CI-42** (037) WHEN a scan fails or publication does not succeed, THE workflow SHALL identify the failed stage and available diagnostic in its run output, fail on a rejected publication caused by invalid workflow configuration, and distinguish a transient service failure from a completed assessment with low scores.
  Why: maintainers must not mistake a green job for an updated badge.
- **R-CI-43** (037) WHEN Scorecard reports findings, a low score, a scan failure or a publication failure, THE result SHALL NOT block pull requests, snapshots or releases or alter their required CI summary.
  Why: Scorecard supplies evidence for maintainer review rather than certifying releases or imposing a score threshold.
- **R-CI-44** (037) WHEN the initial assessment completes, THE maintainer SHALL review every check, record its evidence and applicability, and identify the repository-setting or workflow changes needed for the baseline.
  Why: a low aggregate score alone does not identify the most important risks, and unavailable evidence is not a verified control.
- **R-CI-45** (037) WHEN baseline changes affect default-branch protection or workflow execution, THE repository SHALL retain the required CI summary and DCO checks, protection against force pushes and branch deletion, SHA-pinned actions and least-privilege job credentials, without weakening existing checks to improve the score.
- **R-CI-46** (037) WHEN the baseline is delivered, THE canonical repository SHALL have GitHub Dependabot vulnerability alerts and security updates, secret scanning and secret-scanning push protection enabled and verified, with dependency-update handling consistent with the existing policy.
  Why: weekly assessment does not detect and prevent every vulnerable dependency or accidentally committed secret itself.
- **R-CI-47** (037) WHEN the baseline is delivered, THE repository SHALL assess Java and GitHub Actions with CodeQL and review dependency changes in pull requests, failing dependency review on newly introduced known vulnerabilities, with actionable results and credentials consistent with the existing workflow-security requirements.
  Why (`D-347`, `D-348`): GitHub-managed CodeQL default setup avoids a duplicate analysis pipeline; dependency review covers runtime, development and unknown scopes and fails the existing required CI summary without write-enabled pull-request comments.
  The dependency graph and advisory data may be incomplete, so passing review is not proof of safe dependencies.
  Rejected: bespoke CodeQL before default setup proves insufficient, an optional or runtime-only review, and a Scorecard score gate.
  Revisit: if analysis misses required sources or needs custom queries, or graph coverage or platform constraints require another scanner.
- **R-CI-48** (037) WHEN a baseline finding identifies a dangerous workflow, excessive token permissions, an unpinned action or missing branch protection, THE maintainer SHALL correct it or approve a documented exception with its risk, reason and follow-up before declaring the baseline complete.
  Why: an aggregate green score can hide an important individual weakness.
- **R-CI-49** (037) WHEN baseline remediation is complete, THE maintainer SHALL rerun the assessment, verify the enabled settings and scanner results, and record the before-and-after scores, remaining findings and approved exceptions without overriding badge colors or suppressing checks solely to reach the green target.
  Why: evidence and explicit risk acceptance determine whether the baseline is adequate, not the aggregate target.
- **R-CI-50** (037) WHEN the canonical repository has npm manifests at `/` and `/docs/slides`, THE Dependabot configuration SHALL propose npm dependency updates for both directories weekly with a seven-day default cooldown, while preserving the existing GitHub Actions and Maven update rules.
  Why (`D-350`): reviewed npm vulnerabilities need ongoing update coverage without changing existing policies.
  Rejected: relying only on security-update pull requests, or daily updates that add noise for documentation and development dependencies.
  Revisit: if manifests move, update volume becomes disruptive or the policy changes.
- **R-CI-51** (037) WHEN a change targets `main`, THE ruleset SHALL require a pull request without requiring reviewer approvals for the single-maintainer model, and SHALL limit the repository-role bypass to pull requests only while preserving the required summary, linear history and protection against force pushes and deletion.
  Why (`D-351`): this prevents direct pushes while a sole maintainer can merge after the required checks; GitHub does not allow authors to approve their own pull requests.
  Rejected: an approval the author cannot provide, an always-available bypass permitting direct pushes, and removing the emergency pull-request bypass.
  Revisit: when another maintainer joins or the required checks and bypass policy change.
- **R-CI-52** (037) WHEN a maintainer manually requests a Scorecard assessment on the canonical repository's default branch, THE workflow SHALL assess that branch at the requested run's commit, attempt publication and report the scan and publication outcomes independently.
  WHEN a manual request runs this workflow revision on a ref other than the default branch's full ref, compared without case sensitivity, or on a fork, THE workflow SHALL NOT run the assessment or publish results.
  Why (`D-352`, superseding `D-344`): maintainers can assess dependency and settings changes without waiting for the weekly schedule, while reducing accidental publication from another ref.
  The pinned action labels manual dispatch experimental, so publication needs hosted verification; the guard is not a security boundary against a modified workflow.
  Rejected: waiting for the schedule, creating an unrelated commit to trigger a push, and treating an unpublished assessment as a refreshed badge.
  Revisit: if upstream changes manual-trigger support or rejects a verified default-branch publication.

### Release

- **R-REL-1** WHEN a maintainer starts the release workflow with a commit ID and a version `<major>.<minor>.<patch>`, THE release workflow SHALL refuse the release, unless the commit is on `main`, its CI passed, and no tag for that version exists.
  The build and notes jobs SHALL independently check that the selected commit is on their fetched `main` before switching to it; if either fetch no longer contains it, THE workflow SHALL stop the release.
  Both publishers SHALL wait for the notes job, so a failed notes commit check cannot publish only the image.
- **R-REL-2** WHEN the release workflow accepts a release, it SHALL create a temporary branch from the commit, set the version in all POMs in one commit there, create the tag `v<version>` on that commit, build the artifacts without running the tests, publish them, and delete the temporary branch; `main` stays unchanged.
  Why: the release creates the branch `release/<version>` for the commit of `versions:set`, signed off by the GitHub Actions bot, tags it and deletes the branch, so `main` stays unchanged and the sign-off keeps the DCO (`D-149`).
  Rejected: a release without a version commit, whose JARs would carry `999.0.0-SNAPSHOT`.
  Revisit: never.
- **R-REL-3** (restated, 027) THE release SHALL publish a GitHub Release with the extension JAR, the executable `switchyard-<version>.jar` for both roles, and a distribution ZIP that holds both JARs, a short README with the steps to install them, the licence, the examples ready to run, the helper scripts and the user docs of that release (as amended by [008](../specs/008-adoption/spec.md)).
  One neutrally named JAR runs either role, as `D-311` decides for the JAR and the image together; the tests, sandbox, image and release run the same standalone JAR (`D-142`); `switchyard-dist` builds the ZIP (`D-144`).
  Why the standalone JAR: the module `switchyard-proxy` is built as an uber-JAR only, and the tests, the sandbox, the image and the release run that file, so operators get one file and CI tests what ships (`D-142`).
  Rejected: keeping `fast-jar` for the tests, which would test another layout.
  Revisit: if the uber-JAR's startup time matters.
  Why the module: a module `switchyard-dist` builds the ZIP, so Maven builds every file that a release publishes, and the workflow only uploads them (`D-144`).
  Rejected: zipping in the workflow, untested locally.
  Revisit: if the ZIP goes away.
  Why the examples, the helper scripts and the user docs of the release, with the links to files outside the ZIP rewritten to the release's tag (`D-167`): what an operator runs and reads then matches the JARs, also without access to GitHub.
  Rejected: links to the guides at the tag only; a partial copy of `.spec/`.
  Revisit: when the docs move to Antora.
- **R-REL-4** THE release SHALL publish Switchyard, which runs either the proxy or the controller role, as one container image on `quay.io/ahus1/switchyard`, which is public also while the repository is private, tagged `<version>-0` and `<version>`, and move `latest` to it when it is the highest release.
  A snapshot publishes the image with the tag `nightly`.
- **R-REL-5** (restated, 027) THE container image SHALL run the standalone `switchyard.jar` for either role on the Red Hat Hardened Image with the Java 21 runtime, the smallest of them (`registry.access.redhat.com/hi/openjdk:21-runtime`), and the end-to-end tests and the sandbox SHALL build the image from the same image definition, on the same base image, so CI tests what a release ships.
  As the base image has no shell, the definition SHALL create the controller's state directory without running a command in it.
  Why: one Dockerfile, `switchyard-proxy/src/main/docker/Dockerfile`, serves the tests, the sandbox, the release and the respin, and the role is an option of each container (`R-CFG-18`, `D-311`); the JAR sits at `/opt/switchyard/switchyard.jar`, the licence list at `/licenses/`, and the state directory `/home/build/data` comes from `COPY --chown=65532:0` of an empty directory, with `SWITCHYARD_STATE_DIRECTORY` set to it, because the base image has no shell, and one definition keeps the tests and the release in step (`D-143`).
  Rejected: the inline Testcontainers definition, which drifts from the release; Jib or Quarkus's container extensions, since a respin rebuilds from a released JAR without Maven.
  Revisit: if the base image gains a shell or Switchyard moves to a native image.
- **R-REL-6** THE release and the snapshot SHALL attach a SHA-256 checksum and an SBOM for each file (`D-152`).
- **R-REL-7** THE release workflow SHALL need no secrets other than the repository's own token and the credentials of a robot account that can push only to `quay.io/ahus1/switchyard`, kept as the secrets `QUAY_USERNAME` and `QUAY_PASSWORD` of the GitHub environment `quay`, which only workflows running from `main` may use.
- **R-REL-8** THE repository SHALL hold the notes of each coming release in `docs/release-notes/<version>.md`, edited on `main` until the release and started from `docs/development/release-notes-template.md`, which keeps the template out of the directory that the snapshot reads (user input), with the sections in this order: Highlights, each in the order why, what, how: the value for users or operators, the behaviour they observe, and how they start (user input); Upgrading, for what operators must do or know, such as changed settings, which every release has and which says so when no action is needed; Security, only in a release that fixes a vulnerability of Switchyard or a known vulnerability of a bundled dependency that affects Switchyard, each with its advisory ID, severity, affected versions, impact and a link to the advisory, so that operators see the upgrade is urgent, while changes of the security posture, such as a new trust path, stay under Details (user input); Details; Fixes; and Known issues (user input), where Details groups its lines by the personas they concern and links each to the guide that holds the rest, following Progressive Disclosure (user input); WHEN a maintainer starts a release, THE release workflow SHALL refuse it unless that file exists, and use it as the body of the GitHub Release, followed by the supported Keycloak versions and the list of issues closed since the previous release.
  Amended in the capability: 007 named three sections; Fixes joined them in 0.2.0, and the rule for contributors in `docs/development/keeping-docs-current.md` already lists it.
- **R-REL-9** THE snapshot SHALL publish the same files and image as a release, as a GitHub pre-release named `nightly` with the version of `main`, which the next snapshot replaces, and whose body is the newest file in `docs/release-notes/` without a release.
- **R-REL-15** THE container image SHALL be built for `amd64` and `arm64`, the architectures of the base image, and published as one multi-architecture image under each tag (`D-138`).
- **R-REL-19** BEFORE the release or nightly workflow publishes a GitHub Release or an image, THE workflow SHALL scan the ZIP, JARs and each supported architecture of the image with Trivy, pinned by version and checksum in `.github/tools.env`, and fail when it finds a secret or the scan cannot complete.
  BEFORE the respin workflow publishes an image, THE workflow SHALL scan each supported architecture of that image under the same rules.
  Why: a published file or image layer cannot be taken back, and a respin can introduce secrets through its base image.
- **R-REL-16** THE container image SHALL carry the OCI labels for its source repository, commit, version, creation time, licence, title, and base image name and digest.
- **R-REL-20** THE container image SHALL name Switchyard for Keycloak, not Red Hat, in its `name`, `vendor` and `maintainer` labels, which its base image sets to Red Hat.
  BEFORE the release or nightly workflow publishes a GitHub Release or an image, THE workflow SHALL run Red Hat's `preflight` checks on the image and fail when one fails or cannot complete.
  Why: Red Hat's trademark rules forbid a derived image to claim Red Hat as vendor, and its certification tool `preflight` fails the check `HasNoProhibitedLabels` on the inherited labels.
- **R-REL-17** THE distribution ZIP and the container image SHALL hold the list of third-party dependencies that the JARs bundle, with their licences, generated by the build.
- **R-REL-18** THE distribution ZIP, the container image and each JAR SHALL hold the Apache License and a `NOTICE` file that carries the attributions of the bundled dependencies, as Apache-2.0 section 4(d) asks a redistribution to do, generated by the build.
- **R-REL-21** THE release, nightly and respin workflows SHALL give each job only the GitHub token permissions it needs.
  Jobs that build or check artifacts SHALL NOT have a token that can publish them.
- **R-REL-22** THE workflows SHALL make registry credentials available only to jobs that publish images.
  Building, secret scanning and preflight checks SHALL run without those credentials.
- **R-REL-23** WHEN a release, nightly snapshot or respin publishes an image, THE workflow SHALL publish the same image, including each supported architecture, that passed its secret scan.
  A change to the base image between checking and publication SHALL NOT substitute an unchecked image.
  Why: the build exports one multi-platform OCI layout, the checks use separate copies, and the publisher verifies and transfers the original build artifact with its digests preserved (`D-324`).
  This keeps registry credentials out of build and check jobs and prevents a scanner from changing the publisher's artifact, though a compromised scanner can still report a false result.
  Rejected: rebuilding after scanning or pushing an unchecked staging image publicly.
  Revisit: if the runner or registry cannot preserve and verify the multi-platform digest.
- **R-REL-24** WHEN a secret scan or required preflight check finds a problem or cannot complete, THE workflow SHALL fail and SHALL NOT publish the affected release, snapshot or respin.
  A failed nightly check SHALL NOT delete or replace the previous snapshot or its image.
  Why: all applicable checks gate GitHub and registry publication, which run as separate least-privilege jobs (`D-325`).
  A later publication failure can still leave the destinations out of step (`A-88`).
  Rejected: publishing before image checks or sharing publication credentials with the build.
  Revisit: if the destinations gain a practical cross-service transaction.
- **R-REL-25** WHEN a respin builds an image, THE workflow SHALL use the released proxy JAR, licence, notices and third-party licence list, so its image carries the same required files as a release image.
- **R-REL-26** THE workflows SHALL NOT move an existing numbered image tag to a different image.
  For releases published before this numbering change, THE respin workflow SHALL preserve any existing numbered tags and SHALL start at `-1` if none exists.
  Why: a numbered tag identifies one image while aliases can move, and releases start at `-0` and respins at `-1` (`D-327`, superseding `D-326`).
  The serialized workflows check for a conflict before publication; an independent registry writer can still race them because the personal Quay namespace cannot enforce immutable tags.
  Rejected: renumbering old images or assuming registry-wide immutability.
  Revisit: if the registry or namespace supports enforced immutable tag policies.
- **R-REL-27** WHEN the daily check runs or a maintainer starts it, THE check SHALL select the latest published stable Switchyard release and its current image.
- **R-REL-28** WHEN the current image and candidate base have the same base digest, THE check SHALL report that there is no new base and SHALL NOT start a respin.
- **R-REL-29** WHEN the base digest differs, THE check SHALL compare the installed package versions in the current image and candidate base for `amd64` and `arm64` and consult Red Hat's security data API for the changed packages.
  THE check SHALL log the changed package names, RPM and image architectures, installed and candidate-base versions, and added or removed packages.
  THE check SHALL name the advisories returned by the package search and the candidate RHSA documents it examines, and log exclusion reasons for search-package metadata, product, RPM architecture, noarch repository, already-fixed installed versions and changes that are not upgrades.
  Why: the runner's RPM reads each architecture's database and compares versions without starting the images, whose hardened base has no shell or package manager; RPM ordering includes epochs and non-lexical version rules (`D-331`).
  Rejected: running the image as a scanner, relying on repository updates not yet in the built base, or writing a version comparator.
  Revisit: if the hosted runner's RPM cannot read the image database.
- **R-REL-30** WHEN the check finds an available fix, THE check SHALL automatically start a respin of the selected release without waiting for a maintainer and record the package, architecture, advisory, CVE and its Red Hat severity.
- **R-REL-31** WHEN the check finds no available fix in the API's response, THE check SHALL report that result and SHALL NOT start a respin.
  A changed base digest or a package update alone SHALL NOT start a respin.
  WHEN the base digest differs, THE summary SHALL list changed installed packages even if no fix qualifies.
  WHEN a matching fix candidate is discarded for Low severity or a candidate base that has not reached the fixed version, THE logs and summary SHALL name its package, architecture, advisory, CVE, Red Hat severity and reason.
  A result with no qualifying fix SHALL NOT claim that the image has no known vulnerabilities.
- **R-REL-32** WHEN the check starts a respin, THE respin SHALL use the release selected by the check and SHALL serialize with this repository's release and respin workflows.
  GitHub can cancel an older pending run when another joins the concurrency group; the next check retries from current inputs.
- **R-REL-33** WHEN the check cannot identify the release, inspect either image, obtain or interpret the required advisory data, or start a required respin, THE check SHALL fail visibly and SHALL NOT report that no fix is available.
- **R-REL-34** THE check SHALL make its decision from the images and API responses obtained during that run, without a persistent advisory index.
  THE workflow SHALL retain the run's image pins, package inventories, comparisons and fix records in a `security-respin-evidence` artifact for seven days, including available evidence when a check fails.
  Retained evidence SHALL NOT replace fresh inputs for a later check.
  Why: package changes and advisory exclusions must be inspectable without relying on moving image tags or assuming that later API responses reproduce an earlier run.
  Rejected: recording only the fix count, or using retained evidence as a persistent advisory index.
- **R-REL-35** THE automatic respin SHALL retain the existing respin's release artifacts, publication checks, credential boundaries and non-moving numbered tags.
- **R-REL-36** WHEN an automatically started respin fails, THE respin workflow SHALL report the failure in its run rather than claim that a new image was published.

### Supported versions

- **R-REL-10** WHEN a maintainer or the automatic security check starts the respin workflow with a released version, THE workflow SHALL build the image again from that release's proxy JAR on the current base image without building the JAR again, publish it with the next available numbered tag `<version>-<n>`, starting with `-1`, and move `<version>` and, for the highest release, `latest` to it.
  The next number SHALL be greater than every existing numbered tag for that version.
  A respin SHALL NOT change the GitHub Release, and the numbered tag and the image's labels (`R-REL-16`) are its only record.
- **R-REL-12** THE version on `main` SHALL be `999.0.0-SNAPSHOT`, as on Keycloak's `main`, so no release changes `main`.
- **R-REL-13** THE page `docs/supported-versions.md` SHALL list the supported upgrade paths that the matrix of `R-CI-2` tests, from and to Keycloak 26.6, 26.7 and 26.8, and the Keycloak versions that each Switchyard release supports, and THE operations guide SHALL link to it and name no versions (`D-255`).
  Reworded in the capability: 007 had the operations guide list them; `D-255` renders the page from `.github/supported-versions.json`, and the ID check fails while the page differs.
- **R-REL-14** THE operations guide SHALL say how to upgrade Switchyard itself while it sleeps, between two Keycloak upgrades, since both clusters run the same Switchyard version (`C-2`).

### Around the release: contributing and the sandbox

- **R-DOC-7** THE repository SHALL hold a contributing guide that says how to report a bug, request a feature and propose any other change as a task, how a change to the specifications flows from the constitution to the tasks, and what a code contribution needs: JDK 21, the full verify, running one test and the extended tests, debugging the extension inside the test containers, and the sign-off (DCO); `AGENTS.md` stays the guide for coding agents.
- **R-DOC-8** THE repository SHALL hold issue templates for a bug, a feature and a task, modelled on Keycloak's, where the bug template asks for the Switchyard version, the Keycloak versions of `BLUE` and `GREEN`, the database, the platform and the mode at the time, and asks to reproduce the bug on the latest release or snapshot.
- **R-DOC-9** THE issue chooser SHALL disable blank issues and link the security policy and GitHub Discussions, the place for questions and reports of upgrades that worked.
- **R-DOC-10** THE repository SHALL hold a pull request template that asks for the issue it closes and the specification it changes or implements, and whether the change needs a line in the coming release notes.
- **R-DOC-11** THE README SHALL link `MAINTAINERS.md`, say how Switchyard relates to the Keycloak project, and keep the notice that Keycloak is a trademark of The Linux Foundation.
- **R-DOC-42** THE repository SHALL hold a code of conduct that, as Keycloak's does, adopts the CNCF Code of Conduct and says how to report a violation and appeal a ban; reports go privately to the maintainers of `MAINTAINERS.md`, since Switchyard is a separate project from Keycloak (user decision); the contributing guide and the README SHALL link it.
- **R-DOC-12** THE operations guide SHALL say how to download and verify the artifacts, and the contributing guide SHALL take over how to build from source.
- **R-SBX-13** WHEN a contributor starts the sandbox with `--debug`, THE sandbox SHALL open a debug port without suspending in each Keycloak cluster and in the proxy, on fixed host ports after its other ports, `BLUE`, `GREEN`, then the proxy, bound like them, and print them with its URLs, so an IDE keeps one remote debug configuration per component across restarts and for each new `GREEN` (`D-156`).
  Why: the ports are 8086 to 8088 by default, while the end-to-end tests keep random ports and log them, as they run next to other things and must not collide; no component waits for a debugger, so the sandbox starts as usual.
  Rejected: random ports with a log line, as in the tests, which need a new configuration each start; the proxy in Quarkus dev mode on the host, as the containers would have to reach the host and the sandbox's ports would change; suspending until a debugger attaches, which blocks the startup.
  Revisit: if a contributor needs to debug a component's startup.
- **R-SBX-14** WHILE the sandbox starts, THE sandbox SHALL print a line for each component that is ready, with the seconds since the start, and say that the first start downloads the images, so a contributor sees progress during the minutes before it prints its URLs.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-145` `.github/supported-versions.json` is the one list of supported upgrade paths, read by the CI matrix (`R-CI-2`) and the release notes (`R-REL-8`) and checked against the POM's defaults (`R-CI-5`) by the ID check.
  Why: the matrix, the release notes and the full verify must not drift apart.
  Rejected: a matrix inline in the workflow, which the release notes would repeat.
  Revisit: when Maven reads the versions from it.
- `D-147` Workflow scripts are Bash in `.github/scripts/`, checked with ShellCheck, and the ID check is a single-file Java program; the security respin also uses Python 3 for structured API and RPM data.
  Why: the original CI needed no runtime beyond the JDK and Node for the Markdown rules; structured advisory matching uses the hosted runner's Python without extra packages.
  Rejected: Python for the original scripts, one more runtime; the advisory data needs structured matching beyond a short shell script.
  Revisit: if a script grows past a page.
- `D-169` Pushes to `main` and pull requests run `verify` on code changes, the upgrade-path matrix only on a change to `supported-versions.json` or the CI workflow, and the `compose` and `kubernetes` jobs only on a change to their example, the shared setup and smoke test, the helper scripts, the ZIP's module or the CI workflow; a pull request with the label `full-ci`, read from the API so a re-run after adding it counts, and a run by hand run every job, and the nightly workflow calls the CI as a reusable workflow with every job before it publishes the snapshot (`R-CI-2`, `R-CI-9`, `R-CMP-4`, `R-K8S-2`).
  Why: a full run costs about 49 billed minutes, the private repository has 3,000 a month, and the matrix and the examples rarely fail on a change outside them; the nightly run still tests each commit of `main` with everything before it becomes a snapshot.
  Rejected: every job on every code change; the heavy jobs on `main` only; a narrower path filter for each job without the nightly run; dropping upgrade paths.
  Revisit: when the repository is public, where standard runners cost nothing, or when a break that only the matrix or an example catches reaches `main` more than once.

The review's decisions behind the goal and the scope, `D-134` to `D-139`, `D-152` and `D-153`, stay in the [decision log](../decisions.md), as does `D-255`, which renders the supported versions into `docs/supported-versions.md`.

## Assumptions

- **A-53** Releases and snapshots are rare and cheap to rebuild, so building them without the tests is safe, as long as the commit's CI passed with the same JDK and Maven wrapper.
- **A-54** A release built from a temporary branch differs from its green commit only in the POM versions, which no test depends on.
- **A-55** A run from the oldest to the latest 26.8 patch release covers the patch releases in between, and a switch between two clusters on the same Keycloak version, as for a database upgrade or a move to new infrastructure, is covered by the patch release run.
- **A-56** The standalone Switchyard JAR, in either role (`D-311`), runs on the hardened image without a shell or a package manager; the plan verifies this, and falls back to `ubi9/openjdk-21-runtime` if it does not.
- **A-57** Workflows and templates are verified by running them (`C-15`).
  The release, nightly and respin workflows also have automated helper checks and were exercised on isolated test copies in the main repository (`A-89`).
- **A-58** The `arm64` image runs the same proxy JAR on the same base image as the `amd64` image that CI tests, so it needs no test run of its own.
- **A-59** Preview users get read access to the repository, so they can download the files of a release; the image needs no access (`D-153`).
- **A-88** A registry or GitHub publication can fail after another publication has succeeded; the workflow reports the failure and does not claim that cross-service publication is atomic.
- **A-89** The workflows can be exercised from a test branch in the main repository using temporary, distinctly named test releases and tags, and the isolated image repository `ghcr.io/ahus1/switchyard-pipeline-test`.
  The tests do not alter production releases, the `nightly` release or image, or production Quay tags.
- **A-90** Red Hat's security data API can lag or omit advisories, so a response with no available fix does not prove that the image has no known vulnerabilities.
- **A-91** The repository is public, so scheduled GitHub Actions runs no longer incur the private-repository CI-minute cost that deferred the automatic respin in `D-139`.
- **A-92** A newer base image retains the security fixes of the candidate base, and the next daily run checks for changes made after a respin.
- **A-94** Dependabot and its advisory data have incomplete coverage and may report false positives or miss vulnerabilities; an absence of alerts or pull requests is not a clean bill of health.
- **A-95** A fix may be unavailable or incompatible with a supported Keycloak or Quarkus version, so zero known findings may not be immediately achievable without changing the supported platforms.
- **A-96** The canonical repository is public and uses GitHub-hosted Actions, so the public Scorecard action, API and badge can be used without private-repository Advanced Security support.

## Verification

| Requirements | Verified by |
|---|---|
| `R-CI-5`, `R-CI-6`, `D-141` | The full verify locally, and one matrix path locally with the overrides |
| `R-REL-5`, `R-REL-16`, `R-REL-17`, `A-56` | The full verify with the image from the shared Dockerfile, which runs both roles; `SandboxIT`; `podman inspect` of the labels and `/licenses` |
| `R-REL-18` | `check-licenses.sh` in the full verify lists the ZIP and the JARs; `podman inspect` of the image's `/licenses` |
| `R-REL-3`, `R-REL-6` | `./mvnw -B package` and a review of the ZIP and the SBOMs, with `switchyard-<version>.jar` as the one executable for both roles |
| `R-CI-1` … `R-CI-4`, `R-CI-7`, `R-CI-8`, `R-CI-14` … `R-CI-17` | A pull request on the repository: one changing code, one changing only Markdown, one with an unsigned commit, one with a failing test (`A-57`) |
| `R-CI-9` … `R-CI-13` | `test-nightly.sh` verifies stale-run refusal and consistent commit selection; `workflow_dispatch` of `nightly.yml`, `weekly.yml` and `keycloak-nightly.yml`, once with a forced failure |
| `R-CI-11`, `R-CI-21` … `R-CI-26` | `test-keycloak-nightly.sh` and `test-nightly-update.sh` in `ci-lint.sh`, for the pin, the exact head, the check, an unchanged digest, the sealed pull request with its rereads and refusals, and the failure reports; the hosted runs in `ahus1/switchyard-030-hosted-test` that the [030 plan](../specs/030-event-type-compatibility/plan.md#versions-and-evidence) records; a review of the developer testing guide for `R-CI-24` and `R-CI-26` |
| `R-REL-1`, `R-REL-2`, `R-REL-4`, `R-REL-7` … `R-REL-10`, `R-REL-15`, `R-REL-19` … `R-REL-26` | `test-release.sh`, `test-nightly.sh`, `test-respin.sh` and `test-image-oci.sh`; the isolated hosted release, nightly and respin scenarios and their limitations are recorded in the [034 plan](../specs/034-container-pipeline-hardening/plan.md#hosted-evidence). |
| `R-REL-10`, `R-REL-27` … `R-REL-36` | `test-security-respin.sh` and `test_security_respin.py` cover image selection, both architectures, Red Hat advisory matching and dispatch gates; the [035 plan](../specs/035-automatic-security-respin/plan.md#hosted-rpm-evidence) records hosted RPM and isolated dispatch evidence and its limits. |
| `R-REL-12` … `R-REL-14`, `R-DOC-7` … `R-DOC-12`, `R-DOC-42`, `R-CI-18`, `R-CI-30` | Review |
| `R-CI-27` … `R-CI-35` | The Dependabot CLI on a copy of the POMs proposes only Quarkus patches, the test libraries and the plugins; the draft pull request ran CI with the entry, the page and the Keycloak 26.8.3 target; `CheckIds.java` fails until the supported versions follow a changed `keycloak.latest.version`; the update log after the merge shows the entry (`A-94`) |
| `R-CI-36` … `R-CI-43`, `R-CI-52` | `test-scorecard.sh` checks triggers, guards, permissions, report uploads and scan/publication outcomes; the hosted runs and public viewer are recorded in the [security baseline](../../docs/development/security-baseline.md), including manual publication. |
| `R-CI-44` … `R-CI-51` | The [security baseline](../../docs/development/security-baseline.md) records the initial and repeat assessments, scanner results and accepted limitations; settings and ruleset inspection verified the controls, and `ci-lint.sh` runs dependency-review and Dependabot fixtures. |
| `R-CI-19` | `ReferencePageTest` in both modules, and once with an option removed from the page |
| `R-CI-20` | `check-licenses.sh` in the full verify; once with an unlisted license and once with a stale exception |
| `R-SBX-13`, `R-SBX-14` | `SandboxIT` for the progress lines; `dev/sandbox.sh --debug` by hand, with `jdb` attached to each of the three ports |

## History

- [007](../specs/007-release/spec.md), [plan](../specs/007-release/plan.md) and [tasks](../specs/007-release/tasks.md) added the CI (`R-CI-1` to `R-CI-18`), the releases, snapshots and respins (`R-REL-1` to `R-REL-17`, without `R-REL-11`), the contributing guide and templates (`R-DOC-7` to `R-DOC-12`, `R-DOC-42`) and the sandbox's debug ports and progress (`R-SBX-13`, `R-SBX-14`), with `D-134` to `D-156`; its task T-122 narrowed the matrix and the examples to their changes and moved every job to the nightly run (`D-169`); the 007 spec is frozen.
- [008](../specs/008-adoption/spec.md) amended `R-REL-3`, so the ZIP holds the examples, the helper scripts and the user docs of its release, and added the reference page's check (`R-CI-19`, `D-159`).
- `D-255` rendered the supported versions and upgrade paths of `.github/supported-versions.json` into `docs/supported-versions.md`, which the release notes include and the operations guide links.
- [010](../specs/010-public/spec.md) added the license check (`R-CI-20`) and, for what a redistribution must carry, the notices and the secret scan (`R-REL-18` to `R-REL-20`); the 010 spec stays a draft for what is left.
- [027](../specs/027-proxy-high-availability/spec.md) restated `R-REL-3` and `R-REL-5` for one executable `switchyard-<version>.jar` and one image that run the proxy or the controller role (`R-CFG-18` in [Configuration](configuration.md#roles)), following `D-311`, which stays in the log.
  In the capability, `R-REL-4` and `A-56` were amended to name the one Switchyard image and JAR that run either role.
- [034](../specs/034-container-pipeline-hardening/spec.md) restated `R-REL-4`, `R-REL-10`, `R-REL-19` and `R-REL-20`, and added `R-REL-21` to `R-REL-26` and `A-88` to `A-89`.
  It folded `D-324`, `D-325` and `D-327` into the requirements; `D-328` remains in the decision log because it spans the hosted verification.
- [035](../specs/035-automatic-security-respin/spec.md) restated `R-REL-10` and added `R-REL-27` to `R-REL-36` and `A-90` to `A-92`.
  It folded `D-331` into the requirement; `D-329`, `D-330` and `DV-3` remain in the decision log.
- [030](../specs/030-event-type-compatibility/spec.md) restated `R-CI-11` for the pinned nightly and added `R-CI-21` to `R-CI-26`.
  It folded `D-337` into `R-CI-22`; `D-335` and `D-336` remain in the decision log, and `D-335` supersedes the manual-only nightly testing of `D-153`.
- [036](../specs/036-maven-dependency-updates/spec.md) restated `R-CI-18` and added `R-CI-27` to `R-CI-35` and `A-94` to `A-95`.
  It folded `D-338`, `D-339`, `D-341`, `D-342` and `D-343` into the requirements, replaced `D-151`'s manual Maven updates and dropped `D-340`, the check of what Dependabot sees, which `T-377` did.
- [037](../specs/037-openssf-scorecard/spec.md) added `R-CI-36` to `R-CI-52` and `A-96` for the public Scorecard assessment and repository-security baseline.
  It folded `D-347`, `D-348` and `D-350` to `D-352` into their requirements; `D-345`, `D-346` and `D-349` span requirements and remain in the decision log.
