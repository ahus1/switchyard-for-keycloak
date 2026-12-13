# 027 Proxy high availability

Status: accepted; frozen.

The T-329 requirement numbering and restatements below are approved.
The bounded closing-wait revision is approved.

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

New requirements have their own IDs.
Existing requirements that this feature restates are in the section below.

### Roles and configuration

Capabilities: [Configuration](../../capabilities/configuration.md), [CI and release](../../capabilities/ci-and-release.md), [Ingestion and nodes](../../capabilities/ingestion-and-nodes.md).

- **R-CFG-18** THE deployment SHALL run the proxy and controller as separate instances of one container image, with an explicit `role=proxy|controller` and no default.
  Why: separate instances exercise the same inter-role protocol in every deployment and let public proxies roll independently of the controller.
- **R-PRX-115** THE proxy SHALL route public traffic to `BLUE` and `GREEN`, enforce the freeze and call the controller for the hold; THE controller SHALL run the sequencer, queue, spill, state file and cutover state machine.
- **R-CFG-19** THE proxy SHALL read its own `BLUE`, `GREEN` and controller targets from configuration and SHALL NOT need the queue, sequence IDs, spill or a state volume.
- **R-SPI-96** WHEN a Keycloak node sends a batch to Switchyard, THE extension SHALL send it to the controller using `controller-url` instead of `proxy-url`.
- **R-SPI-97** IF the removed `proxy-url` option is set, THEN THE extension SHALL log an error naming `controller-url`, stay inactive and allow Keycloak to start, as for other extension configuration errors.
- **R-CFG-20** THE controller SHALL read and validate the custom rules file, and distribute the validated rules as desired state for proxies to enforce locally (user decision).
  WHEN the operator reloads the file, THE controller SHALL keep the previous rules if the new file is invalid, and otherwise publish the new rules to proxies.
  THE status SHALL show each known proxy's applied rules and warn while a proxy has not applied the new rules.
  Proxies may temporarily enforce different rules during propagation; an isolated proxy keeps its last applied rules.
- **R-PRX-116** WHEN a proxy receives state from a controller of a different Switchyard version, THE proxy SHALL assume Switchyard is sleeping and not enforce the freeze.
  Different versions may overlap only while Switchyard sleeps; other behaviour during a mismatch is undefined.

### State, membership and freeze

Capabilities: [Capture](../../capabilities/capture.md), [State and status](../../capabilities/state-and-status.md), [Write freeze](../../capabilities/write-freeze.md), [Routing and cutover](../../capabilities/routing-and-cutover.md).

- **R-PRX-117** THE controller SHALL distribute desired state to proxies by long polling, using an instance ID and the version each proxy has applied.
  EACH poll SHALL also report the proxy's in-flight request count per target; IF no state change is available, THE controller SHALL respond within 10 seconds so the proxy can report again (user decision).
  EACH poll SHALL also report the proxy's local hold, refused-write and unknown-write counts (`R-PRX-21`, `R-PRX-22`, `R-STA-18`).
- **R-PRX-118** WHEN a proxy receives desired state, THE proxy SHALL apply it before its next poll, which acknowledges the applied version.
- **R-PRX-119** WHEN a desired-state change requires all proxies to apply it, THE controller SHALL wait for acknowledgements from every known proxy, including one that has just joined, or until an unresponsive proxy is safely gone (user input).
  A proxy's first configuration can become stale before it becomes ready; the controller considers the newer state applied only when that proxy reports it.
- **R-PRX-120** BEFORE sending a proxy its first configuration, THE controller SHALL record that proxy's membership so it survives a controller restart.
- **R-PRX-121** WHEN a proxy starts without desired state, THE proxy SHALL remain unready and receive no public traffic until it has received and applied its first configuration from the controller (user decision).
- **R-PRX-122** WHEN an established proxy loses contact with the controller, THE proxy SHALL continue serving with its last applied state without a time limit (user decision).
  It SHALL NOT derive a new desired state from Keycloak capture reports while the controller is unreachable.
- **R-PRX-123** WHEN an isolated proxy reconnects, THE proxy SHALL apply and acknowledge the controller's current state.
- **R-PRX-124** WHEN a proxy shuts down gracefully, THE proxy SHALL become unready and keep serving for the existing shutdown delay, then stop accepting new connections, continue receiving and applying controller configuration while waiting for in-flight requests to finish, and then tell the controller it is leaving (user decision).
- **R-PRX-125** THE controller SHALL remember each known proxy across controller restarts and SHALL NOT exclude it from acknowledgements merely because it has not been heard from (user decision).
  A proxy is safely gone after a graceful departure or verified external fencing; the means of fencing remain open.
  Why: an isolated proxy may still serve with stale mode or freeze rules.
- **R-PRX-126** WHEN an operator has verified that a missing proxy is externally fenced, THE controller SHALL provide an authenticated REST endpoint for the operator to report that proxy as safely gone (user decision).
  THE operator SHALL ensure that the fenced proxy cannot resume serving stale state (user decision).
- **R-PRX-127** IN Kubernetes, THE proxy SHALL use its Pod UID as its identity and a new random incarnation ID for each process start.
  WHEN a proxy restarts in the same Pod, THE controller SHALL recognize the new incarnation and count its state as applied only after it reports that state (user input).
  A replacement Pod has a different identity and SHALL NOT automatically retire the old Pod.
- **R-PRX-128** THE controller SHALL remember the current incarnation across its own restarts and SHALL reject acknowledgements and departures from recognized earlier incarnations of the same Pod.
- **R-PRX-129** THE controller SHALL assign monotonically increasing counters per proxy and keep them across controller restarts (user decision).
  A process SHALL first obtain a counter bound to its incarnation from the controller and then register with that counter; issuing the counter SHALL NOT itself replace the current incarnation.
  THE controller SHALL accept a different incarnation only with a counter greater than the last accepted registration, while allowing an identical registration to be retried.
  THE controller SHALL also assign a counter to each state update and require the proxy to echo it after applying the update.
  Arrival, departure and status updates SHALL use counters as needed so a delayed message cannot undo a later one (user decision).
  A departure SHALL advance the counter and close that registration, so a delayed retry cannot register the departed incarnation again.
  A delayed acknowledgement SHALL NOT move the controller's acknowledged counter backwards, and a delayed departure from an earlier incarnation SHALL NOT remove a newer one.
- **R-PRX-130** THE controller SHALL keep a small history of earlier incarnations for each Pod and SHALL reject their delayed registrations (user decision).
- **R-PRX-131** THE proxy SHALL keep at most one long poll in flight and retry a failed poll about every second during a drain or its closing step, and outside these steps back off to an interval of at most 10 seconds (user decision).
  Retries use jitter, and a short connection timeout prevents an unreachable controller from indefinitely delaying the next attempt.
