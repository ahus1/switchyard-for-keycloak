# 027 Proxy high availability

Status: draft; not reviewed.

## Goal

An operator can run several Switchyard proxies for public traffic while Switchyard sleeps or records, so the loss or restart of one proxy does not stop users.
One Switchyard controller coordinates the proxies and runs the sequencer; losing it can still lose queued changes, but an established proxy continues serving with its last configuration.
This is the first stage of proxy high availability, prompted by a concern raised in the community chat and built on the direct route of [026](../026-durable-replication/spec.md).

Personas: the administrator needs a deployment and upgrade procedure that works the first time; the on-call SRE needs to see which instances and changes need attention; the security reviewer needs the new connections and failure behaviour explained; the application owner needs to know what users may notice.

## Scope

In scope:

- Multiple public proxies and one controller, shipped in one image and run as separate instances.
- Desired state, proxy membership, the freeze and hold, cutover, controller loss and recovery.
- The extension's controller address, the management endpoints, status, metrics and tracing, examples and user documentation.

Out of scope:

- A combined proxy and controller instance, rejected because two combined instances cannot update without sharing the state file and testing one process would not exercise the communication between roles.
- A surviving queue, controller leader election and controller high availability, the later stage on the [roadmap](../../roadmap.md#not-scheduled).
- Scaling sequencer throughput; this feature scales availability of public traffic.
- Canary routing ([012](../012-canary/spec.md)), a third-party data plane, and the request-in-flight hold ([017](../017-in-flight-hold/spec.md)).
- Defined behaviour beyond the sleeping, not-frozen assumption while Switchyard versions differ; version overlap is permitted only while Switchyard sleeps.

## Terms

- **Proxy**: an instance serving public traffic, enforcing the freeze and asking the controller about the hold.
- **Controller**: the single instance serving the management API and running the sequencer and the cutover state machine.
- **Desired state**: the mode, capture and freeze state, drain timing and custom rules the controller distributes to proxies, with a version to acknowledge.
- **Safely gone**: a proxy that the controller can exclude from acknowledgements because it can no longer serve public requests.
- **Freeze status**: not frozen, freezing or frozen; frozen means every known proxy has applied the freeze or is safely gone, not that requests admitted earlier have finished.

## Requirements

The new requirements are intentionally unnumbered for this draft.
Existing IDs identify the requirements that this feature proposes to restate; numbering new requirements is deferred.

### Roles and configuration

Capabilities: [Configuration](../../capabilities/configuration.md), [CI and release](../../capabilities/ci-and-release.md), [Ingestion and nodes](../../capabilities/ingestion-and-nodes.md).

- THE deployment SHALL run the proxy and controller as separate instances of one container image, with an explicit `role=proxy|controller` and no default.
  Why: separate instances exercise the same inter-role protocol in every deployment and let public proxies roll independently of the controller.
- THE proxy SHALL route public traffic to `BLUE` and `GREEN`, enforce the freeze and call the controller for the hold; THE controller SHALL run the sequencer, queue, spill, state file and cutover state machine.
- THE proxy SHALL read its own `BLUE`, `GREEN` and controller targets from configuration and SHALL NOT need the queue, sequence IDs, spill or a state volume.
- WHEN a Keycloak node sends a batch to Switchyard, THE extension SHALL send it to the controller using `controller-url` instead of `proxy-url`.
- IF the removed `proxy-url` option is set, THEN THE extension SHALL log an error naming `controller-url`, stay inactive and allow Keycloak to start, as for other extension configuration errors.
- THE controller SHALL read and validate the custom rules file, and distribute the validated rules as desired state for proxies to enforce locally (user decision).
  WHEN the operator reloads the file, THE controller SHALL keep the previous rules if the new file is invalid, and otherwise publish the new rules to proxies.
  THE status SHALL show each known proxy's applied rules and warn while a proxy has not applied the new rules.
  Proxies may temporarily enforce different rules during propagation; an isolated proxy keeps its last applied rules.
- WHEN a proxy receives state from a controller of a different Switchyard version, THE proxy SHALL assume Switchyard is sleeping and not enforce the freeze.
  Different versions may overlap only while Switchyard sleeps; other behaviour during a mismatch is undefined.

### State, membership and freeze

Capabilities: [State and status](../../capabilities/state-and-status.md), [Write freeze](../../capabilities/write-freeze.md), [Routing and cutover](../../capabilities/routing-and-cutover.md).

- THE controller SHALL distribute desired state to proxies by long polling, using an instance ID and the version each proxy has applied.
  EACH poll SHALL also report the proxy's in-flight request count per target; IF no state change is available, THE controller SHALL respond within 10 seconds so the proxy can report again (user decision).
- WHEN a proxy receives desired state, THE proxy SHALL apply it before its next poll, which acknowledges the applied version.
- WHEN a desired-state change requires all proxies to apply it, THE controller SHALL wait for acknowledgements from every known proxy, including one that has just joined, or until an unresponsive proxy is safely gone (user input).
  A proxy's first configuration can become stale before it becomes ready; the controller considers the newer state applied only when that proxy reports it.
- BEFORE sending a proxy its first configuration, THE controller SHALL record that proxy's membership so it survives a controller restart.
- WHEN a proxy starts without desired state, THE proxy SHALL remain unready and receive no public traffic until it has received and applied its first configuration from the controller (user decision).
- WHEN an established proxy loses contact with the controller, THE proxy SHALL continue serving with its last applied state without a time limit (user decision).
  It SHALL NOT derive a new desired state from Keycloak capture reports while the controller is unreachable.
- WHEN an isolated proxy reconnects, THE proxy SHALL apply and acknowledge the controller's current state.
- WHEN a proxy shuts down gracefully, THE proxy SHALL become unready and keep serving for the existing shutdown delay, then stop accepting new connections, continue receiving and applying controller configuration while waiting for in-flight requests to finish, and then tell the controller it is leaving (user decision).
- THE controller SHALL remember each known proxy across controller restarts and SHALL NOT exclude it from acknowledgements merely because it has not been heard from (user decision).
  A proxy is safely gone after a graceful departure or verified external fencing; the means of fencing remain open.
  Why: an isolated proxy may still serve with stale mode or freeze rules.
- WHEN an operator has verified that a missing proxy is externally fenced, THE controller SHALL provide an authenticated REST endpoint for the operator to report that proxy as safely gone (user decision).
  THE operator SHALL ensure that the fenced proxy cannot resume serving stale state (user decision).
- IN Kubernetes, THE proxy SHALL use its Pod UID as its identity and a new random incarnation ID for each process start.
  WHEN a proxy restarts in the same Pod, THE controller SHALL recognize the new incarnation and count its state as applied only after it reports that state (user input).
  A replacement Pod has a different identity and SHALL NOT automatically retire the old Pod.
- THE controller SHALL remember the current incarnation across its own restarts and SHALL reject acknowledgements and departures from recognized earlier incarnations of the same Pod.
- THE controller SHALL assign monotonically increasing counters per proxy and keep them across controller restarts (user decision).
  A process SHALL first obtain a counter bound to its incarnation from the controller and then register with that counter; issuing the counter SHALL NOT itself replace the current incarnation.
  THE controller SHALL accept a different incarnation only with a counter greater than the last accepted registration, while allowing an identical registration to be retried.
  THE controller SHALL also assign a counter to each state update and require the proxy to echo it after applying the update.
  Arrival, departure and status updates SHALL use counters as needed so a delayed message cannot undo a later one (user decision).
  A departure SHALL advance the counter and close that registration, so a delayed retry cannot register the departed incarnation again.
  A delayed acknowledgement SHALL NOT move the controller's acknowledged counter backwards, and a delayed departure from an earlier incarnation SHALL NOT remove a newer one.
- THE controller SHALL keep a small history of earlier incarnations for each Pod and SHALL reject their delayed registrations (user decision).
- THE proxy SHALL keep at most one long poll in flight and retry a failed poll about every second during a drain or its closing step, and outside these steps back off to an interval of at most 10 seconds (user decision).
  Retries use jitter, and a short connection timeout prevents an unreachable controller from indefinitely delaying the next attempt.
- THE status SHALL derive the freeze as not frozen, freezing or frozen from the desired state and the acknowledgements of known proxies; WHEN every known proxy has applied the freeze or is safely gone, THE controller SHALL report frozen without waiting for requests admitted under the previous rules (user decision).
  Why: the proxy cannot always tell whether a disconnected request has finished its work in Keycloak.
- WHEN the freeze is released but a known proxy has not applied the release, THE status SHALL warn that the proxy may still enforce it.
- BEFORE making a Keycloak cluster record, THE controller SHALL wait for every known proxy to apply the freeze or be safely gone.
  BEFORE releasing the freeze, THE controller SHALL establish that recording has stopped (user decision).
- WHEN an operator requests recording and the controller is waiting for proxies to apply the freeze, THE controller SHALL return a pending status promptly, show which proxies block recording, and allow the operator to cancel the pending start (user decision).
  Recording starts only after the freeze barrier clears.

### Routing, hold and controller loss

Capabilities: [Routing and cutover](../../capabilities/routing-and-cutover.md), [Queue and delivery](../../capabilities/queue-and-delivery.md).

- WHILE a drain or its closing step is active, WHEN a public request names keys covered by the hold, THE proxy SHALL ask the controller whether a batch for those keys is still on its way to the request's target, and SHALL wait for the answer within the hold timeout.
- WHILE the mode is steady, THE proxy SHALL NOT call the controller for the hold, whether replication uses the proxy or direct route.
  Why: the current hold applies during the drain and closing step, not during steady routing.
- WHEN a hold call times out, THE proxy SHALL forward the request, as the existing hold does.
- WHILE the proxy has established that the controller is unreachable, THE proxy SHALL forward requests without waiting for a hold call (user decision).
  AFTER a successful authenticated long poll, THE proxy SHALL apply the received state before resuming holds where that state requires them.
  A silently dropped connection may take a timeout to detect, and a request forwarded without a hold may see a change that has not yet reached its target.
- WHILE draining, THE controller SHALL send the remaining drain time with its state updates, and EACH proxy SHALL keep a local countdown from the last update (user decision).
- WHEN the drain time changes, THE controller SHALL publish the updated time as a new configuration (user decision).
- WHEN the countdown expires, THE proxy SHALL stop routing new requests to the drained-from cluster, even if the controller is unreachable, and SHALL continue the hold as in the closing step.
  The controller remains responsible for completing the cutover.
  Regular requests already go to the drained-to cluster from the start of the drain; the countdown mainly bounds authentication flow continuations routed back to the drained-from cluster.
- DURING the closing step, THE controller SHALL wait until each known proxy has applied the closing state and reports zero in-flight requests to the drained-from cluster, or is safely gone, before completing the cutover (user input).
  As today, work may still run in Keycloak after a request is no longer visible to its proxy.
- WHEN an operator returns a drain or its closing step to the mode it came from, THE controller SHALL end drain-time delivery protections immediately and MAY restore the direct route without waiting for all proxies to apply the return (user decision).
  THE controller SHALL answer that no hold is needed to a proxy that still asks about the ended drain.
  THE status SHALL warn about each known proxy that has not applied the return, and THE controller SHALL refuse to stop recording until every known proxy has applied it or is safely gone.
  The operator repairs or fences a missing proxy to make the return effective everywhere.
- WHILE not draining, loss of controller contact SHALL NOT by itself change the proxy's mode.
- WHEN the controller loses its queue, THE status and operator guidance SHALL identify that queued changes may need a resync; a failed node send follows the existing outbox or logging behaviour of `R-SPI-72`.
  Why: the queue is not durable, and a slow or unreachable controller is not necessarily a lost one.
  Recovery follows the existing procedure for a proxy restart: a crash may leave no record of the affected users or sessions (`L-4`).
- THE operator guidance SHALL explain that a controller whose state storage is lost may no longer know about established proxies, including isolated ones that still serve, and that the operator must check or fence those proxies before relying on a replacement controller (user decision).
  This recovery relies on the operator; the controller does not enforce a separate lost-membership recovery gate.

### Endpoints, observability and deployment

Capabilities: [State and status](../../capabilities/state-and-status.md), [Observability](../../capabilities/observability.md), [Sandbox and tests](../../capabilities/sandbox-and-tests.md), [Documentation](../../capabilities/docs.md).

- THE controller's regular HTTP port SHALL serve ingestion, the management API, the status page and proxy-to-controller calls, without serving public Keycloak traffic.
- THE controller SHALL authenticate machine-to-machine and management calls with the shared secret; the status page retains its existing access policy.
- EACH role's management port SHALL serve its health checks and metrics; the proxy's management port SHALL NOT serve the controller's API.
- THE status SHALL show the state and acknowledgement of each known proxy and the hash of its installed custom rules, and SHALL identify a proxy that delays a switch or is isolated.
- THE controller SHALL expose a gauge counting known proxies that have lost contact, without a proxy identity label (user input).
  Losing contact does not mean the proxy is safely gone; the status identifies individual proxies.
- WHILE the controller is unreachable, THE proxy and extension metrics SHALL remain available from their own management ports and show the proxy's last applied mode and freeze, and the extension's current capture state, send failures and outbox where supported (user input).
  They do not reveal the controller's queue while it is unreachable.
- THE metrics and spans SHALL be named for what each role measures; the dashboard and alerts SHALL follow any renames in the same release.
- THE Kubernetes example SHALL roll public proxies without a state volume and replace the single controller with `Recreate`, using a `ReadWriteOnce` state volume.
  Why: only the controller writes the state file, so overlapping controller instances would risk losing timeline entries (`L-33`).
  THE operator guidance SHALL require fencing the old controller before forcing a replacement when its termination cannot be established; these settings alone do not prevent overlap after a node partition or force deletion.
- THE Kubernetes example SHALL provide an internal Service for proxy and extension calls and an internal ingress for operator access to the controller's whole regular HTTP port, protected by network access controls or ingress authentication (user decision).
  Operators can also use port-forwarding.
- THE examples, operations guide, architecture guide, reference, threat model, PRFAQ and release notes SHALL describe the split roles, their configuration, rollout, failure behaviour and operator actions.
  THE operator guidance SHALL describe the hold bypass while the controller is unreachable and that a new proxy cannot serve until it receives its first configuration, even while Switchyard sleeps.
- THE tests SHALL exercise multiple proxies and a controller, their desired-state acknowledgements and in-flight counts, joining and departure including delayed messages, pending and cancelled recording, freeze and rules propagation, hold bypass and recovery, a switch and rollback with an isolated proxy, drain countdown expiry during controller loss, controller recovery, and the configuration and authentication changes.

## Restated and withdrawn from earlier specs

The exact replacement text is to be completed during review, before approval.
No frozen feature or capability is changed by this draft.

- `R-SPI-16` and `R-CFG-3` (proposed restatement): the extension uses `controller-url`, and the removed `proxy-url` is diagnosed.
- `R-PRX-19` (proposed restatement): each proxy consults the controller for the hold while draining.
- `R-CFG-12` and `R-CFG-13` (proposed restatement): the controller reads, validates and reloads the custom rules file, and distributes its rules to proxies.
- `R-CAP-7`, `R-CAP-10`, `R-PRX-56` and `R-PRX-57` (proposed restatement): recording starts after the distributed freeze barrier, a pending start is visible and cancellable, and recording cannot stop while a known proxy has not applied a return from a drain.
- `R-PRX-42` and `R-PRX-44` (proposed restatement): each proxy keeps a drain countdown and stops routing to the drained-from cluster when it expires; the controller coordinates the closing step.
- `R-PRX-11` and `R-DLV-8` (proposed restatement): a return from a drain ends drain-time delivery protections immediately, even while proxies are applying the return.
- `R-PRX-28` and related state-file requirements (proposed restatement): the controller owns the state file and proxies receive desired state from it.
- `R-PRX-50` (proposed restatement): a gracefully departing proxy retains the shutdown delay and waits for its in-flight requests before notifying the controller.
- `R-K8S-3` (proposed restatement): proxies roll without a state volume; the controller uses `Recreate` and `ReadWriteOnce`.
- Other affected status, endpoints, configuration and observability requirements need identification in review.

## Constitution and limitations that this changes

- `C-12` and `CA-25` currently permit multiple proxies only while sleeping; this draft proposes an amendment for multiple public proxies while recording, with a single controller and sequencer.
- `C-8` and `C-9` currently assign queues and delivery to the proxy; review an amendment assigning them to the controller while preserving ordering and bidirectional symmetry.
- `C-10` currently assigns routing decisions to the proxy; review an amendment distinguishing the controller's desired mode from each proxy's locally applied routing, including transitions between modes.
- `C-11` currently places ingestion, status and cutover on the proxy's management interface; this draft proposes an amendment for the controller's regular port while keeping control functions off the public proxy.
- Refusal of public requests when safe routing cannot be established must be reviewed against the request-path safety rule `C-5`; no constitution amendment is made by this draft.
- `L-4` narrows: a public proxy restart no longer loses the controller's queue, but losing the controller still can.
- `L-33` narrows for normal Kubernetes rollouts with `Recreate`, but exceptional overlap remains possible and requires operator fencing.

After this spec is approved, review the constitution amendments and fold their approved rules into the constitution (user input).

## Assumptions

- Two to five proxies per controller is a typical deployment size, not a limit; still open for validation.
- An operator keeps Switchyard asleep throughout a version overlap; behaviour beyond the stated mismatch rule is undefined.
- A proxy can reach the controller over an internal network.
  An operator can access the controller's status page and management API through a protected internal ingress or port-forward (user input).
- A normal container restart in the same Kubernetes Pod terminates the previous container incarnation before the new one serves.

## Ideas for the plan

- The image may contain one JAR or separate JARs for the two roles; choose the simpler packaging and launch mechanism.
- Persist proxy membership and use a departure or fencing protocol that does not exclude a proxy while it can still serve.
- The central hold call takes keys and a target without a lock; leave a seam for [017](../017-in-flight-hold/spec.md) to coordinate requests in flight later.
- Streaming keys to every proxy with acknowledgements was considered and rejected for this stage: it puts proxies on the batch path and still needs ordering of competing requests for 017.
- Exact metric names, port options, the connection timeout and retry jitter, remaining option ownership and the verification mapping belong in the plan.

## Open questions

None.
