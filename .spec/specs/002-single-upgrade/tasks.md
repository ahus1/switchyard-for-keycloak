# 002 Correct for one real upgrade: tasks

Status: implemented; awaiting milestone review.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.

## Phase A: risk

- [x] **T-20 Spike: offline session writes.**
  Extend `SessionWriter` with the offline form: `createUserSession(model, true)` and `createClientSession(model, true)` of the persister, loaded with `getOfflineUserSession` (plan, apply).
  A temporary test-only realm resource drives it, as in T-3; T-25 removes it and reuses `SessionWriter`.
  Done when: an `OfflineSessionSpikeIT` obtains an offline token on `BLUE` directly, copies the offline session to `GREEN` through `SessionWriter`, reads it back with its original start times and the same ID as the online session (`A-14`), and refreshes the offline token on `GREEN`, with 26.8.2 as the target and, in a second run, 26.6.4.
  If it fails, stop and report.
  On success, change the plan's risk entry from "spike" to "verified".

## Phase B: wire contract and proxy

- [x] **T-21 Wire contract.**
  `sessionIds` and `resync` in the envelope, `offline` in `SessionSync` and `SessionLogout`, the items `USER_DELETE`, `USER_LOGOUT` and `GRANT_REVOKE`, and the `UserUpsert` fields with their nested records (`R-WIRE-1`, `R-WIRE-2`, `R-WIRE-7`, `R-WIRE-8`, `D-19`).
  The SPI fills `sessionIds` for the items it already captures.
  Done when: `WireContractTest` covers a round trip of each new item and field, a Milestone 1 batch without the new fields, and `password` read when `credentials` is absent.

- [x] **T-22 Ordering by session and resync acceptance.**
  The event store orders on user and session keys (`D-25`, `R-DLV-2`, `R-DLV-5`); ingestion accepts an absent `sessionIds` and rejects one with `null`; a `resync` batch gets `409` unless the mode is steady and names its source cluster (`R-RSY-3`).
  Done when: `InMemoryEventStoreTest` and `DeliveryTest` cover two batches that share only a session ID, and `IngestionTest` covers the new validation and every mode for a resync batch.

- [x] **T-23 Trusted proxies.**
  `switchyard.trusted-proxies` and `switchyard.trusted-proxy-headers`, `TrustedProxies`, and the `Forwarded` and `X-Forwarded-*` parser (`R-PRX-1`, `R-PRX-17`, `R-PRX-18`, `R-CFG-1`).
  Done when: `TrustedProxiesTest` covers IPv4 and IPv6 addresses and ranges, `ForwardedParserTest` covers quoted values, IPv6 in brackets, ports, several elements and malformed input, and `RoutingTest` covers a trusted and an untrusted peer with both header types and the removal of received headers.

## Phase C: SPI

- [x] **T-24 Full user snapshot and apply.**
  `SnapshotReader.user` with every field of `R-SPI-6`, and apply of `USER_UPSERT` field by field with exact sets, credential order, consents and organization memberships (`R-APL-3`, `R-APL-7`, `D-22`, `D-24`); a user without a local copy gets no `USER_UPSERT` (`R-SPI-24`).
  The test realm gains the objects of the plan's `switchyard-e2e` section.
  Done when: `ApplyIT` applies a full `USER_UPSERT` to a new and to an existing user and reads every field back through the admin API, including a credential reorder and a membership type change in both directions on both versions, and rejects each kind of missing reference; `CaptureContextTest` covers `R-SPI-24`.

- [x] **T-25 Capture triggers and `USER_DELETE`.**
  The admin event and model event paths and the user event types of the plan's trigger table (`D-20`, `R-SPI-17`, `R-SPI-18`), and `USER_DELETE` capture and apply (`R-SPI-19`, `R-APL-11`).
  Remove the spike resource and `OfflineSessionSpikeIT` of T-20, and make `SnapshotReader` package-private again.
  Done when: `CaptureIT` makes one change per trigger row on `BLUE`, including adding an organization member and removing a managed one, and finds the change on `GREEN` after delivery; and a deleted user is gone on `GREEN` with its sessions.

- [x] **T-26 Offline sessions.**
  Capture of the offline session on `CODE_TO_TOKEN` and `REFRESH_TOKEN` with an offline refresh token, and apply of both session forms by the `offline` flag (`R-SPI-23`, `R-APL-13`).
  Done when: `CaptureIT` shows the offline session on `GREEN` after an `offline_access` login and its later refresh time after a refresh, and `ApplyIT` shows that applying one form leaves the other unchanged.

