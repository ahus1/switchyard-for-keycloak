# Architecture guide

This guide gives operators and contributors a mental model of Switchyard and explains how it works inside Keycloak.
The [operations guide](operations.md) describes how to deploy, configure and run it, and the [constitution](../.spec/constitution.md) and the [specifications](../.spec/specs/) are the source of truth.

## Overview

```mermaid
flowchart LR
    users["Browsers and applications"] --> public
    operator["Operator"] -- "status, cutover,<br/>wake, sleep, purge" --> proxy

    subgraph proxy["Switchyard proxy"]
        public["Router<br/>routes by mode and marker"]
        management["Sequencer<br/>ingests batches,<br/>assigns the seqId"]
        queueBlue[("Queue for BLUE")]
        queueGreen[("Queue for GREEN")]
        public ~~~ management
        management --> queueBlue
        management --> queueGreen
        public -. "holds while queued" .-> queueBlue
        public -. "holds while queued" .-> queueGreen
    end

    subgraph blue["BLUE: current version"]
        blueNodes["Keycloak nodes<br/>with the extension"]
        blueDb[("BLUE database")]
        blueNodes --- blueDb
    end

    subgraph green["GREEN: new version, on a clone"]
        greenNodes["Keycloak nodes<br/>with the extension"]
        greenDb[("GREEN database")]
        greenNodes --- greenDb
    end

    public -- "traffic" --> blueNodes
    public -- "traffic" --> greenNodes
    blueNodes -- "batch after each commit" --> management
    greenNodes -- "batch after each commit" --> management
    queueBlue -- "apply while ready" --> blueNodes
    queueGreen -- "apply while ready" --> greenNodes
```

Two independent Keycloak clusters run side by side, each with its own database and its own Infinispan.
They never talk to each other; everything goes through the proxy:

