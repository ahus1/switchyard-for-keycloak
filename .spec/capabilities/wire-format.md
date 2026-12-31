# Wire format

Status: living; moved from the specs 001 to 006 (`D-278`), with the changes of 031, 040 and 041.

This is the current contract of what travels between the Switchyard extension and the proxy, and between the proxy and the target clusters: the batch's envelope, its item types and their fields, the encryption of each item's body, and how readers treat fields and types they do not know.
Its code home is `switchyard-common`, the module of records that both the extension and the proxy use.
It collects the wire requirements (`R-WIRE-*`) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [040](../specs/040-final-endings/spec.md) and [041](../specs/041-final-endings-follow-ups/spec.md), as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-WIRE-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.
Since [027](../specs/027-proxy-high-availability/spec.md), references below to the proxy's queue, ingestion, delivery and batch handling mean the controller; public proxies route traffic separately.

## Goal

The extension on one cluster and the extension on the other agree on one format for the changes they replicate, and the proxy between them can queue, order, hold and deliver those changes without reading the replicated user data.
A reader handles a field it does not know without failing, and a type it does not know without applying half a batch.
The format names the Keycloak version that captured each batch, so the target can convert between versions where they differ.

Personas: the [Keycloak maintainer](../personas.md#keycloak-maintainer) and the [contributor without the history](../personas.md#contributor-without-the-history), who add an item type or a field; the [security reviewer](../personas.md#security-reviewer), who checks what the proxy can read.

## Scope

In scope: the records of `switchyard-common` that make up a batch, the envelope's fields, the item types with the fields each one carries, the clear fields and the encrypted body of an item with its authenticated data, the capture record and capture report, the answers and messages of the final endings (refusals, lists of attempts and releases), the header with the Keycloak version, the handling of unknown fields and types, and the dependency boundary of `switchyard-common`.

Out of scope:

- The content of a `USER_UPSERT` and a `SESSION_SYNC` and when the extension captures each item, which belong to the capture (`R-SPI-*`).
- How the extension encrypts and decrypts the bodies and derives the key's ID (`R-SPI-66`, `R-SPI-67`, `R-APL-22`, `R-APL-23`), and how the target applies each item (`R-APL-*`), which belong to the capture and the apply.
- The ingestion endpoint and its answers (`R-ING-*`), the proxy's use of the clear fields (`R-PRX-41`), the queue and the delivery (`R-DLV-*`), and the resync request (`R-RSY-*`), which belong to the proxy and the resync.
- The header `Switchyard-Version` and the status that reports both versions (`R-STA-6`, `R-STA-9`), and the headers `Switchyard-Apply-By` (`D-265`), `Switchyard-Accept-By` (`R-SPI-111`) and `Switchyard-Queue-Id` (`R-SPI-115`).
- Other records of `switchyard-common`, such as `IngestResponse`, `BatchSummary`, `ResyncRequest` and `NodeReport`, whose requirements belong to the capabilities that use them.

## Requirements

### Envelope

- **R-WIRE-1** (restated, 031) THE SYSTEM SHALL represent a batch as an envelope with `schemaVersion`, `batchId` (UUID), `sourceCluster` (`BLUE` or `GREEN`), `sourceVersion`, `keyId` (the ID of the key that encrypted its items' bodies, `R-SPI-66`), `realm` (realm name), `createdAt` (epoch milliseconds), the mandatory `recordingEpoch` of `R-WIRE-17`, `userIds`, `sessionIds`, `singleUseKeys`, where an absent list means none, and an ordered list `items` (`C-6`, `C-8`, `CA-9`, `D-65`, `D-70`, `D-97`).
  `sourceVersion` is the full Keycloak version of the source node, as Keycloak reports it, including the patch version; `userIds` are the IDs of all users its items name, `sessionIds` the IDs of all sessions its items touch, and `singleUseKeys` the single-use key hashes of all single-use records and revoked token IDs its items touch.
  An envelope without `sourceVersion` is malformed (`R-ING-4`).
  Why: every batch carries the version of the cluster that captured it, such as `26.6.4` from Keycloak's `Version.VERSION`, so the extension that applies it can decide on conversions between versions, like the one for single-use objects; the header of `R-WIRE-6` stays for the proxy's status (`D-65`).
  Rejected: the proxy forwards the header on delivery, which ties the version to the transport instead of the batch, and is lost for a batch that a later JDBC queue stores.
  The envelope also carries an `attemptId`, new for each attempt to send the same work, which outcomes, receipts and the lists of `R-APL-42` match (`R-SPI-90`, `R-WIRE-19`); version 5 of the contract (`SCHEMA_VERSION`) carries both fields.
- **R-WIRE-17** (restated, 040) WHEN creating a replication batch, THE SYSTEM SHALL carry the originating recording epoch as `recordingEpoch` in the envelope on both routes and all supported Keycloak versions.
  Resyncs use the epoch of the resync request; retries, outbox replays and spill read-back retain the original epoch even if the batch ID changes.
  (The 031 text also named the controller's echoes, which 040 withdrew with `R-PRX-27`.)
  Work from different epochs must never be combined or relabelled for a later cycle.
- **R-WIRE-8** (withdrawn, 031) The envelope carries no `resync` flag, which served `R-RSY-3` only; the wire contract's version 4 dropped it.
- **R-WIRE-11** THE SYSTEM SHALL carry an `unguarded` flag in the envelope, where an absent flag means a guarded batch or a batch of Milestone 1 or 2a.
- **R-WIRE-6** THE SPI SHALL send its Keycloak version in the header `Switchyard-Keycloak-Version` on every ingestion request and on every authenticated apply response.

### Items

- **R-WIRE-2** THE SYSTEM SHALL represent each item with a `type` discriminator of `USER_UPSERT`, `FEDERATED_USER_UPSERT`, `USER_DELETE`, `USER_LOGOUT`, `USER_SESSIONS`, `SESSION_SYNC`, `SESSION_LOGOUT`, `GRANT_REVOKE`, `SINGLE_USE_PUT`, `SINGLE_USE_REMOVE`, `TOKEN_REVOKE`, `STORED_EVENT` or `STORED_ADMIN_EVENT`, its clear fields and an encrypted body (`R-WIRE-16`).
  Since 031 the extension records no `USER_LOGOUT` and no `GRANT_REVOKE`: a sign-out of all of a user's sessions seals a `SESSION_LOGOUT` per session, and a revoked consent is a change of its user; both types stay in the contract, and the target still applies them.
- **R-WIRE-7** THE SYSTEM SHALL carry an `offline` flag in `SESSION_SYNC` and `SESSION_LOGOUT`, where an absent flag means an online session, so Milestone 1 batches keep their meaning (`C-6`).
- **R-WIRE-9** THE SYSTEM SHALL carry in a `USER_SESSIONS` item the user ID and the IDs of all the user's online sessions and of all the user's offline sessions on the source (`D-28`).
- **R-WIRE-10** THE SYSTEM SHALL carry in a `SINGLE_USE_PUT` the record's key, its expiry time in epoch milliseconds, which is absent for a write with `replace` because Keycloak keeps the record's lifespan without exposing it, and its notes, in a `SINGLE_USE_REMOVE` the record's key, and in a `TOKEN_REVOKE` the revoked token's ID and its expiry time in epoch milliseconds.
  Why: Keycloak does not expose the lifespan, and the only caller of `replace`, the device flow, replaces a record that an earlier `put` created; the target applies such an item with `replace`, which keeps the lifespan of its replicated copy, and skips it if it has no record (`R-APL-17`, `D-42`).
- **R-WIRE-13** THE SYSTEM SHALL carry in a `STORED_EVENT` the event's ID, time, type as its name, realm ID, client ID, user ID, session ID, IP address, error and details, as the source wrote them to its event store.
- **R-WIRE-14** THE SYSTEM SHALL carry in a `STORED_ADMIN_EVENT` the event's ID, time, realm ID, authentication details (realm ID, client ID, user ID and IP address), operation type, resource type, resource path, error and details, and its representation only if the source stored it.
  Why for both: each carries the event as a nested object with the field names of Keycloak's `EventRepresentation` and `AdminEventRepresentation`, and answers `null` to `SwitchyardPayload.userId()`, so the envelope's `userIds` and `sessionIds` stay free of the event's user and session without a special case (`R-SPI-55`); types travel as strings, so a batch from a newer source parses and the apply decides on an unknown type (`R-APL-21`); a flat record would collide with the item's `type` discriminator and make `userId()` the event's user, and the representation's names are the ones administrators know from the admin API (`D-88`).
  Rejected: flat records with renamed fields, such as `eventType` and `eventUserId`; Keycloak's representation classes themselves, a Keycloak dependency in `switchyard-common` (`C-1`).
- **R-WIRE-18** (031) WHEN sending a protected item, THE SYSTEM SHALL carry its immutable obligation ID on both routes, bound to the item by authenticated data.
  Preserve the ID across retries, snapshot re-reads, spill, queue replacement and rebatching, even when the batch or attempt ID changes.
  A later change to the same key gets a different ID.
  The item carries it as `obligationId`, next to the `groupId` of the source transaction that recorded it (`R-APL-33`), and both are bound (`R-WIRE-16`).
- **R-WIRE-15** THE SYSTEM SHALL carry in a `FEDERATED_USER_UPSERT` the user ID, its federation link, the not-before time, the attributes that federated storage holds, the required actions, the stored credentials in the user's order, the identity provider links, the directly assigned realm and client roles, the group memberships, the consents and the verifiable credentials (`R-SPI-68`), each in the form of `R-SPI-6`, and no username, email or other field that the federation provider supplies.

### Encrypted items

- **R-WIRE-16** (restated, 040) THE SYSTEM SHALL carry each item as its `type`, its clear fields, its `obligationId` and `groupId` (`R-WIRE-18`), a `nonce` and a `body`, where `body` is all of the item's fields, its clear fields included, encrypted with AES-256-GCM, and the authenticated data is the batch's `schemaVersion`, `keyId`, `realm`, `sourceVersion` and `recordingEpoch` with the item's `type`, `obligationId`, `groupId` and clear fields (`D-106`, `D-107`), so changing the envelope's epoch invalidates the item.
  The authenticated data leaves out the batch's `batchId`, `attemptId`, `sourceCluster` and `createdAt` and the item's position, because the source sends the same items again in new batches and attempts (`R-SPI-90`, `R-SPI-122`), and the proxy is trusted to order, hold, spill and replay them (`C-8`).
  The clear fields are those the proxy needs to report and log each batch it rejects or fails (`BatchSummary`): the user ID; for a `SESSION_SYNC` and a `SESSION_LOGOUT`, the session ID, the offline flag and, for a `SESSION_SYNC`, the client IDs of its client sessions; for a `GRANT_REVOKE`, which the extension no longer records (`R-WIRE-2`), the client ID; for single-use records, the key's hash and the expiry; for a `TOKEN_REVOKE`, the token ID and the expiry; for stored events, the event's ID, its type or operation type, and its time.
  Why the item's shape: the wire item is `SwitchyardItem(type, clear fields, nonce, body)` with the clear fields as one flat record of nullable fields (`userId`, `sessionId`, `offline`, `clientIds`, `clientId`, `keyHash`, `expiry`, `tokenId`, `eventId`, `eventType`, `time`); the typed payloads stay in `switchyard-common` for the extension only, and `AssociatedData.of` builds the authenticated data from typed values, length-prefixed UTF-8 in a fixed order after the label `switchyard-item-1`, so the proxy's serialization of the JSON does not change it; the proxy handles items by type and clear fields only (`R-PRX-41`), a type it cannot read cannot leak, and the bound fields keep it from moving an item to another realm, user or session (`D-106`).
  (The 031 text named the controller's dropping and echoing of items (`R-PRX-24`, `R-PRX-25`, `R-PRX-27`) as why the proxy rebuilds batches; 040 withdrew them, and the controller now stores, orders and delivers each batch as its source sent it.)
  Rejected: a per-item origin of source batch ID, cluster and position in the authenticated data, which binds an item only to a batch the proxy can replay anyway; typed payloads in the proxy with an encrypted field, which puts the body's types in the proxy's model.
  Revisit: if the source stops sending items again under new batch IDs, for example with the JDBC queue (`C-12`).
  Why the whole payload in the body: one serializer, no merging of JSON objects, and the extension's comparison of the decrypted fields with the received clear fields (`R-APL-23`) catches a mistake in `ClearFields.of` as well as tampering; the repeated fields are a few short strings (`D-107`).
  Rejected: a body without the clear fields, merged back after decrypting by a per-type list of field names that must stay in step with the records.
  Revisit: if the repeated fields grow notably, for example with the client IDs of large sessions.
  Why bytes: the nonce and body are `byte[]` in `SwitchyardItem` and base64 only in JSON, so the proxy queues the ciphertext as bytes, and ingestion rejects a nonce or body that is not base64 as a malformed batch; the body is not compressed (`D-123`).
  Base64 text costs a third more memory per queued item, and Jackson converts at the edges without a change to the format; compressing before encrypting would leak through the ciphertext's length whether attacker-chosen user attributes match secrets next to them, to exactly the holder of the proxy the encryption protects against (CRIME-style), for a small gain; leaving out the clear fields saves about 7% of the body but needs the extension to strip and rebuild JSON properties, where a derived clear field could silently fill a field that was null.
  Rejected: base64 strings in the proxy; compression before encryption; a body without the clear fields.
  Revisit: when queue memory becomes a constraint that the queue sizing in the operations guide cannot meet.

### Final endings

- **R-WIRE-19** (040) THE SYSTEM SHALL carry an attempt ID with every send; carry the refused updates and the items that refuse them, which a `CROSSING_CHANGE` names, in the answer of the direct route and in the outcome `returned`; carry the list of `R-APL-42` in the confirmation and in the answer to a copy, on both routes; carry the obligation IDs, source, realm and epoch in a release; and raise the `schemaVersion`.
  The records are `CrossingChange` with the refused obligation, the target's obligations or the confirmed item that refuse it and the reason `end`, `serving` or `listed` (`R-APL-40`, `R-APL-41`, `R-APL-43`), in the `409` body `{"error":"CROSSING_CHANGE","changes":[...]}` and in `ObligationOutcomes.Failure.crossing`; `ApplyAnswer` with, per applied item, the target's listed attempts and their obligations, in the apply's `200` body and in `ObligationOutcomes.Attempt.listed`; and `Release` with at most 100 obligation IDs (`R-SPI-125`, `D-391`); `SCHEMA_VERSION` is 5, without compatibility for version 4, as no recording epoch mixes versions (`D-70`).
  Why the apply answers `200` with a body for success instead of `204`: the list of `R-APL-42` needs a body, and the source needs it in every answer to a copy, which gets the list stored with its receipt (`D-389`).
  Rejected: a header with the list, which is bounded in size.

### Missing references and admission

- **R-WIRE-20** (041) THE SYSTEM SHALL carry the code `missing_reference` with the kind and name of the missing object and the item that names it, in the answer of an apply and in the outcome the controller reports, and raise the `schemaVersion`.
  The records are `MissingReference` with the kind, such as `REALM_ROLE`, `CLIENT` or `USER`, and the name, in the `409` body `{"error":"missing_reference","item":...,"kind":...,"name":...}` (`MissingReference.Refusal`) and in `ObligationOutcomes.Failure.missing` (`R-APL-7`, `R-DLV-35`).
- **R-WIRE-21** (041) THE controller SHALL say in each call of outcomes to a source (`R-APL-37`) whether its queue for the source's peer accepts batches (`R-DLV-36`), even in a call whose outcomes are all negative, and SHALL answer the check of `R-PRX-167` with the same flag and whether the peer is ready.
  Why: it lets the node that receives the call check at once (`R-SPI-128`) when the controller accepts again; `schemaVersion` rises once for 041, with `R-WIRE-20`.
  The flag is `ObligationOutcomes.accepting`, and the check answers `Admission` with `accepting` and `peerReady`; `SwitchyardBatch.SCHEMA_VERSION` rose from 5 to 6, without compatibility for version 5 (`D-70`).

### Readers

- **R-WIRE-3** WHEN a reader deserializes an envelope or item that contains unknown fields, THE SYSTEM SHALL ignore those fields.
- **R-WIRE-4** WHEN a reader deserializes an item whose `type` is unknown, THE SYSTEM SHALL reject the whole batch as not applicable.
  Since the bodies are encrypted (`R-WIRE-16`), the proxy does not read them: an item with a well-formed but unknown type passes the proxy, and the target's extension rejects the batch as not applicable; ingestion rejects an item without a `type` as malformed.

### Capture state

- **R-WIRE-12** (restated, 031) THE SYSTEM SHALL represent a capture record as the capture state (`SLEEPING` or `RECORDING`), its route (`proxy` or `direct`), the time it was stored, the committed generation and destination even while sleeping, and the recording epoch and clone-ready marker when present, and a capture report as the reporting cluster's name, its capture record, how long ago the record was stored, and the cluster's capture refresh interval.
  The record also carries whether the clone was verified, the active source and the drain's phase, origin and deadline (`R-CAP-26`, `R-CAP-30`), and the report the outbox's summary and the node's protection capability (`R-CAP-5`, `R-SPI-93`).
  A record without a route SHALL use `proxy`, so a record from before the direct route was added remains readable (`D-304`).

### Module

- **R-WIRE-5** THE SYSTEM SHALL keep `switchyard-common` free of runtime dependencies other than the JDK (`C-1`), verified by the build.
  Why: the Maven Enforcer's `bannedDependencies` rule in `switchyard-common` bans everything except `com.fasterxml.jackson.core:jackson-annotations` in `provided` scope and test-scoped dependencies; a build failure catches a forbidden dependency at once, transitive ones included, and needs no extra tool or test code (`D-4`).
  Rejected: a review rule, which relies on people noticing.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-19` `UserUpsert.credentials` carries all stored credentials in the user's order and replaces the Milestone 1 field `password`, which is removed together with `PasswordCredential`.
  Why: a password is one credential among others, and a separate field would need rules for which of the two wins; Milestone 1 was never released, so no queued batch carries the old field.
- `D-51` The wire names a pushed authorization request by `par:<key>`; the capture strips the realm segment that Keycloak 26.8.2 adds, and the apply adds it where the target's `ParEndpoint` has `buildCacheKey`.
  Why: the record must be found on either version, and detecting the method also covers a backport.
  Rejected: a limitation for a pushed authorization request across versions.
- `D-70` While Milestone 2 runs, the wire format has no backward compatibility: the extension and the proxy always come from the same build, so a new field like `sourceVersion` (`D-65`) is mandatory, and a batch without it is malformed; the source version is therefore never unknown (`A-39`).
  The plans of 004 and 006 raised `SCHEMA_VERSION` with the new header fields, so an extension and a proxy from different builds fail loudly at ingestion instead of passing a batch that lacks a field.
  Why: compatibility code for releases nobody runs costs tests and keeps dead paths.
  Rejected: optional fields with a fallback for older senders.
  Revisit: with the first release that operators run, at the latest with Milestone 3; since 008, the proxy reports a mismatch of the Switchyard versions of the extension and the proxy, and since 009 refuses it (`D-168`).
- `D-97` Each item's body is encrypted end to end with AES-256-GCM; the batch's header and each item's type and clear fields stay in the clear as authenticated data, and hold everything the proxy needs without the body: to order and hold items, and to log each batch it rejects or fails (`BatchSummary`).
  Amended in 031, as the resync request that the log named is withdrawn with `R-DLV-9` and the source's outbox keeps the batch instead (caught by the T-440 fold); amended in 040, as the controller no longer drops items (`R-PRX-24`, `R-PRX-25` withdrawn).
  The key is a configured secret of the extension, the same on both clusters, never stored in the database and never given to the proxy; the key ID in the header shows a mismatch as rejected batches; the operator rotates it while Switchyard sleeps with empty queues, so no batch needs the old key and there is no option for a previous key, as for the shared secret (`L-15`).
  Why: user decision; the key stays out of the database, its dumps, backups and clones, so database access alone no longer reveals the replicated credential material; the operator manages it like the shared secret, from the same secret store; no code generates, stores or exchanges it; the proxy never holds it, which is the point of end-to-end encryption.
  Rejected: a key that the first node generates when the database has none, stored in the database and carried to the other cluster by the clone, which needs no secret to distribute, but dumps and backups carry the key.
  Revisit: when Keycloak offers a key store shared across clusters, or operators find the restart for a rotation too costly.
  Narrows `L-15`, `TM-1` and `TM-2`.

## Assumptions

- **A-7** The project may become an official Keycloak project, so it uses the Maven group ID `org.keycloak.switchyard` and the Java base package `org.keycloak.switchyard` (`D-2`).
  It holds for all modules; the project's name is Switchyard for Keycloak where readers first meet it (`D-252`).
- **A-39** While Milestone 2 runs, the SPI and the proxy come from the same build, so the wire contract changes without backward compatibility (`D-70`).

## Verification

| Requirements | Verified by |
|---|---|
| `R-WIRE-1` … `R-WIRE-4`, `R-WIRE-7`, `R-WIRE-9` … `R-WIRE-19` | `WireContractTest` (common, unit: round trip of every item type and field, of `SwitchyardItem` and of `FederatedUserUpsert`; absent fields and flags keep their meaning; unknown fields ignored; an unknown type fails the body; stored events with unknown types as strings and `userId()` `null`; the capture report; `ClearFields.of` per type; `AssociatedData` independent of the JSON's field order and of the batch ID, source, time and position; round trips of `CrossingChange`, `ApplyAnswer`, `Release` and the outcomes' refusals and lists) |
| `R-WIRE-12` route | `CaptureSwitchTest` checks the stored route and the default for an older record. |
| `R-WIRE-12`, `R-WIRE-16` … `R-WIRE-18` | `WireContractTest`, `ReceiptGateTest`, `WriterBoundaryIT`, `ApplyIT`, `IngestionTest`, `ApplyResourceTest`, `DirectRouteIT`, `SwitchRecoveryIT` |
| `R-WIRE-19` | `WireContractTest`; `CrossingRefusalTest` and `SettleTest` for the `409` and `200` bodies; `GroupDispatchTest`, `DeliveryTest` and `OutcomeLedgerTest` for the outcome `returned` and the lists on both routes; `ReleaseTest` and `ReleaseRouteTest` for the release |
| `R-WIRE-20`, `R-WIRE-21` | `WireContractTest` (the `409` body and the outcome with the missing object, the flag and `Admission`); `ApplyIT` (the `409` with kind and name); `OutcomeCallbacksTest` (the flag in each call of outcomes), `ManagementRoutesTest` (the check's answer) |
| `R-WIRE-5` | The Enforcer rule, checked by `./mvnw verify` |
| `R-WIRE-6` | `OperatingIT`: the status names both clusters' versions, `BLUE` reported on ingestion and `GREEN` on its apply responses |

## History

- [001](../specs/001-walking-skeleton/spec.md) defined the envelope, the first three item types, the readers and the version header (`R-WIRE-1` to `R-WIRE-6`), with `D-4`; its [plan](../specs/001-walking-skeleton/plan.md#switchyard-common) has the records and the Jackson mapping.
- [002](../specs/002-single-upgrade/spec.md) added `sessionIds`, the removals, `USER_SESSIONS` and the flags `offline` and `resync` (`R-WIRE-7` to `R-WIRE-9`), and restated `R-WIRE-1` and `R-WIRE-2`, with `D-19`.
- [003](../specs/003-multi-node/spec.md) added `singleUseKeys`, the single-use items, `TOKEN_REVOKE` and the flag `unguarded` (`R-WIRE-10`, `R-WIRE-11`), and restated `R-WIRE-1` and `R-WIRE-2`, with `D-42` and `D-51`.
- [004](../specs/004-operating/spec.md) added `sourceVersion` and the capture record and report (`R-WIRE-12`), and restated `R-WIRE-1`, with `D-65` and `D-70`.
- [005](../specs/005-completeness/spec.md) added the stored events (`R-WIRE-13`, `R-WIRE-14`) and restated `R-WIRE-2`, with `D-88`.
- [006](../specs/006-federated-users/spec.md) added `FEDERATED_USER_UPSERT` and the encrypted items (`R-WIRE-15`, `R-WIRE-16`), and restated `R-WIRE-1` and `R-WIRE-2`, with `D-97`, `D-106`, `D-107` and `D-123`.
- [026](../specs/026-durable-replication/spec.md) added the direct route to the capture record (`D-304`); the capability now states the field and the default for older records.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the recording epoch and the obligation ID (`R-WIRE-17`, `R-WIRE-18`), restated `R-WIRE-1`, `R-WIRE-12` and `R-WIRE-16`, and withdrew `R-WIRE-8`, with version 4 of the contract; the fold also amended `D-97`, which still named the withdrawn `R-DLV-9`.
- [040](../specs/040-final-endings/spec.md) added the refusals, lists of attempts and releases (`R-WIRE-19`) with version 5 of the contract and the apply's answer `200` with a body (`D-389`), and restated `R-WIRE-17` and `R-WIRE-16` without the controller's echoes and dropping; the fold also noted on `R-WIRE-2` that the extension records no `USER_LOGOUT` and no `GRANT_REVOKE` since 031, and amended `D-97`.
- [041](../specs/041-final-endings-follow-ups/spec.md) added the missing references and the flag of the queue's admission (`R-WIRE-20`, `R-WIRE-21`) with version 6 of the contract.
- A change to the wire format adds its requirements to its own spec as a delta against this file, and the feature's last task folds it in here.
