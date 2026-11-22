# 011 Metrics

Status: draft, a conversation starter; not reviewed.

## Goal

Operators measure how much Switchyard sends and how far each target lags behind, on the metrics endpoints they already scrape, so they can size the queue before they wake Switchyard and see during an upgrade when the target falls behind.
This is Milestone 2g (`D-125`), widened from the extension's capture metrics to the proxy's queue and delivery, because once the proxy answers the extension when a batch is queued ([009](../009-hardening/spec.md), `D-67`), Keycloak's log no longer shows a slow or failing target.

Personas: the administrator new to Switchyard, who sizes the queue before the first wake, and the on-call SRE, who watches an upgrade and its alerts.

## Scope

In scope: Micrometer metrics of the extension on Keycloak's metrics endpoint and of the proxy on its management interface, their names and tags, and the operations guide's section on them, with the queue sizing and example alerts.

Out of scope:

- The counters on the status page and in the status JSON ([009](../009-hardening/spec.md)), which need no metrics stack.
- Tracing, which 2c added.
- Dashboards that Switchyard ships; the operations guide shows queries instead.

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

### Extension

- THE extension SHALL count the items each node sends, per type and capture state, such as `switchyard_capture_items_total{type="USER_UPSERT",state="recording"}`, also while asleep, where it counts the items it would send without reading snapshots or encrypting (`D-125`).
- WHILE recording, THE extension SHALL measure the JSON size of each batch it sends, such as `switchyard_capture_batch_bytes` (`D-125`).
- THE extension SHALL measure how long each send to the proxy takes, and count the sends that time out, fail or are rejected, so the dispatch timeout can be set from measured values.
- THE extension SHALL measure the wait for the race guard's lock, since it adds to the delay of a request (`CA-12`).
- THE extension SHALL count the batches it applies and the ones it rejects, next to the existing `switchyard_apply_skipped_events_total`.

### Proxy

- THE proxy SHALL expose its metrics on its management interface.
- THE proxy SHALL report per target the number of pending batches and the age of the oldest one, and count the batches it accepts, delivers, fails and retries, and the items it drops because a logout overtook them.
- THE proxy SHALL measure per target the time from accepting a batch to its apply at the target, the replication lag, which is the main signal once the proxy answers the extension when a batch is queued (`D-67`).
- THE proxy SHALL count per target the seconds that delivery slots are in use, summed over all slots, such as `switchyard_delivery_slot_seconds_total{target="GREEN"}`, next to the configured concurrency as a gauge, and the time batches wait for a free slot.
  Why: the rate of this counter is the average number of deliveries in flight; when it reaches `switchyard.delivery.concurrency`, 8 by default, delivery is saturated, and a raised concurrency or a faster target shortens the drain.
  A counter instead of a gauge of the deliveries in flight: a scrape every 15 or 30 seconds samples a gauge and misses the short peaks between scrapes, while the counter's rate covers every moment of the interval.
  The proxy adds the time in use when a delivery ends, and for deliveries still running at a scrape, so a long delivery does not show as one jump.
- THE proxy SHALL count the requests it holds and the holds that time out, per target (`R-PRX-19`).
- THE proxy SHALL report its mode, the desired capture state, and each cluster's readiness and capture state as gauges, so an alert can tell an expected state from an unexpected one.

### Documentation

- THE operations guide SHALL say how to derive the queue limit from the capture metrics before the first wake, and give example alerts: a target that falls behind, failed deliveries, sends from Keycloak that time out, and a mode that stays draining.

## Open questions

- Do the metrics use Keycloak's naming and the prefix `switchyard_` on both components, and which tags are allowed: realm, or none, to keep the cardinality bounded?
- Does the proxy's replication lag measure from accepting the batch or from the source's commit, which needs the source's clock in the batch (009's preflight checks that the clocks agree)?
- Does the extension count per node only, and does the documentation explain how to sum the nodes of a cluster?
- Does the sleeping capture know the item types without reading snapshots, as `D-125` asks the 2g spec to check?
- Is a histogram needed for the batch size and the replication lag, or do a sum, a count and a maximum suffice?
