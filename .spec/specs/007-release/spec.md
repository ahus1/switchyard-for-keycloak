# 007 Release artifacts

Status: draft, a conversation starter; not reviewed.

## Goal

Operators download a released Switchyard extension and proxy from GitHub, and can verify that what they run is what this repository built.
Every pull request runs the same build and tests as a release, so a release holds no surprises.

## Scope

In scope:

- GitHub Actions workflows for pull requests and for releases.
- The artifacts of a release, their checksums and their provenance.
- How a tag sets the version.

Out of scope:

- Publishing to Maven Central.
- Changes to the modules' code, beyond what packaging needs.

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHEN a pull request is opened or updated, THE build SHALL run the full verify (`./mvnw -B verify`), including the Testcontainers end-to-end tests, with JDK 25 and `--release 21`.
- WHEN a version tag `v<major>.<minor>.<patch>` is pushed, THE release workflow SHALL build that version, run the full verify and publish a GitHub Release with the extension JAR and the proxy.
- THE release SHALL attach a SHA-256 checksum for each artifact, an SBOM and a build provenance attestation.
- THE release workflow SHALL not need secrets other than the repository's own token.
- THE build SHALL run the end-to-end tests for each supported upgrade path, from Keycloak 26.6 to 26.8 and from one 26.8 patch release to a later one, each with the rollback, as a test matrix (`C-2`).
- THE release SHALL replace the build-from-source section of the operations guide with how to download and verify the artifacts, and name the supported upgrade paths that the matrix tests.

## Open questions

- Which form of the proxy: a Quarkus `fast-jar` zip, a container image on `ghcr.io`, or both?
  The end-to-end tests already build an image from `ubi9/openjdk-21-runtime`.
- Does a release also run the extended tests (`-Pextended`, `C-15`)?
- Snapshots: nightly builds, or a build per push to `main`, or none?
- Versioning: does the tag set the Maven version during the build, or does a release commit change the POMs?
- Which 26.8 patch releases does the matrix pair: the oldest with the latest, or each with the next?
- Who may push a release tag, and is the tag signed?
