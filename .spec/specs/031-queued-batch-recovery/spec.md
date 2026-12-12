# 031 Recovery of queued batches

Status: draft; not reviewed.

## Goal

An operator can recover changes that the proxy accepted into its queue before it restarted, when the source cluster has an outbox.
The proposal keeps a record in the source cluster's outbox until the proxy confirms delivery, rather than relying on the proxy's volatile queue alone (user proposal).

Personas: the on-call SRE needs to recover from a proxy crash without guessing which users or sessions were affected; the administrator needs a clear account of what remains at risk before a switch or rollback.

## Scope

In scope:

- A recoverable source-side record for a batch queued by the proxy, its confirmation on target delivery and recovery when the proxy loses its queue.
- Both replication directions, the proxy route and a drain, including its closing step, ordering and per-request holds.
- The interaction with the existing failure outbox, retries, status, metrics and operator guidance.

Out of scope:

- An outbox entry in the original Keycloak transaction for every change, or closing `L-31`, the crash between that transaction's commit and dispatch.
- A persistent proxy queue, proxy leader election or controller high availability.
- Claiming recovery from an outbox on Keycloak 26.6, which has no outbox table (`L-47`).
- Changing the direct route merely because the proxy route gains recovery.

## Terms

- **Queued batch**: a source batch that the proxy accepted but whose target delivery has not been confirmed.
- **Recovery record**: the source cluster's outbox record of a queued batch, retained until the delivery outcome permits its removal.
- **Delivery confirmation**: evidence that the target accepted the batch, not merely that the proxy queued it.

## Requirements

The requirements are unnumbered for this draft.
They describe the proposed outcome; the open questions must be resolved before approval.

### [Capture](../../capabilities/capture.md) and [queue and delivery](../../capabilities/queue-and-delivery.md)

- WHEN the proxy queues a source batch and the source cluster supports the outbox, THE system SHALL record that batch for recovery in the source cluster's outbox (user proposal).
- WHEN the proxy confirms successful delivery of a queued batch, THE system SHALL remove the corresponding recovery record from the source cluster's outbox without removing records for other changes (user proposal).
- WHEN the proxy loses a queued batch but its recovery record remains, THE system SHALL make the change available for delivery again without operator identification of its users or sessions.
- WHILE the proxy holds a queued batch, THE system SHALL retain the existing per-request hold and ordering guarantees for its keys.
- IF the source cluster does not support the outbox, THEN THE system SHALL retain the existing queue-loss limitation and operator recovery for changes from that cluster.

### [Sandbox and tests](../../capabilities/sandbox-and-tests.md)

- THE tests SHALL cover queued changes in both directions, proxy loss before and after delivery, loss of a delivery confirmation, and whether recovery introduces stale overwrites beyond the existing ordering limitations.
- THE tests SHALL exercise the interaction with the failure outbox, concurrent changes to the same keys, cutover and rollback, and a source without an outbox.

## Restated and withdrawn from earlier specs

The affected requirements need review before approval; this draft changes no frozen capability.

- `R-DLV-8` and `R-ING-1`: define what a queued acknowledgement promises and when the recovery record is durable.
- `R-SPI-72` to `R-SPI-77` and `R-SPI-80`: distinguish queued-batch recovery from failed-send entries, including when a relay may resend or remove an entry.
- `R-PRX-112` and `R-PRX-114`: review cutover and route handover with recovery records that may coexist with a live proxy queue.
- `L-4`: a proxy restart may cease to lose recoverable queued changes from a source with an outbox, subject to the resolved protocol and its remaining failure windows.

## Constitution and limitations that this changes

- `C-3` describes when the race-guard transaction writes failure outbox entries; review whether it needs an amendment to record a queued batch.
- `C-4` and `C-8` require ordering; the existing outbox sends current state, so recovery cannot simply resend it ahead of an older proxy-queued batch or over a newer change from the other cluster.
- `C-5` bounds request-path delay and keeps capture failures from failing user requests; recording and confirmation must be designed around that rule.
- `L-31` remains: the proposal does not by itself protect a change before dispatch.

## Assumptions

- Keycloak 26.7 and later provide the outbox used by the existing failure relay; Keycloak 26.6 does not (`R-SPI-84`).
- A proxy and its source cluster can communicate through their existing authenticated connection paths; the availability and timing of a confirmation are not yet established.

## Ideas for the plan

- Correlate each queued batch and its recovery record with a stable identity; a confirmation must be idempotent and specific to the delivered work.
- Exercise the boundary where the proxy acknowledges queueing, the outbox transaction commits, the target applies and the source removes the record, including crashes and lost replies at each point.
- Consider snapshots, terminal and append-only items, single-use records, and proxy-generated echoes separately; a recovery method that rereads current state is not equivalent to replaying every original item.
- Measure outbox writes, acknowledgement traffic and request-path cost before choosing the protocol.

## Open questions

- How is the recovery record committed without a gap where the proxy has acknowledged queueing but the record can be lost, while preserving the bounded fail-open request path?
- How does the source learn of a delivery that happens before its record is committed, or when the confirmation, source cluster or proxy is unavailable?
- When may the relay resend, and how are duplicate delivery, old snapshots, concurrent writes on both clusters and the proxy's per-key order handled?
- What should happen when a batch is rejected, purged, superseded, echoed, spilled or given up, rather than successfully delivered?
- Should queued-batch recovery records count as pending failure-outbox entries for cutover and route handover, and how does the hold see work during recovery?
