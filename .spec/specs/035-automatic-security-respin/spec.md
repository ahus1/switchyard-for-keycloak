# 035 Automatic security respin

Status: accepted; frozen.

## Goal

The latest released Switchyard for Keycloak image is automatically respun when a Red Hat security fix is available for one of its OS packages.
The check uses Red Hat's security data API without keeping state between runs.

Personas: the security reviewer needs the published image to receive available base-image fixes; the maintainer needs a failed check to be visible without publishing an unchecked image.

## Scope

In scope:

- A daily check and a maintainer-started check of the latest stable release's image.
- Security fixes for CVEs of Moderate, Important or Critical Red Hat severity in the Red Hat Hardened Image packages for both supported architectures, as identified by Red Hat's security data API.
- Automatically starting the existing respin when the newer base image contains an applicable fix.
- Recording the checked release, the result and any failure in the workflow runs.

Out of scope:

- The `nightly` image and older releases.
- Respins for package changes without a security advisory.
- Vulnerabilities in the Switchyard JAR or its bundled dependencies.
- A persistent advisory index or a guarantee that Red Hat's API reports every advisory as soon as it is published.
- A notification in place of the automatic respin.

## Terms

- **Current image**: the image under the latest stable Switchyard release's version tag.
- **Candidate base**: the current digest of the Red Hat Hardened Image used to build the released image.
- **Available fix**: a Red Hat security advisory identifies an installed package on a supported architecture, the candidate base contains a version that provides its fix, and the fix addresses a CVE of Moderate, Important or Critical Red Hat severity.

## Requirements

### [CI and release](../../capabilities/ci-and-release.md)

- **R-REL-27** WHEN the daily check runs or a maintainer starts it, THE check SHALL select the latest published stable Switchyard release and its current image.
- **R-REL-28** WHEN the current image and candidate base have the same base digest, THE check SHALL report that there is no new base and SHALL NOT start a respin.
- **R-REL-29** WHEN the base digest differs, THE check SHALL compare the installed package versions in the current image and candidate base for `amd64` and `arm64` and consult Red Hat's security data API for the changed packages.
- **R-REL-30** WHEN the check finds an available fix, THE check SHALL automatically start a respin of the selected release without waiting for a maintainer and record the package, architecture, advisory, CVE and its Red Hat severity.
- **R-REL-31** WHEN the check finds no available fix in the API's response, THE check SHALL report that result and SHALL NOT start a respin.
  A changed base digest or a package update alone SHALL NOT start a respin.
- **R-REL-32** WHEN the check starts a respin, THE respin SHALL use the release selected by the check and SHALL serialize with this repository's release and respin workflows.
- **R-REL-33** WHEN the check cannot identify the release, inspect either image, obtain or interpret the required advisory data, or start a required respin, THE check SHALL fail visibly and SHALL NOT report that no fix is available.
- **R-REL-34** THE check SHALL make its decision from the images and API responses obtained during that run, without a persistent advisory index.
- **R-REL-35** THE automatic respin SHALL retain the existing respin's release artifacts, publication checks, credential boundaries and non-moving numbered tags.
- **R-REL-36** WHEN an automatically started respin fails, THE respin workflow SHALL report the failure in its run rather than claim that a new image was published.

## Restated and withdrawn from earlier specs

- **R-REL-10** (restated) WHEN a maintainer or the automatic security check starts the respin workflow with a released version, THE workflow SHALL build the image again from that release's proxy JAR on the current base image without building the JAR again, publish it with the next available numbered tag `<version>-<n>`, starting with `-1`, and move `<version>` and, for the highest release, `latest` to it.
  The next number SHALL be greater than every existing numbered tag for that version.
  A respin SHALL NOT change the GitHub Release, and the numbered tag and the image's labels are its only record.

## Assumptions

- **A-90** Red Hat's security data API can lag or omit advisories, so a response with no available fix does not prove that the image has no known vulnerabilities.
- **A-91** The repository is public, so scheduled GitHub Actions runs no longer incur the private-repository CI-minute cost that deferred the automatic respin in `D-139`.
- **A-92** A newer base image retains the security fixes of the candidate base, and the next daily run checks for changes made after a respin.

## Ideas for the plan

- Query changed binary package names in batches and page through all results.
- Check the advisory's product and architecture, and use RPM version ordering rather than string ordering.
- Verify the check with the older `pam-libs` package and [RHSA-2026:105294](https://access.redhat.com/errata/RHSA-2026:105294).
- Revisit `D-139`: this feature checks security fixes for the latest release, not every package change or the snapshot.

## Open questions

None.
