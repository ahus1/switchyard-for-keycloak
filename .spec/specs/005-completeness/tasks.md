# 005 Completeness: tasks

Status: implemented; awaiting milestone review.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
Where a task says so, `./mvnw -B verify -Pextended` must be green as well (`C-15`, `D-50`).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
SPI tasks run in the main loop, as they depend on Keycloak internals; T-72 touches only `switchyard-common` and the proxy's tests and goes to a Sonnet sub-agent.

## Phase A: credential writes

- [x] **T-70 User provider proxy.**
  `SwitchyardUserProviderFactory` with its service registration, the proxy over every interface of the delegate's class hierarchy, the unwrapped exceptions, `equals`, `hashCode`, `toString` and `close`, the capture of the four writes and of the compare-and-swap `updateCredential` by name, the unwrapped provider without `UserCredentialStore`, and `CaptureContext.credentialWritten` with its checks (`R-SPI-46` … `R-SPI-50`, `D-89`, `D-90`).
  `CompletenessIT` starts here with scenario steps 1 and 2.
  Done when: `UserProviderProxyTest` covers an interface of a superclass, a default method, an exception of the delegate, `close`, each write with its result, the compare-and-swap with a test interface, and a provider without `UserCredentialStore`; `CompletenessIT` steps 1 and 2 pass.

## Phase B: service-account sessions

- [x] **T-71 Capture of `CLIENT_LOGIN`.**
  The capture of a `CLIENT_LOGIN` with the detail `refresh_token_type` as the session part of `CODE_TO_TOKEN`, and nothing without it (`R-SPI-51`, `R-SPI-52`, `D-91`).
  Done when: `CaptureContextTest` covers both cases and the offline form; `CompletenessIT` steps 3 and 4 pass, and the test leaves the proxy in mode `BLUE`.

## Phase C: stored events

- [x] **T-72 Wire contract of stored events.**
  `StoredEvent` and `StoredAdminEvent` with their nested events and `userId()` answering `null`, their registration in `SwitchyardPayload`, `events` and `adminEvents` in `ResyncRequest`, and their identification, counts and resync entries in `BatchSummary` (`R-WIRE-2`, `R-WIRE-13`, `R-WIRE-14`, `R-SPI-25`, `R-DLV-9`, `R-CFG-4`, `D-88`); goes to a Sonnet sub-agent.
  Done when: `WireContractTest` covers the round trip, an unknown event type as a string, `userId()`, and a summary and resync body without details, IP addresses or representations; `ShutdownReportTest` shows a discarded batch with stored events and their resync entries.

- [x] **T-73 Capture of stored events.**
  `SwitchyardEventStoreProviderFactory` with its service registration, `SwitchyardJpaEventStoreProvider` for the JPA store and the delegating store for others, the capture of a copy after the write with the representation only if stored, the values in `CaptureContext`, dropped on a rollback, and the unguarded classification (`R-SPI-43`, `R-SPI-53` … `R-SPI-55`, `CA-17`, `D-92`).
  Done when: `CaptureContextTest` covers the values, the rollback, the classification of a batch with only stored events and of one that also names a user, and an envelope without the event's user and session; a container test shows a success event, an error event and an admin event captured on `BLUE`, and Keycloak's expiry of admin events running without an error.

- [x] **T-74 Apply of stored events.**
  The direct write to the target's event store, the check for an existing ID, the skip of an unknown type or operation type with its `WARN` line, counter and span attribute, and Micrometer's core as a `provided` dependency (`R-APL-10`, `R-APL-19` … `R-APL-21`, `D-93`, `D-94`).
  Done when: `ApplyIT` shows an unknown type skipped and counted while the batch's other items apply; `CompletenessIT` step 5 passes, including the batch delivered again.

- [x] **T-75 Resync of stored events.**
  The event entries in `Resync.validate` and `Resync.read`, their count towards the maximum, the unguarded send of a request with only revoked tokens and stored events, and the entries in the dispatch's `WARN` line (`R-RSY-4`, `R-RSY-6`, `R-SPI-25`).
  Done when: `ResyncTest` covers the validation, the maximum and an entry the source does not hold; `CompletenessIT` step 6 passes.

## Phase D: documentation and closing

- [x] **T-76 Documentation.**
  `docs/operations.md` (`R-DOC-5`) and `docs/architecture.md` as the plan describes, the known limitations (`L-3` removed, `L-8` and `L-21` narrowed), the Keycloak follow-ups (`KF-13` narrowed, `KF-14` added), `TM-18` in the threat model, and a check of `docs/prfaq.md`.
  Done when: the user has reviewed it.

- [ ] **T-77 Close the milestone.**
  As T-65: check the requirement → test mapping, remove redundant tests, run `./mvnw -B verify -Pextended`, report the duration of both builds, set the statuses to implemented, and update `docs/prfaq.md` and `AGENTS.md` where needed.
  Done when: the user has reviewed the milestone.