- **R-STA-35** THE status SHALL derive the freeze as not frozen, freezing or frozen from the desired state and the acknowledgements of known proxies; WHEN every known proxy has applied the freeze or is safely gone, THE controller SHALL report frozen without waiting for requests admitted under the previous rules (user decision).
  Why: the proxy cannot always tell whether a disconnected request has finished its work in Keycloak.
- **R-STA-36** WHEN the freeze is released but a known proxy has not applied the release, THE status SHALL warn that the proxy may still enforce it.
- **R-CAP-23** BEFORE making a Keycloak cluster record, THE controller SHALL wait for every known proxy to apply the freeze or be safely gone.
  BEFORE releasing the freeze, THE controller SHALL establish that recording has stopped (user decision).
- **R-CAP-24** WHEN an operator requests recording and the controller is waiting for proxies to apply the freeze, THE controller SHALL return a pending status promptly, show which proxies block recording, and allow the operator to cancel the pending start (user decision).
  Recording starts only after the freeze barrier clears.

### Routing, hold and controller loss

Capabilities: [Routing and cutover](../../capabilities/routing-and-cutover.md), [Queue and delivery](../../capabilities/queue-and-delivery.md).

- **R-PRX-132** WHILE a drain or its closing step is active, WHEN a public request names keys covered by the hold, THE proxy SHALL ask the controller whether a batch for those keys is still on its way to the request's target, and SHALL wait for the answer within the hold timeout.
  IF an extracted key exceeds 4 KiB in UTF-8, THE proxy SHALL omit that key, continue the hold for the remaining keys, and log a warning without the key or token.
  IF the serialized hold call exceeds 1 MiB in UTF-8, THE proxy SHALL forward the request without waiting for the hold and log a warning without keys or tokens.
  EACH warning SHALL identify the scenario and its consequence, measured size and limit, target cluster, request method and endpoint category, and trace ID when available, without logging keys or tokens.
  It SHALL include a sanitized path when the endpoint is recognized, replacing request-supplied path segments with placeholders and omitting the query and fragment; otherwise it SHALL omit the path.
  The warning for an oversized key SHALL also name its source, such as a cookie, token parameter, bearer token or path.
- **R-PRX-133** WHILE the mode is steady, THE proxy SHALL NOT call the controller for the hold, whether replication uses the proxy or direct route.
  Why: the current hold applies during the drain and closing step, not during steady routing.
- **R-PRX-134** WHEN a hold call times out, THE proxy SHALL forward the request, as the existing hold does.
- **R-PRX-135** WHILE the proxy has established that the controller is unreachable, THE proxy SHALL forward requests without waiting for a hold call (user decision).
  AFTER a successful authenticated long poll, THE proxy SHALL apply the received state before resuming holds where that state requires them.
  A silently dropped connection may take a timeout to detect, and a request forwarded without a hold may see a change that has not yet reached its target.
- **R-PRX-136** WHILE draining, THE controller SHALL send the remaining drain time with its state updates, and EACH proxy SHALL keep a local countdown from the last update (user decision).
- **R-PRX-137** WHEN the drain time changes, THE controller SHALL publish the updated time as a new configuration (user decision).
- **R-PRX-138** WHEN the countdown expires, THE proxy SHALL stop routing new requests to the drained-from cluster, even if the controller is unreachable, and SHALL continue the hold as in the closing step.
  The controller remains responsible for completing the cutover.
  Regular requests already go to the drained-to cluster from the start of the drain; the countdown mainly bounds authentication flow continuations routed back to the drained-from cluster.
- **R-PRX-139** DURING the closing step, THE controller SHALL wait until each known proxy has applied the closing state and reported its in-flight count to the drained-from cluster under that state, or is safely gone, before completing the cutover (user input).
  It SHALL also wait for those counts to reach zero, but for no longer than the controller's `switchyard.hold.timeout` after the drain deadline, `2s` by default.
  The timeout does not excuse a missing closing-state acknowledgement or count, even if the proxy is unreachable.
  A moved drain deadline moves this bound, and a controller restart uses the persisted drain deadline rather than starting the wait again.
  IF the controller completes the cutover with a nonzero count after that bound, THEN it SHALL log a warning naming the drained-from and drained-to clusters, each reporting proxy and its count, and the risk that a late write may overwrite a newer change.
  A request can still run and commit on the drained-from cluster after the switch; its batch can arrive after the hold ends and overwrite a newer change on the target, or the clusters can disagree until a later change or resync.
  If the chosen route is `direct`, the route handover also delivers batches before answering, subject to the forward timeout (`R-PRX-114`); it does not extend the request hold or prevent a later write.
  As today, work may also run in Keycloak after a request is no longer visible to its proxy.
- **R-PRX-140** WHEN an operator returns a drain or its closing step to the mode it came from, THE controller SHALL end drain-time delivery protections immediately and MAY restore the direct route without waiting for all proxies to apply the return (user decision).
  THE controller SHALL answer that no hold is needed to a proxy that still asks about the ended drain.
  THE status SHALL warn about each known proxy that has not applied the return, and THE controller SHALL refuse to stop recording until every known proxy has applied it or is safely gone.
  The operator repairs or fences a missing proxy to make the return effective everywhere.
- **R-PRX-141** WHILE not draining, loss of controller contact SHALL NOT by itself change the proxy's mode.
- **R-STA-37** WHEN the controller loses its queue, THE status and operator guidance SHALL identify that queued changes may need a resync; a failed node send follows the existing outbox or logging behaviour of `R-SPI-72`.
  Why: the queue is not durable, and a slow or unreachable controller is not necessarily a lost one.
  Recovery follows the existing procedure for a proxy restart: a crash may leave no record of the affected users or sessions (`L-4`).
- **R-DOC-61** THE operator guidance SHALL explain that a controller whose state storage is lost may no longer know about established proxies, including isolated ones that still serve, and that the operator must check or fence those proxies before relying on a replacement controller (user decision).
  This recovery relies on the operator; the controller does not enforce a separate lost-membership recovery gate.

### Endpoints, observability and deployment

Capabilities: [State and status](../../capabilities/state-and-status.md), [Observability](../../capabilities/observability.md), [Preflight and hardening](../../capabilities/preflight-and-hardening.md), [Sandbox and tests](../../capabilities/sandbox-and-tests.md), [Documentation](../../capabilities/docs.md).

