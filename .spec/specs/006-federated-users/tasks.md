# 006 Federated users and closing gaps: tasks

Status: implemented; awaiting milestone review.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order, which follows the delivery order of the spec (`D-102`).
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available).
Where a task says so, `./mvnw -B verify -Pextended` must be green as well (`C-15`, `D-50`).
The coordinator then ticks the box and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, removal of tests that no longer serve a purpose, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
SPI tasks run in the main loop, as they depend on Keycloak internals; the proxy's part of T-92 (`R-PRX-41`) goes to a Sonnet sub-agent once the common contract of that task compiles.

## Phase A: the user provider and its user models

- [x] **T-78 User provider writes and method lists.**
  The lists of `D-109` for `UserProvider` in `UserProviderProxy`, the capture of each listed write with the user it names (`addUser` the returned user, `removeUser` as a `USER_DELETE`), the startup `WARN` for each method of the delegate in none of the lists, and no capture while applying (`R-SPI-56`, `R-SPI-57`, `R-SPI-59`).
  Done when: `UserProviderProxyTest` covers each listed write, a throwing write that leaves no target, a structural write without capture and an unlisted method with its `WARN`; `ApplyIT` shows that an apply of each user item captures nothing; a full verify shows no `WARN` for 26.6.4 or 26.8.2.

- [x] **T-79 User model proxy.**
  `UserModelProxy` with the read list of `D-109`, the wrapping of returned models alone and in streams and collections, delegated `equals`, `hashCode` and `toString`, no double wrapping, and arguments passed unchanged (`R-SPI-58`, `D-110`).
  Done when: `UserProviderProxyTest` covers the wrapping in each container type, no double wrapping and `equals` both ways; `UserModelProxyTest` covers a capture for every non-read and none for the reads.

- [x] **T-80 Test providers module.**
  The module `switchyard-e2e-providers` compiled against the baseline, `TestFederationProviderFactory` (`switchyard-test-federation`), the realm resource `switchyard-test` with the attribute write without an event, the JAR in both clusters' images, and the component with two users in `realm-test.json` (`D-118`).
  `FederatedUsersIT` starts here with scenario step 5.
  Done when: a user of the test federation logs in on `BLUE`; `FederatedUsersIT` step 5 passes.

## Phase B: users without import

- [x] **T-81 Wire contract for users without import.**
  `FEDERATED_USER_UPSERT` with the fields of `R-WIRE-15`, its handling in the proxy like a `USER_UPSERT`, and `BatchSummary` (`R-WIRE-2`, `R-WIRE-15`).
  Done when: `WireContractTest` covers the round trip of `FederatedUserUpsert`; the proxy queues and drains it like a `USER_UPSERT`, which `FederatedUsersIT` shows from T-83.

- [x] **T-82 Federated storage wrapper and snapshot.**
  `SwitchyardFederatedStorageProviderFactory` with its service registration and startup check, `FederatedStorageProxy` with the list of `D-109` and its startup `WARN`, the single capture kind `USER` and the choice of the item in the guard's transaction, and `SnapshotReader.federatedUser` from the unwrapped federated storage (`R-SPI-24`, `R-SPI-60` … `R-SPI-64`, `D-111`, `D-112`).
  Done when: `FederatedStorageProxyTest` covers each listed write, the `UserCredentialStore` methods, a compare-and-swap, `preRemove(realm, user)` as a delete and the other `preRemove` without capture; `CaptureContextTest` covers the item chosen by the rows; a login of a test federation user on `BLUE` queues no user item until a write to federated storage.

- [x] **T-83 Apply and removal of users without import.**
  `FederatedUserWriter` with `DetachedFederatedUser`, the credential order through `moveCredentialTo`, the exact sets, the eviction before and after, a missing component as a missing reference, and the removal of `D-115` (`R-APL-24`, `R-APL-25`, `R-APL-11`, `D-114`, `D-115`).
  Done when: `FederatedUsersIT` steps 1 to 4 and 8 pass; `ApplyIT` covers a missing component; no apply calls the test federation provider.

- [x] **T-84 Resync of users without import.**
  `Resync` builds a `FEDERATED_USER_UPSERT` from federated storage for a user ID of a federation, with empty sets without a federated user row, without calling the federation (`R-RSY-1`).
  Done when: `ResyncTest` covers a federated user with and without a row; `FederatedUsersIT` step 9 passes.

- [x] **T-85 Shared LDAP directory and `LdapIT`.**
  The OpenLDAP image built from `alpine.image`, its start in parallel with the other containers, the administrator password in `Secrets`, the seed LDIF generated at runtime, `realm-ldap.json` with the realm `switchyard-ldap` and its two components imported by `BLUE`, and `LdapIT` with both components (`D-120`, `A-48`, `A-51`).
  Done when: `LdapIT` passes both parts of `D-120`, including the first-login order on 26.6.4 and 26.8.2; the full verify's runtime is reported with the directory.

