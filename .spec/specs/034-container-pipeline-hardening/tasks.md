# 034 Container pipeline hardening: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `034 T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
Do not push to `main` or publish a production release, snapshot or respin as a test without the maintainer's agreement.

## Handover

T-351 verified the multi-platform OCI export, pinned Trivy and Preflight, and digest-preserving transfer to an isolated local registry.
T-352 added the OCI build, scan, Preflight and publication helpers, keeping the old workflow interfaces intact.
Its focused helper checks are run manually until the workflows migrate.
T-353 split the respin into build, scan and publication jobs, and checked its context against the 0.5.0 release assets.
T-354 gates both release publishers on the checks and transfers the version commit, release files and image as separate verified artifacts.
Its branch cleanup requires proof that this run created the branch; an interrupted push before that proof can leave the branch for an operator to remove.
T-355 gates both nightly publishers on the checks, separates the current workflow helpers from the selected source and updates the threat model.
The full `./mvnw -B verify` passed in 9:57, above the 7:30 runtime budget.
The maintainer manually added `0.5.0-0` to the original 0.5.0 image; both tags have the same manifest digest.
T-356's hosted results are recorded in the plan.
A selected older test-branch commit was rejected twice when GitHub pushed its older workflow revision without `workflows` permission.
The maintainer accepted the verification gap; whether it affects older commits on production `main` is unverified.
The maintainer accepted the feature.

T-358 folded the requirements and verification into [CI and release](../../capabilities/ci-and-release.md).
`D-324`, `D-325` and `D-327` are folded into their requirements; `D-328` remains in the log.
The release notes, operations guide, threat model, personas and roadmap reflect the feature.
The README, PRFAQ, architecture, reference, slides, limitations, feedback, developer guide and agent instructions need no change for the publication hardening.
All tasks are complete; the feature is frozen.

## Phase A: checked publication

- [x] **T-351 The image transfer toolchain is verified.**
  Check that the selected GitHub-hosted runner has Buildx and Skopeo, and exercise an actual multi-platform Buildx OCI export, both platforms with the pinned Trivy, Preflight against the exported `amd64` image, and a digest-preserving transfer to an isolated local registry (`R-REL-19`, `R-REL-20`, `R-REL-23`, `D-324`).
  Check a clean image and synthetic secrets in each architecture, and compare the exported and transferred index and platform digests.
  Record the tool versions, commands, results and any incompatibility in the plan.
  Done when: the pinned scanner finds each planted secret for the intended reason, the clean scans and Preflight pass, the transfer preserves the digests, and an incompatible tool or registry behavior is reported before implementation.
  Use uniquely named local resources and remove only those created by this task.

- [x] **T-352 Image helpers build and check one OCI artifact.**
  Add or adapt the image build, platform scan, Preflight and publication helpers described in the plan, with checksum and platform validation and without registry credentials in build or check paths (`R-REL-19`, `R-REL-20`, `R-REL-22` to `R-REL-24`, `D-324`).
  Keep the existing workflows working until their callers migrate; remove any temporary compatibility interface only after all callers have moved.
  Done when: focused checks cover both supported platforms, missing or duplicate platforms, a clean image, synthetic secrets, scanner and Preflight failures, digest-preserving publication to a local registry and resource cleanup; the workflow and shell linters pass.
  Prerequisites: T-351.

- [x] **T-353 A respin scans the released image before publishing.**
  Split the respin into credential-free build and check jobs and a short registry publication job, with the original build artifact passed independently to the scanner and publisher (`R-REL-10`, `R-REL-19`, `R-REL-21` to `R-REL-26`).
  Build its context from the checksum-verified released JAR and ZIP, including the generated notice and licences.
  Select the next numbered tag from `-1`, preserve older numbered tags, fail closed on registry errors and publish mutable aliases only after the numbered tag.
  Update the image-tag description in the operations guide and the coming release notes.
  Done when: focused checks cover the released context, both scan architectures, old and new tag numbering, pagination, a conflicting tag, an unavailable registry and an alias failure; workflow and documentation checks pass.
  Prerequisites: T-352.

- [x] **T-354 A release publishes only checked artifacts.**
  Split release preparation, checks and GitHub and registry publication, carrying the signed-off version commit, annotated tag, distribution and original OCI artifact across the job boundaries as the plan describes (`R-REL-1`, `R-REL-2`, `R-REL-4`, `R-REL-7`, `R-REL-19` to `R-REL-24`, `D-324`, `D-325`, `D-327`).
  Gate both destinations on the scans and Preflight, use `<version>-0` for the first image, and clean up only this run's temporary branch with its expected commit.
  Done when: focused checks cover invalid inputs, bundle and artifact mismatches, failed checks, existing numbered tags, publication failures and safe branch cleanup; the workflow and shell linters pass.
  Prerequisites: T-353.

- [x] **T-355 A nightly replaces a snapshot only after checks pass.**
  Separate nightly build, checks and the GitHub and registry publishers; keep the existing skip behavior and report failures from the new jobs (`R-CI-9`, `R-CI-16`, `R-REL-19` to `R-REL-24`, `D-324`, `D-325`).
  Remove compatibility paths no longer used after all workflows have migrated.
  Review and update the threat model for the changed publication trust path.
  Done when: focused checks cover the job dependencies, scanner and Preflight failure gates, unchanged previous snapshot on a failed check, skip behavior and failure reporting; the workflow, shell and documentation checks pass.
  Prerequisites: T-354.

- [x] **T-356 The workflows are exercised without production publication.**
  Run the plan's release, nightly and respin scenarios from a test branch in this repository with distinct test releases and tags and the isolated GHCR package, including synthetic secrets, scanner and Preflight errors, both image architectures, artifact isolation, digest equality, numbered-tag conflicts, older releases, alias failure and branch cleanup (`A-88`, `A-89`, `R-REL-4`, `R-REL-10`, `R-REL-19` to `R-REL-26`, `D-328`).
  Verify the published respin's JAR, notice and licences and that its GitHub Release did not change.
  Run the workflow and documentation checks and the phase's full verify; measure artifact transfer time and check workflow timeouts.
  Done when: every applicable requirement in the plan's verification mapping has evidence, the isolated workflow runs pass, `./mvnw -B verify` passes with its runtime reported, a runtime over the testing budget is raised with the maintainer, and the limitations of GHCR and the test-only workflow changes are reported.
  If the test package or its credentials are unavailable, report the blocker instead of publishing to production.
  Prerequisites: T-355.

- [x] **T-357 The maintainer accepts the feature.**
  The maintainer reviews the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [x] **T-358 Fold into the capability file.**
  Move the new and restated requirements and verification into the CI and release capability, and fold single-requirement decisions into their requirements.
  Review the PRFAQ, README, operations guide, release notes, threat model and other living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: documentation checks and `CheckIds.java` pass, every requirement is in the capability file, and the spec, plan and tasks are frozen.
  Prerequisites: all other tasks.