- **R-PRX-142** THE controller's regular HTTP port SHALL serve ingestion, the management API, the status page and proxy-to-controller calls, without serving public Keycloak traffic.
- **R-PRX-143** THE controller SHALL authenticate machine-to-machine and management calls with the shared secret; the status page retains its existing access policy.
- **R-PRX-144** EACH role's management port SHALL serve its health checks and metrics; the proxy's management port SHALL NOT serve the controller's API.
- **R-STA-38** THE status SHALL show the state and acknowledgement of each known proxy and the hash of its installed custom rules, and SHALL identify a proxy that delays a switch or is isolated.
- **R-STA-39** WHEN an operator requests `GET /` on the proxy's management port, THE proxy SHALL answer `200` with an HTML page identifying it as a Switchyard proxy, without requiring the shared secret.
  The page SHALL show no Switchyard or Keycloak version, operational status or control functions.
  The proxy SHALL send headers that forbid scripts and framing, and prevent the page from being cached.
  This identification page is not a status endpoint; status remains on the controller (`C-11`).
- **R-MET-33** THE controller SHALL expose a gauge counting known proxies that have lost contact, without a proxy identity label (user input).
  Losing contact does not mean the proxy is safely gone; the status identifies individual proxies.
- **R-MET-34** WHILE the controller is unreachable, THE proxy and extension metrics SHALL remain available from their own management ports and show the proxy's last applied mode and freeze, and the extension's current capture state, send failures and outbox where supported (user input).
  They do not reveal the controller's queue while it is unreachable.
- **R-MET-35** THE metrics and spans SHALL be named for what each role measures; the dashboard and alerts SHALL follow any renames in the same release.
- **R-SBX-30** THE Kubernetes example SHALL roll public proxies without a state volume and replace the single controller with `Recreate`, using a `ReadWriteOnce` state volume.
  Why: only the controller writes the state file, so overlapping controller instances would risk losing timeline entries (`L-33`).
  THE operator guidance SHALL require fencing the old controller before forcing a replacement when its termination cannot be established; these settings alone do not prevent overlap after a node partition or force deletion.
- **R-SBX-31** THE Kubernetes example SHALL provide an internal Service for proxy and extension calls and an internal ingress for operator access to the controller's whole regular HTTP port, protected by network access controls or ingress authentication (user decision).
  Operators can also use port-forwarding.
- **R-DOC-62** THE examples, operations guide, architecture guide, reference, threat model, PRFAQ and release notes SHALL describe the split roles, their configuration, rollout, failure behaviour and operator actions.
  THE operator guidance SHALL describe the hold bypass while the controller is unreachable and that a new proxy cannot serve until it receives its first configuration, even while Switchyard sleeps.
- **R-TST-21** THE tests SHALL exercise multiple proxies and a controller, their desired-state acknowledgements and in-flight counts, joining and departure including delayed messages, pending and cancelled recording, freeze and rules propagation, hold bypass and recovery, a switch and rollback with an isolated proxy, drain countdown expiry during controller loss, controller recovery, and the configuration and authentication changes.

## Restated and withdrawn from earlier specs

These replacements take effect when this revision is approved and the feature is delivered.
No frozen feature or capability is changed by this spec.
References to a replication route named `proxy` remain the name of that route, which now goes through the controller.

### Configuration and capture

- **R-CFG-1** (restated) THE proxy SHALL take as configuration its public and management ports, one base URL per cluster and no cluster management base URL, the controller base URL, the shared secret, the token request body limit, the trusted proxy addresses (single addresses and CIDR ranges, none by default), the type of the forwarded headers (`R-CFG-15`), the hold timeout (`2s` by default) and the maximum number of held requests per target (`1000` by default).
  THE controller SHALL take as configuration its regular and management ports, one base URL per cluster and no cluster management base URL, the shared secret, the forward timeout, the hold timeout (`R-PRX-139`), the delivery concurrency limit per target, the initial mode and the maximum size of the queue per target (`R-CFG-16`).
  Each instance reads its own `switchyard.hold.timeout`; the controller's value bounds its closing wait and a proxy's value bounds its request holds.
  The controller derives cluster readiness from the extension's capture report; the removed `management-url` is refused with its replacement (`R-CFG-9`, `D-158`).
- **R-CFG-7** (restated) THE controller SHALL take as configuration the state directory, which defaults to `data` relative to its working directory, whether the state file is enabled, which it is by default, the drain time (`R-PRX-42`), the maximum retry time (`R-DLV-5`) and whether the status page requires the secret (`R-STA-12`), in addition to `R-CFG-1`.
  THE proxy and controller SHALL take the connections' maximum lifetime (`R-PRX-48`).
  THE extension SHALL take the capture refresh interval and no default capture state: the controller keeps the desired state and sets it on each cluster.
- **R-CFG-5** (restated) THE controller SHALL keep queued batches behind a `SwitchyardEventStore` interface, `seqId` assignment behind a sequencer interface, and the cutover mode behind a mode store interface that changes the mode only by compare-and-set, each with an in-memory implementation (`C-12`).
- **R-CFG-16** (restated) THE controller SHALL take `switchyard.queue.memory-size`, the bytes of the batches in memory per target, `64M` by default and accepting values down to `1K`, so tests force the spill with a few batches; and `switchyard.queue.spill-directory`, `spill` relative to its working directory by default; and `switchyard.queue.max-size` SHALL default to `2G`, up from `64M`.
  It offers no way to resize the queue at runtime.
  The maximum bounds memory and spill files together (`D-233`).
- **R-CFG-3** (restated) THE extension SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the base URL of the controller's regular HTTP interface, such as `https://controller:8080`, to which it adds the path of each endpoint itself, the shared secret, the dispatch timeout, the maximum number of entries in a resync request, and the encryption key, a base64-encoded 256-bit key; it takes no previous key (`D-97`).
  The race guard is always on and has no option (`D-31`).
  The endpoints' paths are fixed and per-node reports use a second endpoint on the same controller.
  The operator rotates the key while Switchyard sleeps with empty queues, when no batch needs the old key (`D-97`).
  `R-SPI-16` covers missing configuration and `R-SPI-97` the removed option.