- **Traffic**: users and applications reach Keycloak only through the proxy's public port.
  The mode decides which cluster gets the traffic, and while draining, a login finishes on the cluster where it started.
  While draining, the router also checks the queue of the drained-to cluster and [holds](#the-hold) a request whose user or session still has a batch queued there.
- **Replication**: the Switchyard extension, a Keycloak provider JAR built from `switchyard-spi`, on each node captures every change to users, sessions and single-use records, and sends it to the proxy after the change has committed.
  The proxy puts it in order and applies it on the other cluster, usually before the user's request completes.
- **Control**: the operator switches the mode, wakes Switchyard or puts it to sleep, and purges the queue of a stopped cluster, through the proxy's management API; the proxy switches only to a cluster that is ready and has caught up.

Both clusters keep the same state for users and sessions, so a session, a token or a cookie from one works on the other, in both directions.
Realm configuration is not replicated, which is why it is frozen during the migration window.

## How a change travels

While Switchyard sleeps, the extension captures nothing, and none of this happens; see [Sleeping and recording](#sleeping-and-recording).
While it records:

1. A Keycloak request changes a user or a session, for example a login, and Keycloak emits an event or writes to a wrapped provider.
2. Inside the Keycloak transaction, the extension records which users, sessions and single-use records changed.
3. After the transaction has committed, the extension takes the [race guard's](#the-race-guard) lock, reads the current state of these users and sessions, and sends it as one batch to the proxy.
   The user's request waits for this at most for the dispatch timeout, and succeeds even if the proxy cannot be reached.
4. The proxy gives the batch the next `seqId`, the only sequence number in the system, and stores it in the queue of the other cluster.
5. If the other cluster is ready and nothing earlier for the same user, session or single-use record is queued, the proxy applies the batch there at once, within the forward timeout, and answers the extension.
   Otherwise the batch stays queued, and the proxy delivers it as soon as the cluster reports ready on `/health/ready`.
6. The other cluster applies the batch in one transaction through its extension's apply endpoint.
   It marks the Keycloak session as applying a batch, so it captures nothing of it and sends nothing back.

A batch carries the state, not the change: the current user and session as the source read them.
Applying an older state after a newer one would lose a change, so the order matters.

## Ordering

The proxy delivers the batches of one target in `seqId` order whenever they share a user, a session or a single-use record, and delivers unrelated batches concurrently.
A failed delivery is retried with backoff and blocks only the later batches that share something with it.

### The race guard

The `seqId` reflects the order in which the batches reach the proxy.
On one node, Keycloak serializes changes to the same rows; across the nodes of one cluster, two transactions can commit in one order and reach the proxy in the other.
The race guard makes the order in which batches reach the proxy match the order of the snapshots they carry:

1. After the commit, the extension starts a new transaction and locks the stored rows of the batch's users, in ID order, and then those of its online and offline sessions.
2. It reads the users and sessions under the lock, sends the batch to the proxy, and releases the lock once the proxy has answered or the dispatch timeout has passed.

A change on another node waits for the lock, so it reads its snapshot only after the earlier batch has its place in the proxy's queue.
The lock is a pessimistic row lock that doesn't wait, which Hibernate renders for each database; the extension retries it with a short random backoff until the dispatch timeout has passed since the commit, so it never blocks a Keycloak thread.

If the lock cannot be taken in time, the extension sends the batch without it and marks it unguarded.
A batch whose users and sessions have no stored rows, for example users of a user federation without import, has nothing to lock and is unguarded as well.
A batch that holds only single-use records or revoked tokens carries only what its transaction wrote and needs no lock.

### Sign-outs and session updates

A sign-out on one cluster can race with a session update that the other cluster read just before the sign-out reached it.
When the proxy ingests a sign-out, it drops the queued updates of the signed-out sessions for the cluster the sign-out goes to, and drops later updates of them that the other cluster read before the sign-out arrived there.
A batch whose items were all dropped stays in the queue, empty, so the order of the remaining batches is unchanged.

While draining, both clusters serve the user, so the proxy also sends each sign-out and revoked grant back to the cluster it came from, after every batch for that cluster that names the session or the user.
This errs on the side of signing out: a session that the user started there at the same moment is removed as well, as a sign-out a moment later would.

## What the extension captures

The extension captures through Keycloak's own extension points, so Keycloak runs unchanged:

| Source | Captures |
|---|---|
| User events and admin events | logins, refreshes, sign-outs, profile and credential changes, consents and administrator changes to users |
| Model events | role mappings, group and organization memberships, identity provider links and removals of users, also when no admin event fires |
| Wrapped single-use store | device and CIBA requests, pushed authorization requests, SAML artifacts, used action tokens, OTP codes, client assertions and DPoP proofs |
| Wrapped revoked token store | revoked tokens with Keycloak 26.7 and later, also with the `stateless` feature |
| Wrapped cluster provider | the user cache's invalidations, which reveal user changes without an event |
| Wrapped user provider | credential writes, such as a used HOTP or recovery code, a WebAuthn counter, a password rehash and a changed credential label, also without the user cache |
| Wrapped event store | the user and admin events that Keycloak stores, as written |

The wrappers delegate to the provider that Keycloak would otherwise select, so its options keep working; the delegate is the provider of the SPI with the highest order after the wrapper, which can be a custom user provider or event store.
Selecting a provider by option bypasses the wrapper, and the extension warns at startup.

### User changes without events

Some changes to a user emit no event, for example a login with a recovery code, the counter of an HOTP or a WebAuthn credential, a password rehash, a periodic user federation sync, or an extension that changes users.
Keycloak's user cache tells the other nodes of its cluster about each of these changes, and the extension sees these messages through the wrapped cluster provider on the node that sends them, with an embedded and an external Infinispan.
It then sends the user's current state, or a removal if the user no longer exists.
Invalidations sent while applying a batch are ignored, so applying never echoes back.

A message that names no user follows a cache clear, which changes no user, or a frozen change, so the extension ignores it.
Without the user cache, for example with the `stateless` feature, there are no messages, and the extension sends the user with every refresh instead.
Credential writes are the exception: the wrapped user provider captures them in any case, see [Credential writes](#credential-writes).

### Credential writes

Keycloak writes a user's stored credentials through the credential store of its user provider, JPA by default, for example when a login validates a HOTP or recovery code before the login completes, or when an administrator changes a credential's label.
The wrapped user provider sends the user after each successful write, in the transaction that wrote it, so the change reaches the other cluster with or without the user cache and without an event.

The wrapper is a dynamic proxy, not a class:

- `UserProvider` is a set of interfaces that changes between Keycloak versions, and the delegate implements more of them, which Keycloak casts to; the proxy implements every interface of the delegate and forwards each call, including methods that a later version adds.
- It recognizes a credential write by the method's name and parameters, so it also captures the compare-and-swap `updateCredential` that a later Keycloak release adds, without a reference to it at compile time.
- A user provider without a credential store is used as is.

Users of a user federation without import have no stored row; Keycloak keeps their credentials in a separate store that the wrapper does not see (`L-24`).

### Stored events

The wrapped event store writes each user and admin event first, then captures a copy as Keycloak stored it, with the admin event's representation only if the realm includes it.
The copies travel as values in the batch of the transaction that stored them, like single-use records; an error event, which Keycloak stores in a transaction of its own, gets a batch of its own.
A stored event never changes once written, so a batch that holds only stored events, single-use records and revoked tokens is sent without the race guard's lock.

On the other cluster, the apply writes each event directly to the event store, not through Keycloak's event builder, so the realm's event settings do not filter it and no event listener runs.
It skips an event whose ID is already stored at that time, so a repeated batch or a resync adds no duplicate, and an event whose type it does not know, which it counts.

For Keycloak's JPA event store, the wrapper is a subclass of the JPA store, because Keycloak's expiry of admin events casts the store to that class (`KF-14`); any other event store gets a plain delegating wrapper.

### Single-use records

Single-use records live outside the user and session data, in Keycloak's single-use store.
The extension replicates them so that a step started on one cluster can finish on the other, and a record used up on one cluster cannot be used again on the other.

- Some single-use writes take effect at once, before the transaction commits, so the extension sends them even when the Keycloak transaction that wrote them rolls back.
- Keycloak 26.6 and 26.8 name pushed authorization requests differently, so the apply side translates their keys.
- A key can be a bearer secret, so the proxy orders the batches of one record by the hash of its key, and the logs show only that hash.
- Authorization codes and Keycloak's internal refresh locks are not replicated: the proxy routes a code's redemption to the cluster that issued it, and a refresh lock lasts seconds.

### Sessions in the database

Keycloak 26 stores online user sessions in its database by default.
When an administrator removes a single session, Keycloak's event names only the session ID, and the extension reads the session's user from the database, so the proxy can order the removal after that user's other changes.
The race guard also locks the stored session rows.

## Sleeping and recording

The operator sets one capture state, `SLEEPING` or `RECORDING`, for both clusters through the proxy, which sends it to each cluster's capture endpoint, `/realms/master/switchyard/capture`, with the shared secret.

```mermaid
sequenceDiagram
    participant Operator
    participant Proxy
    participant Node1 as BLUE node 1
    participant Db as BLUE database
    participant Node2 as BLUE node 2
    Operator->>Proxy: POST /q/switchyard/capture RECORDING
    Proxy->>Proxy: write the state file
    Proxy->>Node1: POST capture RECORDING
    Node1->>Db: store the capture record in SERVER_CONFIG
    Node1-->>Node2: cluster notification
    Node2->>Db: read the capture record
    Node1-->>Proxy: capture report
    loop every capture refresh interval
        Node2->>Db: read the capture record
    end
```

- **The capture record**: the node that receives the state stores it with the time in Keycloak's `SERVER_CONFIG` table, under one key that does not name the cluster.
  A cluster started on a clone of the database inherits the record, so it records from its first request when the cluster it was cloned from records.
  Without a record, a node uses its configured default, `SLEEPING`, so a new installation sleeps until the operator wakes it.
- **The notification and the refresh**: the storing node tells the other nodes of its cluster with a cluster event, and each reads the record again in a transaction of its own.
  Each node also reads the record at startup, before Keycloak serves requests, and every capture refresh interval, because a node that starts during a change can read the old record and join after the notification, and a cluster event can be lost in a network split.
- **The gate**: each node keeps its state in one field, and every capture entry point, the event listener, the user cache invalidations, the single-use and revoked-token stores and the resync endpoint, returns at once while it sleeps.
  A sleeping node takes no lock, reads nothing and sends nothing, but still applies the batches it receives.
- **The proxy**: it reads each cluster's capture report on every readiness check, sends the desired state again with backoff to a cluster that reports another one or cannot be reached, so a cluster that starts later gets it, and refuses a switch to a draining mode unless both clusters record.

## The proxy's state

The proxy keeps its mode and the desired capture state in a state file in a directory of its own, which an operator mounts from a persistent volume.
It writes a temporary file in that directory, syncs it to disk and renames it over the old file before it acts on a change, so a restarted proxy routes to the cluster the operator last chose.
The queue and the `seqId` counter stay in memory until Milestone 3's persistent queue.

## Routing

| Mode | Regular traffic goes to | Login flows and code redemptions started on the other cluster go to |
|---|---|---|
| `BLUE` | `BLUE` | `BLUE` |
| `DRAINING_TO_GREEN` | `GREEN` | `BLUE`, where they started |
| `GREEN` | `GREEN` | `GREEN` |
| `DRAINING_TO_BLUE` | `BLUE` | `GREEN`, where they started |

The proxy marks the `AUTH_SESSION_ID` cookie and the authorization code with the cluster that issued them, and while draining routes a request with a marker to that cluster.
Every other request follows the mode, and works on either cluster because its state is replicated.

### The hold

While draining, a request can reach the drained-to cluster before a batch it depends on, for example a refresh of a session whose last update is still queued.
The proxy reads the user (`sub`) and the session (`sid`) from the `KEYCLOAK_IDENTITY` cookie, and for the token, revocation, introspection and logout endpoints from the `refresh_token`, `token` or `id_token_hint` parameter.
It reads them without checking signatures, because they only delay the request.
While a batch queued for that cluster names the user or the session, the proxy holds the request, up to the hold timeout, and then forwards it.

## Tracing

With tracing enabled, each hop of a batch records an OpenTelemetry span and passes its context on in the W3C `traceparent` header:

```mermaid
flowchart LR
    request["Keycloak request<br/>(BLUE)"] --> dispatch["switchyard dispatch<br/>(extension on BLUE)"]
    dispatch -- "traceparent" --> ingest["switchyard ingest<br/>(proxy)"]
    ingest --> deliver["switchyard deliver<br/>(proxy, per attempt)"]
    deliver -- "traceparent" --> apply["switchyard apply<br/>(extension on GREEN)"]
```

The extension uses Keycloak's `TracingProvider`, so it follows Keycloak's `tracing-enabled` option and sampler: the dispatch span is a child of the request that committed the change, and the apply span a child of the span that Keycloak's HTTP server continued from the delivery.
The proxy uses Quarkus' OpenTelemetry extension, keeps the ingest span's context with the queued batch, and starts each delivery attempt as a child of it, so a batch delivered minutes later still joins its trace.
The spans name the batch, never the users, sessions or single-use keys in it.
