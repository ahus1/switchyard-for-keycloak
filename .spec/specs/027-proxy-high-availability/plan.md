# 027 Proxy high availability: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) under the constitution as amended by `CA-28`.
The cross-feature decisions and the amendment are recorded in [decisions.md](../../decisions.md).
T-329 numbers the new requirements and restates affected earlier ones; the revision is approved.

## Spec changes

The approved T-329 revision supplies complete replacement requirements for the changed ownership and behavior and assigns IDs to the new requirements.
The approved hold-size revision bounds extracted keys and serialized calls and specifies the warning context.
The approved proxy landing-page revision gives operators a role identification page on the proxy's management root.
The approved admission-count revision permits a refused write to count until its refusal ends.
The approved counter-reporting revision reports per-proxy samples, changes the status JSON to schema 2 and warns when preflight lacks a current sample.
The approved closing-wait revision bounds the wait for reported in-flight requests and requires an uninterrupted transition to direct-route handover.
The capability files remain unchanged until the feature's last task.

## Versions and boundaries

No new Keycloak or library version is needed.
Keep one Quarkus application in the `switchyard-proxy` module and one neutrally named executable JAR, `switchyard.jar`, in the existing image, with the required runtime option `switchyard.role=proxy|controller`; the role selects its routes, workers, storage and readiness.
The extension and controller retain the existing batch and capture wire contracts in `switchyard-common`; the controller-to-proxy protocol is private to `switchyard-proxy`, so it adds no Keycloak or Quarkus dependency to `switchyard-common` (`C-1`).
The extension's `controller-url` replaces `proxy-url`; an explicitly configured removed option disables the extension even if the new one is also set.

## Design

### Roles, listeners and packaging

`SwitchyardConfig` validates the role, role-specific targets and options at startup.
The proxy needs the cluster URLs, controller URL and secret, but no state, spill or queue directory.
The controller needs the cluster URLs, state and queue settings, secret and optional rules file.
Both roles retain their own TLS and management configuration.
`StateBeans`, `LifecycleRecorder`, readiness checks, `CaptureMonitor`, delivery workers and the cutover ticker start only for the role that owns them; a proxy must neither create nor clean a controller's state or spill.

Register `PublicRoutes` and `WriteGate` on the regular listener only for the proxy role.
Refactor `ManagementRoutes` to register ingestion, node reports, status, the status page, operator endpoints and the internal protocol on the controller's regular listener, not on the proxy or either management listener.
Keep role health and metrics on the Quarkus management listener.
Apply `BearerAuth` to each machine and operator route, keep the existing status-page policy, body limits and neutral public refusals, and ensure the proxy's public listener cannot forward a Switchyard control path.
Role-specific route tests check the actual listeners, including `404` and `401`, rather than merely checking which beans exist.

Observe Quarkus's `ManagementInterface` event and register a `GET /` handler on its router only in the proxy role.
Return a fixed HTML identification page, without reading state or contacting the controller, with `Cache-Control: no-store`, a content security policy that forbids scripts and framing, and `X-Content-Type-Options: nosniff`.
It needs no secret, does not expose a status or control endpoint, and does not change the controller's existing status page or the public proxy routes.

The container image, distribution ZIP, Compose and Kubernetes examples, sandbox and CI invocations set the role explicitly.
Rename the released JAR to `switchyard-<version>.jar` and the image's JAR to `switchyard.jar`, and update the Dockerfile, release assembly and scripts that refer to the old name.
Keep one JAR rather than producing a second Quarkus application or introducing another production Maven module.
`SwitchyardConfig`, `Dispatcher`, `NodeReporter` and the extension's metadata use `controller-url`; the existing Keycloak configuration-error behavior leaves Keycloak running with the extension inactive when `proxy-url` is set.

### Controller state and proxy membership

Extend `StateStore` and `FileStateStore` with a versioned controller record containing the existing mode, capture state, deadline, route and timeline, the pending capture operation, desired-state version, and proxy membership.
Read the current state-file format and write a new format atomically with the existing sync-and-rename discipline.
Persist each membership, registration counter and closed departure before acting on it; if the write fails, do not acknowledge the registration, departure, fencing or desired-state change.
Serialize membership changes, barrier evaluation and capture/cutover transitions under the controller's state-change boundary, without holding it during a network call.
The production controller needs a persistent state volume; the existing in-memory store remains for tests and explicitly disabled persistence.

