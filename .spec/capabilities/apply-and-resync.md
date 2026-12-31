# Apply and resync

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of how the Switchyard extension applies a batch that the proxy delivers to the target cluster, and how a resync brings the target level with the source again: the apply endpoint, the apply of each item type, the check of encrypted items, the guard against loops, the check of the recording epoch, the receipts of applied items, the refusal of crossing updates, the settling of the target's own replaced obligations, the release of receipts, the source's endpoint for the controller's outcomes, the administrator's resync and the administrator's calls on the outbox.
It collects the requirements `R-APL-*` and `R-RSY-*` of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md), [030](../specs/030-event-type-compatibility/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [040](../specs/040-final-endings/spec.md) and [041](../specs/041-final-endings-follow-ups/spec.md), and the requirements `R-SPI-*` of those specs that concern applying, as they hold now.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-APL-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.
Since [027](../specs/027-proxy-high-availability/spec.md), references below to the proxy's queue, delivery, status and resync mean the controller; public proxies route traffic separately.

The code lives in `switchyard-spi`, in the packages `org.keycloak.switchyard.spi.apply` (the apply endpoint `ApplyResource` with the endpoint for releases, `BatchApplier`, the receipts and their lists in `ReceiptGate`, the refusal of crossing updates `CrossingRefusals`, the settling of replaced obligations `Settling`, the endpoint for the controller's outcomes `OutcomeResource`, and one writer per kind of data), `org.keycloak.switchyard.spi.resync` (the administrator's endpoints `ResyncResource` and `OutboxResource`), `org.keycloak.switchyard.spi.capture` (`Resync`, which reads the current state that an administrator's resync records in the outbox), and `org.keycloak.switchyard.spi.outbox` with `StoreOutboxAdministration` of `org.keycloak.switchyard.spi.store` (the administrator's calls on the outbox), and `KeyStripes`, `ReleaseStore` and `Serving` of `org.keycloak.switchyard.spi.store` (the stripes of single-use keys, the releases and the serving cluster) ([code map](../../docs/development/code-map.md)).

## Goal

The target cluster ends in the state of the source for every user, session, single-use record, revoked token and stored event that a batch carries, however often the batch arrives, without calling a user federation, sending back-channel logouts or sending the batch back (`C-6`, `C-7`).
A batch that the target cannot apply as a whole changes nothing and names why.
A batch is applied only within the recording epoch of both clusters and at most once per obligation, and the source retires an obligation only once the other cluster confirms it or a change that replaces it settles it.
The source's outbox keeps every change until it is confirmed, and an administrator's resync records the current state of the named users, sessions, revoked tokens and stored events in the outbox again, so both clusters converge without a new copy of the database.

Personas: the [on-call SRE](../personas.md#on-call-sre), who runs a resync or requeues the outbox's dead letters, the [administrator](../personas.md#administrator-new-to-switchyard), who reads a rejected batch's reason in the status, and the [security reviewer](../personas.md#security-reviewer), who checks that the target applies only items sealed with the configured key.

## Scope

In scope: the extension's apply endpoint and its answers, the apply of each item type, the decryption and check of items before the apply, the guard that keeps an apply from being captured again, the check of the recording epoch, the receipts of applied items and the endpoint for the controller's outcomes, the refusal of crossing updates, the settling of replaced obligations, the lists of attempts in a confirmation and the releases of receipts, the administrator's resync endpoint and the resync into the outbox; the answer to a model exception and the administrator's calls on the outbox.

Out of scope:

- Recording a change on the source and dispatching its batch, including the race guard of the capture and the outbox that keeps an obligation until it is confirmed (the capture capability, `R-SPI-*`, `R-CAP-*`).
- The batch's format, its envelope and the encryption of items (the wire format, `R-WIRE-*`, `R-SPI-66`, `R-SPI-67`).
- The proxy's queue, its order of delivery and the apply's fence with `Switchyard-Apply-By` (`R-DLV-*`, `R-DLV-18`); its decision `D-265` is listed below, as it shapes how the apply runs.
- The initial copy of the source's database that starts the target (`A-11`).
- The metrics of the apply, such as `switchyard_apply_skipped_events_total` (the [observability](observability.md) capability, `R-MET-8`).

## Requirements

### The apply endpoint

- **R-APL-1** (restated, 040) WHEN the SPI receives `POST /realms/{realm}/switchyard/apply` with a valid secret, THE SPI SHALL require `R-APL-36` in addition to authentication before applying the batch, apply all items of the batch in order within one transaction, with `MIRROR_INBOUND_APPLY` set on the `KeycloakSession`, and respond `200` with the lists of `R-APL-42` (`D-389`).
  (Restated in the 040 fold; the 031 text responded `204`.)
- **R-APL-36** (031) WHEN receiving a batch on either route, THE target SPI SHALL independently check `recordingEpoch` against its own authorized recording cycle and reject the entire batch without applying any item or confirming success if the epoch is absent, mismatched or no longer active.
  A matching epoch does not replace the clone-ready check.
  Why: the apply admits a protected batch only with the strict wire contract, another source and `Switchyard-Apply-By`, and answers `400` with `invalid_batch` otherwise, and `409` with `epoch_not_active` for a batch outside the local epoch or before its clone-ready marker (`D-370`).
  An apply locks its stripes without waiting and retries the whole transaction through the guard until its apply deadline, as the capture's lock waits do (`D-265`), and a concurrent receipt insert retries the same way; a wake or sleep locks the state row, then every stripe in order, and an apply never locks the state row, so the two cannot deadlock.
  A refusal while sleeping or in another epoch is retryable, as the controller's retry budget and purge bound it, while a malformed batch is not; a relabelled item fails authenticated decryption with `422`.
  Rejected: waiting on the stripe lock, which holds a database connection for as long as a sleep takes; an optional deadline, which would leave an apply without a bound on its retries.
  Revisit: if contention on the stripes shows in the apply latency, or a supported database reads a stale state row under its stripe lock, as MySQL's repeatable read might.
- **R-APL-45** (041) WHEN applying a batch with a single-use key, THE target SPI SHALL check the batch's deadline (`Switchyard-Apply-By`, `R-DLV-18`) again after it locked the stripes of its single-use keys and before it writes the receipt, and refuse the batch as late, as the first check does.
  Why: the first check runs after the locks of the batch's users and sessions, but before the lock of a single-use key's stripe, so a thread that stalls between them for longer than the clock margin can apply after a later batch of the same key (`L-43`); with the check after the last lock, a copy that passes it holds every lock it needs until it commits, as `A-103` assumes.
  Rejected: taking the stripes before the first check, which holds the stripes while the batch waits for the locks of its users and sessions, and keeps a later batch of the key waiting behind locks it does not need.
  Rejected: dropping the stripe lock (review question): Keycloak updates single-use records in place, `replace` when a user approves or denies a device or CIBA request (`DeviceGrantType`) and a `put` over the rotation record of an OID4VCI refresh token with its use count (`OID4VCIRefreshTokenProvider`), so two puts of one key need an order; and even a key that is only put and removed, such as an authorization code issued on one cluster and redeemed on the other, needs the lock, as an apply of its put that checked for an unconfirmed local removal before that removal committed would bring the redeemed code back (`R-APL-40`), verified on Keycloak 26.8.4.
  `ApplyResource.admitAfterLocks` takes the stripe lock, checks the deadline again and then admits the receipt, and answers a late batch `503` with `apply_too_late`, as the first check does.
- **R-APL-2** IF the secret is missing or wrong, or the SPI has no secret configured, THEN THE SPI SHALL respond `401` and change nothing.
- **R-APL-18** WHEN the SPI applies a batch, THE SPI SHALL pass its `sourceVersion` to every conversion between Keycloak versions, and IF the batch has no `sourceVersion`, THEN THE SPI SHALL reject it as malformed and change nothing.
- **R-APL-7** (restated, 002, 041) IF an item names a realm that does not exist on the target, or a `USER_UPSERT` username or email belongs to a different user ID, THEN THE SPI SHALL roll back the whole batch and respond with a not-applicable rejection that names the item and the reference; IF an item names a user, a realm or client role, a client, a group, an organization or one of its groups, a user federation provider, an identity provider or a client scope that does not exist on the target, THEN THE SPI SHALL roll back the whole batch and respond `409` with the code `missing_reference`, the item, and the kind and name of the missing object.
  Why a user too: a session or a partial update of a user whose creation waits for its own missing reference would otherwise become a dead letter at once, while the creation applies later (`R-SPI-127`, user decision); why every structural kind: an edit on both clusters is made on one first for each kind alike.
  Why `409` with a body (`D-396`): a missing reference is a `MissingReferenceException`, a subtype of `NotApplicableException` with the kind and name, as the writers already throw at each missing object, and the controller already reads the body of a `409`, which tells `missing_reference` from `CROSSING_CHANGE`.
  Rejected: a status code of its own, such as `424`, which proxies in front of Keycloak may not pass through unchanged.
  A user that does not exist on the target, named by a session or by a user item without a username, is a missing user, and the apply logs a missing reference at `INFO`, rate-limited per kind.
  A realm that exists on one cluster only is not supported, as both clusters start as clones and the freeze excludes creating or removing a realm (`C-14`); Keycloak answers `404` for it before the apply runs.
  (The 002 text rejected a missing reference as not applicable; the 001 text named only a user, realm role, client or realm, and a username.)
- **R-APL-28** WHEN the SPI rejects a user item because its username or email belongs to another user, THE SPI SHALL name both user IDs in the reason, and not the username or email.
  Why: the reason reaches the proxy's status JSON and logs, which name user IDs for a resync but no personal data (`TM-13`).
- **R-APL-8** WHEN the same batch is applied twice, THE SPI SHALL end in the same state as after one application (`C-6`).
- **R-APL-32** WHEN applying an item throws a `ModelException` other than a `ModelDuplicateException`, THE apply SHALL answer `409` with the reason, instead of `422`, and roll back the batch.
  Why: a model exception may be a race that one more attempt fixes; the controller retries every answer but success, `422`, and `409` with the code `CROSSING_CHANGE` or `missing_reference` (`R-DLV-5`, `R-DLV-34`, `R-DLV-35`), and the outbox relay retries it until its own limit.
  (Why amended in the 040 fold, which named the proxy's `204`, and in the 041 fold for `missing_reference`.)
  Rejected: `422` for every model exception, which dead-letters a race; `409` for a duplicate as well, which is permanent.

### Receipts and outcomes

- **R-APL-38** (restated, 040) WHEN applying a protected item on any supported Keycloak version, THE target SPI SHALL commit a receipt for its epoch, source, realm and obligation ID in the same transaction as the change, with the list of `R-APL-42`.
  Store only those identifiers and the list's attempt IDs in the receipt, never the item or its payload.
  A failed transaction leaves neither change nor receipt.
  A session write that Keycloak defers past the commit keeps Keycloak's semantics, as after a native write: the source sends it as a batch of its own, and if it fails on the target, the receipt stands and Switchyard does not reconcile the cache with the database.
  After validating the request, acknowledge an already receipted item as applied without repeating its effects, with its stored list, including for concurrent retries on different nodes.
  Apply all remaining items in order and commit their changes and new receipts together, or roll them all back.
  Return one outcome for the delivered batch, never a partial success.
  Keep receipts across restarts and switches until the source releases their obligations (`R-APL-44`) or sleep ends the cycle, then delete them.
  (The 031 text stored no list and kept every receipt until sleep ended the cycle.)
- **R-APL-37** (031) WHEN any source node receives a delivery confirmation from the controller, THE SPI SHALL authenticate the call with the shared secret, retire only matching obligations for that source, realm, epoch and delivery attempt, and acknowledge success only after commit.
  A repeated confirmation of completed work succeeds without another change; a stale confirmation cannot retire newer work.
  The public proxy must not expose this endpoint.

### Crossing changes, settling and releases

- **R-APL-40** (040) WHEN applying a batch with an update of an entity that an end of the target covers, while that end's obligation is in the target's outbox and not confirmed, also as a dead letter, THE target SPI SHALL refuse the whole batch with `409` and the code `CROSSING_CHANGE`, naming the refused updates and the ends that refuse them, and change nothing.
  THE SPI SHALL read the outbox under the same locks of `Guard` as the apply, so the apply waits for a local end in progress or sees it, and SHALL never refuse a batch because of its ends.
  Why: the update was read on the other cluster before it applied the end, so applying it would bring back what ended; the end reaches the other cluster unhindered and settles the update there (`R-APL-42`, `R-SPI-122`), so nothing is lost and nothing waits in a queue.
  Why a dead letter refuses: a sign-out that keeps failing stays final on the cluster where it happened, until an administrator sends it again or removes it.
  Rejected: tombstones written where an end happens and where it is applied, cleared by a watermark (earlier draft): they needed the start time of a session to tell an offline session created again under the same ID, cover times compared across the clocks of the clusters, and slots claimed in each recording transaction with a database clock that never goes back; the unconfirmed end in the outbox already is that tombstone (user decision).
  Rejected: a sign-out that waits for a crossing update, which refuses the end until the target's own update is confirmed: it holds the target's queue behind the end, and deadlocks while the target is behind its spill (user input).
  Rejected: answering the update as applied without applying it, as `R-APL-39` did: it loses a user that the other cluster created again under the same ID after it applied the deletion.
  Why in the apply (`D-388`): refusals, settling and lists live in `BatchApplier` and `ReceiptGate` under `Guard`'s locks; `CrossingRefusals` refuses inside `ReceiptGate`, after the epoch check and the receipt lookup and before any receipt, under `Guard`'s locks, so a copy with a receipt is never refused and a refusal rolls back everything; one join on `SWITCHYARD_OWNER`'s owner key per batch reads the target's own obligations of the batch's entities, as the locks already order the apply against local writers and `SWITCHYARD_OWNER` already indexes obligations by entity.
  The join of 101 owner keys took a median of 2.3 ms on PostgreSQL and 2.2 ms on H2 with 1,000,000 obligations (T-458).
  Rejected: a tombstone table of its own (above); a query per item, which multiplies round trips.
  Revisit: if the join shows in the apply's latency on PostgreSQL with 10 million obligations.
  Why single-use keys lock a stripe (`D-390`): `KeyStripes` locks one of 256 rows of `SWITCHYARD_KEY_STRIPE`, chosen by the hash of the key in its wire form, with a pessimistic write lock in stripe order; the local writer waits for it in Keycloak's transaction before Keycloak changes its cache, and the apply takes it without waiting and retries through `Guard` as for its other locks; without a lock an apply may miss a `SINGLE_USE_REMOVE` that commits meanwhile (`L-43`), and a stripe table bounds the rows.
  Rejected: locking the single-use record itself, which Keycloak keeps in a cache, not a table; the epoch guard's stripes, which every recording transaction already contends on.
  Revisit: if contention on the stripes shows under load.
- **R-APL-41** (040) WHILE the target is the serving cluster, WHEN applying a batch with an update of an entity for which the target's outbox holds its own obligation of that entity that is not confirmed and not a dead letter, THE target SPI SHALL refuse the batch as `R-APL-40` does.
  The cluster that is not serving never refuses because of its own updates.
  Why the drain target wins during a drain: when both clusters change the same user or session at the same moment while draining, each applied the other's state over its own, so they ended with each other's and disagreed until the next change (`L-37`); with the drain target winning, both end with its state, which it serves after the switch, and the drained cluster's change is lost, as a change of the cluster that is not serving is outside a drain (`L-41`), so one rule holds at all times (user decision).
  Rejected: neither cluster refusing during a drain (earlier draft), which keeps the silent disagreement of `L-37`.
  A switch's entry waits until each update that the cluster that is not serving committed before the entry is applied or settled, not only accepted by a queue, and a group that this refusal parked counts as neither (`R-PRX-156`), so the entry waits until the serving cluster's change reached the other cluster and settled it there, and a switch whose entry times out is refused.
  Why the refusal holds during the entry: a parked group sent again once the entry began would overwrite the serving cluster's newer change on both clusters, and the serving cluster's own update would then be refused as listed (`R-APL-43`); an update of the cluster that is not serving that a queue accepted before the entry but delivered only during the drain, when the drain target wins, would replace the newer change of the cluster that served before on both clusters, although both changes came before the drain (review).
  Rejected: carrying the generation of the decision under which an item was recorded, so the cluster that served keeps refusing crossing updates recorded before the drain, which needs another field in every item for a backlog that is small, as the cluster that is not serving has no traffic (user decision).
  Why: the other cluster read its change before it applied the serving cluster's newer one, for example while it is behind its spill, so applying it would overwrite the newer state on the serving cluster; as only one cluster refuses, its own updates always go through, so the refusals cannot deadlock, and the rule holds on both routes.
  Why a dead letter does not refuse: it holds back nothing of its entity (`R-SPI-83`).
  Rejected: the controller's refusal of a cluster behind its spill (`R-PRX-164`, withdrawn in 040), which covers only the proxy route and the time behind the spill, needs its own retry rule (`R-SPI-120`, withdrawn in 040), and leaves the controller a rule about what an item means; refusing on both clusters, which deadlocks when each holds an unconfirmed change that the other refuses.
  Why the serving cluster is the stored decision's destination (`D-386`): `Serving` reads the `destination` of the decision that the extension stores, for every kind of decision, the drain's target during a drain and the return cluster after a cancel, as the controller already builds every decision with the cluster traffic goes to, so no new field is needed, and the entry stores no decision (`A-104`).
  While a decision is copied to the second cluster after its commit at the first, both may consider themselves serving for that short time; their refusals then park updates on both sides, and the parked groups go again within a capture refresh interval once both store the decision (`R-SPI-122`); ends are never refused for that reason.
  Rejected: a serving flag in the decision, which repeats the destination; asking the controller at apply time, which needs the controller on the direct route.
  Revisit: if a decision kind appears whose destination is not the cluster traffic goes to.
- **R-APL-42** (040) WHEN applying an item from the other cluster, THE target SPI SHALL, in the transaction of the apply and under its locks of `Guard`, settle its own obligations that the item replaces and that have no open send, and mark those that it replaces and that have an open send to be settled when their outcome arrives, unless it is a confirmation, or when it turns out unknown, instead of being sent again.
  THE SPI SHALL list in the item's confirmation the attempts with an open send of its own obligations of updates of the item's entity and of what the item covers, store the list with the item's receipt, and repeat it in every answer to a copy of the item, on both routes.
  Why: the applied item already overwrote on the target what those obligations would send, so sending them would send the other cluster's state back to it (user input); an attempt with an open send cannot be recalled, so the other cluster refuses it (`R-APL-43`); a confirmation can be lost, and the source then gets the list from the answer to the copy it sends again.
  The target's own ends are never settled by an apply, so an end wins on both clusters.
  `Settling` settles in the apply's transaction and makes a parked group of the applied entities due; a reserved group counts as an open send, as its sender may have read its members.
  Why `200` with a body (`D-389`): the apply answers success with `200` and a body instead of `204`, as the list needs a body, and the source needs it in every answer to a copy.
  Rejected: a header with the list, which is bounded in size.
- **R-APL-43** (040) WHEN the confirmation of an item reaches its source with a list of the target's attempts, THE source SPI SHALL store the list under the locks of `Guard` of the item's entity, in the transaction that retires the item, keep it until the other cluster releases their obligations (`R-APL-44`), and refuse every copy of a listed attempt that arrives, as `R-APL-40` does, naming the confirmed item.
  Why: a listed attempt was read before its cluster applied the item, so it carries the state that the item replaced, and once the confirmation arrived, the refusals of `R-APL-40` and `R-APL-41` no longer stop it; its cluster settles it or sends it again as a new attempt, read after the apply, which goes through (`R-SPI-122`).
  It also covers a user deleted on one cluster and created again under the same ID on the other: the other cluster's change, read after it applied the deletion, waits for the deletion's confirmation (`R-APL-40`, `R-SPI-122`), and one read before is refused, so the user created again replicates and the deleted one does not come back.
  Rejected: refusing a listed obligation once, by its ID, which lets a second copy of a stale attempt through after a fresh attempt used up the refusal; a fence on creating a user under the ID of a deleted one, which covers the realm and partial imports but not a federated user whose ID the provider builds from its external ID and that appears without a creation in Keycloak; blocking every change of a deleted user's ID while a tombstone stays, which loses a user created again under the same ID (user decision: no such limitation).
- **R-APL-44** (040) WHEN the target receives a release from a source, THE target SPI SHALL delete the receipts of the released obligations, with the lists stored with them, and drop the attempts of these obligations from its lists of `R-APL-43`, in bounded passes, and acknowledge the release after commit.
  `POST /realms/{realm}/switchyard/releases` deletes them in one transaction and answers `204`; the source sends releases as `R-SPI-125` says, and when a copy whose outcome is unknown can no longer apply follows `D-387`.
  Why: the receipts of 031 grow with every protected item until Switchyard sleeps, about 30 million rows and 7–8 GB on PostgreSQL for a week at 50 items per second (user input).
  Rejected: a watermark per source, before which the source holds nothing unconfirmed (earlier draft): it needed a recording time in every item, slots that each recording transaction claims so a commit held in the database holds the watermark back, and a database clock that never goes back (user decision); a horizon set by the target, which refuses items older than it, as an item can wait in the controller's spill for as long as a target is unavailable; a watermark from obligation IDs, which are random and give no order.

### Encrypted items

- **R-APL-22** WHEN applying a batch, THE SPI SHALL decrypt each item's body with the configured key and check that the decrypted fields match the item's clear fields, before it applies any item.
- **R-APL-23** IF a batch's `keyId` does not name the configured key, or any item fails decryption or authentication, or its decrypted fields do not match its clear fields, THEN THE SPI SHALL apply none of its items, respond with a not-applicable rejection that names the batch's `keyId` and the item, and log one `ERROR` line with the batch ID, the `keyId` and the action to correct configuration and resync (`R-LOG-10`).
  Why: the `body` is the JSON of the whole payload, clear fields included, and after decrypting, the SPI derives the clear fields from the payload and rejects the item as failing authentication if they differ from the received ones (`D-107`); one serializer serves the whole payload, no JSON objects are merged, and the comparison catches a mistake in `ClearFields.of` as well as tampering; the repeated fields are a few short strings.
  Rejected: a body without the clear fields, merged back after decrypting, which needs a per-type list of field names that must stay in step with the records.
  Revisit: if the repeated fields grow notably, for example with the client IDs of large sessions.

### Users

- **R-APL-3** WHEN applying a `USER_UPSERT`, THE SPI SHALL create the user with the given ID if absent, otherwise update it, and make each field present in the item equal to the item: the scalar fields, the not-before time and the federation link; the stored attributes and required actions as exact sets; the credentials as an exact set with the given IDs, stored values and order; and the identity provider links, realm role mappings, client role mappings, group memberships, organization memberships with their membership type, organization group memberships and consents as exact sets.
  (As restated by 002; the 001 text covered the scalar fields, the password credential and the direct realm role mappings.)
  Why: the apply writes the user in Keycloak's local storage and evicts it from the user cache before and after, with the old and the new username and email (`D-26`).
  `session.users()` validates an imported user of a user federation against the federation and returns the federation's wrapper (`UserStorageManager.importValidation`), so its setters would write to the federation, for example LDAP, which the source already wrote, or fail on a read-only one; local storage writes only Keycloak's copy, and the item carries the stored state, so it must reach the database rows; a cached adapter would keep the old values, and the old username and email would still resolve.
  Writing through the cache saves nothing: its adapter reads the user from the database on the first setter (`getDelegateForUpdate`) and evicts it at the commit.
  Rejected: writing through `session.users()`, which goes through the cache and the federation providers.
  Revisit: if the user capture moves to a finer grain, per changed field or relation (`D-101`).
  Consents are applied with `addConsent`, `updateConsent` and `revokeConsentForClient`, and the target sets their created and last updated times itself, as the JPA store ignores the model's times, so tests compare consents by client and client scopes only (`D-22`).
  Why: the times are informational and no token check reads them; writing them would need direct JPA access.
  An organization membership is added with `addMember` or `addManagedMember` and removed with `removeMember` only for an unmanaged member; a change of type leaves and rejoins the organization's internal group with `MembershipMetadata` of the new type, which is how both versions store it (`D-24`, `A-18`).
  Why: `removeMember` deletes a managed member, and `updateMembershipType` exists only in 26.8; the source sends a `USER_DELETE` when it deletes a managed member, so the target never needs to remove one.
  Revisit: when the oldest supported version has `updateMembershipType`.
- **R-APL-30** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL clear on the target each field of the user that the snapshot carries empty, such as the email, the first and last name and the federation link, so the target's user matches the snapshot (`D-26`).
  The plan lists every nullable field of the snapshot and checks each.
  Why: an empty field in a user snapshot clears the field on the target, for the fields that the reader always fills (`D-266`); the snapshot is the whole state (`D-26`), and both sides run the same release, so an empty field means empty, not unknown.
- **R-APL-11** WHEN applying a `USER_DELETE`, THE SPI SHALL remove the user and with it the user's sessions, for a user without import by removing its data from the target's federated storage without calling the user federation provider, and treat an absent user as success.
  (As restated by 006; the 002 text had no user without import.)
  Why: a `USER_DELETE` for a user ID of a federation first removes the user's identity provider links and consents through `session.users()` (`D-114`), then publishes `UserPreRemovedEvent`, calls `preRemove(realm, detached)` of the unwrapped federated storage, publishes `UserRemovedEvent` with the detached model, so the session providers and the organization cache clean up as for any user, and evicts the user from the cache; it never calls the federation's `removeUser`, which would delete the user in LDAP (`D-115`).
  It is what `UserStorageManager.removeUser` does around the federation's own removal, except that the organization cache's listener finds the user's organizations through the memberships that `preRemove` deletes, so `UserPreRemovedEvent` comes first.
  Rejected: removing only the sessions directly, which misses the other listeners of the removal event; Keycloak's order of the events, which leaves the organization cache's entries of the member until they expire.
  Revisit: if a listener of the removal event reads more of the user than the ID.
- **R-APL-26** WHEN applying a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` that carries verifiable credentials, THE SPI SHALL make the user's verifiable credentials and issued credentials equal to the item as exact sets with the given IDs, except that it SHALL NOT add an issued credential whose expiry has passed; a client scope that does not exist on the target is a missing reference (`R-APL-7`).
  Why: Switchyard replicates the verifiable credentials of the OID4VC feature, for users with and without a stored row, as fields of the user items (`D-103`); the feature is a preview in 26.8.2, and an operator who reads that Switchyard replicates a user's credentials assumes all of them (user decision).
  Rejected: leaving them out as a known limitation.
  Revisit: when the feature changes its storage or becomes supported.
  One class, `VerifiableCredentials`, reaches the 26.8.2 methods and entities by reflection, resolved once at startup (`D-113`); the apply removes through `session.users()`, writes the additions and changes as entities with the given IDs, revisions, dates and attributes through the entity manager, creating the `FederatedUser` row first for a user without import, and then invalidates the cached verifiable credentials with `session.users().removeVerifiableCredential(userId, "switchyard-cache-invalidation")`.
  Why: Keycloak's add methods generate IDs and its update computes a new revision, so the exact sets need the entities, and the SPI compiles against 26.6.4, which has neither the methods nor the entities.
  Rejected: a second module compiled against 26.8.2 for one class; Hibernate's HQL `insert`; the user cache's internal `UserCacheManager`.
  Revisit: with adds that keep a given ID, a cache eviction by user ID (`KF-15`), a 26.7 baseline, or a second Keycloak API that needs a path per version, which moves to modules per Keycloak minor version packaged into one provider JAR that selects its classes at startup; separate JARs per version are rejected, because a wrong JAR on a cluster breaks capture there.
- **R-APL-27** IF an item carries verifiable credentials and the target's Keycloak version does not store them, THEN THE SPI SHALL apply the rest of the item, leave the credentials out, and log one `WARN` line with the user ID and the batch's `sourceVersion`, as for an unknown event type (`R-APL-21`).
  Why: rejecting the item on a target that cannot store them would block a rollback to an earlier version (`D-103`).

### Users without import

- **R-APL-24** WHEN applying a `FEDERATED_USER_UPSERT`, THE SPI SHALL make each field present in the item equal to the item in the target's federated storage, the attributes, required actions, credentials, identity provider links, role mappings, group memberships and consents as exact sets and the credentials in the given order, without calling the user federation provider and without creating a user in `USER_ENTITY`, and evict the user from the user cache before and after (`D-26`).
  Why: `FederatedUserWriter` applies through the unwrapped federated storage with a `DetachedFederatedUser`, a dynamic proxy of `UserModel` that answers its ID and its federation link and throws for every write (`D-114`); credentials are created with their IDs and put in order with `moveCredentialTo`, the user is evicted with `evict(realm, detached)` before and after, and `session.users().getUserById` would call the federation, for example LDAP, which the apply must not.
  The identity provider links and consents go through `session.users()`, which routes a user ID of a federation to federated storage without calling the federation and invalidates the user cache's entries for them; a change of the organization memberships invalidates the organization cache's entries of the member with the key formats of `InfinispanOrganizationProvider`, as its invalidation method is package-private and `OrganizationProvider.addMember` calls the federation.
  Rejected: the federation's own `UserModel` through `session.users()`, which calls the federation; writing the `FED_USER_*` entities, which duplicates federated storage; evicting the whole realm's caches, which costs every other user.
  Revisit: with `KF-15`, or if a supported version changes the organization cache's key formats.
- **R-APL-25** IF a `FEDERATED_USER_UPSERT` names a user federation provider that does not exist on the target, THEN THE SPI SHALL handle it as a missing reference (`R-APL-7`).

### Sessions

- **R-APL-4** WHEN applying a `SESSION_SYNC` for a session ID that does not exist on the target, THE SPI SHALL create a persistent user session with that ID, and client sessions for the listed clients, preserving the start times, last refresh time and notes of the item (`C-6`).
  Why: the apply writes the user session through `UserSessionPersisterProvider.createUserSession(model, false)` with a detached `UserSessionModel` that reports the item's ID, start time, last refresh time and notes, and then loads it (`D-7`, verified by `SessionStartSpikeIT` on 26.6.4 and 26.8.2 in both directions); the JPA persister stores the model's start time.
  Times have second precision, so a session replicated within milliseconds could start one second later on the peer, and its tokens would then fail `isIssuedBeforeSessionStart` at random; keeping the origin's start time also compares the token's `iat` with a time from the same clock, so clock skew between the clusters does not matter.
  Rejected: the deprecated `importUserSessions`, as the SPI uses no deprecated Keycloak API except the one of `DV-1`.
- **R-APL-5** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL advance the last refresh time if the item's is later, create missing client sessions, update existing client sessions' timestamp and notes, and leave the user session's start time unchanged.
- **R-APL-31** WHEN applying a `SESSION_SYNC` for an existing session, THE SPI SHALL remove the notes of the user session and of its client sessions that the item does not carry, and clear a client session's action and redirect URI that the item carries empty, so the session's notes equal the snapshot's.
  Why: the apply replaces a session's notes with the snapshot's (`D-268`), as the source's notes are the whole state, as `R-SML-3` sends them, and Keycloak sets no note on the target alone.
  Rejected: keeping a note `mirrored_from_peer` as the target's own mark, as no code sets it; the apply marks itself through the session's attribute `MIRROR_INBOUND_APPLY` instead.
- **R-APL-6** WHEN applying a `SESSION_LOGOUT`, THE SPI SHALL remove the user session with that ID if it exists, and treat an absent session as success.
- **R-APL-39** (withdrawn, 040) `R-APL-40` refuses the update instead of answering it as applied, for every end and not only a session's sign-out, as long as the end is not confirmed, so the sync still queued when the confirmation arrived is settled by the end's apply (`R-APL-42`) or returned (`R-APL-43`); `D-381` is superseded.
- **R-APL-12** WHEN applying a `USER_LOGOUT`, THE SPI SHALL remove all online user sessions of that user and leave offline sessions unchanged, as Keycloak does on the source.
  Why: the target never sends back-channel logout requests while applying (`D-23`), as the source cluster already notified the clients, and the clients' back-channel URLs are the same for both clusters.
- **R-APL-13** WHEN applying a `SESSION_SYNC` or `SESSION_LOGOUT` with the offline flag, THE SPI SHALL apply `R-APL-4` … `R-APL-6` to the offline session with that ID and leave the online session with the same ID unchanged, and vice versa.
- **R-APL-14** WHEN applying a `GRANT_REVOKE`, THE SPI SHALL remove the client's offline client sessions of that user, and remove the user's offline user sessions that have no client session left, as Keycloak does on the source.
  With the `online` flag, it also removes the client's client sessions from the user's online sessions.
- **R-APL-15** WHEN applying a `USER_SESSIONS`, THE SPI SHALL remove the user's online sessions and offline sessions whose IDs the item does not list in the same form (`D-28`).
  Why: a resync is authoritative for sessions: a user's resync lists all the user's sessions, and the target removes the ones not listed; a session's resync removes the client sessions the source no longer has (`D-28`, user decision).
  A lost administrator sign-out or consent revocation names only the user, so an additive resync could not heal it; the operations guide tells administrators to resync on the cluster that serves, so the target is the inactive cluster and has no sessions of its own that the source does not know (`R-RSY-3` withdrawn in 031, which enforced this in the controller).
  Rejected: an additive resync, with the operator removing the sessions on the other cluster by hand.
- **R-APL-16** WHEN applying a `SESSION_SYNC`, THE SPI SHALL also remove the session's client sessions whose clients the item does not list, for captured batches as for resync batches (`L-9`, `L-10`, `L-11`).
  (As restated by 003; the 002 text removed them only for a batch with the `resync` flag, `D-28`.)

### Single-use records and revoked tokens

- **R-APL-17** WHEN applying a `SINGLE_USE_PUT` with an expiry time, THE SPI SHALL store the record with the item's key and notes and the lifespan left until the item's expiry time, and skip it if the expiry time has passed; WHEN applying one without an expiry time, THE SPI SHALL replace the notes of the existing record, keeping its lifespan, and skip it if the record is absent (`D-42`); WHEN applying a `SINGLE_USE_REMOVE`, THE SPI SHALL remove the record and treat an absent record as success; WHEN applying a `TOKEN_REVOKE`, THE SPI SHALL add the entry to `RevokedTokenProvider`, or where the target has no such provider the single-use record `<id>.revoked`, with the lifespan left until its expiry time, skip it if the expiry time has passed, and treat an existing entry as success; a single-use key `par:<key>` is stored as the target's Keycloak names a pushed authorization request (`D-51`).
  Why the `replace`: a `SINGLE_USE_PUT` from `replace` carries no expiry time and is applied with `replace`, keeping the target record's lifespan (`D-42`), as Keycloak does not expose the lifespan, and the only caller, the device flow, replaces a record that an earlier `put` created.
  All these writes go through `session.getProvider(…)`, so they reach Switchyard's wrappers, which record nothing under `MIRROR_INBOUND_APPLY`; the fallback to the single-use record where the target lacks `RevokedTokenProvider` follows `D-40`.
  Why `par:<key>`: the wire names a pushed authorization request by the key of 26.6.4, and the apply adds the realm segment with the batch realm's ID where the target's `ParEndpoint` has `buildCacheKey(String, String)` (`D-51`); the record must be found on either version, and detecting the method rather than comparing versions also covers a backport.
  Rejected: documenting a pushed authorization request across versions as a limitation, as a login during the switch would fail.
- **R-APL-29** WHEN a cluster applies the single-use record of a used client assertion or JWT authorization grant from a Keycloak version with the other key format (`L-29`), THE extension SHALL store it under the keys its own version looks up: a bare token ID from 26.6 under each validator's prefix on 26.7 and later, and a prefixed one without its prefix on 26.6.

### Stored events

- **R-APL-19** WHEN applying a `STORED_EVENT` or a `STORED_ADMIN_EVENT`, THE SPI SHALL write the event to the target's event store with the item's ID, time and fields, whatever the target realm's event settings, because the source stored it.
- **R-APL-20** WHEN applying a stored event whose ID the target's event store already holds, THE SPI SHALL skip it, so a batch delivered again, or a batch for an event that a database clone already holds, stores each event once.
  Why: the apply writes a stored event directly to the target's event store with `session.getProvider(EventStoreProvider.class)`, not through an `EventBuilder`, so no settings filter it and no listener runs; it first queries the realm's events with the event's time as both bounds and skips an existing ID, and skips an unknown type or operation type (`D-93`).
  The event's primary key would make a second insert fail the whole batch's transaction, and the time index makes the query cheap.
  Rejected: catching the constraint violation, which marks the transaction for rollback.
- **R-APL-21** IF the target does not know a stored event's type or an admin event's operation type, THEN THE SPI SHALL skip that item, log one `WARN` line with the event's ID, its type and the batch's `sourceVersion`, count it, and apply the batch's other items.
  Why: the count is the Micrometer counter `switchyard.apply.skipped.events` with the tag `kind` (`user`, `admin`), and the apply span gets the attribute `switchyard.skipped_events` (`D-94`), so an operator sees it on Keycloak's metrics endpoint as Keycloak's own meters, without reading logs; since 011 the counter lives in the extension's meter holder (`R-MET-19`) instead of `Metrics.globalRegistry`.
  Rejected: the span attribute alone, which is not countable over time; a counter in the proxy, which does not know which items the target skipped.
- **R-APL-34** (030) WHEN applying a stored user event whose type is known to the target, THE extension SHALL write it under the existing stored-event rules on both the supported Keycloak 26 versions and a 27 version containing the merged `EventType` change.
  A known type is one that the target's Keycloak version recognizes, including a custom type registered there.
  Why: the enum-only lookup skipped even a known `LOGIN` event as unknown on the nightly; `EventTypes` looks the name up through the public static `valueOf(String)`, resolved once by reflection and cached, which the 26 enum and the nightly's registry both offer, and an unexpected failure of the lookup fails the apply instead of skipping the event (`D-332`, which stays in the decision log because it shapes the capture too).
  Rejected: the nightly's `resolve`, whose placeholder for an unknown name makes an unknown event look known.
- **R-APL-35** (030) IF a stored user event's type is unknown to the target, THEN THE extension SHALL skip and report it while applying the other items, as `R-APL-21` already requires.
  An unknown type includes a custom type of a newer Keycloak version that the target lacks; both versions reject such a name with `IllegalArgumentException`, which is the only failure taken for an unknown type.
  Why: Keycloak 26 cannot configure a 27 custom event type for recording, so dropping it on the 26 target is acceptable and expected (user decision).

### No loops

- **R-APL-9** WHILE applying a batch, THE SPI SHALL emit no batch of its own (`C-7`).
- **R-APL-10** WHILE applying a batch, THE SPI SHALL write to the target's event store only the stored events that the batch carries (`R-APL-19`), and call no event listeners.
  (As restated by 005; the 001 text wrote no entries to the target's event store, specific to Milestone 1.)
- **R-SPI-4** WHILE the `KeycloakSession` carries the attribute `MIRROR_INBOUND_APPLY`, THE SPI SHALL capture nothing (`C-7`).
- **R-SPI-5** (restated, 031) WHEN a user session that an inbound apply created is written again outside an inbound apply, THE SPI SHALL capture the write like that of any other session (`R-SPI-1`, `C-7`).
  The T-440 fold caught that it still named the event capture of `R-SPI-2` and `R-SPI-3`, which `D-369` replaced with row writes; the 031 spec does not restate it.
- **R-SPI-59** WHILE applying a batch (`C-7`), THE SPI SHALL capture nothing through the wrapped user provider, the user model proxies or the wrapped federated storage.
- **R-SPI-16**, which also makes the extension reject every apply request while it lacks its shared secret, cluster name or controller URL, lives in the [capture capability](capture.md#configuration).

### The administrator's resync

- **R-RSY-1** (restated, 031) WHEN an administrator with the `manage-users` role of a realm sends `POST /admin/realms/{realm}/switchyard/resync` with a list of user IDs and a list of session IDs with their user IDs, THE SPI SHALL record, in the request's transaction, an outbox obligation for each of these items, and answer `202` with the number it recorded:
  - for each user with a row in `USER_ENTITY`, a `USER_UPSERT`; for each user without import, a `FEDERATED_USER_UPSERT`, with empty sets if the user has no federated user row; each followed by a `SESSION_SYNC` for each of the user's online and offline sessions and a `USER_SESSIONS` (`D-28`); for any other user, a `USER_DELETE`;
  - for each session, in both its online and offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, preceded by its user's item as above.

  Users and sessions are recorded as snapshots, which the send reads, so a user or session gone by then is sent as its deletion or logout; a session without a row when the request runs, its user's `USER_SESSIONS`, revoked tokens (`R-RSY-5`) and stored events (`R-RSY-6`) are sealed as read.
  The obligations carry no `resync` flag; they are ordered behind the earlier changes of the same users and sessions, retried, confirmed and kept as dead letters like every recorded change, and survive a controller restart.
  The resync is the only administrator's call that records entries, and only from the current state (`R-APL-33`).
  (031 replaced the batch with the `resync` flag and the controller's answer; as restated by 006; the 002 text had a `USER_UPSERT` for each existing user and no user without import.)
  Why: the outbox gives the resync what every recorded change has: order behind earlier changes of the same owner, retries, confirmation, dead letters and survival of a controller restart, and the request holds no locks while it waits for the controller; the controller's mode check of `R-RSY-3` no longer applies, as the batch is ordinary, and the operations guide tells administrators to resync on the cluster that serves (`D-383`, user decision).
  Rejected: the synchronous send, which a controller restart loses; the extension refusing a resync unless its cluster serves, which needs the mode in the extension's view (user decision); keeping the flag for the controller's check, which turns a refused resync into retries that end as a dead letter.
  Revisit: if administrators need a resync to answer only once the other cluster applied it.
- **R-RSY-2** (restated, 031) WHEN the SPI records a resync, THE SPI SHALL take no guard; the send reads and sends its entries under the guard like every recorded change (`R-SPI-32`), and a failure leaves them for retry instead of failing the administrator's request.
  (031 replaced the read and send under the guard with the proxy's outcome; as restated by 003; the 002 text sent it under the user locks of the withdrawn `R-SPI-13`.)
- **R-RSY-10** (withdrawn, 031) A resync no longer sends while the request runs, so it holds no row locks for the administrator's request (`D-383`).
- **R-RSY-3** (withdrawn, 031) No batch carries the `resync` flag any more: an administrator's resync is an ordinary recorded change, accepted in any mode (`R-RSY-1`), and the controller asks no cluster to resync parked keys (`R-PRX-164`, itself withdrawn in 040: the serving cluster refuses a crossing update and the source parks it, `R-APL-41`, `R-SPI-122`).
  The operations guide tells administrators to resync on the cluster that serves, as a resync on the other one sends its older state (user decision); the manual resync of a lost batch that `D-13` chose gave way to the outbox.
- **R-RSY-4** (restated, 031) IF a resync request is not authorized, names no users, sessions, revoked tokens or stored events, or names more entries than the configured maximum, THEN THE SPI SHALL reject it without recording anything; WHILE the cluster sleeps, THE SPI SHALL answer `409`.
  (031 recorded nothing instead of building no batch, and added the answer while sleeping; as restated by 005; the 002 text named only users and sessions, and 003 added revoked tokens.)
- **R-RSY-5** WHEN a resync request (`R-RSY-1`) also lists revoked token IDs with their expiry times, THE SPI SHALL add to the resync batch a `TOKEN_REVOKE` for each ID that `RevokedTokenProvider` on the source cluster contains and whose expiry time has not passed, and skip the other IDs; the IDs count towards the maximum of `R-RSY-4` (`D-36`).
  Why: a resync covers revoked tokens that still exist on the source, but not single-use records (`D-36`); a revoked token ID is a `jti`, or for a used action token the user ID, expiry, nonce and action, which grant nothing on their own and which Keycloak's events already log, and a resync of one only adds a denial that the target lacks, whatever expiry time the administrator sends; a single-use key can be a bearer secret, for example `dc.<deviceCode>`, so the logs carry only its hash, and `SingleUseObjectProvider` can neither list records nor find one by its hash.
  Rejected: logging single-use keys in clear, which lets anyone who reads the logs redeem a device code; a lookup table from hash to key on each node, which is lost on restart and keeps the secrets in memory longer; reading the expiry time from the source, which neither provider offers.
  Revisit: if Keycloak's store can return a record's lifespan and find records by hash.
  Single-use records stay out of the resync also with the item encryption (`D-127`, `L-17`): the extension does not log their keys encrypted with the item key so that a resync request could carry them back.
  Why: the records live for seconds to minutes, such as about 60 seconds for a pushed authorization request and 10 minutes for a device code, so they have usually expired on both clusters before an operator reads the `WARN` line and runs a resync; the gain is a code accepted once more, or a pending device or pushed authorization request missing, on the other cluster for those minutes; the cost is a new encrypted clear field that the proxy can log, a decryption in the resync endpoint, an expiry that the store still cannot return, and logs that keep secrets readable by anyone who later holds both the logs and the item key.
  Rejected: the key encrypted with the item key in the `WARN` line and the resync request; the sealed item itself in the log, which also carries the notes.
  Revisit: with single-use records of longer lifespans, a faster or automatic resync that runs within their lifespan, a Keycloak store that returns a record's lifespan, or an item key that rotates often enough that old logs no longer matter.
- **R-RSY-6** WHEN a resync request (`R-RSY-1`) also lists stored user events and admin events, each with its ID and time, THE SPI SHALL add to the resync batch a `STORED_EVENT` or a `STORED_ADMIN_EVENT` for each one that the source's event store holds for the request's realm with that ID at that time, as stored, and skip the others; the events count towards the maximum of `R-RSY-4`.

### The resync of parked keys

The controller parks no keys since 031; since 040 the serving cluster refuses a crossing update (`R-APL-41`) and the source's outbox parks it (`R-SPI-122`), where 031 had the controller refuse the snapshots of a cluster behind its spill (`R-PRX-164` and `R-SPI-120`, both withdrawn in 040).

- **R-RSY-7** (withdrawn, 031) The controller parks no keys and asks no cluster to resync them; the source's outbox keeps the refused batch instead (`R-PRX-164`, `R-SPI-120`).
  Its decision `D-227`, the size of the controller's requests, went with it.
- **R-RSY-8** (withdrawn, 031) The extension has no endpoint for the resync of parked keys (`R-RSY-7`); its decision `D-228`, the extension's `too_many` answer, went with it.
- **R-RSY-9** (withdrawn, 031) With no resync of parked keys there is none to retry or give up (`R-PRX-164`).
- **R-RSY-11** (withdrawn, 031) The `outbox` resync flag served `R-DLV-20` only.

### The administrator's calls on the outbox

- **R-APL-33** (restated, 031) THE extension SHALL offer an administrator, with the token and the role of the resync endpoint, three calls under `/admin/realms/<realm>/switchyard/outbox` on the cluster's own entries, which any node answers: `GET` lists the realm's entries of the current recording epoch, oldest first and at most `max`, split into pending and dead letters, each with its ID, the ID of its group, the entity, the type, the error of its last failed send, when it was recorded or last requeued and, for a pending entry, when it is sent next, never the payload, and with whether the list was cut short; `POST requeue` with entry IDs, or `all` for the dead letters, makes them pending again with the time restarted; `DELETE` with entry IDs, or `all` for the dead letters, removes them; THE extension SHALL offer no call that creates an entry.
  WHEN an administrator requeues or removes an outbox entry by ID, THE extension SHALL act on every entry recorded in the same source transaction for the same realm.
  A group is applied in one transaction with one outcome (`R-APL-38`), so it fails, waits and is sent again as a whole (`D-364`).
  The resync is the only call that records entries, and only from the current state (`R-RSY-1`).
  (The T-440 fold corrected the list's fields: 031's text still named the attempts, which the outbox of 031 does not count, so the list no longer has that field.)

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-101` The diff-based apply leaves the roadmap: the apply keeps writing the whole snapshot (`D-26`).
  Once the proxies of `D-98` and `D-100` prove reliable, a later milestone may capture user changes at a finer grain, per changed field or relation, and send less data.
  Why: user decision; with user snapshots only for actual changes (`D-100`), few upserts arrive without a change, and the diff would skip few writes; a diff against local storage saves no reads, and one against the cached user still reads consents and organizations (`D-26`).
  Rejected: the diff-based apply in 2f, which costs a comparison per field for little gain.
  Revisit: if traces show the apply's writes as a notable part of the added latency, or when finer-grained capture is planned.
- `D-265` The apply locks its users' and sessions' rows first, in a transaction of its own per attempt with the race guard's lock that does not wait and its backoff, and refuses a batch past the time that the proxy sets in `Switchyard-Apply-By` (`R-DLV-18`).
  Why: the lock makes a later batch of the same user wait for the earlier apply, and the time refuses an apply that starts after the proxy gave up on it; together they keep the order of `R-DLV-2` without storage on the target.
  The time is absolute, so the clocks must agree within the margin of five seconds, as tokens issued on one cluster and checked on the other already need.
  Rejected: a fence table of the last `seqId` applied per key, which needs a table of Switchyard's own in Keycloak's database and a stream identity that survives a restart of the proxy; a time relative to the receipt, which misses the time the request waits in Keycloak before it runs; a limitation only, as the overwrite is silent; a lock timeout of the time left in the request's transaction, as `D-38` found lock timeouts above zero not portable, and a failed lock without one leaves a PostgreSQL transaction unusable (found in T-257); a field in the body, as the time belongs to each attempt and not to the batch, and the body is a bare list of items that would need an envelope.
  Revisit: if the clocks cannot be kept in sync, or if a target applies batches of users without a row, such as users without import, out of order in practice.

## Assumptions

- **A-11** Any consistent copy of the `BLUE` database can be the starting point of `GREEN`: `pg_dump` and `pg_restore` as in the tests, a storage or cloud snapshot, or a promoted streaming replica.
  The copy is taken after every `BLUE` node records, and the operations guide names a promoted read replica as the usual production clone, with `BLUE`'s JGroups discovery rows and certificate removed before `GREEN` starts.
- **A-15** The clone keeps component IDs, so a federation link names the same user federation provider on both clusters.
- **A-17** An administrator reaches the resync endpoint through the proxy, which routes it to the active cluster; that is the cluster that logged the failed dispatch, as long as no switch happened since (`R-RSY-3`).
  Since 031, the resync records in the outbox and no cluster logs a failed dispatch; the operations guide tells administrators to resync on the cluster that serves (`R-RSY-1`).
- **A-18** Keycloak stores an organization membership as a membership of the organization's internal group, with the membership type as metadata, and organization groups are groups of the organization type (`JpaOrganizationProvider` in 26.8.2).
- **A-19** The configuration of organizations does not change during a migration window (`C-14`, `CA-3`): the organizations themselves, their settings, domains, identity provider links and groups.
  It still holds, and the proxy now enforces it: its write freeze refuses these admin writes while Switchyard records, and passes memberships, which are user data ([Write freeze](write-freeze.md#classifying-writes)).
- **A-43** `Event`, `AdminEvent`, `EventType` and `OperationType` are the same in 26.6.4 and 26.8.2, and in 26.7.5 of the supported range; a later version may add event types, which `R-APL-21` covers.
  The Keycloak nightly turns `EventType` into an interface with custom types (030, `R-APL-34`, `R-APL-35`); review this assumption when Keycloak 27 becomes supported.
- **A-45** Keycloak's event store can find a stored event by its realm and time but not by its ID (`EventQuery`, `AdminEventQuery`, verified in 26.6.4 and 26.8.2), so a resync names each event with its time, and the SPI filters the events of that realm and time by ID.
- **A-48** The ID of a user without import names the same user on both clusters: it has the form `f:<component ID>:<external ID>`, the clone keeps component IDs (`A-15`), and both clusters reach the same user federation backend, for example the same LDAP directory, which the operator keeps so for the migration window.

- **A-103** (040) An apply deadline bounds when a copy can still start to apply, not when it commits, and that is enough: the target checks the deadline after it locked the batch's users and sessions and before its first write, the receipt (`R-DLV-18`, `ReceiptGate`), so after the deadline a copy is either refused, or holds those locks until it commits or rolls back, and every later change of those users and sessions, a later attempt of its obligation included, waits for it and then finds its receipt.
  A release that deletes the receipts while such a copy commits leaves at most an orphan receipt, which the end of the epoch removes, and no wrong state; a source that retires an item stores its list under the same locks, so a copy cannot pass the check of `R-APL-40` or `R-APL-41` and commit after the list that would refuse it.
  The deadline set by one clock and checked by another has the clock-skew margin of the retry fence (`R-SPI-90`), which preflight's `CLOCK_DIFFERS` bounds; the direct route sends the deadline too; and the source counts an answer as the target extension's only with the header `Switchyard-Version` and a code it knows, so an intermediate proxy's error is an unknown outcome.
  Since 041 the target checks the deadline again after it locked a single-use key's stripe (`R-APL-45`), which closed `L-43`, so a copy that passes holds every lock it needs.
  Exception: a group whose batch has only single-use items and an unknown outcome is still never released, and its receipts stay until the epoch ends (`D-387`); 041 does not lift it, although the condition of `D-387`'s revisit is now met.
  (The 040 text said that the target locked a single-use key's stripe only after the deadline check (`D-390`, `L-43`).)
  Why not keep every unknown outcome open until the epoch ends: each restart of the controller or purge of its queue would then keep the receipts and lists of every batch it held, up to the whole spill, until Switchyard sleeps (user decision).
- **A-104** (040) Both clusters consider themselves the serving cluster only while a decision is copied after its commit, as each serves when its stored decision's `destination` is its own cluster in the current epoch (`D-386`); a refusal in that time parks the update, and the parked groups go again within a capture refresh interval once both clusters store the decision (`R-SPI-122`); ends are never refused for that reason.

## Verification

| Requirements | Verified by |
|---|---|
| `R-APL-1`, `R-APL-2`, `R-APL-4` … `R-APL-9` | `ApplyIT`; for `R-APL-4` it moves the target's clock forward (`D-11`), so the session started several seconds earlier, and checks that its start times and a refresh with its token survive; `CaptureIT` checks that a password hashed on `BLUE` logs the user in on `GREEN` |
| `R-APL-3`, `R-APL-7`, `R-APL-11` … `R-APL-14` | `ApplyIT` (one batch per item type, a `409` with the kind and name for each kind of missing reference, a missing user for a session included, and `422` for the email of another user), `FullFidelityIT` |
| `R-APL-7` (041) | `VerifiableCredentialsIT` (a missing client scope answers `409`), `WriterBoundaryIT` (a rejected later item names a missing role), `SwitchyardMetricsTest` (the counter by kind, `R-MET-37`), `WireContractTest` (`R-WIRE-20`) |
| `R-APL-45` | `ReceiptGateTest` (the stall after the stripe lock, no receipt written, a batch at its deadline still applies) |
| `R-APL-15`, `R-APL-16` | `ResyncIT`; `R-APL-16` for captured batches also `FlowsIT` step 1 and `ApplyIT` |
| `R-APL-17` | `FlowsIT` steps 2 and 3, `StatelessIT` (the fallback of `D-40`), `ApplyIT` |
| `R-APL-18` | `ApplyIT` (a batch without `sourceVersion` is rejected and changes nothing) |
| `R-APL-10`, `R-APL-19` … `R-APL-21` | `ApplyIT` (an unknown type skipped with the counter, the others applied), `CompletenessIT` step 5 |
| `R-APL-34`, `R-APL-35` | `EventTypesTest` (the lookup with the enum and the interface shape: a registered name, an unknown name, and an unexpected failure that is not an unknown type); `NightlyEventsIT` with the pinned nightly (known built-in events applied in both directions and again without a duplicate, a registered custom type applied on the nightly, the custom type skipped on 26 with its `WARN` line, and an unknown event with an unrelated admin event in one batch on both targets); `ApplyIT` for the counter; the [030 plan](../specs/030-event-type-compatibility/plan.md#versions-and-evidence) records the runs |
| `R-APL-22`, `R-APL-23` | `ItemCipherTest` (round trip, tampered body, nonce, clear field or authenticated data, another key), `FederatedUsersIT` steps 10 and 11 |
| `R-APL-24`, `R-APL-25`, `R-APL-11` for users without import | `FederatedUsersIT` steps 1 to 4 and 8, `LdapIT` (apply and removal without calling LDAP), `ApplyIT` (a missing component) |
| `R-APL-26`, `R-APL-27` | `VerifiableCredentialsIT` (extended: apply both ways, an expired issued credential not added, a missing client scope), `FederatedUsersIT` step 7 (the `WARN` on 26.6.4) |
| `R-APL-28` | Review; the reason text is not asserted by a test |
| `R-APL-29` | `ApplyIT` step 9 |
| `R-APL-30`, `R-APL-31` | `ApplyIT` (cleared email, names and federation link; removed notes and a cleared action) |
| `R-SPI-4`, `R-SPI-59` | `ApplyIT` (an applied session and an apply of each user item capture nothing), `OperatingIT` step 5 |
| `R-RSY-1`, `R-RSY-2`, `R-RSY-4` | `ResyncTest`, `ResyncResourceTest`, `ResyncIT`, `FederatedUsersIT` step 9 |
| `R-RSY-4` … `R-RSY-6` | `ResyncIT`, `ResyncTest`, `CompletenessIT` step 6 |
| `R-APL-32` | `ApplyResourceTest` |
| `R-APL-33` | `OutboxResourceTest`, `OutboxIT` step 3 |
| `R-APL-36`, `R-APL-1` | `ApplyResourceTest`, `ReceiptGateTest`, `WriterBoundaryIT`, `DirectRouteIT`, `SwitchRecoveryIT` |
| `R-APL-38` | `ReceiptGateTest`, `ReleaseTest`, `WriterBoundaryIT`, `RecoveryIT`, `SwitchRecoveryIT` |
| `R-APL-37` | `OutcomeResourceTest`, `DispatchStoreTest`, `OutboxIT`, `PublicBlockIT` |
| `R-APL-40`, `R-APL-41`, `R-APL-43` | `CrossingRefusalTest` (each reason, dead letters, the serving rule on and off, never an end refused, no receipt on refusal), `CrossingRefusalIT` on PostgreSQL and H2 (the owner join, the single-use stripe), `ServingTest`, `FinalEndingsIT` |
| `R-APL-42` | `SettleTest` (settled without an open send, marked with one, ends kept, lists stored and repeated for a copy), `ApplyResourceTest`, `WriterBoundaryIT` |
| `R-APL-44` | `ReleaseTest`, `ReleaseIT` on PostgreSQL, `ReleaseRouteTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the apply endpoint and the apply of users and sessions (`R-APL-1` to `R-APL-10`) and the guard against loops (`R-SPI-4`), with `D-7`.
- [002](../specs/002-single-upgrade/spec.md) restated `R-APL-3` and `R-APL-7` for every field of a user, added deletes, logouts, revoked grants and offline sessions (`R-APL-11` to `R-APL-16`) and the resync (`R-RSY-1` to `R-RSY-4`), with `D-13`, `D-22`, `D-23`, `D-24`, `D-26` and `D-28`.
- [003](../specs/003-multi-node/spec.md) restated `R-APL-16` for captured batches, `R-RSY-2` for the race guard and `R-RSY-4`, and added single-use records and revoked tokens (`R-APL-17`, `R-RSY-5`), with `D-36`, `D-42` and `D-51`.
- [004](../specs/004-operating/spec.md) added the source version (`R-APL-18`).
- [005](../specs/005-completeness/spec.md) restated `R-APL-10` and `R-RSY-4` and added stored events (`R-APL-19` to `R-APL-21`, `R-RSY-6`), with `D-93` and `D-94`.
- [006](../specs/006-federated-users/spec.md) restated `R-APL-11` and `R-RSY-1` for users without import and added encrypted items, users without import and verifiable credentials (`R-APL-22` to `R-APL-27`, `R-SPI-59`), with `D-101`, `D-103`, `D-107`, `D-113`, `D-114`, `D-115` and `D-127`.
- [008](../specs/008-adoption/spec.md) added the reason without personal data (`R-APL-28`).
- [009](../specs/009-hardening/spec.md) added the single-use keys of the other format (`R-APL-29`).
- [018](../specs/018-queue-spill/spec.md) added the resync of parked keys (`R-RSY-7` to `R-RSY-9`) and restated `R-RSY-3`, with `D-227` and `D-228`.
- [023](../specs/023-review-findings/spec.md) added the cleared user fields, the replaced session notes and the resync's lock time (`R-APL-30`, `R-APL-31`, `R-RSY-10`), with `D-265`, `D-266`, `D-268` and `D-269`.
- [026](../specs/026-durable-replication/spec.md) answered a model exception with `409` and added the administrator's calls on the outbox and the resync into it (`R-APL-32`, `R-APL-33`, `R-RSY-11`).
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the check of the recording epoch, the receipts, the endpoint for the controller's outcomes and the apply of a sync after an unconfirmed logout (`R-APL-36` to `R-APL-39`), restated `R-APL-1` and `R-APL-33` for the epoch, the outbox's groups and the fields the list really reports and `R-RSY-1`, `R-RSY-2` and `R-RSY-4` to record the administrator's resync in the outbox, and withdrew the resync batch's flag, the resync of parked keys and the resync into the outbox for the controller (`R-RSY-3`, `R-RSY-7` to `R-RSY-11`); it folded in `D-370`, `D-381` and `D-383`; 040 withdrew `R-APL-39`; the fold also restated `R-SPI-5` for the capture of session rows.
- [030](../specs/030-event-type-compatibility/spec.md) added the apply of stored events with either shape of Keycloak's `EventType` (`R-APL-34`, `R-APL-35`) and noted the review of `A-43`; `D-332` stays in the decision log, as it shapes the capture too.
- [040](../specs/040-final-endings/spec.md) added the refusal of crossing updates by an unconfirmed end and by the serving cluster, the settling of replaced obligations with the lists of open attempts, and the releases of receipts (`R-APL-40` to `R-APL-44`), restated `R-APL-38` and, in its fold, `R-APL-1` for the answer `200`, amended the Why of `R-APL-32`, and withdrew `R-APL-39`, superseding `D-381`; it folded `D-386` into `R-APL-41`, `D-388` and `D-390` into `R-APL-40` and `D-389` into `R-APL-42`; `D-387` stays in the decision log, as it spans the capture and the apply.
- [041](../specs/041-final-endings-follow-ups/spec.md) added the second deadline check after the lock of a single-use key's stripe (`R-APL-45`), which closed `L-43`, restated `R-APL-7` to answer a missing reference, a missing user included, with `409` and `missing_reference`, and amended `A-103` and the Why of `R-APL-32`; it folded `D-396` into `R-APL-7`.