- **R-SPI-16** (restated) IF the extension has no shared secret, no cluster name or no controller URL configured, THEN THE extension SHALL capture nothing, reject every apply request and log one `WARN` at startup that names the missing options (`C-11`, `R-CFG-3`); `R-CFG-8` covers the encryption key.
- **R-CFG-12** (restated) WHERE the operator sets the option of the rules file, THE controller SHALL read from that YAML file a list of rules, each with a path pattern, optional methods defaulting to all writes, a category, open or frozen, and for a frozen rule an optional status between `400` and `599`, an optional message replacing the configured refusal message (`R-CFG-14`), and an optional media type and body, which the proxy sends instead of the body of `R-PRX-59`, with each `{reference}` replaced by the reference of `R-LOG-8`.
  The file SHALL also hold named responses with these fields, which a frozen rule names instead of setting them itself; a rule SHALL set either a response's name or its own fields, not both.
  A path pattern matches the normalized path, with `{name}` for one segment and `**` at its end for any rest.
  The controller SHALL distribute validated rules for proxies to enforce locally (`R-CFG-20`).
  The YAML parser SHALL reject anchors and aliases and enforce a 1 MiB size limit (`D-194`).
- **R-CFG-13** (restated) WHEN the controller starts with a rules file that does not parse or holds an invalid rule, such as a rule that names an unknown response or sets both a name and its own fields, THE controller SHALL not start and SHALL name the rule and the error.
  WHEN the operator calls the authenticated reload on the controller, THE controller SHALL read the file again and use and publish it only if valid, otherwise keep the previous rules and answer `400` with the rule and the error.
  WHEN the controller uses a reloaded rules file, THE controller SHALL log an `INFO` line that names the rules added, removed or changed.
  WHEN a proxy applies reloaded rules, THE proxy SHALL reset the throttling of warnings about unknown writes (`R-LOG-4`), so the next unknown write of each key is logged at once; the counts of `R-STA-18` are not reset.
  The reload answers `RULES_INVALID` and `RULES_FILE_NOT_SET` as codes of their own (`D-202`, `D-175`).
- **R-CAP-7** (restated) WHEN the controller receives an authenticated `POST /q/switchyard/capture` with a capture state, THE controller SHALL write it as the desired capture state to the state file (`R-PRX-31`), send it to the capture endpoints of both clusters, and respond with the capture status of both clusters.
  A recording start waits for the distributed freeze and can be pending and cancelled as `R-CAP-23` and `R-CAP-24` specify.
  The controller SHALL release the freeze only after recording has stopped, and SHALL refuse to stop recording while a known proxy has not applied a return from a drain (`R-PRX-140`).
- **R-CAP-10** (restated) IF a capture change is requested while the mode is draining or in its closing step, THEN THE controller SHALL reject it with `409` and the reason.
  A pending recording start can be cancelled as `R-CAP-24` specifies.
- **R-CAP-12** (restated) WHEN a node acts on a capture state, at its start, after the cluster event of a change and at each capture refresh interval, THE extension SHALL send to the controller's regular HTTP interface, authenticated with the shared secret, its per-node report: its node name, its capture state, the name of its cache cluster, its view of the cache cluster with the view's ID and its members, the cache clusters that share its database with their members, and the facts of `R-PRE-7`, with its clock at sending.
- **R-CAP-18** (restated) THE controller SHALL keep in its state file when the capture state last changed, and the status SHALL show it as recording or sleeping since that time; after a wake, the advice SHALL say to clone a cluster's database once all its members record, or, without views, once one capture refresh interval has passed; after a sleep, it SHALL say that removing the proxy is safe once Keycloak's login timeout has passed since then.

### Routing, hold and delivery

- **R-PRX-9** (restated) THE proxy SHALL expose no Switchyard endpoint on its public listener; ingestion and control endpoints are on the controller's regular HTTP interface (`C-11`).
- **R-PRX-10** (restated) WHEN the controller receives `POST /q/switchyard/cutover` on its regular interface with a valid secret, a mode in its body (`R-PRX-87`) or, until 1.0, in the query parameter `mode` (`R-PRX-89`), and an allowed transition (`R-PRX-11`), THE controller SHALL publish that desired mode to proxies and respond `200` with the `mode` and, when the request starts or moves a drain, its deadline as `drainDeadline`.
  IF the controller cannot write the new state to its state file, THEN it answers `503` and keeps the mode (`R-PRX-32`).
  Each proxy routes requests under its applied mode until it applies the new one.
- **R-PRX-11** (restated) THE controller SHALL accept from an operator only a request for `BLUE` or `GREEN`; a request for the other cluster's mode SHALL start a cutover through the entry step (`R-DLV-12`) and the draining mode toward it, a request for the drained-to cluster's mode during the drain or its closing step SHALL move the drain's deadline (`R-PRX-42`), and a request for the mode it came from during the drain or its closing step SHALL return to that mode at once, under the refusals of `R-PRX-12`.
  The modes and transitions are `BLUE`→`DRAINING_TO_GREEN`→`GREEN`, `GREEN`→`DRAINING_TO_BLUE`→`BLUE`, and from each draining mode back to the mode it came from.
  The return ends drain protections immediately and retains the acknowledgement barrier of `R-PRX-140`.
- **R-PRX-19** (restated) WHILE the proxy's applied mode is draining or in its closing step, WHEN a public request names a user or a session that a batch still queued for the request's target cluster also names, THE proxy SHALL consult the controller and hold the request until no such batch is queued or the hold timeout `switchyard.hold.timeout`, 2 seconds by default, expires, and then forward it (`C-5`).
  WHEN the controller is known unreachable, the proxy bypasses the hold as `R-PRX-135` specifies.
  Oversized keys and hold calls follow `R-PRX-132`.
  The hold orders a request after batches queued before it; simultaneous changes to the same user or session can still diverge until another change or resync (`L-37`).
- **R-PRX-21** (restated) IF the number of requests held for a target at a proxy reaches `switchyard.hold.max-requests`, 1000 by default, THEN THE proxy SHALL forward further requests without holding them and count them as `holdOverflows`.
  The controller's status JSON and page SHALL show each proxy's last reported count per target, with its sample's availability (`R-STA-18`).
  A held request that ends before its batch, because its hold timed out or its client disconnected, frees its slot at once, but leaves a small registration on the batch until the batch ends (`L-42`, `R-PRX-98`).
- **R-PRX-22** (restated) EACH proxy SHALL count held requests and requests whose hold timed out per target cluster, as `held` and `holdTimeouts`.
  THE controller's status JSON and page SHALL show each proxy's last reported counts per target, with their sample's availability (`R-STA-18`).
- **R-PRX-42** (restated) WHEN a cutover enters the draining mode, THE controller SHALL end the drain through the closing step once the drain time has passed, `switchyard.drain.time`, 60 seconds by default.
  A request MAY name its own drain time, such as `"drain": "300s"`, and a new request for the same target during the drain or its closing step SHALL move the deadline to its own drain time from now, so `"drain": "0s"` ends the drain at once.
  THE status SHALL show the drain and the time left, the timeline records it, and the controller's state file keeps the deadline, so a restarted controller resumes the drain or goes on to the closing step if the deadline has passed (`D-173`).
  Proxies receive the remaining time and enforce the local countdown of `R-PRX-136` to `R-PRX-138`.
