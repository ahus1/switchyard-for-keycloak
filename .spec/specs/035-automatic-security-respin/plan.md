# 035 Automatic security respin: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
The decisions are recorded in [decisions.md](../../decisions.md).

## Spec changes

The maintainer clarified that the check starts a respin, rather than only notifying, and covers OS packages.
The maintainer chose Moderate-or-higher CVE severity, the latest stable release only, and the existing release/respin lock.
The check's selected release stays selected if another release appears, and a newer base may be used for the build (`A-92`).

## Versions

No application dependency or module boundary changes.
The checker uses the GitHub-hosted Ubuntu runner's Docker, RPM, Python 3 and GitHub CLI, and public Red Hat and Quay endpoints.
The [Ubuntu 24.04 runner inventory](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md) lists RPM; the first implementation task verifies that the actual runner's RPM can read the Hummingbird database and compare its versions.
If it cannot, stop for a plan change rather than reporting an empty inventory.

## Design

### Select and inspect

Add `.github/workflows/security-respin.yml`, scheduled daily and runnable by a maintainer.
Its read-only check job pages through published, non-draft, non-prerelease releases, selects the highest stable numeric version under the rules of `.github/workflows/respin.yml`, then resolves the release's version-tag image and the current `registry.access.redhat.com/hi/openjdk:21-runtime` base to immutable image index digests.
Validate the version and digests before using them.
Check both platform images' base-name and base-digest labels against each other and the expected hardened base; unexpected, missing, inconsistent or malformed labels fail the run.
If the base index digest is unchanged, record that and stop.

Add `.github/scripts/check-security-respin.sh` and `.github/scripts/security_respin.py` for inspection and advisory evaluation.
Resolve and inspect each image index for exactly one `linux/amd64` and one `linux/arm64` manifest.
For each pinned platform image, create a uniquely identified container without starting it, extract the RPM database and OS-release metadata without executing image code, and remove that container even on failure.
Read the database at `usr/lib/sysimage/rpm` with the runner's `rpm --dbpath`, without executing code from the image.
Require Hummingbird OS metadata and a readable, nonempty inventory of ordinary packages; exclude RPM signing-key records.
Read package name, epoch, version, release and architecture, and compare the two inventories separately for each platform, including `noarch` packages.
Report added and removed packages, but only packages present in both images with different versions can provide a fix under this spec.
Use temporary files for a run only; clean up only resources it created.

### Match fixes

For the changed binary package names, query Red Hat's `csaf.json` package-search endpoint in batches and page through every result.
Pre-filter the search results by their observed Hummingbird package-list format, then read each candidate's full CSAF document and resolve the CVE's fixed product through the product tree and its relationships to Red Hat Hardened Images and the Hummingbird RPM PURL (`DV-3`).
Match the exact package and platform, including `noarch`, not a substring or a package from RHEL or another product.
Use the RPM epoch, version and release from the inventory; for a fixed RPM take the epoch from the CSAF product ID and cross-check its name, version, release and architecture against the PURL (`DV-3`).
An advisory is a candidate fix only when the installed version is older than its fixed version and the candidate base's version is at least that fixed version.

Query Red Hat's CVE API in batches for each candidate CVE's individual Red Hat severity; an advisory's aggregate severity is not a substitute.
Only Moderate, Important and Critical qualify.
Validate the response, requested identifiers, product links and severity; missing or malformed required information, failed requests and incomplete pagination fail the check rather than mean no fix.
Fetch only from the expected Red Hat API host, and bound retries and response sizes.
An empty successful search means only that the API reports no qualifying fix, not that none exists (`A-90`).
Report each qualifying package, architecture, old and new version, advisory, CVE and severity in the workflow log and summary.
An unchanged base, unchanged packages, a non-security update or Low-severity fixes do not start a respin.

Use the runner's native RPM version comparison for version and release, and compare epochs as numbers.
Keep package values out of executable shell or Lua source; pass them as data.
Test epoch changes, numeric segments, tilde and caret ordering, equality and malformed input against RPM.

### Start the existing respin

