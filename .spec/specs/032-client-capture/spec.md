# 032 Capture of client edits

Status: draft; not reviewed.

## Goal

An application owner or administrator can create, change and remove a client while Switchyard records, and the edit holds on both clusters, so a new application, a changed redirect URI or a rotated client secret no longer waits for the end of a migration window.
This is the first kind of structural edit of `D-105`, chosen first because these edits cannot wait for a window (roadmap, [feedback page](../../../docs/feedback.md)).

Personas: the [application owner](../../personas.md#application-owner) needs to onboard or change an application during a long window; the [administrator](../../personas.md#administrator-new-to-switchyard) needs a freeze that is shorter and a clear list of what stays frozen; the [on-call SRE](../../personas.md#on-call-sre) needs a disabled client or a rotated secret to hold on both clusters, also after a rollback.

## Scope

In scope:

- The client itself: its `clientId` and UUID, its enabled state, settings and attributes, redirect URIs, web origins, protocol, authentication flow overrides and secret, including a rotation and the registration access token that Keycloak keeps with the client.
- The rows that belong to one client and are edited with it: its protocol mappers, its assignment of client scopes (default and optional), its scope mappings and the full-scope setting, and its service account user, which Switchyard already replicates as a user.
- Creating, updating and removing a client, through the admin REST API, the admin console, dynamic client registration and Keycloak's own runtime writes, such as the secret's expiry and registered nodes.
- Both directions, the proxy route and the direct route, a drain, a rollback, and the resync of a failed batch.
- The rules of the proxy's freeze for these writes, `C-14`, the operations guide and the user docs.

Out of scope:

- Client scopes themselves, client roles, composite roles, realm roles, groups and the other structural edits of `C-14`; they stay frozen and are later specs of `D-105`.
- Authorization services of a client (resource server, resources, scopes, policies and permissions); the UMA writes stay frozen (`D-185`, `L-26`).
- Realm settings, identity providers, authentication flows, organizations and keys.
- Client sessions, consents and offline tokens; Switchyard replicates them as session and user data (`R-SPI-*` of 002 and 006), and this spec adds only what happens to them when the client is removed.
- Replicating the changes made while Switchyard does not record.

## Terms

- **Client edit**: a committed change of a client or of one of the rows that belong to it, by any path.
- **Client snapshot**: the client and its owned rows as one item, applied as a unit.
- **Owned rows**: the rows of a client's protocol mappers, scope assignments and scope mappings, which have no meaning without the client.

## Requirements

The requirements are unnumbered for this draft.
They describe the proposed outcome; the open questions must be resolved before approval, and the plan then chooses the capture path.

### [Capture](../../capabilities/capture.md) and [wire format](../../capabilities/wire-format.md)

- WHEN a transaction commits a client edit while Switchyard records, THE SPI SHALL send the client's snapshot in the transaction's batch, serialized after the commit under a lock on the client's row, so batches of one client keep their order (`C-4`, `C-8`).
- WHEN a transaction creates, changes or removes an owned row, THE SPI SHALL send the snapshot of the client it belongs to.
- WHEN a transaction removes a client, THE SPI SHALL send a removal item that names the client's UUID and `clientId`, which a later snapshot of the same client does not undo.
- THE SPI SHALL capture the edit whichever path wrote it, including Keycloak's runtime writes to a client, without failing or delaying the request beyond `C-5`.
- THE snapshot SHALL carry the secret in the encrypted form of the other credential material (`CA-7`), and no secret in a log line, a metric or a status page.

### [Apply and resync](../../capabilities/apply-and-resync.md)

- WHEN the target applies a client snapshot, THE target SHALL create the client under the same UUID when it does not exist, replace its settings and owned rows when it does, and be idempotent, since a batch can arrive twice.
- WHEN the target applies a client snapshot, THE target SHALL apply it under the echo-loop guard and invalidate its caches, so the target does not send it back and its next request sees the edit.
- WHEN the target applies a client's removal, THE target SHALL remove the client with the sessions, consents and offline tokens that Keycloak removes with it, and keep the removal in effect against a snapshot that arrives later with an older `seqId`.
- WHEN a snapshot refers to a client scope or a role that the target lacks, THE target SHALL reject the snapshot with a reason that names it and leave the client as it was, and the status SHALL show it.
- WHEN a batch of a client fails, THE resync SHALL send the client's current snapshot again, as it does for a user.

### [Write freeze](../../capabilities/write-freeze.md)

- WHILE Switchyard records, THE proxy SHALL let through the writes to a client and to its owned rows that the SPI captures, and keep refusing the writes to the client's roles, its authorization services and every other structural edit.
- WHEN a request changes a client and a frozen part together, such as an import that carries roles, THE proxy SHALL refuse it as a frozen write.
- WHEN an operator's rules freeze or open a client write, THE built-in rules SHALL yield to the operator's rules as they do today (`R-CFG-12`).

### [Routing and cutover](../../capabilities/routing-and-cutover.md)

- WHILE the proxy drains, THE system SHALL hold a request for a client until the batches queued for it are delivered, as it holds a request for a user.
- WHEN the cutover, a rollback or the controller's status checks for pending work, THE system SHALL count a client's queued and failed batches as it counts a user's.

### [Docs](../../capabilities/docs.md) and [sandbox and tests](../../capabilities/sandbox-and-tests.md)

- THE operations and user guides SHALL list the client edits that hold on both clusters and the ones that stay frozen, and the architecture guide SHALL describe the capture.
- THE tests SHALL cover a client's creation, update, secret rotation, disabling and removal in both directions, a snapshot that arrives twice or out of order, a missing scope on the target, an edit through each path (admin REST API, console, dynamic registration, runtime writes), and a rollback after an edit.
- THE tests SHALL show that a login, a token request and a refresh for a client that is being edited on the other cluster stay unaffected.

## Restated and withdrawn from earlier specs

The affected requirements need review before approval; this draft changes no frozen capability.

- `R-PRX-55` and `R-PRX-56` (write freeze): the list of frozen forms drops the client and its owned rows, including dynamic client registration.
- `R-SPI-*` that say structural edits are not captured: restate the scope of capture (`capture.md`, "Structural edits, such as clients").
- `L-44` (secret expiry that differs between clusters): removed when the expiry that Keycloak writes at a login is captured; otherwise it stays.

## Constitution and limitations that this changes

- `C-14` removes the client, its protocol mappers, its scope assignments and its scope mappings from the frozen structural edits (a `CA-*` amendment).
  The precondition that both clusters start from a clone stays, since the target needs the scopes and roles that a client refers to.
- `C-4` and `C-8` apply to the new item without change; review that the item's lock covers a client's owned rows.
- A new limitation for what stays frozen and for a snapshot that the target rejects.
- `L-44` may close; `L-26` stays.

## Assumptions

- **A-?** Keycloak's client provider and client models see every write to a client and its owned rows, including Keycloak's own runtime writes.
  Verified by: still open; [researching Keycloak's internals](../../../docs/development/keycloak-research.md).
- **A-?** A database clone leaves the client scopes, roles and realm configuration identical on both clusters at the start, and the freeze keeps them so, so a snapshot's references resolve on the target.
  Verified by: still open.
- **A-?** Admin events do not suffice, because they are optional and miss runtime writes and registration.
  Verified by: still open.

## Ideas for the plan

- Wrap the client provider and return model proxies, as 2e does for users (`D-98`, `D-100`), and record the client's id in the capture context, then read and serialize it after the commit in the race guard's transaction.
- Send the whole client as one snapshot, as `SESSION_SYNC` does, rather than field edits, so a lost batch needs no history and the apply is a replace; compare the size and the cost for a client with many mappers.
- Lock the `CLIENT` row for the order and the race guard; a removal is a tombstone with its `seqId`.
- Split the work in tasks that ship alone: wire contract and apply with tests, capture, proxy rules and hold, docs, `C-14`'s amendment.
- Keep the freeze rules for the client's subpaths narrow at first: open `clients` and `clients/{client}` with its mappers and scope assignments, leave `roles` and `authz` frozen.

## Open questions

- Should the first release capture all the client's owned rows, or only the client and its attributes, so protocol mappers and scope mappings stay frozen first?
- How does the apply treat a runtime write that Keycloak makes on both clusters at the same time, such as the secret's expiry stamped by a first login (`L-44`), when the last write wins?
- Which writes does a client removal cascade to, and which of them does the target repeat itself, such as the service account user and the user's sessions?
- Does the first release include dynamic client registration and the registration access token, or does it stay frozen as an operator's choice?
- Is a client snapshot that the target rejects a hard failure for the batch, a status entry only, or a dead letter?
- Does a client edit made during a drain on the drained-from cluster, where both clusters take writes, need a merge rule, or is the last write per client enough?
