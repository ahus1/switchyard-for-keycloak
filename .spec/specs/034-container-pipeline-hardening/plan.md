# 034 Container pipeline hardening: technical plan

Status: accepted; frozen.

The requirements and verification are consolidated into [CI and release](../../capabilities/ci-and-release.md).
`D-324`, `D-325` and `D-327` are folded into their requirements; `D-328` remains in the decision log.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The decisions are in [decisions.md](../../decisions.md).

## Spec changes

The maintainer changed the initial image tag to `-0` and the first respin to `-1` after approving the plan.
The maintainer then approved verification on a test branch in the main repository and an isolated GHCR package instead of a fork.

## Versions

Keep the pinned Trivy and Preflight versions in `.github/tools.env` and the existing pinned Actions.
Use Docker Buildx and Skopeo from the GitHub-hosted Ubuntu runner for image export and transfer; confirm their availability on the selected runner before relying on them.
No application dependency or module boundary changes.

## Design

### Publication boundaries

Split `.github/workflows/release.yml`, `.github/workflows/nightly.yml` and `.github/workflows/respin.yml` into preparation, checking and short publication jobs.
Give build and check jobs read-only or no GitHub token permissions, as their operations require, and no `quay` environment.
Only the image publication job uses `environment: quay` and references the robot credentials; it downloads and publishes the checked image rather than running Maven, the image build, Trivy or Preflight.
Keep registry authentication scoped to that job and do not pass credentials in artifacts, outputs or command arguments.
GitHub release and tag publication gets a separate job with `contents: write` and only the other permissions it needs.
All checkouts disable persisted credentials.

For a release, prepare the signed-off version commit, temporary release branch and annotated tag locally from the selected green commit.
Build and scan the distribution with a read-only token, and transfer the version commit, branch and tag as a Git bundle with the build artifacts.
The GitHub publication job validates the bundle's expected commit and refs, pushes the branch and tag, and creates the release only after the file scan, image scans and Preflight pass.
Use the current workflow revision's pipeline helpers, not an old release commit's copies, while building the selected commit's source and Dockerfile.
Compute release notes with the issue-read permission only in a job that needs it.
Delete only the temporary branch created by this run, after publication or failure, using its expected commit as a lease; never delete a pre-existing or changed branch.
Retain the tagged version commit and do not change `main` (`R-REL-2`).

For nightly, build the artifacts, checksums and notes without write access, then run the image checks.
Only after all checks pass may a publication job replace the GitHub pre-release and another publish `nightly` to the registry.
Include the new jobs in the nightly failure report and retain its skip behavior.
For respin, read and verify the release assets without registry credentials, construct and check the image, then publish it in the registry job.
Do not use the GitHub token's write permission for an image push.

Use workflow artifacts only for the same run, with short retention.
Record each artifact's immutable ID and SHA-256 in outputs of its producing job, and fail closed on a mismatch before consuming or publishing it.
Keep the release files, image and Git bundle distinct, and do not put credentials in any of them.
The checks gate both publication jobs; a failure after one publication has started can still leave a partial publication (`A-88`).

### One image, checked before publication

Change `.github/scripts/build-image.sh` to resolve the current base's multi-platform digest once, build both `linux/amd64` and `linux/arm64` with the existing OCI labels and export one OCI image archive without pushing.
Keep the original release's version label, the numbered respin's version label, revision, creation time, base name and digest.
Retain the archive as the publication artifact and unpack copies into private work directories for inspection.
Reject missing, duplicate or unexpected platforms.

Upload the OCI archive from the build job before running any scanner, and pass its artifact ID and checksum to separate scan and publication jobs.
The scan job downloads its own copy on a fresh runner; the publisher independently downloads the original build artifact, never a copy uploaded by the scan job.
This keeps a compromised scanner from modifying what the publisher receives, though it cannot make a compromised scanner's verdict trustworthy.

Change `.github/scripts/scan-secrets.sh` to select each platform from that OCI layout with Skopeo into a local image archive, and invoke pinned Trivy on each archive with its existing offline secret-scan options.
Fail on a finding, an absent platform, conversion failure or scanner failure.
Keep the existing release-file scan, including unpacked ZIPs and JARs.
Report a successful scan in words rather than interpreting Trivy's `-` as a count.

Change `.github/scripts/preflight.sh` to put the already built `amd64` image from the same OCI layout into an isolated local registry, then run Preflight against it.
Do not rebuild from the context or pull a newer base.
Require both successful execution and the explicit `PASSED` verdict, since Preflight can return zero for a failed check.
Use run-specific registry names and ports, and remove only resources created by that invocation.