When the read-only check finds a fix, a separate dispatch job with `actions: write` and only the other permissions it needs calls the existing `respin.yml` through GitHub's workflow-dispatch API with the validated release version and `main` as the ref.
It does not receive Quay credentials.
Request the dispatched run's ID and record its URL; a failed dispatch fails the check.
GitHub documents `workflow_dispatch` as an event that can start a workflow using `GITHUB_TOKEN`.
The dispatched respin keeps the existing `release` concurrency group, release-asset checks, image scans, `quay` environment, numbered tags and publication path.
Its build resolves one base digest for both architectures as it does today.
A release published between the check and respin does not retarget the selected release; the respin's existing highest-release check decides whether to move `latest`.

The automated dispatch runs only in `ahus1/switchyard-for-keycloak` from `main`; test-branch adaptations must not dispatch the production workflow.
The lock serializes this repository's release and respin runs, not external registry writers; GitHub can replace a pending run in a concurrency group, so cancellation remains visible and the next check retries from current inputs.
The candidate tag can move before the build; the maintainer accepts `A-92` rather than a cross-registry lock or an extra publication guard.
The dispatched workflow reports its own failure; successful dispatch alone is not reported as successful publication.

### Verification without production publication

Add focused offline tests for the image inventory, API and decision logic in `.github/scripts/test-security-respin.sh` and Python tests alongside the helper.
Stub registry, RPM, Red Hat and GitHub calls; never dispatch or publish a production respin in a test.
Also compare representative versions with the real runner RPM, and test malformed product trees, missing CVEs, page boundaries, architecture mismatches and fixed versions that the candidate has not reached.
Add these tests to `.github/scripts/ci-lint.sh`.
Use an isolated hosted test branch and test-only workflow destinations to verify the real hosted runner, `GITHUB_TOKEN` dispatch, the production-shaped lock and failure reporting.
Obtain approval before pushing that branch or creating its temporary resources; do not merge the test-only adaptations or change production tags.
Record what the hosted test cannot prove about the real Quay credentials or production dispatch.

#### Hosted RPM evidence

T-359 used the isolated branch `test/035-rpm-hosted-20261215`; its test-only workflow is not part of the production workflow.
The [hosted run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49504747167) passed on Ubuntu 24.04 image `20261129.29.1`, with RPM 4.18.2 and Docker 28.0.4.
It resolved base index `sha256:a7d08773acdb454b407a304155ae269a3b01e09a8687e9973540dd45c73daec9`, created but did not start a container per platform, copied its RPM database and OS-release file, and queried with `rpm --dbpath ... -qa`.
Both the `amd64` and `arm64` databases yielded 46 packages and identified Hummingbird; each included `pam-libs` `0:1.7.2-4.2.hum1` for its architecture.
RPM's `rpm.vercmp` returned the expected order for `1.10` versus `1.9`, `1.0~rc1` versus `1.0`, `1.0^git1` versus `1.0` and equal versions; native `rpmverCmp` also confirmed epoch precedence for `1:1.0-1` versus `0:999-99` and `2:1.0-1` versus `10:1.0-1`.
The workflow and its exact commands remain on the test branch for inspection.

The [first probe](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49504227389) found that this base needs a placeholder command for `docker create`, though the container is never started.
The [second probe](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49504356661) read `amd64` but Docker refused to pull `arm64` under the same index digest in its classic image store; the passing probe resolves and pulls each platform's distinct manifest digest.
These runs verify this runner and the tested base, not future runner versions, production dispatch or Quay publication.

#### Hosted dispatch evidence