A member has an operator-visible instance ID, an incarnation ID, a registration counter, a closed/active state and bounded prior-incarnation history.
Kubernetes supplies the Pod UID as instance ID through the downward API; each process draws an incarnation UUID.
Outside Kubernetes, the operator supplies a stable unique instance ID for the lifetime of that instance, and a replacement under a new ID leaves the old member until departure or fencing.
The controller authenticates an operator's explicit fence, persists it and only then excludes the member from barriers.
Its guidance requires external fencing first; neither a timeout nor a status-page indication is proof that an isolated process stopped.

The controller issues monotonically increasing counters bound to the instance and incarnation before registration; issuing one does not replace the registered incarnation.
Counter issuance is conditional on the registration the requester observed, so a delayed attempt based on an older registration cannot replace a newer one.
Registration retries use the same issued counter; the controller accepts an identical active registration, rejects an older one, and advances the stored counter and closes the registration on departure.
A retry of that registration then cannot resurrect it, and an earlier incarnation's delayed departure cannot remove its replacement.
Status samples carry an increasing per-incarnation sample counter and the applied desired-state version; older samples cannot overwrite a newer count or acknowledgement.
Persist the controller-issued high-water marks; on a controller restart, issue a fresh authenticated polling session and discard old sessions' delayed reports, while retaining membership and requiring fresh reports before a barrier completes.
Counter allocation may reserve a bounded range to avoid a state-file write for every poll; a new session cannot reuse a reserved range from an older session.
The plan's tests must cover allocation, registration, departure, delayed delivery and restart interleavings, not just ordered calls.

A controller without its previous volume cannot know that it lost membership.
It starts under the existing missing-state-file rules, without inventing a membership-recovery gate; the operator checks and fences old proxies before relying on the replacement.
The state volume and `Recreate` do not fence a partitioned controller; document the manual fence before forced replacement.

### Desired state, rules and long polling

Add a controller-side `ProxyMembership` and `DesiredState` service in `state`, and a proxy-side `ControllerClient` that applies an immutable local snapshot.
The snapshot contains the version, capture and freeze decisions, mode, closing state, remaining drain time, controller version and the validated custom rules and their hash.
Use one atomic snapshot for `WriteGate`, markers, `Routing` and the per-target request counters; a proxy starts unready and publishes the first snapshot before becoming ready.
Admit and count a request with that snapshot before the write gate runs; a refused write releases its count when the refusal ends and never reaches the hold or an upstream.
The reported in-flight count can include such a write, including while the gate reads a SCIM request body.
It never adopts capture from Keycloak reports.
Established proxies retain their last snapshot, including rules, indefinitely while isolated.
On a version mismatch, apply the spec's sleeping and not-frozen assumption; mixed versions are permitted only while sleeping.

Move `OperatorRules` file reads and reload to the controller, keeping `WriteRules` parsing and built-in rules in the existing freeze layer.
A valid reload creates a new desired-state version; an invalid reload keeps the old rules and its existing refusal.
The proxy installs the full rules and mode in one snapshot before acknowledging that version; status compares the desired hash with each member's applied hash and warns while they differ.
Do not treat a hash alone as the rules or assume a reload has reached an isolated proxy.
Keep the rule-change timeline, warning reset and counts required by `R-CFG-13`.

The private authenticated protocol has counter issuance, registration, one long poll, graceful departure, operator fencing and a hold call under the controller's `/q/switchyard/` paths.
The long poll carries the identity, incarnation, session, sample counter, applied version, in-flight counts and proxy-local counter sample; the controller responds immediately on a new version, otherwise within 10 seconds.
The sample contains held requests, timeouts and overflows per target, refused writes per code with their recording-start time, and unknown-write counts per key since proxy start.
Keep the existing bound of 1000 distinct unknown-write keys plus `other`, and the 200-character key limit; do not reduce the reported keys to a smaller list.
Bound and validate the poll body while reading it, allowing the maximum validated rules text and all bounded counters together, including worst-case UTF-8 JSON escaping.
Reject malformed or oversized reports without replacing an earlier valid sample or acknowledging their state.
It includes a freshly calculated remaining drain time on every response, even without a new version.
The proxy uses a monotonic local countdown from receipt; an update can extend a drain, including after its earlier countdown expired.
The proxy has at most one poll in flight, reconnects after about one second during drain or closing, and otherwise backs off up to 10 seconds, with jitter.
Use a one-second connection timeout and a response timeout longer than the server's 10-second long poll, so an idle healthy poll is not classified as a failure.