- **R-PRX-44** (restated) WHEN a drain ends, THE controller SHALL enter the closing step and publish it to the proxies.
  Each proxy SHALL send no new request to the drained-from cluster, also none that a login marker would route back, and SHALL keep the per-request hold as while draining; the controller SHALL keep delivering before it answers.
  THE controller SHALL switch to the target's mode once the acknowledgements and bounded in-flight wait of `R-PRX-139` are satisfied, the target's queue is empty and the target is ready.
  WHEN the chosen replication route is `direct`, THE controller SHALL begin the direct-route handover as that closing step ends, without a gap in delivery-before-answer between the drain and the handover (`R-PRX-114`).
  The handover need not wait for the full timeout when the in-flight counts reach zero sooner.
  A proxy counts a request as in flight at the moment it routes it (`R-PRX-14`); a login still open on the drained-from cluster starts again on the target.
  A console open across Keycloak versions can fail to load parts of the other version or have its tokens refused (`L-30`).
- **R-PRX-46** (restated) WHEN an operator requests a cutover with `force`, THE controller SHALL skip only the waits and refusals for pending batches toward the target, the entry step (`R-DLV-12`, `R-DLV-13`) and the closing step's wait for the target's queue, drain for the request's drain time, keep delivering the queue in the background, log the users and sessions of the pending batches as a resync body, keep them as `forcedCutover` in the authenticated status JSON, and record the forced cutover with the pending count in the timeline.
  It still refuses a target that is not ready, a node that does not record and a spilled backlog (`R-PRX-12`), and the closing step still observes `R-PRX-139`.
  A forced request for the same target during a drain or its closing step makes that switch forced, and a later request without `force` makes the closing step wait for the queue again.
  A batch delivered after the switch can overwrite a change that the target made to the same user since (`L-32`); the operator can purge the queue and resync from the logged body instead.
- **R-DLV-8** (restated) WHILE the controller's mode is `BLUE` or `GREEN` and no route handover is active, WHEN the controller accepts a batch, THE controller SHALL answer the extension once it has queued the batch, and deliver it under `R-DLV-2` … `R-DLV-5` in the background; WHILE draining, in the closing step, in the entry step and during a route handover, it SHALL deliver the batch before it answers, and answer with outcome `queued` once the forward timeout, `200ms` by default, expires (`CA-22`, `D-67`, `R-PRX-114`).
  Returning from a drain ends this drain-time protection immediately (`R-PRX-140`); route handover retains its own protection (`R-PRX-114`).
- **R-PRX-72** (restated) THE controller SHALL write the spill files to a directory of their own, `switchyard.queue.spill-directory`, apart from the state file's (`switchyard.state.directory`, `R-PRX-28`), and the container image SHALL set it to a directory of its own as it does for the state file.

### State and lifecycle

- **R-PRX-15** (restated) WHEN the controller starts without a state file, or with the state file turned off, THE controller SHALL start in the configured initial mode, `switchyard.initial-mode`, `BLUE` by default.
- **R-PRX-28** (restated) WHEN the controller starts and its state file exists, THE controller SHALL take its mode and desired capture state from the file (`D-64`) and distribute desired state to proxies.
- **R-PRX-29** (restated) WHEN the controller starts and its state file does not exist, THE controller SHALL start in its configured initial mode, and take the desired capture state from the capture records the clusters report (`R-CAP-5`): `RECORDING` as soon as any cluster reports that it records, and `SLEEPING` once every cluster has answered and none records, without sending a capture state to a cluster while the desired one is unknown.
  The status JSON leaves `capture` out and the page shows "unknown" until adoption, and the timeline records it with `by` set to `adoption`.
  A proxy never adopts capture from cluster reports (`R-PRX-122`).
- **R-PRX-100** (restated) WHEN the controller starts without a state file, THE controller SHALL publish a state that refuses the writes of the freeze (`R-PRX-56`, `R-PRX-57`) until each cluster has answered its first capture report or failed it, and then follow the capture state it adopted (`R-PRX-29`).
  While no capture state is adopted after that first round, such as while `BLUE` sleeps and `GREEN` does not exist yet, proxies decide on writes as while Switchyard sleeps; with a state file, the capture state comes from the file.
  A proxy remains unready until it has applied its first configuration (`R-PRX-121`).
- **R-PRX-30** (restated) IF the controller's state file exists but cannot be read or parsed, or has an unknown format version, THEN THE controller SHALL log an `ERROR` that names the file and the cause, and refuse to start.
- **R-PRX-31** (restated) WHEN the controller changes its mode, desired capture state, drain deadline, timeline, desired-state version, membership, counters or pending barrier intent, THE controller SHALL first write the state file as a temporary file in the same directory that it syncs to disk and renames over the old file, and only then act in the new state.
- **R-PRX-32** (restated) IF the controller cannot write the state file, THEN THE controller SHALL log a `WARN` that names the file and the cause, keep its previous state, and answer the request that asked for the change with `503`, the code `STATE_FILE_NOT_WRITABLE`, the cause and the next step (`R-STA-14`).
  Routing and delivery go on in the current mode, so a full volume refuses only changes.
- **R-PRX-33** (restated) THE controller SHALL write the state file `switchyard-state.json` in a new format version, with the mode, desired capture state, time and source of the last change, time capture last changed (`R-CAP-18`), drain deadline (`R-PRX-42`), whether the controller runs (`R-STA-22`), timeline (`R-STA-16`), desired-state version, membership, counters and pending barrier intent, and no queue data, `seqId` or secret.
  IT SHALL read format version 1 with an empty timeline and version 2 with its timeline on a best-effort basis, using defaults for fields absent from those formats, and write the new format at the next change.
- **R-PRX-34** (restated) WHEN the controller starts with the state file enabled, THE controller SHALL create the state directory if it does not exist and probe that it can write there (`R-PRX-51`), and IF it cannot create it or cannot write to it, THEN THE controller SHALL log an `ERROR` that names the directory and the cause, and refuse to start.
- **R-PRX-35** (restated) WHERE the controller runs in the Quarkus `dev` or `test` profile, or `switchyard.state.enabled` is `false`, THE controller SHALL keep its state only in memory and use no state file; in the `dev` and `test` profiles, `switchyard.state.enabled=true` turns the file on.
- **R-PRX-51** (restated) THE controller SHALL write its state file through a temporary file whose name is unique to the instance, and probe the state directory at startup with such a name, so instances that share the directory do not overwrite or delete each other's temporary file.
  This is not a controller fencing mechanism; exceptional overlap can still lose timeline entries (`L-33`).
