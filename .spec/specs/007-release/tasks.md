# 007 Continuous integration and releases: tasks

Status: accepted; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
All tasks commit to `main` and are pushed, so the workflows run where they will run later; at the end, the task commits are squashed into a few and the maintainer force-pushes `main` (T-107).
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available); from T-99 on, the CI run on `main` must be green as well.
The coordinator then ticks the box, commits and pushes.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
A matrix path that needs a change in the extension or the proxy stops the task for a report, since code changes are out of scope.
Tasks that change the end-to-end tests run in the main loop; the workflows, scripts and templates go to Sonnet sub-agents where they do not depend on each other, and the coordinator reviews and commits.

Working on `main` needs no test hooks: a `workflow_dispatch` workflow can be started once it exists on `main`, and the environment `quay` admits `main`.
The checks that only pull requests run, the path filter and the sign-off, are tested with throwaway pull requests.
Test images, the test release and the issues of forced failures are deleted once their task is done.

## Phase A: build

- [x] **T-95 Version on `main` and test versions.**
  The version `999.0.0-SNAPSHOT` in all POMs (`R-REL-12`); the properties `keycloak.blue.version` and `keycloak.green.version`, the copy of the remote providers in both versions, and `E2eSettings.blueVersion` and `greenVersion` instead of the baseline and latest version in `SwitchyardEnvironment`, `OperatingIT` and `MultiNodeIT` (`R-CI-5`, `R-CI-6`, `D-140`).
  Done when: a full verify is green; `./mvnw -B verify -pl switchyard-e2e -am -Dkeycloak.green.version=26.7.5` starts `GREEN` on 26.7.5 and installs the remote providers of 26.7.5, whatever the result of the tests.

- [x] **T-96 Upgrade paths.**
  The three paths of the matrix run locally; tests that need a newer feature are gated by `E2eSettings` with an assumption that names the version, and versions in assertions come from `E2eSettings` (`R-CI-2`, `D-141`).
  Done when: the end-to-end tests pass on 26.6.4 → 26.7.5, 26.7.5 → 26.8.2 and 26.8.0 → 26.8.2, with the skipped tests listed in the report; the default run skips none; the runtime of each path is reported.

- [x] **T-97 Standalone JAR and the shared image.**
  The uber-JAR, `THIRD-PARTY.txt` of the proxy with `license-maven-plugin`, the Dockerfile of `D-143` with its static labels, the build context in `switchyard-proxy/target/image/`, and `SwitchyardEnvironment` and the sandbox building the image from it with the state file at `/home/build/data/switchyard-state.json` (`R-REL-5`, `R-REL-16`, `R-REL-17`, `D-142`, `D-143`).
  Done when: a full verify and `SandboxIT` are green with Podman; the image runs as user `65532` and holds `/licenses/THIRD-PARTY.txt`; `podman inspect` shows the static labels; `A-56` holds, or the task stops for the fallback.

- [x] **T-98 Distribution, SBOMs and supported versions.**
  The module `switchyard-dist` with the ZIP of `R-REL-3`, the SPI's licence list, the CycloneDX SBOMs of both JARs and the ZIP (`R-REL-3`, `R-REL-6`, `R-REL-17`, `D-144`); `.github/supported-versions.json` (`D-145`); the profile `keycloak-nightly` with the snapshot repository and the mapping of `999.0.0-SNAPSHOT` to the image tag `nightly` (`R-CI-11`).
  Done when: `./mvnw -B package -DskipTests` writes the ZIP with both JARs, `README.md`, `LICENSE` and both licence lists, and an SBOM next to each file; the test against Keycloak's nightly build starts both clusters locally, and its result is reported.

## Phase B: CI

- [x] **T-99 CI workflow.**
  `ci.yml` with the jobs `changes`, `verify`, `upgrade-paths` from `supported-versions.json`, the artifacts of a failed run, and `summary` (`R-CI-1` … `R-CI-5`, `R-CI-7`, `R-CI-8`, `R-CI-17`, `D-146`); the first push of the task commits to `origin/main`.
  Done when: the run on `main` is green with all four test jobs, and a throwaway pull request that changes code runs them too; a commit with a failing test, reverted afterwards, keeps the reports and the containers' logs as an artifact; the runtime of each job and the minutes of one run are reported.

- [x] **T-100 Docs checks.**
  `package.json` with the pinned `markdownlint-cli2` and `markdownlint-rule-max-one-sentence-per-line`, `.markdownlint-cli2.jsonc`, `lychee.toml`, `.github/scripts/CheckIds.java` with the check of `supported-versions.json` against the POM, the job `docs`, and the fixes of the existing findings (`R-CI-15`, `D-147`).
  Done when: the three checks pass locally and in CI; a duplicated ID, a broken anchor and two sentences on one line each fail locally; a commit that changes only Markdown skips the test jobs while `summary` passes.