T-363 used the isolated branch `test/035-dispatch-hosted-20261215`, rooted at `e5c28503`; its two test-only workflows remain on that branch.
The [guard run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49646106105) showed that the unmodified production dispatch script refuses the test branch.
The test then adapted the script to dispatch a stub workflow on the test branch, without production credentials or publication.
The GitHub token returned a run ID and matching URL, and the selected version `0.5.0` reached both stub respins unchanged: [first](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49646166047), [second](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49646188406).
The stub used a separate concurrency group with the same settings as `release`; the second run waited until the first released it.
In a [three-dispatch test](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49646804423), GitHub cancelled the [older pending run](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49646909780), as the plan's concurrency caveat describes.
An invalid version made the [stub respin](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49647627426) fail while its [dispatcher](https://github.com/ahus1/switchyard-for-keycloak/actions/runs/49647510258) succeeded, so dispatch success alone is not publication.

The test did not exercise the production `main` guard passing, the actual release or respin workflows, Quay credentials, image build, scan or publication, or overlap with a real release.
Its separate concurrency group prevents test runs from queuing or cancelling production runs.
The phase's `./mvnw -B verify` passed in 10:02 with JDK 25, exceeding the 7:30 testing budget; it downloaded dependencies after a stale Quarkus test model was removed.
The preceding attempts stopped after 49 and 23 seconds on missing Maven JARs referenced by that model.

## Decisions

- **D-329** Compare the released image with the current hardened base and query Red Hat's security data API for changed RPMs.
  Why: it is stateless and checks fixes actually present in a base the respin can build on.
  Alternatives rejected: digest-only respins, which include non-security rebuilds; RSS alone, which omitted recent hardened-image advisories; and OSV.dev, which adds an indexing stage.
  Revisit if the API's observed latency or omissions are unacceptable.
- **D-330** Dispatch the existing respin with `GITHUB_TOKEN`, using its `release` concurrency group and selected release version.
  Why: it retains one publication path and its credential boundaries without a new token.
  Alternatives rejected: a second publisher; notifications instead of publication; and a cross-registry lock, which the registries do not offer.
  Revisit if external registry writers or overlapping runs make the existing lock insufficient.
- **D-331** Use the runner's RPM to read both architectures' databases and compare RPM versions without starting either image.
  Why: the hardened image has no shell or package manager, and RPM ordering includes epochs and non-lexical version rules.
  Alternatives rejected: running the image as a scanner; relying on repository updates that might not yet be in the built base; and a hand-written version comparator.
  Revisit if the hosted runner's RPM cannot read the image database.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-REL-27` | Workflow fixture: scheduled and manual paths select the highest stable release; no release or invalid selection fails. |
| `R-REL-28` | Image fixture: equal base digests produce no dispatch. |
| `R-REL-29` | Image fixtures: inspect `amd64`, `arm64` and `noarch` independently, including package additions and removals; missing or duplicate platforms fail. |
| `R-REL-30` | Advisory fixtures and the `pam-libs` example: a fixed Moderate-or-higher CVE in either architecture dispatches once with the selected release and records its evidence. |
| `R-REL-31` | Fixtures: unchanged packages, non-security updates and Low-only CVEs do not dispatch. |
| `R-REL-32` | Workflow fixture and isolated hosted run: the selected version is passed unchanged and release/respin jobs share the existing concurrency group. |
| `R-REL-33` | Fixtures: registry, database, API, pagination, parsing, severity and dispatch failures fail without a no-fix result. |
| `R-REL-34` | Two independent fixture runs produce the same result without an earlier run or stored advisory index. |
| `R-REL-35` and `R-REL-10` | Existing respin tests plus the isolated hosted run: dispatch uses the existing checked publication path and preserves manual invocation, tags and credentials. |
| `R-REL-36` | Isolated hosted failure injection: a failed dispatched respin has a failed run and is not reported as published. |

## Documents to update

- Fold the accepted requirements and their decisions into [CI and release](../../capabilities/ci-and-release.md) in the feature's last task.
- The latest-release check supersedes `D-139` with a security-fix criterion (`D-329`); `nightly` remains outside this feature's scope.
- Update the relevant idea in [010](../010-public/spec.md) when the feature finishes, without marking the rest of that feature done.
- Update the next release notes and the operations guide's image-tag description with the user-visible behavior in the same change; review the threat model and other living documents at the last task.

## Risks

- The API and its package search can lag or omit advisories (`A-90`); a successful check is not a vulnerability-free verdict.
- A change to Red Hat's search-result package format can cause the pre-filter to miss a fix (`DV-3`).
- A fixed-version threshold is evidence of a candidate fix, not proof that every older build is affected; backports and vendor data need careful matching.
- A newer base is assumed to retain the observed fix (`A-92`); an external writer can race the repository's lock.
- Ubuntu's installed RPM and its SQLite database support must be verified on a hosted runner before relying on them.
- GitHub schedules can be delayed, and a dispatched respin can fail after the check has succeeded; the two runs expose those outcomes separately.