- **R-PRX-49** (restated) EACH role SHALL offer liveness, readiness and startup endpoints on its management interface, `/q/health/live`, `/q/health/ready` and `/q/health/started`, without the shared secret.
  The proxy's readiness SHALL say whether it has applied its first controller configuration and serves public traffic, not whether the clusters are ready.
  A cluster that is down must not take a configured proxy out of its load balancer, as it can still route to the other one.
- **R-PRX-50** (restated) WHEN the proxy is asked to stop, THE proxy SHALL report not ready and keep serving for a shutdown delay, `quarkus.shutdown.delay`, then stop accepting connections and let requests in flight finish within a shutdown timeout, `quarkus.shutdown.timeout`, before it stops.
  It SHALL continue receiving and applying controller configuration while waiting and notify the controller of departure after its requests finish (`R-PRX-124`).
  The `dev` and `test` profiles set the delay to `0s`; the delay gives a Kubernetes Service time to drop the endpoint (`D-177`).
- **R-PRX-52** (restated) THE controller SHALL log a `WARN` line WHEN it shuts down while a cluster records or a queue is not empty, counting the batches it loses per target (`R-DLV-9`); WHEN it starts with a state file whose desired capture state is `RECORDING`, saying that this is expected only after a restart of the single controller; and WHEN the capture state that the nodes report after its start differs from its state file's, naming the cluster, the nodes and both states, until it has pushed its own state.

### Freeze, ingestion and observability

- **R-PRE-12** (restated) WHEN the preflight check runs and a proxy's last report contains unknown writes, THE controller SHALL warn, naming their keys, that Switchyard will refuse them while it records and that a rule opens or freezes them.
  IF a known active proxy has not reported its counts or has lost contact, THEN THE preflight check SHALL warn that the unknown-write information is incomplete, identify that proxy and give the age of its last sample when available.
  A report is a sample, not a guarantee that no unknown writes occurred after it.
- **R-PRX-53** (restated) THE proxy SHALL classify each write on its public listener whose path is under `/admin/` or under `/realms/{realm}/` as open, frozen or unknown, from the operator's rules (`R-CFG-12`) first and the built-in rules second, the first matching rule deciding; THE proxy SHALL forward every request that is not a write, also to an unknown endpoint, without a warning, as HTTP defines `GET`, `HEAD` and `OPTIONS` as safe.
  A rule matches the segments of the path without its query one by one: `{name}` matches any one segment, a trailing `**` matches any rest, also none, and every other segment matches itself, case-sensitive.
  The proxy SHALL classify with the same applied snapshot that selects and counts the request's target.
  A write refused by the freeze SHALL NOT reach an upstream or wait for a replication hold, but MAY count as in flight to its selected target until its refusal ends.
  An in-flight count can therefore include a write that Keycloak never receives and can conservatively delay the closing step (user decision).
- **R-PRX-56** (restated) WHILE the proxy's applied state freezes writes, WHEN a write is frozen, THE proxy SHALL refuse it without contacting any upstream, with `409`, `403` for SSF's stream management, or the status that a matching operator's rule sets, and the code `STRUCTURAL_FREEZE`, or `UMA_FREEZE` for the writes of `D-185`; WHILE its applied state does not freeze writes, THE proxy SHALL forward frozen writes.
  The code is not in the refusal's body (`R-PRX-59`); the log line (`R-LOG-5`) and the status JSON's counts (`R-STA-18`) name it.
- **R-PRX-57** (restated) WHILE the proxy's applied state freezes writes, WHEN a write is unknown, THE proxy SHALL refuse it as `R-PRX-56` does, with `409` and the code `UNKNOWN_WRITE`; WHILE its applied state does not freeze writes, THE proxy SHALL forward it, count it and warn about it (`R-LOG-4`), so the operator can add a rule before waking Switchyard.
  The key under which the proxy counts an unknown write is its method and its path up to and including the provider segment, with `{realm}` for the realm and `/…` for any rest, such as `POST /admin/realms/{realm}/my-extension/…`, or up to the first segment after `/admin/` outside a realm, cut to 200 characters; a forwarded write counts and warns only when the cluster did not answer `404` or `405` (`R-LOG-4`).
- **R-ING-1** (restated) WHEN the controller receives `POST /q/switchyard/events` on its regular interface with a valid secret and a well-formed envelope, THE controller SHALL assign the next `seqId`, store the batch for the peer of `sourceCluster`, and respond `202` with the assigned `seqId` and the delivery outcome (`applied`, `queued` or `failed`) known at that time.
  A batch from a cluster behind its spill whose items the controller parked or dropped all is answered `204` without a `seqId` instead (`R-PRX-84`).
  The answer's timing follows `R-DLV-8`; a batch that spills is answered once handed to the target's writer, without waiting for the write (`R-PRX-86`).
- **R-ING-2** (restated) THE controller SHALL assign `seqId` values that strictly increase across all accepted batches, in the order it accepts them (`C-4`).
  The store takes the next `seqId` under its lock in the step that stores the batch, so `seqId` order equals acceptance order (`A-8`); an echo (`R-PRX-27`, `R-PRX-83`) takes a `seqId` of its own from the same sequence, and a batch answered `204` takes none.
  The `seqId`s start at 1 in each controller process, as it keeps no queue across a restart (`L-4`).
- **R-STA-1** (restated) WHEN the controller receives `GET /q/switchyard/status` with a valid secret, THE controller SHALL respond with the desired mode, the desired capture state and, for each cluster, its readiness, the Keycloak version it last reported (`R-WIRE-6`, `R-STA-6`) or null if none, its reported capture state with the age of its record and its capture refresh interval, and its queue statistics: pending, delivered, failed and rejected batches, the batches in flight, the oldest pending `seqId` and when the controller accepted it, the last delivery error, and the list of failed batches, each with `seqId`, `batchId`, realm, source cluster, rejection reason and the resync body for its users and sessions (`R-DLV-16`), without item contents.
  IF the secret is missing or wrong, THEN THE controller SHALL respond `401` (`C-11`).
  It also shows the known proxies and their applied state as `R-STA-38` specifies.