- [x] **T-101 Hardening and sign-off.**
  Actions pinned by SHA with the version as a comment, the permissions of `R-CI-16`, the job `lint` with `actionlint`, `zizmor` and ShellCheck, the job `dco`, and `.github/dependabot.yml` (`R-CI-14`, `R-CI-16`, `R-CI-18`, `D-151`).
  Done when: `lint` and `dco` are green; a throwaway pull request with an unsigned commit fails `dco`; `zizmor` reports nothing.

## Phase C: snapshots, scheduled runs and releases

- [x] **T-102 Snapshot and scheduled runs.**
  `.github/scripts/report-failure.sh`, `nightly.yml`, `weekly.yml` and `keycloak-nightly.yml` (`R-CI-9` … `R-CI-13`, `R-REL-4`, `R-REL-9`, `R-REL-15`, `D-148`, `D-150`, `D-153`).
  Done when: a run started by hand publishes the pre-release `nightly` with the files, checksums and SBOMs, and pushes the multi-architecture image `nightly` whose labels name the commit and the base image's digest; a second run without a new green commit publishes nothing; a forced failure opens an issue, and a second one comments on it; the extended tests and the test against Keycloak's nightly build run once.

- [x] **T-103 Release.**
  `release.yml` with its checks, the temporary branch, the tag, the build, the checksums, the GitHub Release with the notes and the image (`R-REL-1` … `R-REL-4`, `R-REL-7`, `R-REL-8`, `R-REL-15`, `R-REL-16`, `D-149`).
  Done when: each refusal of `R-REL-1` and `R-REL-8` shows in a run; a release of the version `0.0.1` with a test notes file publishes a GitHub Release whose body holds the notes, the supported versions and the closed issues, with the files and checksums, and the image `0.0.1` with `latest`, which no real release uses yet; the temporary branch is gone; `sha256sum -c` passes on the downloaded files; the release, its tag, the notes file and the image tags, `latest` included, are deleted after T-104.

- [x] **T-104 Respin.**
  `respin.yml` (`R-REL-10`).
  Done when: a respin of the test release of T-103, before its deletion, pushes the image again on the current base image with the JAR unchanged, tagged `0.0.1-1`, moves `0.0.1` to it, and leaves the GitHub Release unchanged.

## Phase D: documentation and closing

- [x] **T-105 Contributing.**
  `CONTRIBUTING.md`, the issue forms, the issue chooser and the pull request template (`R-DOC-7` … `R-DOC-10`, `R-DOC-12`).
  Done when: the docs checks pass; the issue chooser on GitHub shows the three forms and the two links.

- [x] **T-106 User-facing docs.**
  `docs/release-notes/0.1.0.md`, the README, the operations guide, `TM-21` in the threat model, and `AGENTS.md` (`R-REL-8`, `R-REL-13`, `R-REL-14`, `R-DOC-11`, `R-DOC-12`).
  Done when: the docs checks pass; the operations guide names the supported paths of `supported-versions.json`, the download for preview users, the verification with the checksums, the image's state directory, and the upgrade of Switchyard while it sleeps.

- [x] **T-108 Debug and progress in the sandbox.**
  `dev/sandbox.sh --debug`, the debug port of the proxy, the fixed debug ports and the progress lines of the sandbox, `docs/sandbox.md`, the contributing guide and `AGENTS.md` (`R-SBX-13`, `R-SBX-14`); before T-107, so the squash includes it.
  Done when: `SandboxIT` passes with the progress lines; `dev/sandbox.sh --debug` prints the three ports, and `jdb` attaches to each of them.

- [x] **T-107 Squash and first CI on the rewritten `main`.**
  The task commits squashed into a few focused commits, the maintainer's force-push of `main`, the deletion of the test issues and of the pre-release `nightly` built from a commit that no longer exists.
  Done when: no test release, tag, image tag or issue remains; `ci.yml` on the new head of `main` is green; `nightly.yml` started by hand publishes a snapshot of it; the maintainer has made `summary` a required check of `main` and is ready to start the release of `0.1.0`.

- [x] **T-122 Run the matrix and the examples on their changes, and every job nightly.**
  `changes.sh` with the outputs `compose`, `kubernetes` and `matrix`, the label `full-ci`, `ci.yml` as a reusable workflow, the job `test` in `nightly.yml`, and the docs that said every change (`R-CI-2`, `R-CI-9`, `R-CMP-4`, `R-K8S-2`, `D-169`).
  Done when: a pull request run on a change to the proxy runs `verify` without the matrix and the examples; a re-run after adding `full-ci` runs every job; `nightly.yml` started by hand on `main` runs every job before it publishes the snapshot.
  Verified on `main` and the nightly only, by the maintainer's choice, to save CI minutes: CI on `main` ran every job after the change to `ci.yml`, and `nightly.yml` started by hand on `c7e002f` ran every job and published the snapshot and the image; the first pull request checks the label `full-ci` and the scope of a change to the proxy.