### Freeze and capture

Add a pending-recording phase to the controller's capture orchestration in `ManagementRoutes` and `CaptureMonitor`.
The request persists and publishes the frozen snapshot, answers `202` with pending status, and names blocking members in authenticated status.
Once every known member has acknowledged that version or is safely gone, the serialized transition permits the existing capture push to Keycloak.
The membership registration and barrier check share the state-change boundary, so a proxy joining before the recording transition is included and first receives the frozen snapshot.

While the start has not begun pushing recording, `SLEEPING` cancels it, persists the cancellation and publishes the unfrozen state; a concurrent cancellation and start are serialized so the response cannot claim cancellation after recording was sent.
After a push has begun, the ordinary sleeping transition establishes that all clusters have stopped before releasing the freeze.
On controller restart, resume a persisted pending operation from reports and acknowledgements rather than assuming it completed.
Derive freeze status from the desired freeze and every known member's applied version, not a separate stored status; show a warning for an unacknowledged release.
No freeze acknowledgement asserts that previously admitted requests finished.

### Cutover, hold and rollback

Split `CutoverRun` into controller coordination and local request admission.
On each proxy, route and increment the chosen target's in-flight count under the same lock that applies the closing snapshot; decrement once on completion or disconnect.
A poll reports the closing version and counts from one snapshot.
For each active member, distinguish a missing sample or closing acknowledgement from a nonzero count in a closing-version sample.
The former still blocks until the member reports or is safely gone; the latter blocks only until the persisted drain deadline plus the controller's configured `switchyard.hold.timeout`.
Use the controller's existing option, default `2s`, independently of each proxy's setting, and document both uses; do not add another timeout.
A zero count lets the step finish sooner, subject to the acknowledgements, target readiness and queue checks.
Use the current persisted deadline after a move or restart, and do not restart the bounded wait when a controller starts.
Serialize membership, the decision and the mode switch as today so a joining proxy is not missed.
If the switch succeeds with a nonzero reported count after the bound, log the two clusters, each such member and its last closing-version count, and the risk of a late write; do not claim the sampled requests are still running.
The samples can lag until the next poll, so the warning can include requests that have already finished.
Do not treat a disconnected request as proof that its Keycloak work ended.

When the chosen route is `direct`, activate route-handover delivery protection before publishing the steady mode, and keep it active through `EMPTYING` and `CONFIRMING` until all live nodes report `direct`.
Make ingestion's decision to deliver before answering coherent with that transition: it must not observe the steady mode together with a pre-handover state, including under concurrent ingestion.
The existing ticker starts handover only on its next pass after the mode switch, leaving a gap; eliminate that gap rather than relying on the ticker interval.
Do not expose a successful steady-mode switch if its state write fails, and leave the prior drain protections in effect.
The handover remains bounded by the existing forward timeout and does not keep the per-request hold active.

Keep the controller's existing queue indexes and event-driven `RequestHold` waiting behind an authenticated hold endpoint accepting a target and bounded keys.
The proxy extracts keys as today, preserving each key's source for warnings, limits held public requests per target, and calls the controller asynchronously within the existing hold timeout; disconnect cancels its waiter and both sides release their resources.
Enforce the per-target concurrency limit only on the proxy; at the limit, forward and count further requests without waiting for a controller probe.
Measure each extracted key in UTF-8 bytes and omit only those over 4096 bytes; if no keys remain, forward without a hold call.
Serialize the call as UTF-8 JSON, and forward without calling the controller if it exceeds 1048576 bytes.
Bound the authenticated controller's request body to 1048576 bytes while reading it, independent of listener defaults or controller configuration.
For each skipped key or bypassed oversized call, log the context required by `R-PRX-132`, never the key or token.
For recognized endpoints, use a fixed path template with placeholders for every request-supplied segment, never a reconstructed raw path; omit the query, fragment and unrecognized paths.
Do not let user-controlled log fields inject log lines or grow without bounds.
The controller answers immediately when the drain has ended.
Prefer HTTP/2 for controller calls over TLS using ALPN or cleartext using h2c when available, and fall back to HTTP/1.1.
Allow concurrent hold calls without a small connection-pool cap; enforce one long poll in flight with the client's serialized state machine and reject stale responses with the existing counters.
Propagate the proxy hold span's trace context to the controller without adding identities as metric labels; finish the span on every outcome, including no matching batch, refusal, failure and cancellation.
When T-339 activates the controller route, extract the incoming trace context for controller-side work and exercise the live route's propagation.
When a connection failure or failed poll establishes controller unreachability, bypass subsequent hold calls; a hold that merely times out waiting for a queued batch is not evidence that the controller is unreachable.
After a successful authenticated poll, apply its state before clearing the bypass.

