# 030 Event type compatibility

Status: draft; not reviewed.

## Goal

An operator preparing a future upgrade from Keycloak 26 to 27 can use the same Switchyard extension on both clusters without the change to Keycloak's user event type breaking capture or stored-event replication.
This feature addresses the change merged in [keycloak/keycloak#55858](https://github.com/keycloak/keycloak/pull/55858), not all changes needed to support Keycloak 27.

Personas: the administrator needs an upgrade and rollback that preserve sessions; the on-call SRE needs an unknown stored event type to remain visible rather than silently losing it.

## Scope

In scope:

- The `EventType` change from an enum to an interface, its effect on the extension's event listener, stored-event capture and stored-event apply, and compatibility with the currently supported Keycloak 26 versions.
- Built-in user events and custom user event types registered on Keycloak 27, including a type unknown to the receiving cluster.
- Focused compatibility checks before a Keycloak 27 image is available, followed by verification on real Keycloak containers once one is available.

Out of scope:

- Declaring Keycloak 27 supported, adding a supported upgrade path, or claiming that other Keycloak 27 changes are compatible.
  The [new Keycloak minor recipe](../../../docs/development/recipes/new-keycloak-minor.md) covers the broader research, verification and documentation.
- Changing the event listener or event store settings of a realm, or mirroring events that Keycloak does not store (`L-3`).
- Changing admin event operation types, the wire format, or the rules for sessions and stored events beyond this compatibility change.

## Terms

- **Known event type**: a user event type that the receiving Keycloak version recognizes, including a custom type registered there.
- **Unknown event type**: a user event type that the receiving Keycloak version does not recognize, including a 27 custom type absent from a 26 target.

## Requirements

The requirements are unnumbered while this draft is reviewed.
The existing requirements named below continue to hold.

### [Capture](../../capabilities/capture.md)

- WHILE Switchyard records, WHEN Keycloak emits a built-in user event used to capture a session or logout, THE extension SHALL capture it under the existing rules on both the supported Keycloak 26 versions and a 27 version containing the merged `EventType` change.
- WHEN Keycloak stores a built-in or custom user event while Switchyard records, THE extension SHALL capture its type name and fields without failing the event store write because `EventType` is an interface.
  Why: the same extension must capture stored events and must not break Keycloak requests when the event type changes (`C-2`, `C-5`, `R-SPI-53`).
- WHEN Keycloak emits a custom user event, THE extension SHALL NOT treat its name as one of the built-in session-capture events unless it is that built-in event.

### [Apply and resync](../../capabilities/apply-and-resync.md)

- WHEN applying a stored user event whose type is known to the target, THE extension SHALL write it under the existing stored-event rules on both the supported Keycloak 26 versions and a 27 version containing the merged change.
- IF a stored user event's type is unknown to the target, THEN THE extension SHALL skip and report it while applying the other items, as `R-APL-21` already requires.
  Why: Keycloak 26 cannot configure a 27 custom event type for recording, so dropping it on the 26 target is acceptable and expected (user decision).

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- THE compatibility checks SHALL exercise the extension built against the oldest supported Keycloak version with both the enum and interface forms of `EventType`, including event dispatch, stored-event capture and type lookup.
- BEFORE this feature is accepted, THE tests SHALL verify the same extension JAR on real Keycloak 26 and 27 containers, with user event storage enabled, in both directions.
  They SHALL cover login, token refresh, logout, a known stored event and an unknown event type, and SHALL check that an unrelated item in a batch with an unknown stored event still applies.
  A simulated API or source inspection is not a substitute for this check.

## Restated and withdrawn from earlier specs

- No requirement is withdrawn; `R-SPI-1`, `R-SPI-2`, `R-SPI-3`, `R-SPI-22`, `R-SPI-53` and `R-APL-19` to `R-APL-21` continue to hold.
- `A-43` in [Apply and resync](../../capabilities/apply-and-resync.md) describes the supported 26 versions; its event type assumption needs review when 27 is supported.

## Assumptions

- The merged Keycloak 27 change still exposes event type names and a lookup for registered types when a 27 test image becomes available; verify against that image and its corresponding source.
- No Keycloak 27 nightly image is available at drafting time.
  This does not imply that the rest of the 27 API or upgrade path is compatible.

## Ideas for the plan

- Dispatch built-in capture events by their names without bytecode that assumes `EventType` is a class or invokes `ordinal()`; handle custom types without treating them as built-ins.
- Probe and cache the version-appropriate event type name and lookup operations, so the extension can still compile against the oldest supported Keycloak and run as one JAR (`C-2`).
  Check unknown type handling independently on each version, including exceptions from the lookup.
- Exercise the compiled artifact against both API shapes before the container is available; use the real Keycloak test to verify transactions and event-store behaviour.
- Review the 27 API again when an image is available; the version may contain other incompatible changes outside this feature.

## Open questions

None.
