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
- What a human contributor needs once CI exists: a contributing guide, issue and pull request templates.

Out of scope:

- Publishing to Maven Central.
- Changes to the modules' code, beyond what packaging needs.

## Draft requirements

Keycloak 26.7 joins the supported versions with this release.
It sits between the two tested versions, so the extension's handling of the differences between 26.6 and 26.8 should cover most of it; the tests show what differs, such as the keys of client assertions (`L-29`).

- THE build SHALL test Keycloak 26.7 like the other versions, with its own version property and test providers, and the operations guide SHALL list the upgrade paths from and to it.

To be turned into EARS requirements once the open questions are settled.

- WHEN a pull request is opened or updated, THE build SHALL run the full verify (`./mvnw -B verify`), including the Testcontainers end-to-end tests, with JDK 25 and `--release 21`.
- WHEN a version tag `v<major>.<minor>.<patch>` is pushed, THE release workflow SHALL build that version, run the full verify and publish a GitHub Release with the extension JAR and the proxy.
- THE release SHALL attach a SHA-256 checksum for each artifact, an SBOM and a build provenance attestation.
- THE release workflow SHALL not need secrets other than the repository's own token.
- THE build SHALL run the end-to-end tests for each supported upgrade path, from Keycloak 26.6 to 26.7 and to 26.8, from 26.7 to 26.8, and from one 26.8 patch release to a later one, each with the rollback, as a test matrix (`C-2`).
- WHEN scheduled, THE build SHALL run the end-to-end tests from the latest supported Keycloak version to Keycloak's nightly build and back, so a change in Keycloak's internals that Switchyard uses, and the next major version such as 27.0, show up before their release; a failure there does not block a Switchyard release.
- THE release SHALL sign its artifacts, or its container image, so operators can verify them without trusting the download location.
- THE repository SHALL hold a contributing guide for humans that names the JDK the build needs (21 or 25), how to run one test and the extended tests, how to debug the extension inside the test containers, the sign-off (DCO), and when a change needs a spec, a plan and tasks; `AGENTS.md` stays the guide for coding agents.
- THE README SHALL state who maintains Switchyard and how it relates to the Keycloak project, so readers know who backs it.
- THE repository SHALL name a place for questions and feedback besides issues, such as GitHub Discussions, and a changelog that each release extends.
- THE release SHALL publish which Switchyard version supports which Keycloak versions, and how to upgrade Switchyard itself between two Keycloak upgrades while it sleeps, since both clusters must run the same Switchyard version.
- THE repository SHALL hold issue templates for bugs and for upgrade reports, and a pull request template.
- THE release SHALL replace the build-from-source section of the operations guide with how to download and verify the artifacts, and name the supported upgrade paths that the matrix tests.

## Open questions

- Which form of the proxy: a Quarkus `fast-jar` zip, a container image on `ghcr.io`, or both?
  The end-to-end tests already build an image from `ubi9/openjdk-21-runtime`.
- Does a release also run the extended tests (`-Pextended`, `C-15`)?
- Snapshots: nightly builds, or a build per push to `main`, or none?
- Versioning: does the tag set the Maven version during the build, or does a release commit change the POMs?
- Which 26.8 patch releases does the matrix pair: the oldest with the latest, or each with the next?
- Who may push a release tag, and is the tag signed?
- Which source versions does Switchyard support beyond 26.6 and 26.7, such as 26.4, and does the guide explain how to reach a supported source version first?
- Does the test matrix cover databases other than PostgreSQL, such as MySQL, Oracle and SQL Server, for which the race guard is untested?
- Does the build require JDK 25, or is JDK 21 enough to build and test, so the contributing guide can name one?
- Does a nightly failure against Keycloak's nightly build open an issue, or only show in the workflow's status?
- The nightly build has the version `999.0.0-SNAPSHOT`: do the tests take the test framework's providers from Keycloak's snapshot repository, and do Switchyard's version checks treat it as the newest version?

## Sources

The stakeholder walkthroughs after Milestone 2e: a security reviewer (supply chain), a new contributor, a Keycloak maintainer (nightly builds) a community evangelist (ownership, feedback channels, changelog) and a migration consultant (compatibility and support policy).