Returning from a drain publishes the original steady mode and ends deliver-before-answer and hold protection at once, without waiting for proxy acknowledgements; direct-route handover follows the existing safety checks.
Keep a return-version barrier in controller state: warn for each known proxy that has not applied it and refuse a request to stop recording until all acknowledge or are safely gone.
Persist it across controller restarts and do not clear it merely because a later status sample is missing.
The delayed proxy can continue serving its stale mode until repaired or fenced, so this is not a guarantee of immediate global rollback.

### Observability and deployment

`StatusResponse`, `Advice`, timeline and the page name the controller's desired state, pending capture, freeze progress, return barrier, membership, isolation and rule hashes.
Retain the latest accepted counter sample in controller memory per current proxy incarnation, along with its controller receipt time; a new incarnation or controller restart has no sample until it reports.
Reject delayed samples using the existing session and sample ordering, and never let a report without counts turn missing counts into zero.
Mark an available sample `CURRENT` while its active proxy is connected, `STALE` after contact is lost or the proxy is closed or fenced, and `UNAVAILABLE` when no sample exists.
Show receipt time and age for an available sample, and explain that even a connected proxy's sample can lag.
Keep safely gone proxies' last available samples visible, but do not warn that preflight is incomplete merely because they are gone.

The authenticated status JSON uses schema 2, removes `writes.refused` and `writes.since`, and shows each proxy's own sample and its availability without summing refused counts whose recording-start times differ.
Preserve the bounded unknown keys and their counts for status and preflight; a missing sample is not an empty report.
The controller page shows per-proxy refused and unknown totals and per-target hold counts with sample availability, without write paths, realms, keys or proxy identity details; it points to authenticated JSON for detail and keeps the existing page privacy and secret policy.
The approved status-page cleanup separates a responsive migration overview from full diagnostics using `view=diagnostics` on the same route.
Navigation and refresh links carry the selected view and `refresh=off`, so the required meta refresh does not discard an operator's disclosure state; the page uses neither native expand/collapse sections nor JavaScript.
The overview distinguishes desired routing from proxy acknowledgements, keeps current problems and coordination warnings visible, and labels preflight as historical; diagnostics retains every existing counter, explanation and command without changing JSON, verdicts or cutover checks.
The controller also subscribes to the existing readiness transition listener before capture monitoring starts, and schedules preflight on a worker when either cluster becomes ready.
Keep at most one automatic run active and one pending rerun, and stop scheduling during shutdown; no automatic-preflight service starts in the public proxy role.
Readiness transition and scheduler tests verify first readiness, recovery, unchanged polls, coalescing, shutdown and role isolation without depending on wall-clock delays.
Preflight warns for the unknown keys in available samples, and separately warns for every active proxy whose sample is unavailable or whose contact is lost, naming the proxy and giving the sample's age when available.
This warning does not block preflight, and it does not claim that a current sample includes writes after it.
Update every direct consumer of the removed fields, including `FreezeIT`, and document the schema migration, sample lag and the distinction between proxy-local metrics and controller samples.

Role-specific metrics expose each proxy's last applied mode, freeze and connectivity, and a controller gauge counts disconnected known members without identity labels.
Keep extension metrics on each Keycloak node, including capture and outbox state; none can report the inaccessible controller's queue.
Update spans, dashboard queries and alerts with the same role ownership, including existing rules' Prometheus fixtures.

