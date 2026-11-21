# 010 Once the repository is public

Status: draft, a collection of ideas; not reviewed.

## Goal

Collect what becomes possible, or free, once `ahus1/switchyard` is public, so that making it public is one planned step and not a series of surprises.
Each idea names where it comes from; the review turns the ideas into EARS requirements or drops them.

## Scope

In scope: CI, release and repository settings that GitHub offers only for public repositories, or only with Enterprise Cloud for private ones.

Out of scope:

- Changes to the extension's or the proxy's behaviour ([009](../009-hardening/spec.md)).
- Documentation for adopters ([008](../008-adoption/spec.md)).
- Publishing to Maven Central, which [007](../007-release/spec.md) leaves out for reasons unrelated to visibility.

## Ideas

### Supply chain

- Build provenance attestations for each file of a release and a snapshot, and for the container image per architecture, verified with `gh attestation verify`, as `R-REL-6` first asked; respins attest their image too (`D-152`).
- An SBOM of the container image, generated with Syft and attested with the image, besides the licence list of `R-REL-17`.
- The operations guide explains how to verify the attestations, next to the checksums.
- OpenSSF Scorecard as a weekly workflow, with its badge in the README.

### Respins

- A daily check that compares the packages of the current base image with their versions, as Red Hat's catalog lists them, with those under the latest release's image and under the snapshot's image, and respins each image whose packages differ without a maintainer; the snapshot's image keeps the tag `nightly`; a digest that changed with the same packages causes no respin; a failed respin opens an issue or comments on the open one, as nightly failures do (`D-139`, formerly `R-REL-11` of 007).
- The check compares the `amd64` package list, since both architectures come from the same packages, and skips a digest that the catalog does not list yet; the catalog answers slowly and may lag the registry.

### Code and dependency scanning

- CodeQL code scanning for Java and for the workflows.
- Secret scanning with push protection.
- The dependency review action on pull requests, which fails on a new dependency with a known vulnerability.
- Dependabot security alerts and security updates for the Maven dependencies, in addition to the action updates that the 007 plan proposes.

### Security reports

- Private vulnerability reporting through GitHub's security advisories, linked from `SECURITY.md`.

### CI

- GitHub's standard runners cost no minutes for public repositories; while the repository is private, the matrix and the nightly runs count against the account's monthly minutes, and 007 may need to run fewer jobs until then.
- The extended tests run daily instead of weekly, and the test against Keycloak's nightly build runs on a daily schedule instead of only on demand, with an issue on failure as for the other scheduled runs (`D-153`).
- The `arm64` runners for public repositories allow an end-to-end run on `arm64`, which `A-58` skips.

### Visibility

- Preview users no longer need read access to the repository to download a release (`D-153`).

- Make the image repository `quay.io/ahus1/switchyard` public at the same time.
- Announce Switchyard to the Keycloak community, for example in the Keycloak mailing list and in Discussions; no spec plans this yet.

## Open questions

None; the first release does not wait for the repository to go public (`D-153`).

## Sources

The review of the 007 plan, which found that attestations need Enterprise Cloud in a private repository (`D-152`) and moved the daily respin here to save CI minutes (`D-139`).
