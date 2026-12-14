# 034 Container pipeline hardening

Status: accepted; frozen.

The current requirements live in [CI and release](../../capabilities/ci-and-release.md).
This feature is frozen history.

## Goal

A maintainer can release, publish a nightly snapshot or respin a Switchyard for Keycloak image with publication credentials available only where they are needed.
The workflows check the artifacts before publication, including the image of a respin, and publish the image they checked.

Personas: the security reviewer checks the supply chain; the maintainer needs a failed check to stop publication without replacing a previous snapshot or image.

## Scope

In scope:

- The release, nightly and respin workflows, their GitHub token permissions and their access to registry credentials.
- Secret scanning of the files and images they publish, and the existing preflight check for releases and snapshots.
- The respin's image context, including the released licence and notices.
- A numbered, non-moving image tag for the initial release image and each respin.
- Verification of the workflows and their failure paths without publishing a production release or image.

Out of scope:

- Changing the robot account, registry, release artifacts or supported architectures.
- Adding image signing, provenance attestations, vulnerability scanning or an automatic respin.
- Guaranteeing an atomic publication across GitHub Releases and the registry if a later publication step fails.

## Requirements

### [CI and release](../../capabilities/ci-and-release.md)

- **R-REL-21** THE release, nightly and respin workflows SHALL give each job only the GitHub token permissions it needs.
  Jobs that build or check artifacts SHALL NOT have a token that can publish them.
- **R-REL-22** THE workflows SHALL make registry credentials available only to jobs that publish images.
  Building, secret scanning and preflight checks SHALL run without those credentials.
- **R-REL-23** WHEN a release, nightly snapshot or respin publishes an image, THE workflow SHALL publish the same image, including each supported architecture, that passed its secret scan.
  A change to the base image between checking and publication SHALL NOT substitute an unchecked image.
- **R-REL-24** WHEN a secret scan or required preflight check finds a problem or cannot complete, THE workflow SHALL fail and SHALL NOT publish the affected release, snapshot or respin.
  A failed nightly check SHALL NOT delete or replace the previous snapshot or its image.
- **R-REL-25** WHEN a respin builds an image, THE workflow SHALL use the released proxy JAR, licence, notices and third-party licence list, so its image carries the same required files as a release image.
- **R-REL-26** THE workflows SHALL NOT move an existing numbered image tag to a different image.
  For releases published before this numbering change, THE respin workflow SHALL preserve any existing numbered tags and SHALL start at `-1` if none exists.

## Restated and withdrawn from earlier specs

- **R-REL-4** (restated) THE release SHALL publish Switchyard, which runs either the proxy or the controller role, as one container image on `quay.io/ahus1/switchyard`, which is public also while the repository is private, tagged `<version>-0` and `<version>`, and move `latest` to it when it is the highest release.
  A snapshot publishes the image with the tag `nightly`.
- **R-REL-10** (restated) WHEN a maintainer starts the respin workflow with a released version, THE workflow SHALL build the image again from that release's proxy JAR on the current base image without building the JAR again, publish it with the next available numbered tag `<version>-<n>`, starting with `-1`, and move `<version>` and, for the highest release, `latest` to it.
  The next number SHALL be greater than every existing numbered tag for that version.
  A respin SHALL NOT change the GitHub Release, and the numbered tag and the image's labels (`R-REL-16`) are its only record.
- **R-REL-19** (restated) BEFORE the release or nightly workflow publishes a GitHub Release or an image, THE workflow SHALL scan the ZIP, JARs and each supported architecture of the image with Trivy, pinned by version and checksum in `.github/tools.env`, and fail when it finds a secret or the scan cannot complete.
  BEFORE the respin workflow publishes an image, THE workflow SHALL scan each supported architecture of that image under the same rules.
  Why: a published file or image layer cannot be taken back, and a respin can introduce secrets through its base image.
- **R-REL-20** (restated) THE container image SHALL name Switchyard for Keycloak, not Red Hat, in its `name`, `vendor` and `maintainer` labels, which its base image sets to Red Hat.
  BEFORE the release or nightly workflow publishes a GitHub Release or an image, THE workflow SHALL run Red Hat's `preflight` checks on the image and fail when one fails or cannot complete.
  Why: Red Hat's trademark rules forbid a derived image to claim Red Hat as vendor.
- No other requirement is withdrawn; `R-CI-16`, `R-REL-2`, `R-REL-7` and `R-REL-15` to `R-REL-18` continue to hold.

## Assumptions

- **A-88** A registry or GitHub publication can fail after another publication has succeeded; the workflow reports the failure and does not claim that cross-service publication is atomic.
- **A-89** The workflows can be exercised from a test branch in the main repository using temporary, distinctly named test releases and tags, and the isolated image repository `ghcr.io/ahus1/switchyard-pipeline-test`.
  The tests do not alter production releases, the `nightly` release or image, or production Quay tags.

## Verification

- Exercise the release, nightly and respin workflows in an isolated environment, checking their permissions, credentials, published tags, image architectures and required image files.
- Identify test-only workflow changes and report separately what they cannot verify about the production workflows or Quay.
- Verify initial and repeated respin numbering, including an older release with and without existing numbered tags, without moving an existing numbered tag.
- Plant a synthetic secret in each relevant input and verify that the scan fails before publication; also verify scanner and preflight execution failures.
- Verify that the checked image is the published image, and that a failed nightly check leaves the previous snapshot and image unchanged.

## Open questions

None.