- [x] **T-86 LDAP in the sandbox.**
  The sandbox starts the directory and the realm `switchyard-ldap` with one directory user, and writes the LDAP entries to `sandbox.env` (`R-SBX-12`, `D-121`).
  Done when: `SandboxIT` checks the LDAP entries in `sandbox.env` and a login of the directory user on `BLUE`.

- [x] **T-87 Verifiable credentials.**
  `VerifiableCredentials` with its reflection resolved at startup, the snapshot fields in `UserUpsert` and `FederatedUserUpsert`, the capture of the verifiable credential writes in both wrappers, including the removal by issued credential ID, the apply through the entity manager with the cache invalidation, the expired issued credentials, the missing client scope, and the `WARN` on a target without them; the realm resource's verifiable credential writes and the client scope that `VerifiableCredentialsIT` creates; `VerifiableCredentialsIT` in the `extended` profile (`R-SPI-68` … `R-SPI-70`, `R-APL-26`, `R-APL-27`, `D-113`, `D-119`).
  Done when: `FederatedUsersIT` step 7's second half passes; `VerifiableCredentialsIT` covers capture and apply both ways, removal by an administrator and by issued credential ID, an expired issued credential and a missing client scope; `./mvnw -B verify -Pextended` is green.

## Phase C: race guard

- [x] **T-88 Lock on the federated user row.**
  `Guard.lock` locks the `FederatedUser` rows after the `USER_ENTITY` rows, both in ID order and without waiting, and `Guard.realms` reads either table (`R-SPI-28`, `D-116`).
  Done when: `GuardTest` covers both groups and a held `FederatedUser` row that fails the lock; `GuardIT` covers a user without import.

## Phase D: fewer capture paths

- [x] **T-89 Capture check.**
  The hidden option `capture-check`, the `ERROR` line with the marker for each target of a user, admin or pre-removal event that no wrapper captured, the allow list with reasons, the option set in the environment, and the scan of the container logs in `SharedEnvironment` after each class (`R-SPI-65`, `D-117`).
  Done when: a test-only write through an unwrapped path makes the scan fail; the full verify and `./mvnw -B verify -Pextended` are green with the check on.

- [x] **T-90 Removal of the other user capture paths.**
  The user parts of `CaptureContext.record(Event)`, `record(AdminEvent)`, `record(ProviderEvent)` and `invalidated()`, the refresh capture, the `cluster` package with its provider factory, and the check of T-89 (`R-SPI-1`, `R-SPI-17` … `R-SPI-20`, `R-SPI-22`, `R-SPI-37`, `R-SPI-38`, `R-SPI-42`).
  Done when: `FederatedUsersIT` step 6 passes; `CaptureIT`, `FullFidelityIT` and `CompletenessIT` pass without the old paths; `./mvnw -B verify -Pextended` is green.

## Phase E: encryption

- [x] **T-91 Key, key ID and cipher.**
  The option `encryption-key` in `SwitchyardConfig` with its `ERROR` line and the unconfigured SPI, the key ID of `D-108`, and `ItemCipher` with `AssociatedData` (`R-SPI-67`, `R-CFG-3`, `R-CFG-4`, `R-CFG-8`, `D-108`).
  Done when: `SwitchyardConfigTest` covers a missing, malformed and short key; `ItemCipherTest` covers the round trip, a tampered body, nonce, clear field or authenticated data, another key, the key ID, and no key in messages.

- [x] **T-92 Encrypted items end to end.**
  `SwitchyardItem` with `ClearFields` and the `keyId` in the header with a new `SCHEMA_VERSION`; the SPI encrypts on send and decrypts every item before the apply, with the comparison of `D-107` and the rejection of `R-APL-23`; the proxy reads only types and clear fields; `Secrets` and the environment give both clusters the same key, and the sandbox writes it to `dev/.generated/` (`R-WIRE-1`, `R-WIRE-16`, `R-SPI-66`, `R-APL-22`, `R-APL-23`, `R-PRX-41`, `R-SBX-11`, `D-106`, `D-107`).
  Done when: `WireContractTest` covers `ClearFields.of` per type and `AssociatedData` independent of JSON field order and of the batch ID, source, time and position; `InMemoryEventStoreTest` covers supersede, drop and echo with opaque bodies; `FederatedUsersIT` steps 10 and 11 pass; `SandboxIT` checks the key file.

## Phase F: documentation and closing

- [x] **T-93 Documentation.**
  `docs/operations.md` (`R-DOC-6`), `docs/architecture.md`, `docs/sandbox.md` and `docs/threat-model.md` as the plan describes, the known limitations (`L-24`, `L-8` and `L-18` resolved for users without import, `L-21` and `L-15` narrowed), and `KF-15` checked against the code.
  Done when: the user has reviewed it.

- [ ] **T-94 Close the milestone.**
  As T-77: check the requirement → test mapping, remove redundant tests, run `./mvnw -B verify -Pextended`, report the duration of both builds, set the statuses to implemented, and update `docs/prfaq.md` and `AGENTS.md` where needed.
  Done when: the user has reviewed the milestone.