After both image scans and, for release and nightly, Preflight succeed, the registry publication job downloads the original build artifact, verifies its checksum and uses `skopeo copy --all --preserve-digests` to publish the complete index and all its images under the intended tags.
Fail if the registry cannot retain the index and image digests, and verify the published index digest against the checked index.
The scanner's per-platform conversion is only a way to inspect the image layers; it is not the publication artifact.

A local probe with synthetic `amd64` and `arm64` OCI images selected the requested architecture with Skopeo, found a planted secret in the `arm64` image with the locally installed Trivy, passed a clean `amd64` image, and preserved the index digest in an OCI-to-OCI copy.
That initial probe did not verify the pinned Trivy version, Buildx export or Preflight; T-351 checks them below.
The fresh-runner build, scan and release split also follows the approach proposed in [keycloak-rel/keycloak-rel#208](https://github.com/keycloak-rel/keycloak-rel/pull/208), whose multi-platform scan and CI jobs had not yet run when reviewed.
That proposal invokes Trivy directly on an OCI layout; this plan uses explicit platform selection and conversion, which the local probe exercised, until the pinned Trivy's multi-platform layout handling is verified.

T-351 verified the toolchain locally with Buildx 0.39.1, BuildKit 0.35.2, Skopeo 1.25.1, checksum-verified Trivy 0.77.0 and Preflight 1.23.0.
The [Ubuntu 26.04 runner image inventory](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2604-Readme.md) lists Buildx and Skopeo; the hosted run must still verify the actual runner.
The local checks used uniquely named builder and registry resources and a registry port chosen by Docker:

- `docker buildx build --platform linux/amd64,linux/arm64 --provenance=false --output type=oci,dest=...` exported three small fixtures and the real proxy context, with the real base pinned by digest.
- For each platform, `skopeo --override-os linux --override-arch <arch> copy oci:<layout> docker-archive:<file>:fixture:<arch>` selected that platform, whose config was checked before scanning.
  `trivy image --quiet --scanners secret --offline-scan --exit-code 1 --skip-version-check --disable-telemetry --input <file>` passed on both clean fixtures and both real image platforms, and detected a synthetic private key on each platform without flagging the other.
- `skopeo copy --all --preserve-digests --dest-tls-verify=false oci:<layout> docker://127.0.0.1:<port>/switchyard:spike` copied the real two-platform image to the isolated registry.
  The index bytes and digest matched, and fetching each platform manifest by its index digest produced that same digest.
- `preflight check container 127.0.0.1:<port>/switchyard:spike --insecure` returned zero and `Preflight result: PASSED` on the exported image.

These are local checks, not evidence that GitHub artifact transfer, the hosted runner, or Quay publication works.

### Respin context and tags

In `.github/workflows/respin.yml`, download and checksum the released ZIP and proxy JAR.
Extract `LICENSE.txt`, `NOTICE` and `licenses/switchyard-proxy-THIRD-PARTY.txt` from that verified ZIP, and use the Dockerfile at the release tag.
Copy them with the verified JAR into the image context, then build and scan it like a release image.
The ZIP's generated `NOTICE`, not the source tree's unaggregated notice, is required.

The initial release pushes `<version>-0`, then `<version>` and, only for the highest release, `latest`.
A respin lists all active numbered tags for its version, including every page, and chooses one above the maximum with a minimum of `-1`.
This keeps old `-1` respins intact and does not invent a `-0` tag for old releases.
Before any numbered-tag push, check that it is absent; distinguish a missing tag from a registry or authorization error, and fail rather than overwrite or guess.
Retain the shared release/respin concurrency group and recheck immediately before the push.
If the numbered push succeeds but an alias fails, report the partial publication and do not reuse that number for a different image.
Update mutable aliases only after the numbered tag succeeds.

Quay's documented immutable-tag policies are not available in personal namespaces, so the workflow cannot enforce immutability against an independently concurrent registry writer.
The concurrency group serializes these workflows, but does not lock external writers; document this residual risk rather than claiming registry-enforced immutability.

### Hosted verification

Create a separate test branch, without pushing or changing `main`.
On that branch only, adapt the release, nightly and respin workflow files to use distinct test names for their GitHub releases, tags and temporary branches, and `ghcr.io/ahus1/switchyard-pipeline-test` for images.
Keep their existing file names so GitHub can dispatch the branch versions of workflows that exist on the default branch.
Disable schedules and use test-only concurrency groups.
Check that each chosen name is absent before use; never delete or move an existing production release, tag, image or branch.
Publish test GitHub releases as pre-releases without marking them latest.

The test copies may select the test branch's commit instead of requiring a commit on `main`, and substitute test release notes where needed.
Their GHCR publisher gets only the permissions and authentication needed for that test package; no production Quay credentials are used.
Adapt the respin's tag enumeration to the test registry, and isolate nightly failure reporting so injected failures do not create or alter production issues.
Keep the production job boundaries, artifact transfers, scanners, Preflight and publication helpers unchanged wherever possible.
Run the failure and success scenarios in the verification mapping, and record the exact test-only differences, run URLs and results.

The test branch and the test releases, tags and images remain for the maintainer to inspect and remove.
Do not merge the test-only changes or publish a production release or image.
The GHCR run verifies the hosted workflow and digest-preserving transfer to that registry, not Quay authentication, Quay publication or the unmodified production-only selection and destination guards.
Report those gaps rather than treating the test copies as proof of them.

#### Hosted evidence

The test branch is `test/034-pipeline-verification-20261214`; its fixtures and workflow differences are in `.github/test-fixtures/README.md` on that branch, not on `main`.
The nightly copy substitutes a lightweight test gate for reusable CI and records failure reports without writing issues.
The respin copy reads GHCR tags instead of Quay's paginated API, and adds a read-only inspector.
The synthetic pre-release `v999.34.0` uses adapted `999.34.4` assets and has no original numbered image; it is not an actual release.

- [Release 999.34.4](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49401740571) passed both publishers and inspection, made an annotated tag on a signed-off version commit, and cleaned up its branch.
  The earlier [999.34.1 release](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49393741248) published successfully but its additional test-only inspector failed; the corrected inspector passed in later runs.
- [Respins -1](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49395654770) and [-2](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49396709150) checked both architectures, their image digests, released JAR and licence files, and unchanged GitHub Release.
  The [synthetic legacy respin](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49402899959) started at `-1`, while the [older 999.34.1 respin](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49403298385) continued at `-5` and verified that `latest` and `-1` through `-4` had not moved.
- The [number conflict](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49401845652) failed before changing aliases, and the [alias failure](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49399419536) reported the published `-3` as a partial publication.
  The latter's first attempt stopped on a GHCR connection error before the injected failure; its retry reached the intended fault.
- [Nightly publication](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49396620657) passed and the [unchanged commit](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49397702209) skipped.
  The [test gate](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49397734348), [amd64 secret](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49398019431), [scanner error](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49399383627) and [Preflight error](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49398742895) stopped publication and retained the previous snapshot and image.
- A [secret in release files](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49395303319) and an [arm64 image secret](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49398059149) stopped publication.
  [Prohibited vendor labels](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49401093919) caused Preflight's `HasNoProhibitedLabels` check to fail, even though Preflight exited zero, and both publishers skipped.
- [Tampering before the scan](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49401778004) failed the checksum and skipped both publishers.
  [Tampering after the scan](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49400078386) left the independently downloaded publication artifact intact; the published index and both platform digests matched the build.
- The [rejected input](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49404605445) stopped at the test-only guard.
  The [failure after pushing](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49403924903) retained its tag, removed its own branch and created no GitHub Release; the independently running image publisher succeeded.

On the fresh `999.34.4` run, image artifact upload took 6 seconds and downloads took 4–7 seconds; build, scan, Preflight and publisher jobs finished within their configured 30- and 20-minute limits.
The full `./mvnw -B verify` passed in 9:57, above the 7:30 budget, which was raised with the maintainer.
The existing local respin helper checks cover paginated Quay API responses and an older release without numbered tags against a mock; GHCR does not verify Quay authentication, real pagination or publication.

Additional test runs exposed partial publications.
The [historical test-branch commit release](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49396761903) published an image but GitHub rejected its branch and tag because the GitHub App lacked `workflows` permission for the older workflow revision.
A [fresh run from the same historical commit](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49405760168) reproduced that rejection and also published its image; this does not establish whether an older commit on production `main` behaves the same way.
The maintainer accepted this production verification gap for the feature; the test does not establish that production releases from older commits will succeed.
The [retried current-tip release](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49399124563) published an image but could not download its recorded bundle artifact ID; verification failed closed, and a fresh current-tip release passed.
Neither run created its GitHub Release.

## Decisions

- **D-324** Export one multi-platform OCI layout, scan both of its images on a separate runner and publish the original build artifact with digest preservation.
  Why: it separates building and checking from registry credentials, keeps the scanner from changing the publisher's artifact, and prevents a moving base image from changing what is published after a scan.
  Alternatives rejected: rebuilding after scanning, which can publish different layers; pushing an unchecked staging image to the public registry.
  Revisit: if the runner or registry cannot preserve and verify the multi-platform digest.
- **D-325** Gate both GitHub and registry publication on all applicable checks, then publish in separate least-privilege jobs.
  Why: a failed image check must not replace a GitHub release or snapshot, and neither publisher needs the other's credentials.
  Alternatives rejected: publishing the GitHub release before the image checks; sharing publication credentials with the build.
  Revisit: if the release destinations gain a practical cross-service transaction.
- **D-327** Keep numbered image tags non-moving within the serialized workflows, starting new releases at `-0` and respins at `-1`.
  Why: a tag identifies one image while the version and `latest` aliases can move; old numbered respins must not be overwritten.
  Alternatives rejected: renumbering old images; assuming registry-wide immutability in a personal namespace.
  Revisit: if the registry or namespace changes and supports enforced immutable tag policies.
  This supersedes `D-326`.
- **D-328** Exercise test-only workflow copies on a branch in the main repository, with distinct test releases and tags and an isolated GHCR package.
  Why: the maintainer can inspect and remove the test releases without creating a fork or touching production publication destinations.
  Alternatives rejected: publishing production tags as a test; treating local checks as evidence of hosted artifact transfer; assuming GHCR proves Quay behavior.
  Revisit: if a Quay test repository becomes available or production Quay behavior must be verified before acceptance.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-REL-21`, `R-REL-22` | Review production job permissions, environment and secret references; on the test branch verify build and check jobs run without write tokens or registry secrets and publishers receive only their own test credentials. |
| `R-REL-23`, `R-REL-15`, `R-REL-16`, `R-REL-19` | Build an OCI index, scan both platforms, copy the original build artifact to an isolated registry, and compare the checked and published index and platform digests, architectures and labels; modify the scanner's local copy and verify it cannot replace the publisher's artifact. |
| `R-REL-19`, `R-REL-24` | Plant synthetic secrets separately in release files and each image architecture, and inject scanner failures; release, nightly and respin must fail before publication, leaving a previous nightly release and image unchanged. |
| `R-REL-20`, `R-REL-24` | Run Preflight against the built image, an image with prohibited labels, and an unavailable or failing Preflight; verify that neither release destination is published on failure. |
| `R-REL-25`, `R-REL-17`, `R-REL-18` | On the test branch, respin a test release from its checksum-verified assets and inspect both resulting images for the JAR, generated notice, licence and third-party licence list. |
| `R-REL-4`, `R-REL-10`, `R-REL-26` | On an isolated registry, exercise an initial release, consecutive respins, older releases with and without numbered tags, paginated tags, existing-tag conflicts and a failed alias update; verify the tags and unchanged GitHub Release. |
| `R-REL-1`, `R-REL-2`, `R-REL-7`, `A-88`, `A-89` | Exercise test release copies on the branch and GHCR, including a rejected input, a failed check, a failed publication and branch cleanup; verify the chosen commit, signed-off version commit, annotated tag and unchanged `main`, and report production guards not exercised. |
| `R-CI-9`, `R-CI-16` | Run the existing workflow and shell linters, then exercise successful, skipped and failed nightly test runs on the branch, including isolated failure reporting. |

Use the repository's existing lint and documentation checks.
Exercise the pinned scanner with both a clean and a synthetic-secret fixture; do not treat an exit caused by a tool error as proof of detection.
Do not start a production release, nightly publication or respin as a test.
The isolated registry package must be accessible before the hosted checks can be claimed complete.

## Documents to update

Update the image tag descriptions in `docs/operations.md` and the next release notes.
Review `docs/threat-model.md` for the changed build and publication trust paths.
At the feature's last task, fold the approved requirements, decisions and verification into `.spec/capabilities/ci-and-release.md` and review the other living documents.

## Risks

- Artifact transfer adds time and storage for the multi-platform image; measure it against the workflow timeouts.
- A registry or copy tool that changes the OCI index or a manifest fails the digest check instead of silently publishing a different image.
- A concurrent writer outside these workflows can race the numbered-tag check in a personal Quay namespace.
- A failed publication after another destination has succeeded needs operator recovery; the workflow is not a cross-service transaction.