- [x] **T-27 Session removals and revocations.**
  Admin sign-out, admin session removal with the user lookup, grant revocation with the `online` flag, and token revocation (`R-SPI-20` … `R-SPI-22`, `R-SPI-26`, `R-APL-12`, `R-APL-14`, `D-21`, `D-23`).
  Done when: `CaptureIT` covers each removal on `GREEN`, including an admin's removal of an online and of an offline session with the user ID in the batch (`A-20`), on both versions as the source; `CaptureContextTest` covers a removal without a stored row, which declares only the session ID.
  If the stored row is not readable before the commit, stop and report.

- [x] **T-28 Resync.**
  The `switchyard` admin realm resource, its validation and the `resync-max-entries` option, and the resync body in the `R-SPI-25` `WARN` line (`R-RSY-1`, `R-RSY-2`, `R-RSY-4`, `R-CFG-3`).
  Done when: `ResyncIT` runs `R-E2E-4`, and `SwitchyardConfigTest` covers the new option.

- [x] **T-36 Authoritative resync.**
  The `USER_SESSIONS` item, a user's resync with all the user's sessions, and the removal of unlisted sessions and client sessions on apply (`D-28`, `R-WIRE-9`, `R-RSY-1`, `R-APL-15`, `R-APL-16`).
  Done when: `WireContractTest` covers the new item, and `ResyncIT` heals a lost sign-out and a lost consent revocation as `R-E2E-4` describes.

- [x] **T-37 Ending an application's sessions.**
  Capture of a `LOGOUT` event with `revoked_client` as both forms of the event's session (`R-SPI-27`, `L-10`).
  Done when: `CaptureIT` ends the test client's sessions in the account console of `GREEN`, the version that has the endpoint, and `BLUE` then shows neither the online nor the offline session.

## Phase D: end to end, documentation and spike

- [x] **T-29 Full fidelity end to end.**
  Done when: `FullFidelityIT` runs steps 1–7 of `R-E2E-3` with the state comparison of the plan after each step.

- [x] **T-30 Operations guide.**
  `docs/operations.md` as the plan describes (`R-DOC-1`), with every command checked against the sandbox.
  Done when: the user has reviewed it.

- [x] **T-35 Shutdown report.**
  Requested during the review of T-30: the proxy logs the batches a graceful shutdown discards (`R-DLV-9`).
  Done when: `ShutdownReportTest` passes and the sandbox shows the lines on a proxy stop.

- [x] **T-31 Spike: multi-node race.**
  The `spike` profile and `MultiNodeRaceSpike` with two `BLUE` nodes (`R-SPK-1` … `R-SPK-3`).
  Done when: the spike runs each scenario of `R-SPK-2` with a configurable count and prints the differences per scenario, and the regular build does not run it.

- [x] **T-32 Spike: candidate guard and report.**
  The guard prototype behind its system property, a second run of `T-31`'s scenarios with it, and `docs/spike-multi-node-race.md` (`R-SPK-4`, `R-SPK-5`).
  Done when: the user has reviewed the report; its conclusion then goes into `decisions.md`.

- [x] **T-38 Queue limit.**
  Requested during the review of T-34 (open point OP-4): the proxy rejects batches for a target whose queue reached `switchyard.queue.max-size` while the SPI logs each with its resync body (`R-DLV-10`, `D-30`).
  Done when: `InMemoryEventStoreTest` and `DeliveryTest` cover the rejection and the full verify passes.

- [x] **T-34 Threat model.**
  A threat model of the proxy, the SPI's ingestion and apply endpoints, the replicated data and the migration window, in `docs/threat-model.md`, with each threat's mitigation or the limitation that leaves it open ([known limitations](../../known-limitations.md), [Keycloak follow-ups](../../keycloak-follow-ups.md)).
  A short `SECURITY.md` at the repository root says how to report a vulnerability and links to the threat model and the known limitations; later milestones update the threat model when they add trust paths.
  Runs before T-33.
  Done when: the user has reviewed it.

- [ ] **T-33 Close the milestone.**
  As T-19: check the requirement → test mapping, remove redundant tests, report the duration of `./mvnw -B verify`, set the statuses to implemented, and update `docs/prfaq.md` and `AGENTS.md` where needed.
  Done when: the user has reviewed the milestone.