In Kubernetes, use a `Deployment` for proxies and a single controller deployment with `Recreate`, `ReadWriteOnce` state storage, an internal Service and a protected internal ingress for the controller's whole regular port.
The ingress authenticates or restricts the whole port; it is not assumed to filter paths.
The status page can also be accessed by port-forward.
The Compose example and sandbox start both roles, and the test environment adds multiple independently addressable proxies.

## Decisions

- **D-311** Use one neutrally named, runtime-selected Quarkus JAR and image for both roles.
  Why: it preserves the module boundary and exercises the network protocol even for a single public proxy.
  Alternatives rejected: a combined runtime, or separate Maven production modules and images.
  Revisit if independent role dependencies or release cadence justify separate artifacts.
- **D-312** Persist membership, counters and barrier intent with the controller state, and re-establish polling sessions after a controller restart.
  Why: an absent proxy must remain visible and an old message must not clear a barrier.
  Alternatives rejected: forgetting silent members or relying on a timeout as fencing.
  Revisit if controller high availability replaces the single state file.
- **D-313** Distribute controller-validated rules with versioned desired state.
  Why: a new proxy already waits for configuration, and local enforcement continues during controller loss.
  Alternatives rejected: independent local rules files or asking the controller on each public write.
  Revisit if operators need independently managed proxy policy.
- **D-314** Keep proxy request admission local and move only the queue-dependent hold to the controller.
  Why: routing continues while the controller is unreachable and the controller retains the existing event-driven queue indexes.
  Alternatives rejected: copying queue keys to every proxy or making all routing calls synchronous.
  Revisit with [017](../017-in-flight-hold/spec.md).
- **D-315** Make recording start a persisted, cancellable pending operation behind the distributed freeze barrier.
  Why: an isolated proxy can hold the barrier indefinitely, so an operator request must not wait indefinitely.
  Alternatives rejected: starting capture before the acknowledgements or keeping the request open.
  Revisit if the management API adopts a common operation resource.
- **D-316** Retain one long poll with bounded, mode-dependent retry and bypass holds when controller unreachability is established.
  Why: one poll carries both configuration and counts, while repeated hold timeouts would otherwise delay public requests throughout an outage.
  Alternatives rejected: a permanent hold timeout per request or a separate connectivity protocol.
  Revisit if operators observe that reconnection or the 10-second report interval delays a switch.
- **D-317** End drain protections on an immediate return, but retain a persisted acknowledgement barrier before stopping recording.
  Why: the operator can reverse routing promptly and repair or fence a stale proxy without silently losing its subsequent changes.
  Alternatives rejected: keeping drain delivery protections until every proxy reconnects or permitting sleep while an old proxy still routes.
  Revisit if operational experience needs a stronger return guarantee.
- **D-318** Count admission before the freeze check, including a write later refused.
  Why: the freeze, routing and in-flight sample use one applied snapshot without holding a lock across the gate's asynchronous body read.
  Alternative rejected: check first and revalidate the snapshot before admission, which requires coordinating repeated asynchronous classification and its side effects.
  Revisit if conservative counts or slow request bodies materially delay drains.
- **D-319** Report proxy-owned counters as ordered, per-incarnation poll samples and show their freshness instead of treating missing samples as zero.
  Why: local counts have different lifetimes and can lag or be unavailable while a proxy is isolated.
  Alternatives rejected: combining refusal counts across recording starts or adding a separate synchronous request for each status or preflight read.
  Revisit if operators need durable or real-time cross-proxy accounting.
- **D-320** Bound the closing step's wait for reported in-flight requests by the controller's existing hold timeout after the drain deadline, and carry synchronous delivery without a gap into direct-route handover.
  Why: a slow request should not block a switch indefinitely, while an unacknowledged proxy can still route traffic and must remain a barrier.
  Alternatives rejected: waiting indefinitely for zero, treating an unresponsive proxy as gone, or adding a separate timeout option.
  Revisit if late writes or sampled-count warnings occur often enough to need a stronger in-flight request guard.

## Constitution amendment

