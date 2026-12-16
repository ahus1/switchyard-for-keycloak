# 030 Keycloak 27 nightly compatibility

Status: accepted; frozen.

## Goal

An operator preparing a future upgrade from Keycloak 26 to 27 can use the same Switchyard extension on both clusters, with the existing Switchyard behaviour verified against the Keycloak 27 nightly.
This includes the user event type change merged in [keycloak/keycloak#55858](https://github.com/keycloak/keycloak/pull/55858) and any other incompatibilities that prevent the existing tests from passing.

Personas: the administrator needs an upgrade and rollback that preserve sessions; the on-call SRE needs an unknown stored event type to remain visible rather than silently losing it.
The Keycloak maintainer needs a current, tested nightly pin without manually updating it.

## Scope

In scope:

- The `EventType` change from an enum to an interface, its effect on the extension's event listener, stored-event capture and stored-event apply, and compatibility with the currently supported Keycloak 26 versions.
- Built-in user events and custom user event types registered on Keycloak 27, including a type unknown to the receiving cluster.
- Other Keycloak 27 nightly incompatibilities exposed by the existing tests, including the default and extended suites.
- Fixes needed to make those tests pass without weakening the behaviour they verify, while preserving compatibility with the supported Keycloak 26 versions.
- A scheduled and maintainer-triggered process that proposes updates to the pinned nightly image, with automatic merge after the required checks pass when practical and maintainer merge otherwise.

Out of scope:

- Declaring Keycloak 27 supported or adding a supported upgrade path.
  The [new Keycloak minor recipe](../../../docs/development/recipes/new-keycloak-minor.md) covers the broader research, verification and documentation.
- Changing the event listener or event store settings of a realm, or mirroring events that Keycloak does not store (`L-3`).
- New functionality unrelated to making the existing behaviour and tests compatible with Keycloak 27.

## Terms

- **Known event type**: a user event type that the receiving Keycloak version recognizes, including a custom type registered there.
- **Unknown event type**: a user event type that the receiving Keycloak version does not recognize, including a 27 custom type absent from a 26 target.

## Requirements

The existing requirements named below continue to hold.

### [Capture](../../capabilities/capture.md)

- **R-SPI-98** WHILE Switchyard records, WHEN Keycloak emits a built-in user event used to capture a session or logout, THE extension SHALL capture it under the existing rules on both the supported Keycloak 26 versions and a 27 version containing the merged `EventType` change.
- **R-SPI-99** WHEN Keycloak stores a built-in or custom user event while Switchyard records, THE extension SHALL capture its type name and fields without failing the event store write because `EventType` is an interface.
  Why: the same extension must capture stored events and must not break Keycloak requests when the event type changes (`C-2`, `C-5`, `R-SPI-53`).
- **R-SPI-100** WHEN Keycloak emits a custom user event, THE extension SHALL NOT treat its name as one of the built-in session-capture events unless it is that built-in event.

### [Apply and resync](../../capabilities/apply-and-resync.md)

- **R-APL-34** WHEN applying a stored user event whose type is known to the target, THE extension SHALL write it under the existing stored-event rules on both the supported Keycloak 26 versions and a 27 version containing the merged change.
- **R-APL-35** IF a stored user event's type is unknown to the target, THEN THE extension SHALL skip and report it while applying the other items, as `R-APL-21` already requires.
  Why: Keycloak 26 cannot configure a 27 custom event type for recording, so dropping it on the 26 target is acceptable and expected (user decision).

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- **R-TST-22** BEFORE this feature is accepted, THE existing applicable default and extended tests SHALL pass with the latest supported Keycloak 26 version and a Keycloak 27 nightly in the test configurations that exercise both versions and both replication directions.
- **R-TST-23** WHEN a test cannot apply to that version pair, THE verification SHALL identify the test and its version-specific reason, and SHALL retain coverage of its existing behaviour on an applicable supported version pair.
  THE tests SHALL NOT be skipped, removed or weakened merely to make the nightly run pass.
- **R-TST-24** BEFORE this feature is accepted, THE existing tests SHALL pass on the supported Keycloak 26 versions and upgrade paths under their existing CI and extended-test rules.
- **R-TST-25** THE verification SHALL record the nightly image digest and the test results, so the results identify the build tested even when the nightly tag moves.
- **R-TST-26** THE compatibility checks SHALL exercise the extension built against the oldest supported Keycloak version with both the enum and interface forms of `EventType`, including event dispatch, stored-event capture and type lookup.
- **R-TST-27** BEFORE this feature is accepted, THE tests SHALL verify the same extension JAR on real Keycloak 26 and 27 containers, with user event storage enabled, in both directions.
  They SHALL cover login, token refresh, logout, a known stored event and an unknown event type, and SHALL check that an unrelated item in a batch with an unknown stored event still applies.
  A simulated API or source inspection is not a substitute for this check.

### [CI and release](../../capabilities/ci-and-release.md)

- **R-CI-21** WHEN scheduled daily or started by a maintainer, THE CI SHALL compare the stored Keycloak nightly image digest with the current `quay.io/keycloak/keycloak:nightly` digest.
- **R-CI-22** WHEN that digest has changed, THE CI SHALL propose the new immutable digest in a pull request; IF it has not changed, THEN THE CI SHALL NOT create an update pull request.
- **R-CI-23** WHEN a nightly-image update pull request is proposed or updated, THE CI SHALL run the applicable default and extended Keycloak nightly compatibility tests against the proposed digest and record the tested image and results.
- **R-CI-24** WHEN automatic merging is practical and the nightly-image update pull request's default and extended compatibility tests and required checks pass for its current head and repository protections permit the merge, THE CI SHALL merge it automatically.
  THE CI SHALL NOT bypass required checks, reviews or other branch protections.
- **R-CI-25** IF the image cannot be resolved, the tests fail, or automatic merging cannot proceed, THEN THE CI SHALL report the failure or pending condition without merging an unverified digest.
- **R-CI-26** IF automatic merging is impractical, THEN THE CI SHALL leave the pull request for a maintainer to merge after the compatibility tests and required checks pass, and SHALL document why automatic merging is not used.

## Restated and withdrawn from earlier specs

- No requirement is withdrawn; `R-SPI-1`, `R-SPI-2`, `R-SPI-3`, `R-SPI-22`, `R-SPI-53` and `R-APL-19` to `R-APL-21` continue to hold.
- **R-CI-11** (restated) WHEN started by a maintainer, THE Keycloak nightly workflow SHALL run the end-to-end tests from the latest supported Keycloak version to the pinned Keycloak nightly image and back.
  It SHALL use the test framework's remote providers of version `999.0.0-SNAPSHOT` from the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`), which only this run adds to the build.
- `A-43` in [Apply and resync](../../capabilities/apply-and-resync.md) describes the supported 26 versions; its event type assumption needs review when 27 is supported.
- The scheduled update and its pull-request tests change the manual-only nightly-testing decision in `D-153`; review that decision in the plan.

## Assumptions

- **A-93** A Keycloak 27 nightly image is available, but its snapshot version and contents can change before the release.
  Passing tests against one nightly does not establish support for Keycloak 27.

## Ideas for the plan

- Dispatch built-in capture events by their names without bytecode that assumes `EventType` is a class or invokes `ordinal()`; handle custom types without treating them as built-ins.
- Probe and cache the version-appropriate event type name and lookup operations, so the extension can still compile against the oldest supported Keycloak and run as one JAR (`C-2`).
  Check unknown type handling independently on each version, including exceptions from the lookup.
- Use the real Keycloak test to verify transactions and event-store behaviour, in addition to focused checks of both API shapes.
- Investigate each remaining nightly test failure after the event type fix; a failure may expose another incompatibility or follow from the event type break.
- Consider how pull-request checks start when an automation token creates or updates the pull request, and how auto-merge behaves when repository settings or required reviews block it.

## Open questions

None.