- **R-STA-2** (restated) WHEN the controller receives `GET /` on its regular HTTP port, THE controller SHALL respond with a minimal HTML page titled "Switchyard" that shows the desired mode, the desired capture state and, for each cluster, its URL, its readiness, its reported capture state, its number of pending batches, its nodes and its verdict, without the secret unless `R-STA-12` asks for it.
  The approved status-page cleanup prioritizes an overview of desired routing, proxy acknowledgements, capture, the next step, blockers and cluster summaries, with the full tables, URLs, commands and historical preflight findings in a linked `/?view=diagnostics` view.
  Both views preserve active problems, the existing verdict semantics and the exposure restrictions; URL-selected views and refresh controls retain the selected view and refresh setting without JavaScript or transient expand/collapse state.
  The current presentation requirements are maintained in [State and status](../../capabilities/state-and-status.md#status-page).
- **R-STA-18** (restated) THE controller's status JSON SHALL show each known proxy's last reported refused-write counts per code since that proxy last applied recording, with the time its counts began, and its unknown-write keys and counts since that proxy started.
  It SHALL identify each sample as current, stale or unavailable, and show when an available sample was received; a missing sample SHALL NOT be shown as zero.
  The status JSON SHALL use schema version `2` and remove the former aggregate `writes.refused` and `writes.since` fields rather than combine counts with different start times (user decision).
  It SHALL show the operator's rules in effect, with the file's path, its SHA-256 hash, the time it was loaded and its rules.
  It SHALL show each known proxy's applied rules and hash, including a warning while those differ from the desired rules (`R-CFG-20`, `R-STA-38`).
- **R-STA-19** (restated) THE controller's status page SHALL show each known proxy's last reported totals of refused and unknown writes and whether its sample is current, stale or unavailable, and SHALL point to the status JSON for details.
  It SHALL show no write paths, realms or keys.
- **R-STA-16** (restated) THE controller SHALL keep a timeline of each change of mode and capture state with its time, the duration of each drain and the counters at each switch, in its state file and across sleeps and wakes, and the authenticated status JSON SHALL show it; it SHALL keep at most the latest 100 entries and show how many it dropped since the last clearing.
  The entries are of the kinds `MODE`, `CAPTURE`, `DEADLINE`, `CLOSING`, `REFUSED`, `CLEARED`, `RULES`, `START` and `STOP`; the requirements that add a kind say what it holds, such as `R-PRX-42`, `R-PRX-44`, `R-PRX-46`, `R-DLV-13`, `R-STA-21` and `R-STA-22`.
- **R-STA-17** (restated) WHEN an operator clears the timeline through the controller's authenticated regular interface, `POST /q/switchyard/timeline/clear`, THE controller SHALL start a new timeline whose first entry records the clearing with the caller's address, and answer `200` with the new timeline; THE controller SHALL NOT clear the timeline on its own, also not at the start of a migration.
- **R-STA-21** (restated) WHEN the controller starts with a rules file or uses a reloaded one, and the file's SHA-256 hash differs from the last one in the timeline (`R-STA-16`), THE controller SHALL record an entry in the timeline with the hash, so the timeline shows which rules were published during an upgrade.
  WHEN Switchyard starts to record, THE timeline's entry for the change of capture state SHALL hold the file's hash.
  WHEN the controller starts, THE controller SHALL log an `INFO` line with the file's path and its hash.
- **R-STA-22** (restated) WHEN the controller starts or stops gracefully while Switchyard records or a drain is open, THE controller SHALL record an entry in the timeline: at a start with its version, the rules file's hash and whether its last stop was graceful, and at a stop with the counters of each cluster's queue, so the report shows each controller restart and the batches it may have lost (`L-4`).
- **R-MET-9** (restated) EACH role SHALL expose its metrics at `/q/metrics` on its management port, `9000` by default, next to its health endpoints, without the shared secret, and with its TLS settings for the port.
  The status page is on the controller's regular interface (`R-PRX-142`).
- **R-MET-13** (restated) THE proxy SHALL count the requests it holds per target in one counter with the tag `outcome` of `released` or `timeout` (`R-PRX-19`).
- **R-MET-14** (restated) THE controller SHALL report its desired mode and capture state, and each cluster's readiness and capture state, as gauges that are `1` for the current value of the tag `state` and `0` for the others.
  EACH proxy SHALL report its applied mode and freeze locally (`R-MET-34`).
- **R-TRC-2** (restated) WHILE the controller's tracing is enabled, THE controller SHALL record a span for the ingestion of each batch as a child of the received context, keep the context with the queued batch, record a span for each delivery attempt as a child of it, and send the delivery's context in `traceparent` to the apply endpoint.
- **R-TRC-8** (restated) WHILE the proxy's tracing is enabled, WHEN the proxy holds a public request, THE proxy SHALL record the hold as a child span `switchyard hold` of the request's server span, from the start of the hold to its release, with the target, the number of ordering keys and the outcome `released`, `timeout` or `overflow` as attributes.
  A hold that ends in `timeout` or `overflow` SHALL set the span's status to `ERROR` with the outcome as its description, while the request goes on to the cluster.
  The controller call propagates tracing without logging token contents or keys (`R-MET-35`).

### Examples and release

- **R-CMP-1** (restated) THE repository SHALL hold a Docker Compose example of a minimal deployment with TLS: one PostgreSQL server with a database for each cluster, `BLUE` and `GREEN` Keycloak with one node each and the extension, a public proxy and a controller from the same image, TLS on the public proxy and controller connections, a realm with one client and one test user, and the minimal theme that shows which cluster serves a page.
  A helper container using `openssl` SHALL create the certificates and generated secrets and key in a git-ignored file.
  It leaves out LDAP, Jaeger and tracing, debug ports, more than one node per cluster, the end-to-end tests' realms and the sandbox's console.
  The images come as in `R-CI-8`; the example takes the Switchyard image by tag, the released version by default, the extension JAR from a local directory, and the Keycloak versions of `BLUE` and `GREEN` and the realm to import from settings.
  `GREEN` gets its database from a one-shot service that dumps `BLUE`'s database and restores it into `GREEN`'s; the guide says that production promotes a read replica instead.
  The example and guide live in `examples/compose/`, and the ZIP's Compose file names the published image and its commands name the profile of each service that `docker compose up` does not start, so `podman-compose` runs the example as Docker Compose does (`D-160`, `D-165`).
  Developer mode builds the JARs on the host with Java; the quick start requires only Docker or Podman Compose (`D-166`).
- **R-CMP-2** (restated) THE Compose example's guide SHALL walk through every option of the extension, proxy and controller that the example sets and say which ones have to match and why, as in `R-DOC-19`, then the shared secret, the encryption key that only the Keycloak nodes hold and that both clusters need, and each URL: the public URL, each cluster's URL for the proxy and controller, and the controller's URL for the extension and proxy.
  For each part, it SHALL say how to verify it before the upgrade, for example with `openssl s_client`, the status JSON, the capture report of each cluster, and a login whose session the other cluster receives.
  It SHALL show where a team adds its own provider JARs to the Keycloak image, next to the extension, and list the errors of a first run with their fix: a wrong shared secret, which answers `401`, an untrusted certificate, which fails the TLS handshake, and a different encryption key, which rejects a batch.
- **R-SBX-2** (restated) WHEN a developer runs the sandbox start script, THE SYSTEM SHALL build what is needed, start PostgreSQL for `BLUE`, `BLUE`, a public proxy and a controller in mode `BLUE`, and keep them running in one foreground process until the developer stops it.
- **R-SBX-22** (restated) THE sandbox SHALL give the controller a rules file at `dev/.generated/rules/switchyard-rules.yaml`, its directory mounted into the controller's container, and SHALL write it from a commented example with no active rules when it is missing, so a contributor edits it in place and the edits survive a restart of the sandbox.
- **R-SBX-26** (restated) THE sandbox SHALL start the controller with a small `switchyard.queue.memory-size`, such as `256K`, which a few dozen logins fill, so a demo shows the spill and its catch-up on the dashboard within minutes while the unserved cluster is stopped, and SHALL print the limit with the other components' settings.
- **R-K8S-3** (restated) THE Kubernetes example SHALL replace the public proxies with a rolling update without a state volume and replace the single controller with `Recreate` and a `ReadWriteOnce` state volume.
  The proxy is a `Deployment` with `maxSurge: 1` and `maxUnavailable: 0`; each role's startup, readiness and liveness probes use `/q/health/started`, `/q/health/ready` and `/q/health/live` on its management port over HTTPS.
  The controller settings do not fence a partitioned instance; an operator must fence it before forcing a replacement (`R-SBX-30`).
- **R-REL-3** (restated) THE release SHALL publish a GitHub Release with the extension JAR, the executable `switchyard-<version>.jar` for both roles, and a distribution ZIP that holds both JARs, a short README with the steps to install them, the licence, the examples ready to run, the helper scripts and the user docs of that release.
  The tests, sandbox, image and release run the same standalone JAR (`D-142`); `switchyard-dist` builds the ZIP (`D-144`).
- **R-REL-5** (restated) THE container image SHALL run the standalone `switchyard.jar` for either role on the Red Hat Hardened Image with the Java 21 runtime, `registry.access.redhat.com/hi/openjdk:21-runtime`, and the end-to-end tests and sandbox SHALL build the image from the same image definition on the same base image, so CI tests what a release ships.
  As the base image has no shell, the definition SHALL create the controller's state directory without running a command in it.

### User documentation

- **R-DOC-3** (restated) THE operations guide SHALL describe installing Switchyard asleep, waking it before an upgrade while only the running cluster exists, waiting until the status shows that every node of the running cluster records (`R-CAP-12`) before cloning that cluster's database, so the new cluster records from its first request and the batches queued since waking bring it up to date, putting Switchyard to sleep after an upgrade, purging the batches queued for a cluster that will not return, keeping the controller's state file on a persistent volume, replacing a controller safely, rolling public proxies, and enabling tracing in Keycloak, the proxy and the controller.
- **R-DOC-19** (restated) THE operations guide SHALL say which TLS settings have to agree, and why: the certificate of the proxy's public port with the option that sets it, and the `--hostname` of both clusters, so the issuer is the same; the clusters' certificates and the trust stores the proxy and controller check them with; and the controller's endpoints that the extension and proxy call.
- **R-DOC-20** (restated) THE operations guide SHALL name as a prerequisite that each cluster's URL, which the proxy and controller call, is a load balancer that routes only to nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up; it and its diagrams SHALL show one URL per cluster for each role, and name Keycloak's management port only for Keycloak's own probes (`R-DLV-11`).
- **R-DOC-28** (restated) THE operations guide SHALL hold Kubernetes notes on what is specific to Switchyard, each with a small snippet, and link to the complete manifests of the Kubernetes example (`R-K8S-1`) instead of copying them: adding the extension to the Keycloak image and its options to the Keycloak custom resource, `GREEN` as a second custom resource on the cloned database and outside `BLUE`'s cache cluster, the Service pointing at public proxies, and a single controller with its state file on a persistent volume and its spill on a volume of its own.
  It SHALL describe the controller's `Recreate` deployment, the proxies' rolling updates and the external fencing needed before a forced controller replacement (`R-SBX-30`).
- **R-DOC-37** (restated) THE operations guide SHALL tell the operator to clear the timeline before each new migration, after handing the last one's report to the sign-off, and to update Switchyard versions only while it sleeps and without changing the mode or capture state during the update.
  Public proxies of the same version can be rolled while recording.
- **R-DOC-57** (restated) THE README SHALL describe briefly that a controller restart can lose the queue even though public proxies can be rolled, without needing to mention the spill; THE PRFAQ SHALL answer what happens while the new cluster is built for hours; and the feedback page's question on a lost queue SHALL also ask whether the defaults, `64M` in memory and `2G` in all, fit the time a build of the new cluster takes, and say that the spill is there.
- **R-DOC-58** (restated) THE operations guide SHALL say what to do when the controller's desired mode names a cluster that is not the one the users have been working on: do not switch with a cutover, which `R-CAP-11` refuses while a cluster does not record, with or without `force`, because the users would land on a cluster that lacks their changes; safely stop the controller and check or fence established proxies before restarting it without its state file and with `switchyard.initial-mode` set to the cluster that holds the current state, and continue as after a controller crash (`R-DOC-61`).

## Constitution and limitations that this changes

The approved `CA-28` amends `C-4`, `C-8`, `C-9`, `C-10`, `C-11`, `C-12` and `C-14` for the controller's ownership, each proxy's applied routing state and the authenticated internal interface.

- `C-5` continues to bound request-path failures; `CA-28` makes no amendment to it.
- `L-4` narrows: a public proxy restart no longer loses the controller's queue, but losing the controller still can.
- `L-33` narrows for normal Kubernetes rollouts with `Recreate`, but exceptional overlap remains possible and requires operator fencing.

The approved amendment is recorded in the decision log and folded into the constitution.

## Assumptions

- Two to five proxies per controller is a typical deployment size, not a limit; still open for validation.
- An operator keeps Switchyard asleep throughout a version overlap; behaviour beyond the stated mismatch rule is undefined.
- A proxy can reach the controller over an internal network.
  An operator can access the controller's status page and management API through a protected internal ingress or port-forward (user input).
- A normal container restart in the same Kubernetes Pod terminates the previous container incarnation before the new one serves.

## Open questions

None.