- **CA-28** Amend `C-4`, `C-8`, `C-9` and `C-12` so the single controller owns the sequencer and per-target queues, and amend `C-10` so it coordinates desired mode while public proxies route with their individually applied modes.
  Permit several public proxies while recording, with a single controller and no automatic exclusion of an isolated proxy.
  Amend `C-11` and `C-14` so ingestion and control are on the controller's internal regular listener, proxy/controller calls use TLS and the shared secret, and the public listener remains free of control functions.
  During transitions proxies can temporarily apply different modes; existing ordering, fail-open bounds and per-request routing remain.
  Why: the public traffic path can survive a proxy loss without introducing a second sequencer.
  Affects the 027 spec, the named constitution rules and the capability restatements above.
  Alternatives rejected: retaining one public proxy while recording, or a shared distributed queue and controller election.
  Revisit when a separately specified controller HA design is adopted.

## Requirement → verification mapping

The mapping names each new and restated requirement.
Tests named for the new protocol are to be added; existing tests retain their coverage under the split roles.

| Spec requirement | Verification |
|---|---|
| `R-CFG-1`, `R-CFG-5`, `R-CFG-7`, `R-CFG-16`, `R-CFG-18`, `R-CFG-19`, `R-PRX-115` | Existing `ConfigTest`, `InMemoryEventStoreTest`, `SpillStartTest` and `ReferencePageTest`; `RoleConfigTest`: role-specific options, controller and proxy hold timeout uses and defaults, store ownership and required role |
| `R-CFG-3`, `R-SPI-16`, `R-SPI-96`, `R-SPI-97` | Existing extension `SwitchyardConfigTest`, `CaptureIT` and `ApplyIT`; `NodeDepartureIT`: controller URL, old option alone and with the new option, inactive extension and Keycloak startup |
| `R-CFG-12`, `R-CFG-13`, `R-CFG-20`, `R-STA-21` | Existing `WriteRulesTest`, `RulesReloadTest`, `WriteGateTest`, `StateFileTest` and `ReferencePageTest`; new `ProxyRulesTest`: validation, invalid reload, propagation, isolated members, hash, timeline and warning reset |
| `R-PRX-116` | New `ControllerClientTest`: mismatch assumes sleeping and no freeze; matching versions apply the snapshot |
| `R-PRX-117`, `R-PRX-118`, `R-PRX-119`, `R-PRX-120`, `R-PRX-121`, `R-PRX-122`, `R-PRX-123`, `R-PRX-141` | New `ProxyMembershipTest`, `ControllerClientTest` and `ProxyHaIT`: joins, applied-before-acknowledged snapshots, persistence, first readiness, isolation and reconnect |
| `R-PRX-124`, `R-PRX-125`, `R-PRX-126`, `R-PRX-127`, `R-PRX-128`, `R-PRX-129`, `R-PRX-130` | `LifecycleTest` covers readiness during the delay and an in-flight request; `ControllerClientTest` covers departure and its bounded retries; `ProxyMembershipTest` and `RoleRoutesTest` cover fencing, incarnation, reordered messages, restart and stale sessions. The full shutdown sequence with configuration changes during the wait is not covered by one integrated test. |
| `R-PRX-131`, `R-STA-35`, `R-STA-36`, `R-CAP-23`, `R-CAP-24` | New `ControllerClientTest` and `CaptureBarrierTest`: one poll, retry, timeout, freeze acknowledgements and release, pending and cancelled start, join and restart |
| `R-PRX-132`, `R-PRX-133`, `R-PRX-134`, `R-PRX-135`, `R-PRX-19` | Existing `HoldTest`, `RequestHoldTest` and `FlowsIT`; new `ControllerHoldTest` and `ProxyHaIT`: UTF-8 key and serialized-call limits at and over the boundary, multibyte keys, partial omission, safe warning context and path templates, timeout, outage bypass and recovery |
| `R-PRX-21`, `R-PRX-22`, `R-TRC-8` | `RequestHoldTest`, `ControllerHoldTest`, `HttpControllerTransportTest`, `ProxyCountersTest`, `StatusTest` and `StatusPageTest`: per-proxy per-target hold counts and availability, overflow, span completion and propagation, concurrent holds alongside one poll over HTTP/2 and HTTP/1.1 with and without TLS |
| `R-PRX-136`, `R-PRX-137`, `R-PRX-138`, `R-PRX-139`, `R-PRX-42`, `R-PRX-44`, `R-PRX-46` | `CutoverTest`, `CutoverRunTest` and `ProxyHaIT`: zero before the bound, nonzero at and beyond it, non-default timeout, missing or stale closing sample, fencing, joining, deadline move and restart, target readiness and queue checks, force and warning context; retain `DrainingIT` |
| `R-PRX-140`, `R-PRX-10`, `R-PRX-11`, `R-DLV-8` | `CutoverRunTest`, `IngestionTest` and `RouteHandoverTest`: deterministic concurrent ingestion at the closing-to-direct transition, synchronous forwarding through handover, forward timeout and failed state write; retain `CutoverTest`, `DrainingIT`, `DeliveryTest`, `InMemoryEventStoreTest`, `RouteRoutesTest` and `ProxyHaIT` for return and barriers |
| `R-STA-37`, `R-DOC-61` | New `ProxyHaIT` and existing `FileStateStoreTest`: restart, lost queue and absent state; documentation review checks resync and external fencing |
| `R-PRX-9`, `R-PRX-142`, `R-PRX-143`, `R-PRX-144` | New `RoleRoutesTest`: role listeners, authentication, body limits and absence of public control paths; existing `ManagementMetricsTest` and `LifecycleTest` |
| `R-STA-39` | `RoleConfigTest` and `RoleRoutesTest`: the proxy's actual management root returns the identification page without a secret, no versions or operational status, and the required headers; the controller's management root does not serve the proxy's page, and the public listener keeps routing normally |
| `R-STA-38`, `R-MET-33`, `R-MET-34`, `R-MET-35` | Existing `StatusResponseTest`, `ManagementMetricsTest`, `TracingIT` and `dev/promtool.sh`; new `ProxyMetricsTest`: role-local state, isolation, label bounds, spans, dashboard and alerts |
| `R-SBX-30`, `R-SBX-31`, `R-K8S-3` | `dev/ci.sh kubernetes` and new `RoleRoutesTest`: roles, Service, ingress, volume, `Recreate`, protected controller port and management endpoints; documentation review checks fencing and port-forward |
| `R-DOC-62`, `R-TST-21`, `R-CMP-1`, `R-CMP-2`, `R-SBX-2`, `R-SBX-22`, `R-SBX-26` | `dev/ci.sh compose docs lint`, existing `SandboxIT` and new `ProxyHaIT`; review the example's guide and documentation against the spec and personas |
| `R-CAP-7`, `R-CAP-10`, `R-PRX-53`, `R-PRX-56`, `R-PRX-57` | Existing `CaptureMonitorTest`, `CutoverTest`, `CaptureAdoptionTest` and `WriteGateTest`; new `CaptureBarrierTest` and `ProxyRulesTest`: pending start, release, recording refusal and local freeze enforcement; role-routing tests cover a counted refusal, its release, no hold or upstream call, and a concurrent snapshot change |
| `R-CAP-12`, `R-CAP-18` | Existing `NodeReportsTest`, `NodeReporterTest`, `MultiNodeIT`, `StatelessIT`, `StatusTest`, `StatusPageTest`, `StateFileTest`, `AdviceTest` and `OperatingIT`: reports to the controller and capture advice |
| `R-PRX-15`, `R-PRX-28`, `R-PRX-29`, `R-PRX-30`, `R-PRX-31`, `R-PRX-32`, `R-PRX-33`, `R-PRX-34`, `R-PRX-35`, `R-PRX-51`, `R-PRX-100` | Existing `FileStateStoreTest`, `StateFileTest`, `CaptureAdoptionTest`, `CaptureMonitorTest`, `CutoverTest`, `WriteGateTest` and `OperatingIT`; extend state tests for migration, membership, barriers and failed writes |
| `R-PRX-49`, `R-PRX-50`, `R-PRX-52` | `LifecycleTest`, `ControllerClientTest`, `CaptureMonitorTest`, `FileStateStoreTest`, `ShutdownReportTest` and `RoleRoutesTest`: readiness at pre-shutdown, in-flight completion, departure, controller recovery and warnings; the full shutdown ordering is not covered by one integrated test, as noted for `R-PRX-124` above |
| `R-ING-1`, `R-ING-2` | Existing `IngestionTest`: controller listener, sequence and outcomes; new `RoleRoutesTest` checks authentication and listener isolation |
| `R-STA-1`, `R-STA-2`, `R-STA-16`, `R-STA-17`, `R-STA-18`, `R-STA-19`, `R-STA-22`, `R-PRE-12` | `ProxyCountersTest`, `ProxyMembershipTest`, `ControllerClientTest`, `RoleRoutesTest`, `StatusTest`, `StatusWritesTest`, `StatusPageTest`, `StatusPageSecretTest`, `PreflightTest` and `FreezeIT`: poll bounds with full rules and escaped keys, accepted and reordered samples, restart and replacement, availability and sample age, schema-2 migration, per-proxy totals and page privacy, unknown keys and incomplete preflight warnings for active but not safely gone proxies; retain `StateFileTest`, `FileStateStoreTest`, `LifecycleTest` and `OperatingIT` |
| Status-page presentation: `R-STA-2`, `R-STA-3`, `R-STA-4`, `R-STA-5`, `R-STA-8`, `R-STA-11`, `R-STA-12`, `R-STA-13`, `R-STA-19`, `R-STA-23`, `R-STA-30`, `R-STA-31`, `R-STA-32`, `R-STA-33`, `R-STA-34` | `StatusPageTest`, `StatusPageSecretTest`, `StatusWritesTest` and `ReplicationSectionTest`: compact overview, complete diagnostics, historical preflight, prominent current problems, view and refresh persistence, escaped values and the same restricted view and privacy headers for both views |
| `R-PRX-72` | Existing spill and configuration tests, including `SpillStartTest`, and the image smoke test: controller-owned, separate spill and state directories |
| `R-DOC-3`, `R-DOC-19`, `R-DOC-20`, `R-DOC-28`, `R-DOC-37`, `R-DOC-57`, `R-DOC-58` | `dev/ci.sh docs lint` and documentation review: TLS, safe rollout, state loss and operator recovery |
| `R-MET-9`, `R-MET-13`, `R-MET-14`, `R-TRC-2`, `R-TRC-8` | Existing `ManagementMetricsTest`, `MetricsIT`, `StateMetricsTest`, `IngestionMetricsTest`, `RequestHoldTest`, `WriteGateTest` and `TracingIT`; new `ProxyMetricsTest` checks split ownership |
| `R-REL-3`, `R-REL-5` | `./mvnw -B package`, distribution ZIP review, image smoke in full verify, `SandboxIT` and `podman inspect`: one executable with the required names and shared image definition |

Proxy unit and Quarkus tests run in the default `verify`.
The new environment-owning `ProxyHaIT` belongs in the `extended` profile and is excluded from the default run; the ordinary shared end-to-end environment uses one public proxy and one controller.
Run `dev/ci.sh verify` at the feature's end, report its runtime against the testing budget, and run `./mvnw -B verify -Pextended` at least once after the complete implementation.

## Documents to update

At implementation, update the operations and architecture guides, reference, threat model, PRFAQ, release notes, README, examples, sandbox, metrics dashboard and alerts.
Update the configuration, capture, ingestion, routing, queue, write-freeze, state-and-status, observability, sandbox-and-tests, CI-and-release, documentation and developer-guide capability files in the feature's last task.
Review the roadmap, limitations `L-4` and `L-33`, feedback, personas, slides, code map and `ArchitectureTest` against the delivered behavior.
The approved constitution amendment remains in the decision log and its rule is folded into the constitution.

## Risks

- Controller state loss and forced replacement still need external fencing; one state file and `Recreate` are not a distributed lock.
- During controller loss, established proxies can serve stale routing and rules indefinitely; a new proxy cannot serve, and holds fail open once the loss is established.
- Remaining drain time is calculated at the controller and starts at receipt; network delay and a controller restart can affect when an isolated proxy reaches closing.
- A known proxy can indefinitely block recording, completion of a switch or stopping capture until it reconnects, departs or is safely fenced.
- A rule reload or immediate return can temporarily leave proxies enforcing different snapshots; status must identify laggards, not report convergence prematurely.
- Existing queued changes can be lost with the controller, including on the proxy route outside a drain; this plan adds no durable queue or quorum.
