# State and status

Status: living; a capability file of the living specs (`D-278`).

This is the current contract of what Switchyard keeps about itself and what it tells operators: the controller's state file, the desired state it distributes to the public proxies and their membership, each role's start, readiness and shutdown, the controller's listeners, the status JSON and the status page, the verdicts, the advice, the codes of states, advice and refusals, the versions it reports and the timeline of changes.
It collects the requirements `R-STA-*` and the `R-PRX-*` of the state, membership and lifecycle of [001](../specs/001-walking-skeleton/spec.md), [004](../specs/004-operating/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md), [038](../specs/038-coordinated-shutdown/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [040](../specs/040-final-endings/spec.md) and [041](../specs/041-final-endings-follow-ups/spec.md); as they hold now, with the latest restatement of each.
These specs keep requirements of other capabilities and stay as they are; where a later spec restated a requirement, this file holds the latest text.
Since 027, one controller keeps the state file, the status and the timeline, and one or more public proxies apply the desired state it distributes (`CA-28`); where a requirement below that 027 did not restate names the proxy as the one that keeps the state, answers the status or records the timeline, it holds for the controller.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-STA-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

The code lives in `switchyard-proxy`, in the package `org.keycloak.switchyard.proxy.state`: `StateStore`, `FileStateStore` and `InMemoryStateStore` (the state file, and whether the first round of capture reports is done, which is never written to it), `Timeline` (the timeline) and `StateReadiness`; the root package `org.keycloak.switchyard.proxy` holds `StateBeans`, which produces the store, `LifecycleRecorder`, which records the timeline, `StatusResponse` and `Advice` (the status), `StatusPage` and `ReplicationSection` (the HTML views) and `ManagementRoutes`, which hosts the status JSON, the status page and the endpoints of every capability; `StatusCode`, `ClusterVersions` and `Blocker` sit in `….proxy.common`, and `RoutingReadiness` sits in `….proxy.routing` ([code map](../../docs/development/code-map.md)).
`StateReadiness` checks the controller's state and initial freeze decision together as "controller state ready"; a public proxy checks only its first applied controller configuration, with no separate "write freeze decided" check.
The split of 027 adds, in `….proxy.state`, `DesiredState`, `ControllerProtocol`, `ControllerState`, `ProxyMembership`, `AppliedState`, `ControllerStatus` and `CaptureBarrier` on the controller's side, and `ControllerClient`, `HttpControllerTransport`, `ProxySnapshot` and `LocalAdmission` on the proxy's; and, in the root package, `RoleStartup`, `RoleRoutes`, `ControllerProtocolRoutes` and `ProxyIdentificationPage`.
Since 031, `RoutingDecisions`, `DecisionWriter` and `RouteRecovery` in `….proxy.routing` recover the route and the capture state at a start (`R-PRX-28`, `R-PRX-29`, `R-PRX-100`), `NodeReports` in `….proxy.ingestion` judges the trend of outstanding work (`R-STA-45`), `EpochProof` and `CloneBarrier` there find a standby that is not eligible and the clone readiness (`R-STA-48`, `R-STA-42`), and `OutboxStall` in the root package tells a stalled outbox (`R-STA-8`).

## Goal

An operator sees at a glance, in a browser and without a token, which cluster serves, whether Switchyard records, whether each cluster is fine and what to do next, and finds the details for a script or an incident in the authenticated status JSON, under codes that stay stable across releases.
A restarted controller keeps the cluster the operator last chose and the proxies it knows, recovers the route and the capture state from the clusters when its state file is lost, and shows how both directions catch up; a new proxy takes no traffic before it has the controller's state, an isolated one keeps serving, and a load balancer or Kubernetes takes a proxy out of the traffic before it stops.
The status names each proxy that delays a switch or has lost contact.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who follows the advice through a first upgrade, the [on-call SRE](../personas.md#on-call-sre), who reads the verdicts, the timeline and the refusals during an incident, the migration consultant, who needs the diagnostics and authenticated evidence for handover, and the [security reviewer](../personas.md#security-reviewer), who checks what the page shows without credentials.

## Scope

In scope: the state file and the state store, the desired state and its long poll, proxy membership, incarnations, counters and departure, the controller's listeners and authentication, the proxy's identification page, the initial mode, the start without a state file, the health endpoints and the graceful stop, the warnings at start and stop, the status JSON and its schema version, the queue's admission and its rates, the removal of the reports of gone nodes, the status page with its refresh, logo, verdicts, counters and advice, the option that puts the page behind the secret, the codes of states, advice and refusals, the versions of the proxy and the clusters with the refusal on a mismatch, the freeze status derived from the proxies' acknowledgements, and the timeline; the outboxes with the trend and the stall of their outstanding work, the routes and the peers in the status; recording and recovery, clone readiness, a standby that is not eligible and the next switch in the status.

Out of scope:

- The cutover, its drain, its closing step and the transitions between modes, and the proxies' routing, hold and drain countdown under the applied state (`R-PRX-115`, `R-PRX-116`, `R-PRX-132` … `R-PRX-141`), which [Routing and cutover](routing-and-cutover.md) holds; the timeline here records them.
- The queue, its counts, its spill and its purge, which [Queue and delivery](queue-and-delivery.md) holds; the status here shows them.
- The capture state, its adoption and the per-node reports, which [Capture](capture.md) holds (`R-CAP-*`); the status here shows them, and removes the reports of gone nodes (`R-STA-26`).
- The preflight check and its codes, which [Preflight and hardening](preflight-and-hardening.md) holds; the status page here shows its last result.
- The classification and refusal of public writes, which [Write freeze](write-freeze.md) holds; the status here counts them.
- The options of the state file and the status page, the roles and the custom rules' distribution, which [Configuration](configuration.md) holds (`R-CFG-7`, `R-CFG-18` … `R-CFG-20`).
- The freeze barrier before recording and the pending start (`R-CAP-23`, `R-CAP-24`), which [Capture](capture.md) holds; the freeze status here derives from the same acknowledgements.
- The metrics, which [Observability](observability.md) holds.

## Requirements

### State file

- **R-PRX-15** (restated, 027) WHEN the controller starts without a state file, or with the state file turned off, THE controller SHALL start in the configured initial mode, `switchyard.initial-mode`, `BLUE` by default.
  (The 001 text started every start in the initial mode; the state file of `R-PRX-28` takes precedence since 004.)
- **R-PRX-28** (restated, 031) WHEN restarting with an intact state file, THE controller SHALL restore the recorded mode and desired capture state without requiring both clusters to report (`D-64`), and distribute desired state to proxies.
  Record the proposed decision and generation before requesting the destination commit so a restart can distinguish an uncertain attempt from a settled decision.
  Never reuse an uncertain generation, and resolve its outcome with the destination before publishing a route unless superseded under `R-PRX-161`.
  (The 027 text took the mode and desired capture state from the file without the routing decision's generation.)
- **R-PRX-29** (restated, 031) WHEN starting without a state file, THE controller SHALL recover capture and routing under `R-PRX-158`, retain the original active source during confirmed pre-clone preparation, and use the configured initial mode only when it establishes that no committed routing generation exists.
  After cloning, require fresh reports from both clusters unless the sleeping destination establishes its own decision under `R-PRX-160`.
  A missing report alone proves neither sleep nor that cloning has not yet happened.
  The controller sends no capture state to a cluster while the desired one is unknown.
  (The 027 text started in the configured initial mode and adopted `RECORDING` as soon as any cluster reported that it records, and `SLEEPING` once every cluster had answered and none recorded.)
  The status JSON leaves `capture` out and the page shows "unknown" until the state is adopted, and the timeline records the adoption with `by` set to `adoption`.
  A proxy never adopts capture from cluster reports (`R-PRX-122`).
- **R-PRX-100** (restated, 031) WHEN the controller starts without a state file, THE controller SHALL publish a state that refuses the writes of the freeze ([Write freeze](write-freeze.md), `R-PRX-56`, `R-PRX-57`) and remain unready until it can establish capture state and routing under `R-PRX-29`.
  Until routing is established, preserve the mode of already configured proxies and keep new proxies unready rather than publishing the configured initial mode.
  (The 027 text, amended in the capability, ended the wait once each cluster had answered or failed its first capture report, and then followed the capture state it adopted.)
  While no capture state is adopted after that first round, such as while `BLUE` sleeps and `GREEN` does not exist yet, proxies decide on writes as while Switchyard sleeps; with a state file, the controller takes the capture state from the file and nothing waits.
  The public proxy SHALL apply the freeze decision from its controller configuration, not decide it independently or wait for cluster reports, and remains unready until it has applied its first configuration (`R-PRX-121`).
  Why the freeze: without it, the writes that the freeze refuses passed until the proxy had adopted the clusters' capture state.
  Why the first round and not the adoption (`D-270`): the first round starts at once and ends within the readiness timeout (`switchyard.readiness.timeout`, `2s` by default), and after it the controller knows whether any cluster records; the adoption waits for every cluster's answer unless one records, so before `GREEN` exists a sleeping `BLUE` is never adopted, and the controller would never become ready.
- **R-PRX-30** (restated, 027) IF the controller's state file exists but cannot be read or parsed, or has an unknown format version, THEN THE controller SHALL log an `ERROR` that names the file and the cause, and refuse to start.
- **R-PRX-31** (restated, 027) WHEN the controller changes its mode, desired capture state, drain deadline, timeline, desired-state version, membership, counters or pending barrier intent, THE controller SHALL first write the state file as a temporary file in the same directory that it syncs to disk and renames over the old file, and only then act in the new state.
  (The 004 text named the mode and the capture state; 009 added the drain's deadline of `R-PRX-42` and the timeline of `R-STA-16`, and 027 the desired state, membership, counters and barriers.)
  The controller persists membership, counters and barrier intent so a missing proxy stays visible and an old message cannot clear a barrier after a restart (`D-312`).
- **R-PRX-32** (restated, 027; severity amended by `R-LOG-10`) IF the controller cannot write the state file, THEN THE controller SHALL log an `ERROR` that names the file, the cause and the action to restore writable storage, keep its previous state, and answer the request that asked for the change with `503`, the code `STATE_FILE_NOT_WRITABLE`, the cause and the next step (`R-STA-14`).
  Routing and delivery go on in the current mode, so a full volume refuses only changes.
- **R-PRX-33** (restated, 027) THE controller SHALL write the state file `switchyard-state.json` in format version 3, with the mode, desired capture state, time and source of the last change (for example `cutover` or `capture`), time capture last changed (`R-CAP-18`), drain deadline (`R-PRX-42`), whether the controller runs (`R-STA-22`), timeline (`R-STA-16`), desired-state version, membership, counters and pending barrier intent, and no queue data, `seqId` or secret.
  IT SHALL read format version 1 with an empty timeline and version 2 with its timeline on a best-effort basis, using defaults for fields absent from those formats, and write format version 3 at the next change.
  (The 004 text named the format version, the mode, the capture state and the last change; 009 and 015 added the fields up to the timeline in format version 2; 027 added the rest in format version 3.)
- **R-PRX-34** (restated, 027) WHEN the controller starts with the state file enabled, THE controller SHALL create the state directory if it does not exist and probe that it can write there (`R-PRX-51`), and IF it cannot create it or cannot write to it, THEN THE controller SHALL log an `ERROR` that names the directory and the cause, and refuse to start.
- **R-PRX-35** (restated, 027) WHERE the controller runs in the Quarkus `dev` or `test` profile, or `switchyard.state.enabled` is `false`, THE controller SHALL keep its state only in memory and use no state file; in the `dev` and `test` profiles, `switchyard.state.enabled=true` turns the file on.
- **R-PRX-51** (restated, 027) THE controller SHALL write its state file through a temporary file whose name is unique to the instance, and probe the state directory at startup with such a name, so instances that share the directory do not overwrite or delete each other's temporary file.
  This is not a controller fencing mechanism; exceptional overlap can still lose timeline entries (`L-33`).
  Why no lock: each write replaces the whole file by an atomic rename, so the last write wins; since 027 only the single controller writes the file, and the Kubernetes example replaces it with `Recreate` (`R-SBX-30`), so two writers overlap only exceptionally, such as after a node partition or a forced deletion.

### Desired state and proxy membership

- **R-PRX-117** (027) THE controller SHALL distribute desired state to proxies by long polling, using an instance ID and the version each proxy has applied.
  EACH poll SHALL also report the proxy's in-flight request count per target; IF no state change is available, THE controller SHALL respond within 10 seconds so the proxy can report again (user decision).
  EACH poll SHALL also report the proxy's local hold, refused-write and unknown-write counts (`R-PRX-21`, `R-PRX-22`, `R-STA-18`).
  Desired state holds the mode, the capture and freeze state, the drain timing and the custom rules (`R-CFG-20`), with a version to acknowledge.
- **R-PRX-118** (027) WHEN a proxy receives desired state, THE proxy SHALL apply it before its next poll, which acknowledges the applied version.
- **R-PRX-119** (027) WHEN a desired-state change requires all proxies to apply it, THE controller SHALL wait for acknowledgements from every known proxy, including one that has just joined, or until an unresponsive proxy is safely gone (user input).
  A proxy's first configuration can become stale before it becomes ready; the controller considers the newer state applied only when that proxy reports it.
- **R-PRX-120** (027) BEFORE sending a proxy its first configuration, THE controller SHALL record that proxy's membership so it survives a controller restart.
- **R-PRX-121** (027) WHEN a proxy starts without desired state, THE proxy SHALL remain unready and receive no public traffic until it has received and applied its first configuration from the controller (user decision).
  This holds also while Switchyard sleeps, so a new proxy cannot serve while the controller is unreachable.
- **R-PRX-122** (027) WHEN an established proxy loses contact with the controller, THE proxy SHALL continue serving with its last applied state without a time limit (user decision).
  It SHALL NOT derive a new desired state from Keycloak capture reports while the controller is unreachable.
- **R-PRX-123** (027) WHEN an isolated proxy reconnects, THE proxy SHALL apply and acknowledge the controller's current state.
- **R-PRX-124** (restated, 038) WHEN a proxy shuts down gracefully, THE proxy SHALL become unready, keep serving through its shutdown delay and follow Quarkus' subsequent graceful request handling.
  It SHALL continue receiving and applying controller configuration while Quarkus waits for in-flight requests, then tell the controller it is leaving within the remaining shutdown timeout.
- **R-PRX-125** (restated, 038) THE controller SHALL remember each known proxy across controller restarts and SHALL NOT exclude it from acknowledgements merely because it has not been heard from.
  A proxy counts as gone for the controller's barriers after a graceful departure or verified external fencing.
  A graceful departure does not guarantee that the process has stopped or cannot receive another request before it stops (`L-52`, `D-355`).
  Why: an isolated proxy may still serve with stale mode or freeze rules.
- **R-PRX-126** (027) WHEN an operator has verified that a missing proxy is externally fenced, THE controller SHALL provide an authenticated REST endpoint for the operator to report that proxy as safely gone (user decision).
  THE operator SHALL ensure that the fenced proxy cannot resume serving stale state (user decision).
- **R-PRX-127** (027) IN Kubernetes, THE proxy SHALL use its Pod UID as its identity and a new random incarnation ID for each process start.
  WHEN a proxy restarts in the same Pod, THE controller SHALL recognize the new incarnation and count its state as applied only after it reports that state (user input).
  A replacement Pod has a different identity and SHALL NOT automatically retire the old Pod.
  Assumption (027, unnumbered in its spec): a normal container restart in the same Kubernetes Pod terminates the previous container incarnation before the new one serves.
- **R-PRX-128** (027) THE controller SHALL remember the current incarnation across its own restarts and SHALL reject acknowledgements and departures from recognized earlier incarnations of the same Pod.
- **R-PRX-129** (027) THE controller SHALL assign monotonically increasing counters per proxy and keep them across controller restarts (user decision).
  A process SHALL first obtain a counter bound to its incarnation from the controller and then register with that counter; issuing the counter SHALL NOT itself replace the current incarnation.
  THE controller SHALL accept a different incarnation only with a counter greater than the last accepted registration, while allowing an identical registration to be retried.
  THE controller SHALL also assign a counter to each state update and require the proxy to echo it after applying the update.
  Arrival, departure and status updates SHALL use counters as needed so a delayed message cannot undo a later one (user decision).
  A departure SHALL advance the counter and close that registration, so a delayed retry cannot register the departed incarnation again.
  A delayed acknowledgement SHALL NOT move the controller's acknowledged counter backwards, and a delayed departure from an earlier incarnation SHALL NOT remove a newer one.
- **R-PRX-130** (027) THE controller SHALL keep a small history of earlier incarnations for each Pod and SHALL reject their delayed registrations (user decision).
- **R-PRX-131** (restated, 038) THE proxy SHALL keep at most one long poll in flight and retry a failed poll about every second during a drain or its closing step, and outside these steps back off to an interval of at most 10 seconds, except for the controller's planned-shutdown signal in `R-PRX-146`.
  Retries use jitter, and a short connection timeout prevents an unreachable controller from indefinitely delaying the next attempt.
  The same poll carries configuration and counts, and a failed poll or hold call starts the hold bypass of `R-PRX-135` (`D-316`).
- **R-PRX-145** (038) WHILE the controller can accept incoming requests during shutdown, THE controller SHALL continue processing them normally, including proxy, extension and operator requests.
  WHEN shutdown starts, THE controller SHALL immediately wake outstanding proxy polls and answer them with the normal desired state and a shutdown signal, without waiting for their normal timeout, another poll or the end of the shutdown delay.
  WHEN a proxy poll arrives during shutdown while the controller can accept it, THE controller SHALL answer it promptly with the normal desired state and a shutdown signal, without holding the poll open.
  A poll's reported acknowledgement and counters SHALL be processed normally; the response itself SHALL NOT acknowledge a state that the proxy has not yet applied.
  Every normal poll response carries the required boolean `controllerShuttingDown`; it is transient and peers run the same Switchyard version.
  After the shutdown delay, the controller SHALL follow Quarkus' graceful request handling within its shutdown timeout; the listener may still accept connections and requests during that wait.
  THE controller SHALL default its shutdown delay to one second and its shutdown timeout to five seconds, while preserving operator overrides of those settings.
  Why: a long poll held for its normal ten seconds can prolong a controller replacement (`D-353`, `D-354`).
- **R-PRX-146** (038) WHEN an established proxy receives a shutdown signal with desired state, THE proxy SHALL apply that state, continue serving with its applied configuration, wait approximately five seconds with jitter before its next poll, and resume the existing retry and reconnect rules if the controller remains unavailable.
  THE proxy SHALL acknowledge the applied state only in a subsequent poll.
  Why: established proxies keep public traffic moving without a synchronized burst of reconnects (`D-353`).
- **R-PRX-147** (038) WHEN a proxy is stopping and cannot confirm its departure because the controller is unavailable or restarting, THE proxy SHALL retry the authenticated departure for at most 20 seconds and no longer than the time remaining in its shutdown timeout after Quarkus' graceful request wait.
  The timeout is `quarkus.shutdown.timeout`, 20 seconds by default, shared by request draining and the departure wait rather than added to either.
  The departure wait's 20-second maximum is fixed and has no separate operator option; revisit it if an operator requests one in an RFE.
  The wait SHALL end promptly when the controller confirms the departure or permanently refuses the incarnation.
  Starting a departure SHALL NOT wait for a scheduled poll retry.
  Cancelling an outstanding poll and waiting for it to settle MAY consume the departure budget; IF it does not settle in time, THEN the departure remains unconfirmed.
  Why: a short controller replacement can otherwise leave a stopped proxy recorded as active (`D-354`, `D-356`).
- **R-PRX-148** (038) WHILE a proxy waits to report its departure, THE proxy SHALL remain unready and SHALL NOT start a new controller long poll.
  It SHALL follow Quarkus' graceful HTTP handling without adding a separate public-request admission guard (`D-355`).
  A retry SHALL use the existing incarnation and ordering protections, and a late departure SHALL NOT close a replacement incarnation.
- **R-PRX-149** (038) IF the departure wait ends without confirmation, THEN THE proxy SHALL stop and log that the departure was not confirmed, identify the proxy and state that an operator must verify it is stopped before reporting it as fenced.
  THE controller SHALL retain the proxy as a known member until a valid departure or verified external fencing.
- **R-PRX-150** (038) WHEN a proxy or controller cannot receive or send a shutdown signal, THE proxy SHALL continue the existing loss-of-contact and retry behavior without treating silence or a failed call as a confirmed departure.
  Why: shutdown signals are best effort and Kubernetes can remove a terminating controller from its Service before a proxy reaches it.
- **R-PRX-151** (038) WHEN a controller is shutting down, THE controller SHALL continue to handle a valid proxy departure while its regular listener can still accept it, rather than delaying that departure by the poll retry interval.
  Why: a retiring proxy needs to close its membership even while other proxies defer polling (`D-356`).
- **R-STA-35** (027) THE status SHALL derive the freeze as not frozen, freezing or frozen from the desired state and the acknowledgements of known proxies; WHEN every known proxy has applied the freeze or is safely gone, THE controller SHALL report frozen without waiting for requests admitted under the previous rules (user decision).
  Why: the proxy cannot always tell whether a disconnected request has finished its work in Keycloak.
- **R-STA-36** (027) WHEN the freeze is released but a known proxy has not applied the release, THE status SHALL warn that the proxy may still enforce it.
- **R-STA-37** (restated, 031) WHEN the controller loses its queue, THE status and operator guidance SHALL distinguish automatic recovery of outstanding obligations from changes known to be lost or requiring investigation, rather than recommending resync solely because the queue was lost.
  Why: the queue is not durable, but every recorded change waits in its source's outbox until the target confirms it, so the sources send it again to the next controller (`R-DLV-30`); a slow or unreachable controller is not necessarily a lost one.
  (The 027 text said that queued changes may need a resync, as a crash could leave no record of the affected users or sessions.)
- **R-STA-38** (027) THE status SHALL show the state and acknowledgement of each known proxy and the hash of its installed custom rules, and SHALL identify a proxy that delays a switch or is isolated.

### The controller's listeners

- **R-PRX-142** (027) THE controller's regular HTTP port SHALL serve ingestion, the management API, the status page and proxy-to-controller calls, without serving public Keycloak traffic.
- **R-PRX-143** (027) THE controller SHALL authenticate machine-to-machine and management calls with the shared secret; the status page retains its existing access policy (`R-STA-12`).
- **R-PRX-144** (027) EACH role's management port SHALL serve its health checks and metrics; the proxy's management port SHALL NOT serve the controller's API.
- **R-STA-39** (027) WHEN an operator requests `GET /` on the proxy's management port, THE proxy SHALL answer `200` with an HTML page identifying it as a Switchyard proxy, without requiring the shared secret.
  The page SHALL show no Switchyard or Keycloak version, operational status or control functions.
  The proxy SHALL send headers that forbid scripts and framing, and prevent the page from being cached.
  This identification page is not a status endpoint; status remains on the controller (`C-11`).

### Lifecycle

- **R-PRX-49** (restated, 027) EACH role SHALL offer liveness, readiness and startup endpoints on its management interface, `/q/health/live`, `/q/health/ready` and `/q/health/started`, without the shared secret.
  The controller's readiness SHALL require its state to be read, its initial freeze decision to be complete (`R-PRX-100`), and its endpoints to be serving.
  The public proxy's readiness SHALL require its first controller configuration to be applied and its public routes to be serving, not the clusters to be reachable or ready.
  Why: a cluster that is down must not take the proxy out of its load balancer, as the proxy still routes to the other one.
  Why no separate freeze check at the proxy: the first applied configuration already includes the controller's freeze decision, and no public request is forwarded before that configuration is applied.
- **R-PRX-50** (restated, 038) WHEN the proxy is asked to stop, THE proxy SHALL report not ready and keep serving for `quarkus.shutdown.delay`, five seconds by default, then follow Quarkus' graceful request handling for at most `quarkus.shutdown.timeout`, 20 seconds by default.
  Within the same timeout, it SHALL attempt its departure after Quarkus' graceful request wait, using any remaining time for retries.
  It SHALL continue receiving and applying controller configuration while waiting for in-flight requests.
  IF the timeout expires before the departure is confirmed, THEN it SHALL stop without claiming a confirmed departure (`R-PRX-124`).
  Why 5 and 20 seconds (`D-177`, `D-354`): the readiness delay gives the load balancer time to notice, and the shared request and departure budget fits inside Kubernetes' default grace period of 30 seconds without an added wait; the `dev` and `test` profiles set the delay to `0s`.
  Rejected: no delay, which drops requests during a rolling update; longer values, which need a longer grace period.
  Revisit: if other load balancers need more.
- **R-PRX-52** (restated, 031; severity amended by `R-LOG-10`) WHEN the controller starts with a state file whose desired capture state is `RECORDING`, it SHALL log at `INFO`, saying that this is expected only after a restart of the single controller; and WHEN the capture state that the nodes report after its start differs from its state file's, it SHALL log at `WARN`, naming the cluster, the nodes and both states, until it has pushed its own state.
  (031 removed the `WARN` line of a shutdown while a cluster records and the `ERROR` line for each target whose queued changes the controller loses, with `R-DLV-9`: a shutdown loses no recorded change, as the sources send their changes again to the next controller (`R-DLV-30`); 024 restated it for the shutdown's counts; the 009 text named the pending batches it loses; 027 moved it to the controller.)
  Why these levels: an expected restart is lifecycle information, and a mismatch that the controller corrects is handled (`R-LOG-10`).
  A restart of the single controller while recording, for example after a crash, is legitimate, and it cannot tell it from a second instance (`D-60`, `L-33`).

### Status JSON

- **R-STA-1** (restated, 031, 041) WHEN the controller receives `GET /q/switchyard/status` with a valid secret, THE controller SHALL respond with the desired mode, the desired capture state and, for each cluster, its readiness, the Keycloak version it last reported (`R-WIRE-6`, `R-STA-6`) or null if none, its reported capture state with the age of its record and its capture refresh interval, and its queue statistics: pending, delivered, failed and rejected batches, the batches in flight, the oldest pending `seqId` and when the controller accepted it, the last delivery error.
  (The 031 text also listed the failed batches, each with `seqId`, `batchId`, realm, source cluster, rejection reason, the IDs of its entries in the source's outbox and its trace ID, without a resync body or item contents, which 041 removed, `R-STA-50`; the 027 text listed the resync body for each failed batch's users and sessions; 031 pointed to the source's outbox instead, which keeps the change.)
  IF the secret is missing or wrong, THEN THE controller SHALL respond `401` (`C-11`).
  It also shows the known proxies and their applied state as `R-STA-38` specifies.
  The 001 spec defined the list of failed batches as `R-STA-2` and the `401` as `R-STA-3`; 004 reused both IDs for the status page, so the `401` holds here, and the list held until 041 removed it (`R-STA-50`).
  The other fields of the status JSON belong to the requirements that add them, such as `R-STA-7`, `R-STA-9`, `R-STA-11`, `R-STA-15`, `R-STA-16`, `R-STA-18`, `R-STA-23`, `R-STA-35`, `R-STA-38`, `R-CAP-16` and `R-PRX-45`; the [reference](../../docs/reference.md#the-status-json) lists them all.
  Why the Keycloak version: with a long-lived proxy, since 027 a long-lived controller, the clusters keep their colours across upgrades, so the version tells which release each one runs (`D-15`).
- **R-STA-6** WHEN a cluster answers the proxy's read of its capture report, THE SPI SHALL send its Keycloak version in the header `Switchyard-Keycloak-Version`, and THE PROXY SHALL record it for the status, as it does from the headers of an ingestion request and an apply response.
  Why: the proxy learned the version only from batches, so the status named none for a recording cluster before its first login, which a newcomer to the sandbox meets first; the proxy reads the capture report on every readiness tick (`R-DLV-11`), so the header costs no request.
- **R-STA-7** THE proxy's status JSON SHALL name the proxy's own version, as its build sets it, in a field `proxyVersion`; the status page SHALL not show it.
  Since 027 the controller serves the status JSON, so `proxyVersion` keeps its name and names the release of the controller's build, which the proxies share outside an update while Switchyard sleeps (`R-PRX-116`).
  Why: an operator who reports a problem, or follows the release notes, needs the release of Switchyard as well as the Keycloak versions; the page shows no versions, so it tells an attacker nothing about the software (`TM-17`).
- **R-STA-9** THE SPI SHALL send its own Switchyard version in the header `Switchyard-Version` wherever it sends its Keycloak version (`R-WIRE-6`), and on its capture answers; THE proxy's status JSON SHALL name the version each cluster last reported in `switchyardVersion`, and its status page SHALL give a cluster whose version differs from the proxy's the verdict `Problem`, without naming either version.
  Why: the extension and the proxy come from the same build (`D-70`), and a mismatch otherwise shows only as batches that cannot be parsed or applied (`D-168`).
- **R-STA-10** WHEN a node reports a Switchyard version other than the proxy's (`R-STA-9`), THE proxy SHALL refuse to wake capture and to start a cutover with `409` and the code `VERSION_MISMATCH`, naming both versions, and SHALL refuse batches from that extension with `409`, so its log names both versions (`D-168`).
  The refusal of a wake and a cutover is the preflight check's `VERSION_MISMATCH`, one of the few checks that block (`DV-2`).
- **R-STA-14** WHEN the proxy refuses a request with `409` or `503`, THE answer SHALL be a JSON body with the code of `R-STA-15`, the reason and the next step, such as `{"code":"BACKLOG","reason":"…","next":"…"}`.
  A refused write on the public listener is the exception, as its caller learns only that the change is blocked (`R-PRX-59`).
- **R-STA-15** THE status JSON and every refusal SHALL carry a stable, documented code for each state, piece of advice and refusal reason, and the status JSON a schema version, `schemaVersion`, which rises only when a field is removed or changes meaning, not when a field or a code is added.
  The codes are one enum in the proxy, never renamed or reused, documented on the reference page and checked against it by a unit test (`D-175`), like the options (`D-159`).
  Why: a script can match a code across releases, but not free text.
  Rejected: free text only.
  Revisit: with the first rename of a code.
- **R-STA-18** (restated, 027) THE controller's status JSON SHALL show each known proxy's last reported refused-write counts per code since that proxy last applied recording, with the time its counts began, and its unknown-write keys and counts since that proxy started.
  It SHALL identify each sample as current, stale or unavailable, and show when an available sample was received; a missing sample SHALL NOT be shown as zero.
  The status JSON SHALL use schema version `2` and remove the former aggregate `writes.refused` and `writes.since` fields rather than combine counts with different start times (user decision).
  It SHALL show the operator's rules in effect, with the file's path, its SHA-256 hash, the time it was loaded and its rules.
  It SHALL show each known proxy's applied rules and hash, including a warning while those differ from the desired rules (`R-CFG-20`, `R-STA-38`).
  The unknown keys are bounded, with the writes of further keys counted under `other` (`D-196`).
  The counts are per-incarnation poll samples with their freshness, as `D-319` in the decision log decides for every proxy-owned count, including the hold counts of `R-PRX-21` and `R-PRX-22` and the preflight's unknown writes (`R-PRE-12`).
  Why in memory (`D-200`): the counts start again with each proxy process, as a restart while Switchyard records already records a `START` entry in the timeline (`R-STA-22`), and the counts only guide the operator.
  Rejected: persisting them in the state file.
  Revisit: if operators need the counts across restarts for a report.
- **R-STA-23** (restated, 040, 041) THE status SHALL count and act on spilled batches as on those in memory, and the status page and its JSON SHALL show per target whether it spills, its spilled batches and their bytes, so an operator without a metrics stack sees what `BACKLOG_SPILLED` waits for; the status JSON SHALL also show per target whether the spill is on, and WHILE the spill is off, the status page SHALL say so with the memory size that bounds each queue instead of showing the spill's counts.
  Why: with the spill off by default (`R-PRX-75`), a row that says the cluster does not spill reads as a spill that is idle, not as one that is off (maintainer's review).
  The status JSON shows it as `spill.enabled` per target.
  Why no state behind the spill (`D-394`, superseding `D-226`): after 040 no rule acts on a cluster behind its spill, as a change of the serving cluster wins over a crossing change of the other and the target refuses that change itself, so the state goes with its refusal, echoes, counter, alerts, log line and status flag; the spilled batches already show what a switch waits for.
  Rejected: keeping the flag for information only, which would name a state that no longer changes what the controller does.
  (The 040 text also counted the failed batches, which 041 removed, `R-STA-50`, and showed no state of the spill when it is off; the 031 text also showed whether a cluster is behind its spill; the 018 text also showed the parked keys and whether a resync of them runs, which the controller dropped in 031.)
- **R-STA-25** (withdrawn, 041) The controller keeps no list of failed batches (`R-STA-50`); `failed` keeps counting.
  The 031 text was: THE proxy SHALL keep per target cluster the 100 latest failed batches since the list was last cleared, list them in the status JSON's `failedBatches`, and count the failed batches it left out of the list since then in `failedBatchesOmitted`; `failed` SHALL keep counting every failed batch since the proxy started, and the verdict `FAILED_BATCHES` SHALL hold while the list or the omitted count is not empty.
  Why a bound: the list grew with every failed batch until the proxy restarted, so a cluster that rejected batches for hours could exhaust the heap; a purge (`R-PRX-37`) and the clearing (`R-PRX-107`) empty it.
  Why 100: enough examples for the operator to find the cause, as for the timeline's 100 entries; the log holds a line for each failed batch with its outbox entry IDs and trace ID, without a resync body (`R-LOG-13`), and the source's outbox keeps the change.
  (The 024 text said that the log holds an `ERROR` line with the resync body of each failed batch.)
  (The 031 spec does not restate it; the fold of T-440 caught it.)
  The list keeps the order in which the batches failed and drops the earliest failure when it is full (`D-282`).
  Why: the latest are the latest to fail, and the proxy's log shows them in that order; the list was in `seqId` order before.
  The verdict, the advice and the status page's problem note use the open failed batches, the list plus the omitted count, which the queue's statistics carry as `failedOpen`; `failed`, the timeline's counters and the metrics keep counting every failed batch since the start (`D-283`).
  Why: once cleared, the batches are handled and should not keep the verdict, while the totals stay for the record.
  Out of scope: keeping the failed batches across a restart of the proxy, as its queue is not kept either (`L-4`).
- **R-STA-26** WHEN a node's report arrives, THE proxy SHALL remove the reports of its cluster's nodes that the status shows as gone, by the rules of the status (`R-CAP-16`), so the reports it keeps do not grow with the nodes that restarted under new names while no one reads the status; reading the status, the preflight check or the advice SHALL not change the reports.
  Why on arrival (`D-288`): nodes report at each capture refresh interval, so the removal runs often without a timer of its own, and a read that changes state surprises.
  Rejected: a timer that sweeps the reports, as the reports already arrive at that pace; a cap on the reports, as it could drop a live node's report.

### Status page

- **R-STA-2** (restated, 031) WHEN the controller receives `GET /` on its regular HTTP port, THE controller SHALL respond with a minimal HTML page titled "Switchyard", without the secret unless `R-STA-12` asks for it.
  The default overview SHALL prioritize the desired mode, the desired capture state, the proxies' acknowledgement and contact summary, the next migration step and its blockers, and a compact comparison of the clusters' readiness, reported capture state, pending batches, nodes and verdicts.
  It SHALL distinguish the controller's desired routing from the state proxies last acknowledged, and not describe either as a probe of public traffic.
  A linked diagnostics view, `/?view=diagnostics`, SHALL retain the cluster URLs and all the detailed status-page fields, commands and explanations required below.
  Detailed route, peer, outbox, spill and per-proxy tables and their explanations SHALL remain available in diagnostics rather than dominating the overview; the overview SHALL keep the cluster outbox summary and distinguish unavailable information from zero and unsupported outboxes.
  (031 removed the direct-send table with `R-STA-34`; the earlier text listed it among the diagnostics' tables.)
  (The 031 spec does not restate it; the fold of T-440 caught it.)
  The overview SHALL omit the oldest-entry age when the reported outbox is empty, while retaining it for pending entries or dead letters.
  Both views SHALL keep active cluster problems, lost spill data and proxy coordination warnings prominent instead of requiring a diagnostic lookup.
  When no notice needs attention, the page SHALL omit the empty attention section rather than explain healthy zero counters.
  The layout SHALL use named sections and adapt to narrow screens, without a client-side application.
  Why two URL-selected views: the first-time administrator needs the next safe step, while the SRE and consultant need the full evidence; native disclosure state resets under the required meta refresh, and JavaScript is unnecessary.
  (004's text also showed each cluster's management URL, which 009 removed with the management URLs, `D-158`.)
  The page also shows the switch in progress (`R-PRX-45`), the overall verdict (`R-STA-8`), the advice and the last preflight result (`R-STA-11`), the counters (`R-STA-13`), the spill (`R-STA-23`) and the counts of refused and unknown writes (`R-STA-19`).
  Why without a secret (`D-84`): an operator sees the mode and the clusters' readiness in a browser, and the management port is internal.
  The 001 spec used `R-STA-2` for the list of failed batches, which `R-STA-1` held until 041 removed it (`R-STA-50`).
- **R-STA-46** (031) WHEN presenting recording and recovery, THE controller SHALL reveal detail in stages through the existing overview, linked diagnostics and authenticated status JSON (`R-STA-2`, `R-STA-3`, `R-STA-13`).
  On the overview, a [first-time administrator](../personas.md#administrator-new-to-switchyard) must see who serves traffic, whether recording is active, the health of both clusters and the next safe action without interpreting counters or comparing identifiers.
  Lead with the decision for the current step: when to clone, whether to wait or intervene during catch-up, or whether to request a switch or rollback.
  Keep blockers, unknown readiness and warnings that change the action visible without opening diagnostics.
  For the [on-call SRE](../personas.md#on-call-sre), distinguish delayed work from known loss or unknown outcomes and link the verdict to supporting evidence in diagnostics.
  Show per-direction rates, observation intervals, outstanding work and confirmation delays there, not as a second dashboard on the overview.
  Keep epoch, queue incarnation and obligation IDs and raw errors in authenticated status JSON, not in either HTML view.
  Preserve the selected view and refresh setting across updates.
- **R-STA-3** THE PROXY SHALL show on the page of `R-STA-2` no Keycloak or Switchyard version, no error message, no batch, user or node ID, no realm and no control, escape every value it shows, and send headers that forbid scripts and framing and allow images only from the proxy itself: `Content-Security-Policy: default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'` and `X-Content-Type-Options: nosniff`.
  The 001 spec used `R-STA-3` for the `401` of the status JSON, which `R-STA-1` now holds.
- **R-STA-4** THE controller's status page SHALL refresh itself with an HTML `meta` refresh, without JavaScript, every 2 seconds while the mode is draining and every 10 seconds otherwise, show when it last read the state, in UTC, and offer a link that turns the refresh off and, once off, one that turns it on again.
  The selected overview or diagnostics view SHALL be carried in the URL and retained across refreshes and refresh-control links; switching views SHALL retain whether refresh is off.
  The live page SHALL NOT depend on transient expand/collapse state that a refresh discards.
  Why: the Compose walkthrough and the sandbox show draining and catching up as it happens, and an operator can tell a current page from a stale one; two intervals are simple to explain, and the page is cheap to render.
- **R-STA-5** THE controller's full status page SHALL show the compact Switchyard logo in its header at a readable, responsive size, and link it and a line at the end of the page to the project's repository on GitHub, until the project has a homepage; THE controller SHALL serve the page with `Cache-Control: no-store` and the compact logo from its own JAR at `/switchyard-compact.svg` with a cache time of a day.
  The existing `/switchyard.svg` logo SHALL remain available for the restricted page and existing links.
  The compact variant SHALL use its own URL so an earlier immutable image in the browser's cache cannot replace it with the three-line logo.
  Why: the page is the first thing a newcomer to the Compose example or the sandbox opens, and the logo and link tell them what it belongs to and where to read more; the page is never cached, so a browser shows the current state, and the logo is cached, so the refresh of `R-STA-4` does not fetch it each time; the logo comes from the JAR, so the page needs nothing outside the management interface.
- **R-STA-27** THE proxy's status page, and the minimal page that `R-STA-12` shows, SHALL name the Switchyard symbol as the tab's icon, and THE proxy SHALL serve it from its own JAR at `/favicon.svg` with the cache time of the logo (`R-STA-5`).
  Why: an operator with the status page next to Keycloak's consoles and Grafana finds the tab by its icon; the icon is the symbol cropped to its edges, as the square mark's margin makes it look too small in a tab, and it comes from the JAR, so the page still needs nothing outside the management interface.
- **R-STA-8** (restated, 031) THE proxy's status page SHALL show a verdict for each cluster and the worst of them for the whole page: `Problem` when a cluster is not ready while the desired capture state is `RECORDING`, the mode drains or routes to it, when it has batches it could not apply, when its extension's Switchyard version differs from the proxy's (`R-STA-9`), or when its capture report shows dead letters (`R-SPI-83`); `Attention` when its reported capture state differs from the desired one, when a node does not report the desired capture state (`R-CAP-16`), when a cache cluster's view is split (`R-CAP-17`), when batches are pending, or when its pending outbox entries stall; `OK` otherwise, with a reason for the first condition but no cause, ID or version; THE status JSON SHALL show the same verdict per cluster, as `OK`, `ATTENTION` or `PROBLEM`, with the state code of each condition behind it (`R-STA-15`).
  THE verdict SHALL give `Attention` with `OUTBOX_PENDING` for a cluster's pending outbox entries only when its fresh counts show that they stall while its peer is ready: when the oldest pending entry is older than the observation interval of `R-STA-45`, or no confirmations arrived during it although entries are pending.
  Pending entries alone are information in the outbox column of the page and in the status JSON, not a condition: the outbox keeps every obligation until the peer confirms it (`D-377`), so entries are pending under any traffic, and a peer that is not ready already shows as a condition of its own.
  Dead letters and `BACKLOG_TOO_LARGE` stay problems.
  The page SHALL explain that these are migration verdicts, not an end-to-end availability check; a standby that is not ready SHALL NOT silently be assumed deliberately absent or healthy.
  THE page SHALL NOT disclose outbox entry details.
  (031 restated it so that pending outbox entries count only when they stall; 026 added the dead letters and the pending outbox entries; the 008 text named the conditions without the version, the nodes and the split view, which 008 and 009 added in their own requirements.)
  Why: a newcomer to the sandbox or the Compose example sees at a glance whether things are fine, without reading the counters; the verdict points to the status JSON and the controller's log for the details (`TM-17`).
  Why one interval for the stall (`D-382`): the age and the missing confirmations use the observation interval of the trend, the longer of one minute and four refresh intervals, so the page shows a stall exactly when the trend could have shown progress and did not; a shorter threshold flickers with each retry's backoff, a longer one hides a stall that the trend already shows.
  The age is that of the oldest pending entry, not the oldest entry, so a dead letter, already a problem, does not make the pending entries stall; stale counts and a peer that is not ready give no stall, as their own conditions name the cause.
  Rejected: a separate option for the threshold, which an operator would have to size against the refresh interval; the trend alone, which is unknown until enough reports arrived and so would hide a stall after a restart.
  Revisit: if operators report stalls that the page shows too late or too often.
- **R-STA-11** THE status page SHALL show the advice for the current state, what the operator can do next and what blocks it, such as "GREEN is ready and 0 batches are pending: you can switch".
  The overview SHALL prioritize the next step and blockers, with the commands and remaining advice available in the linked diagnostics view.
  Clone advice SHALL name both the source cluster whose nodes must record and the cluster to start on its database clone.
  A cutover from the chosen `direct` route SHALL offer the automatic handover that the cutover endpoint performs, rather than present that handover's route and outbox prerequisites as reasons the operator cannot request it (`R-PRX-111`).
  Other refusals SHALL remain blockers, and a cluster still using `direct` while the chosen route is `proxy` SHALL be named as awaiting proxy replication rather than an unexplained refusal.
  Both views SHALL summarize the last preflight check as a historical result with its check time, separate from current observations; its individual findings and next steps SHALL remain available in diagnostics.
  The summary SHALL lead with the result, followed by its age; the exact UTC time SHALL remain in the overview's semantic timestamp and tooltip and in the diagnostics text, without a lengthy explanatory introduction.
  The page SHALL stay read-only, keep the self-refresh of `R-STA-4` with its link to turn it off, and run no preflight check itself.
  (The 009 text pointed to `R-STA-8` for the self-refresh, which `R-STA-4` defines.)
  Why the advice as codes (`D-174`): the proxy computes the advice from its state and returns it as codes, which the status page renders in words and the status JSON lists in `advice` with what blocks each step and its command, so scripts and the page agree; what blocks a switch is the cutover endpoint's own check, so the advice never promises a step that the proxy refuses.
  Rejected: advice written by the page's template.
  Revisit: if the advice needs data that only the page has.
- **R-PRX-102** THE proxy SHALL compute the status page's advice from the running counts of `R-PRX-92`, without copying the queue.
  A target's backlog in the advice is its pending and in-flight batches minus the batches in synchronous delivery toward it (`R-DLV-8`), which the ingestion counts in a map whose size the batches in synchronous delivery bound.
  Why (`D-275`): the same numbers as the status, at O(1) plus the few batches in synchronous delivery; the advice copied every pending and in-flight `seqId`, spilled ones included, under the queue's locks.
- **R-STA-12** WHERE an operator turns on the option to require the secret for the status page, `switchyard.status.require-secret`, off by default, THE proxy SHALL show a request without the secret only the name Switchyard, the logo and that the proxy runs; with the secret as a bearer token, the page shows in full.
  Why: the page is public by default (`D-84`), so an operator can open it in a browser without a token; where the management port is reachable by others, the option hides what the page tells about the deployment.
- **R-STA-13** THE status page's diagnostics view SHALL show per cluster the pending, delivered, in-flight, failed and rejected batches, the held requests and hold timeouts, and the age of the oldest pending batch, by the time the controller accepted it; it SHALL show no batch, user or node IDs, realms, reasons, errors or versions, and its advice SHALL point to the authenticated status JSON for them.
  Cumulative counters SHALL be labelled separately from unresolved failures, so a historical failure does not read as an open incident.
  (Restated, 040, without the dropped items, as the controller no longer drops items that a logout overtook.)
- **R-STA-19** (restated, 027 and 031) THE controller's status page's diagnostics view SHALL show each known proxy's last reported totals of refused and unknown writes and whether its sample is current, stale or unavailable, with its sample age, and SHALL point to the status JSON for details.
  The overview SHALL summarize contact, acknowledgement and sampling completeness without showing proxy identities or implying that a missing report is a zero.
  When every active proxy is connected, has acknowledged the desired state and has a current sample, the overview SHALL use one concise up-to-date count rather than enumerate healthy zero counters; diagnostics SHALL retain the full breakdown.
  Neither view SHALL show write paths, realms or keys (`R-STA-13`).
  (Restated, 031) WHEN an active proxy has not acknowledged a desired version that the controller published less than two seconds ago, THE status page SHALL count it as applying the change, not as behind, raise no notice for it, and refresh after one second until it acknowledges or the two seconds pass.
  Why: the controller publishes a change within its tick and the proxy acknowledges it with its next poll, well within a second; a page that rendered in that moment showed a healthy proxy as behind until its next refresh, ten seconds later.
- **R-STA-20** THE status page SHALL show, for the workflow warning, the number of workflows and realms per cluster, and no names (`R-STA-13`), and SHALL point to the status JSON for the detail.

### Timeline

- **R-STA-16** (restated, 027) THE controller SHALL keep a timeline of each change of mode and capture state with its time, the duration of each drain and the counters at each switch, in its state file and across sleeps and wakes, and the authenticated status JSON SHALL show it; it SHALL keep at most the latest 100 entries and show how many it dropped since the last clearing.
  The entries are of the kinds `MODE`, `CAPTURE`, `DEADLINE`, `CLOSING`, `REFUSED`, `CLEARED`, `RULES`, `START` and `STOP`; the requirements that add a kind say what it holds, such as `R-PRX-42`, `R-PRX-44`, `R-PRX-46`, `R-DLV-13`, `R-STA-21` and `R-STA-22`.
  Why 100: one upgrade with a rollback adds a few dozen entries at most, and the state file, which the controller reads at each start, stays at a few tens of kilobytes.
- **R-STA-17** (restated, 027) WHEN an operator clears the timeline through the controller's authenticated regular interface, `POST /q/switchyard/timeline/clear`, THE controller SHALL start a new timeline whose first entry records the clearing with the caller's address, and answer `200` with the new timeline; THE controller SHALL NOT clear the timeline on its own, also not at the start of a migration.
  Why not at each sleep: the timeline is what an operator analyzes after an upgrade, also after a rollback days later.
- **R-STA-24** WHEN an operator clears the timeline during a forced drain, THE proxy SHALL keep the drain forced, and the new timeline SHALL show it.
  While the mode drains, the new timeline keeps, after the `CLEARED` entry, the last `MODE` or `DEADLINE` entry of the drain in progress, from which the proxy reads whether the drain is forced (`R-PRX-46`).
  Why (`D-272`): whether a drain is forced is read from that entry, and the new timeline should show the drain it belongs to.
  Rejected: a field `forced` in the state file, as the timeline already records it.
- **R-STA-21** (restated, 027) WHEN the controller starts with a rules file or uses a reloaded one, and the file's SHA-256 hash differs from the last one in the timeline (`R-STA-16`), THE controller SHALL record an entry in the timeline with the hash, so the timeline shows which rules were published during an upgrade.
  WHEN Switchyard starts to record, THE timeline's entry for the change of capture state SHALL hold the file's hash, so the report of an upgrade starts with the rules in effect.
  WHEN the controller starts, THE controller SHALL log an `INFO` line with the file's path and its hash.
  Which rules each proxy has applied is in the status (`R-STA-18`, `R-STA-38`).
- **R-STA-22** (restated, 031) WHEN the controller starts or stops gracefully while Switchyard records or a drain is open, THE controller SHALL record an entry in the timeline: at a start with its version, the rules file's hash and whether its last stop was graceful, and at a stop with the counters of each cluster's queue, so the report shows each controller restart and the changes it delayed.
  A restart loses no recorded change, as the sources send the changes of its queue again (`R-DLV-30`); the 027 text said the report shows the batches a restart may have lost (`L-4`, removed by 031).
  (The 031 spec does not restate it; the fold of T-440 caught it.)
  A public proxy's restart records no entry, as it has no timeline or state file of its own (`RoleStartup` records start and stop only in the controller role); the status shows its membership (`R-STA-38`).
  Why only then: a controller that sleeps between upgrades may restart often, and its entries would push the last upgrade's out of the 100 that the timeline keeps.
  Whether the last stop was graceful is the state file's field `running` (`D-199`), written `true` at every start and `false` at a graceful stop, also while Switchyard sleeps, since format version 2; a file without the field counts as a graceful stop, so the first start after an upgrade claims no crash.
  Why: the `START` entry tells a crash from a graceful stop without a new file.
  Rejected: a separate marker file; a new format version.
  Revisit: with the next change of the state file's format.

### Recording, recovery and the next switch

- **R-STA-41** (031) WHEN reporting recording and recovery, THE controller SHALL show the epoch, clone readiness, outstanding or unknown work in each direction and the next safe operator action.
  Report source outbox protection separately from target receipt support.
  Distinguish waiting for the active nodes, ready to clone, wrong or premature clone, catching up, blocked recovery and ready to switch.
- **R-STA-42** (031) WHEN reporting clone readiness, THE controller SHALL expose `cloneReady` in the status JSON and show the next action on the status page without requiring operators to compare epoch identifiers.
  While waiting, show how many active members have confirmed recording out of the known total, or say that membership is unknown.
  While nodes or the database barrier wait for transactions that began before recording, show in the status JSON and on the page how long the barrier has waited and the age of the oldest transaction it waits for, where known.
  On databases other than PostgreSQL show that readiness is unverified for commits the database completes after Keycloak gave up on them, and link the operator's check.
  When using the no-view fallback, show the wait and indicate in both JSON and the page even after readiness that Switchyard cannot verify whether every node has reported.
  Only after the marker is stored for the current epoch may the page advise cloning the named source and starting the standby from that clone.
  Show the epoch in authenticated status JSON for troubleshooting.
- **R-STA-48** (031) WHILE a cluster records the established epoch without the clone-ready marker of the epoch's active source, THE controller SHALL show that cluster with the code `STANDBY_NOT_ELIGIBLE` and the remedy to rebuild it from a new clone, in the status JSON, on the status page and as a blocker of the next switch.
  Why: the controller delivers nothing to such a cluster (`R-CAP-27`), and before, only a backlog that did not shrink and a switch refused with `BACKLOG_TOO_OLD` showed it (T-438, maintainer decision).
- **R-STA-44** (031) WHEN reporting a settled serving mode, THE controller SHALL name the serving cluster and the destination of the next switch or rollback on the status page and in status JSON, and explicitly state whether the operator can request it now.
  For example, after switching to GREEN, show `Rollback to BLUE: ready to request`, `catching up`, `blocked` or `unknown`, with the reason and next safe action when not ready.
  Use the same prerequisites as switch entry, never report readiness from stale or missing evidence, and distinguish a switch in progress from a settled route.
  This advice does not authorize a switch: the request still runs fresh checks and the bounded entry step.

### The outboxes and the routes

- **R-STA-28** THE proxy's status SHALL show for each cluster the number of pending entries and dead letters and the age of the oldest, as the capture report gives them, the route the operator chose, and the route each node uses.
- **R-STA-29** THE authenticated status JSON SHALL show for each node whether its peer URL is configured, alongside its peer reachability and route.
  It SHALL distinguish an absent configuration from a configured but unreachable peer and from a node that has not yet checked its peer.
- **R-STA-30** THE status page SHALL show the operator's chosen replication route and, for each cluster, the route its nodes use and whether they reach the other Keycloak cluster: yes, no, not configured or unknown.
  IF nodes of a cluster differ, THEN THE page SHALL show the differing states instead of presenting one as true of every node.
  IF a node is silent or expected nodes have not reported, THEN THE page SHALL indicate that the cluster's state is incomplete.
  THE page SHALL NOT show node IDs or the peer URL (`R-STA-3`), and SHALL preserve the restricted view of `R-STA-12`.
- **R-STA-31** THE status page SHALL show each cluster's pending outbox entries and dead letters separately from the proxy's pending batches.
  IF the counts are unavailable, THEN THE page SHALL say so instead of showing zero; IF the cluster is known not to support an outbox, THEN THE page SHALL say so.
- **R-STA-32** WHEN the status page is accessed without authentication and `switchyard.status.require-secret` is off, THE page SHALL show the route, peer reachability and outbox summaries of `R-STA-30` and `R-STA-31`, without node IDs, peer URLs, secrets or entry details.
  WHEN that option is on, THE page without the secret SHALL continue to show only the minimal view of `R-STA-12`, without those summaries.
- **R-STA-33** THE status page SHALL show the age of each cluster's oldest outbox entry, pending or dead letter, when the capture report supplies it, and SHALL distinguish an empty outbox from unavailable information.
  The unauthenticated page SHALL show this age under the same conditions as the outbox counts of `R-STA-32`.
- **R-STA-34** (withdrawn, 031, with `R-SPI-95` and `R-MET-32`) The controller no longer accumulates or shows the nodes' direct send counts: every change waits in its source's outbox until confirmed, so the outbox's counts, its committed and confirmed rates and its dead letters show both routes' health (`R-STA-45`, `R-MET-27`) (maintainer decision).
- **R-STA-43** (031) WHEN reporting outbox status through capture reports, node reports, status JSON or the status page, THE SYSTEM SHALL NOT require a full recount of outstanding entries on each refresh.
  Distinguish estimates, last observed values and unavailable statistics from current exact counts.
  Missing statistics must not appear as an empty outbox.
- **R-STA-47** (031) WHILE a source's reported outstanding obligations exceed `switchyard.drain.max-backlog`, THE controller SHALL flag that source in the status JSON and on the status page as blocking a switch under `R-PRX-162`, with the count and the limit.
  A controller copy and its source obligation are not two independent lost changes.
- **R-STA-45** (031) WHILE recovering, THE controller SHALL show in both status outputs whether outstanding work in each direction is shrinking, steady, growing or unknown, comparing rates of newly committed and confirmed obligations over the same recent interval.
  Show the rates and observation interval when available, and flag outstanding work with no confirmations during that interval.
  Count each obligation once, not attempts, queue copies, dead-letter transitions or administrative removals.
  Report insufficient or stale observations as unknown, not zero progress.
  Delayed confirmations can hide successful delivery, so neither a rate nor a trend may determine switch readiness.
  Why the window (`D-379`): the trend compares each node's counts over the last minute, or four refresh intervals if longer, starting at the newest first report among the nodes, and calls it steady while both summed rates differ by no more than 5% of the larger.
  Each node reports its process, the recording epoch and its committed and confirmed counts; a node's rate is its delta from its first report at or after the common start to its latest, over that node's own span, summed over the nodes.
  A trend needs every member reporting, with no other process, epoch, lower count or missed report in the window, and a span of at least two refresh intervals; otherwise it is unknown, with the reasons, until the window has passed.
  The flag of no confirmations needs a known trend, so an unknown trend never reads as a stall.
  Rejected: one controller-side sample per refresh of the page, which depends on how often someone looks; the difference of the outbox count, which a cap, a removal or a dead letter changes without progress; an exact equality for steady, which flips on every batch.
  Revisit: if operators read a steady trend while a backlog visibly grows or shrinks, or a minute proves too short for nodes reporting every 30 seconds or more.
- **R-STA-49** (040) THE status and its page SHALL show per cluster the number of parked groups and the age of the oldest, and the number of receipts and listed attempts that its extension holds, and SHALL no longer show `echoedLogouts`.
  The nodes report them with the outbox summary, counted up to the same limit as the outbox (`R-STA-43`); the status JSON shows them as `parkedGroups`, `oldestParkedAgeMillis`, absent without a parked group, `receipts` and `listedAttempts` in each cluster's outbox, and the page's replication section shows the parked groups and the receipts and listed attempts per cluster.
  Why: while the other cluster is unavailable, parked groups wait and receipts grow, and an operator needs to see why.
- **R-STA-50** (041) THE status SHALL no longer have `failedBatches`, `failedBatchesOmitted` and the verdict `FAILED_BATCHES`, and the next switch SHALL no longer be blocked by `FAILED_BATCHES`; a change that failed for good SHALL show as the dead letter in its source's outbox, with the verdict `OUTBOX_DEAD_LETTERS`.
  THE status SHALL keep the counters `failed` and `rejected`.
  Why: since 031 every batch that the controller abandons goes back to its source, which keeps it as a dead letter (`R-DLV-32`), so the list repeated the dead letters, was lost when the controller restarted, and stayed `PROBLEM` until an operator cleared it after the dead letter was already handled (user input).
  `A-105` in [Queue and delivery](queue-and-delivery.md) holds that no failure needs the list.
- **R-STA-51** (041) THE status SHALL show per target whether its queue accepts batches: `REFUSING` while it refuses them (`R-DLV-36`), with the time since when, `ACCEPTING` otherwise, and on the status page, while it accepts but refused a batch during the interval of `R-STA-45`, that it accepts again and refused during that interval; WHILE it refuses, the target SHALL show the warning code `QUEUE_FULL`, which says that the sources' outboxes keep the changes.
  Why: the counter of refused batches only grows, so it does not say whether the queue refuses now, and the reason the outbox does not shrink stays hidden (user input); the state is the one the controller decides batches and checks by (`R-DLV-36`), so the status and the machines agree, and it changes twice per cycle of filling and draining during a catch-up, which is expected (user decision); the interval keeps a refusal visible on the page for as long as the rates of `R-STA-52` cover it.
  Rejected: the counter `rejected` on the status page, which stays in the status JSON and the metrics.
  The status JSON shows it per target as `admission`, with `refusingSince` and `lastRefusal`.
- **R-STA-52** (041) THE status SHALL show per target the batches that its queue accepted and that the controller delivered, as rates per second over the interval of `R-STA-45`, from the counters `switchyard_queue_received_total` with the outcome `accepted` and `switchyard_delivery_attempts_total` with the outcome `delivered`, and `UNKNOWN` until the controller has read the counters twice, after its start or a purge; the status page SHALL show them side by side next to the queue's size.
  Why: the operator sees whether the queue drains faster than the sources fill it, which shows progress in any unit (user input).
  Rejected: rates of outbox entries, which need counters of their own for no better view of progress; a trend of its own, as the trend of `R-STA-45` already says whether the outbox shrinks.
  Why samples of the existing counters (`D-401`): no counter of its own; `Rates` keeps the samples over the window of `R-STA-45`, and a purge and a start clear them; the timer of a second that samples them also ends the refusal periods of `R-DLV-10` (`D-400`).

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-15` The clusters are named `BLUE` and `GREEN` instead of `OLD` and `NEW`, and the status shows each cluster's Keycloak version (`R-STA-1`).
  Why: with a long-lived proxy (`D-14`), `OLD` and `NEW` would require relabelling the active cluster after each upgrade, which means restarting the extension, swapping URLs and changing the meaning of markers in logins in progress; the colours are familiar to operators, and replication is symmetric (`C-9`), so the rename was mechanical.
  Rejected: keeping `OLD` and `NEW`, clear for a single upgrade and wrong afterwards; `A` and `B`, neutral but unfamiliar.
  Revisit: if the colours set expectations of a classic blue-green deployment that Switchyard cannot meet.
- `D-60` (superseded by `CA-28` in 027) The proxy runs as a single instance while Switchyard records; several proxy instances on shared state are not planned (`A-5`, `L-4`).
  Since 027, several public proxies may serve while Switchyard records, and the single controller keeps the queue, the sequence and the state file; the single-instance rule now holds for the controller, not for the proxies.
  The proxy is replaced, including by a rolling update (`R-K8S-3` in [Sandbox and tests](sandbox-and-tests.md#kubernetes-example)), only while Switchyard sleeps, when it holds no queue and a new instance reads its mode from its state file (`R-PRX-28`).
  Why: simplicity; sharing the sequencing, the mode and the delivery claims across instances is complex, and the sleeping mode covers updates between migrations.
  Rejected: the multi-instance proxy of the former Milestone 3.
  It amends `CA-1` and the scope of Milestone 3 in `D-18`, and is amended by `D-130` and `D-131`.
- `D-64` The proxy, since 027 the controller, stores its mode, and since 004 the desired capture state, in a local JSON file instead of in the clusters (`R-PRX-28` … `R-PRX-34`): it reads the file on startup and rewrites it on every change, before it acts in the new state, through a temporary file that it syncs to disk and renames over the old one, so a crash never leaves a partial file; when the file cannot be written, it rejects the change, so it never routes in a mode it has not stored.
  Operators mount the file on a persistent volume if a restarted proxy should keep its mode, and can read it to see the mode.
  Why: simplicity; no extension endpoint and no trust path for the mode, and the startup does not depend on which cluster answers.
  Rejected: the mode stored in `SERVER_CONFIG` of both clusters with an epoch (`D-53`), and taken from whichever cluster answers at startup (`D-59`, superseded by this decision); H2 or another SQL database, which a later version may use together with a persistent queue.
- `D-77` A `StateStore` holds the mode, the desired capture state, the last change, the drain's deadline and the timeline behind the state seam of `C-12`, and changes the mode only by compare-and-set from an expected mode (`C-10`); `FileStateStore` writes a temporary file, forces it to disk and moves it atomically before it publishes the new state (`R-PRX-31`), and `InMemoryStateStore` serves the `dev` and `test` profiles (`R-PRX-35`).
  Why: the state in memory never runs ahead of the file, and a shared store could plug in at the same place.
  Rejected: the earlier `ModeStore` plus a second store for the capture state.
  Revisit: if a persistent queue is planned again (`D-206`).
- `D-130` Several proxy instances may run while Switchyard sleeps, all in the same mode, and the proxy works in front of a multi-site deployment when it sits outside both sites, so each cluster can span sites; before waking, the operator scales down to one instance and keeps one until both clusters sleep again with empty queues.
  Why: a sleeping proxy holds no queue, sequences nothing and only routes to the active cluster; each instance pushes its desired capture state to the clusters, so instances that disagree would put a woken cluster back to sleep.
  Rejected: a single instance at all times as in `D-60`, which makes the proxy a single point of failure also between upgrades, where operators who keep it in place spend most of their time.
  Revisit: if a persistent queue is planned again (`D-206`), or if instances should share a mode.
  It amends `D-60`; two instances that change the state while both run can drop each other's timeline entry (`L-33`, `R-PRX-51`).
  Superseded by 027 (`CA-28`): public proxies may run several at a time also while recording, apply the controller's mode instead of keeping their own, and push no capture state; the scale-down before waking is no longer needed.
- `D-180` (obsolete since 027) A future idea, not scheduled, adds an authenticated endpoint that marks a proxy instance not ready, so its readiness (`R-PRX-49`) fails while it still serves the requests that reach it, and it stops pushing its capture state; before waking, the operator marks all instances but one not ready and waits until the load balancer sends traffic only to that one, instead of scaling down to one instance (`D-130`).
  Why: the instances stay deployed for a fast return to several once Switchyard sleeps again, and a platform without a scaling step can still follow the procedure.
  Rejected: nothing yet; scaling down to one instance stays the procedure.
  Revisit: with the rolling update of the proxy (`R-K8S-3` in [Sandbox and tests](sandbox-and-tests.md#kubernetes-example)) or when operators run several instances.
  027 made it unnecessary, as several proxies may serve while recording and none pushes its own capture state.

## Assumptions

- **A-5** (withdrawn, 027) One proxy instance serves all traffic while Switchyard records, because the queue and the `seqId` counter live in that instance's memory (`D-60`); while Switchyard sleeps, several instances may run in the same mode (`D-130`).
  (The 001 text said one instance serves all traffic, before `D-130` allowed several while asleep.)
  Since 027, the queue and the `seqId` counter live in the single controller, and several public proxies may serve while recording (`CA-28`, `R-PRX-115`).
- **A-84** The proxy and every extension run the same Switchyard version (`C-2`), so a changed status or body needs no handling of mixed versions.
  Since 027, this applies to the proxies, the controller and the extensions.
  The poll protocol of 038 does not guarantee mixed-version compatibility during an update while Switchyard sleeps.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRX-15` | `CutoverTest`, `StateFileTest` |
| `R-PRX-28` … `R-PRX-35` | `FileStateStoreTest` (atomic write, unreadable file, unknown format, unwritable directory, formats 1 and 2 read and migrated to format 3, a malformed format 3 refused, the controller's state persisted, a failed write keeps the previous state), `StateFileTest` (Quarkus test with the file enabled, empty controller state persisted before it acts), `ProxyMembershipTest` (a failed write acknowledges nothing), `CaptureAdoptionTest` (`R-PRX-29`), `RoleConfigTest` (the proxy creates no state file), `OperatingIT` step 5 |
| `R-PRX-28`, `R-PRX-29`, `R-PRX-100` (031) | `RoutingDecisionsTest` and `DecisionWriterTest` (the proposal recorded before the commit, an uncertain generation never reused and resolved before a route is published), `RouteRecoveryTest` (an intact file, a proposal resolved, the original source before cloning, both clusters after cloning, the highest generation), `StateStoreTest` in the extension, `CaptureAdoptionTest`, `StateFileTest`, `RecoveryIT`, `SwitchRecoveryIT` |
| `R-PRX-117` … `R-PRX-123` | `ControllerClientTest` (the long poll, applying before acknowledging, the first configuration, reconnecting), `ProxyMembershipTest` (registration before the first configuration, ordered samples, a new incarnation counts only after it reports), `CaptureBarrierTest` and `CutoverRunTest` (waiting for every known proxy), `ManagementLogTest`, `ProxyHaIT` (`bothProxiesRouteTheSameSessionThroughSwitchAndRollback`, `anIsolatedProxyKeepsServingAndBlocksStoppingAfterReturnUntilItReconnects`, `aControllerWithoutItsStateReadoptsRecordingAndBothProxiesReconnect`) |
| `R-PRX-124` | `ControllerClientTest` (departure retries, cancellation and ordering), `ShutdownBudgetTest` and `RoleStartupTest` (shared deadline and shutdown wait), `dev/ShutdownDefaultsCheck.java` (packaged lifecycle and departure), and `dev/ci.sh kubernetes` (graceful departures during overlapping replacement) |
| `R-PRX-125` … `R-PRX-130` | `ProxyMembershipTest` (persistent members, counters and incarnations, bounded history, the fence and its conditions), `RoleRoutesTest` (the fence endpoint, its secret, confirmation and log line), `StateFileTest` (a fence that cannot be persisted), `ManagementLogTest` (a fence lets a blocked start finish), `ProxyHaIT` (`aMissingClosingAcknowledgementSurvivesRestartUntilAnOperatorFencesTheProxy`) |
| `R-PRX-131` | `ControllerClientTest` (one poll in flight, the retry interval per step), `HttpControllerTransportTest` (one HTTP/2 connection or HTTP/1.1 without starving holds, timeouts and cancellation) |
| `R-PRX-145`, `R-PRX-151` | `ControllerShutdownTest` and `ControllerShutdownLifecycleTest` (racing polls, reports and requests over HTTP/1.1 and HTTP/2), `RoleShutdownDefaultsTest`, and `dev/ShutdownDefaultsCheck.java` (packaged defaults and immediate poll wakeup) |
| `R-PRX-146` | `ControllerClientTest` (apply before the jittered retry, acknowledge on the next poll and recover after loss), and `dev/ShutdownDefaultsCheck.java` (packaged poll retry) |
| `R-PRX-147` … `R-PRX-150` | `ShutdownBudgetTest`, `RoleStartupTest` and `ControllerClientTest` (shared deadline, retries, stalled cancellation, refusal, late results and membership), and `dev/ShutdownDefaultsCheck.java` (packaged lifecycle, departure and cap) |
| `R-STA-35`, `R-STA-36` | `CaptureBarrierTest` (the freeze barrier and the release warning), `StatusResponseTest` (`warnsOfAnUnacknowledgedFreezeReleaseUntilTheProxyAppliesIt`, the unconfirmed freeze of a joining proxy) |
| `R-STA-37` | `ProxyHaIT` (`aRestartShowsTheLostQueueAndTheSourceResendsIt`), `SpillIT`, `FederatedUsersIT`, `FileStateStoreTest` (start and stop entries) |
| `R-STA-38` | `StatusResponseTest` (each proxy's applied state, rules and hash, the proxies that delay the closing step, a proxy without contact), `ProxyMembershipTest`, `ManagementMetricsTest` (the controller's gauge of active proxies without contact) |
| `R-PRX-142` … `R-PRX-144` | `RoleRoutesTest` (the protocol routes need the secret and are on the regular listener only), `RoleConfigTest` (the roles, the proxy's own checks and metrics, no control route on the proxy), `ManagementMetricsTest`, `LifecycleTest` |
| `R-STA-39` | `ProxyIdentificationPageTest`, `RoleConfigTest` |
| `R-PRX-100` | `CaptureAdoptionTest` (without a state file, the controller freezes and stays unready until each cluster answered or failed, then becomes ready with `GREEN` down), `WriteGateTest` (the public proxy enforces the applied freeze), `RoleConfigTest`, `RoleRoutesTest` (role-specific readiness checks) |
| `R-PRX-102` | `AdviceTest`, `IngestionTest` (the backlog equals the former computation for pending, in-flight and synchronous batches, spilled ones included) |
| `R-PRX-49`, `R-PRX-50`, `R-PRX-52` | `LifecycleTest` (health endpoints without the secret, readiness down during the delay, the warnings), `RoleConfigTest` (the proxy's own checks), `FileStateStoreTest`, `RoleStartupTest`, `ControllerClientTest` (the departure, `R-PRX-50`), the Kubernetes CI job's rolling update |
| `R-PRX-51` | `FileStateStoreTest` (two instances on one directory) |
| `R-STA-1`, `R-STA-7`, `R-STA-18`, `R-STA-23` | `StatusTest`, `CutoverRunTest`, `DeliveryTest`, `DrainingIT`, `StatusWritesTest` (each proxy's counts, their freshness, no aggregate fields), `ProxyCountersTest` (the bounded keys), `ProxyMembershipTest` (the latest sample per incarnation), `StatusResponseTest` (the applied rules and hash), `ProxyHaIT` (`freezeAndOperatorRulesReachBothProxies`); the Keycloak versions: `OperatingIT` |
| `R-STA-2` … `R-STA-5`, `R-STA-27`, `R-STA-8`, `R-STA-12`, `R-STA-13`, `R-STA-19`, `R-STA-20` | `StatusPageTest` (no secret needed, the fields, escaped values, the headers, no version, error or control, the refresh, the logo, the verdicts, the minimal page) |
| `R-STA-6`, `R-STA-9` | `ReadinessTest`, `StatusPageTest`, `OperatingIT` |
| `R-STA-10` | `PreflightTest` (the refusal), `NodeReporterTest` and `SwitchyardTest` (the version the extension reports is the version of its build, `D-299`) |
| `R-STA-11` | `AdviceTest` (the advice per state), `StatusPageTest` |
| `R-STA-14`, `R-STA-15` | `ReferencePageTest` (the codes against the reference page), the refusal tests of each endpoint |
| `R-STA-16`, `R-STA-17` | `StateFileTest` (timeline, its limit and clearing on the controller), `FileStateStoreTest`, `OperatingIT` |
| `R-STA-25` | Withdrawn in 041 (`R-STA-50`) |
| `R-STA-50`, `R-STA-1` (041) | `InMemoryEventStoreTest`, `StatusTest` (no `failedBatches`, no verdict `FAILED_BATCHES`), `PurgeTest` (the `404` of the clearing route), `AdviceTest` |
| `R-STA-23` (041) | `StatusPageTest` (the spill's counts with the spill on, moved from `StatusTest` in T-483, and `spill.enabled` true), `StatusTest` (`spill.enabled` false without a directory), `StatusPageViewTest` (the spill off with the memory size, and the spill's counts with it on) |
| `R-STA-51`, `R-STA-52` | `ManagementRoutesTest` (the admission, `QUEUE_FULL` and the rates in the status JSON), `StatusPageViewTest` (`REFUSING`, accepting again after a refusal, the rates side by side), `RatesTest` (with a fake clock: `UNKNOWN` until two samples, the window, cleared at a purge), `StatusTest`, `StatusPageTest` |
| `R-STA-26` | `NodeReportsTest` (the removal on a report, and a summary that changes nothing) |
| `R-STA-24` | `CutoverTest` (after clearing the timeline during a forced drain, the closing step still skips the pending batches, and the timeline shows the drain) |
| `R-STA-21`, `R-STA-22` | `StateFileTest`, `FileStateStoreTest` (new kinds, `running`), `RulesReloadTest` (hash entry), `LifecycleTest` (start and stop entries only while recording or draining) |
| `R-STA-8`, `R-STA-31` … `R-STA-33` | `OutboxStallTest` (the stall by age and by missing confirmations, none for stale counts or a peer that is not ready), `StatusTest`, `StatusOutboxStaleTest`, `StatusPageTest`, `StatusPageSecretTest` |
| `R-STA-19` (031) | `StatusPageViewTest`, `StatusResponseTest`, `StatusWritesTest` (a proxy applying a change published less than two seconds ago) |
| `R-STA-28` | `StatusResponseTest` |
| `R-STA-29`, `R-STA-30` | `StatusResponseTest`, `StatusPageTest`, `RouteRoutesTest` |
| `R-STA-34` | Withdrawn in 031 |
| `R-STA-41`, `R-STA-42`, `R-STA-44`, `R-STA-46` | `AdviceTest` (the next action and the next switch), `StatusPageViewTest` and `StatusPageSecretTest` (the staged views, no epoch or IDs in HTML), `StatusTest` (the status JSON, `cloneReady`), `CloneBarrierTest` (clone readiness and the barrier's wait), `CutoverTest` (the same prerequisites as switch entry), `OutboxIT` |
| `R-STA-43` | `DispatchStoreTest` (the capped count), `StatusTest`, `SourceCutIT` |
| `R-STA-45` | `NodeReportsTest` (the window, the per-node rates, steady within 5%, unknown with its reasons), `ReplicationSectionTest`, `GroupDispatchTest`, `ObligationCounterTest` and `WriterCaptureTest` (each obligation counted once when committed and confirmed) |
| `R-STA-47` | `StatusTest` (`aBacklogAboveTheLimitIsFlaggedWithItsCountAndTheLimit`), `CutoverTest` |
| `R-STA-48` | `CloneBarrierTest` (`STANDBY_NOT_ELIGIBLE`), `StatusTest`, `AdviceTest` |
| `R-STA-49`, `R-STA-23`, `R-STA-13` (040) | `StatusTest` (the crossings in each cluster's outbox, no flag behind the spill), `ReplicationSectionTest` (the page's columns), `DispatchStoreTest` (the counts of the summary), `StatusResponseTest`, `StatusPageTest` |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the initial mode (`R-PRX-15`) and the status (`R-STA-1`), with the list of failed batches as `R-STA-2` and the `401` of the status as `R-STA-3`, and `A-5`, with `D-15`.
- [004](../specs/004-operating/spec.md) added the state file (`R-PRX-28` to `R-PRX-35`), restated `R-STA-1` and reused `R-STA-2` and `R-STA-3` for the status page without marking them restated, with `D-64`, `D-77` and `D-84`; this file keeps the page under these IDs, as the code and the docs cite them so, and holds 001's obligations in `R-STA-1`.
- [008](../specs/008-adoption/spec.md) added the page's refresh, logo and verdicts and the versions (`R-STA-4` to `R-STA-9`), with `D-168`.
- [009](../specs/009-hardening/spec.md) added the proxy's lifecycle (`R-PRX-49` to `R-PRX-52`), the refusal on a version mismatch, the advice, the option for the page, the counters, the codes and the timeline (`R-STA-10` to `R-STA-17`), and restated `R-STA-2`, with `D-130`, `D-174`, `D-175`, `D-177` and `D-180`.
- [015](../specs/015-security-gaps/spec.md) added the writes in the status, the rules' and the lifecycle's timeline entries (`R-STA-18` to `R-STA-22`), with `D-199` and `D-200`.
- [018](../specs/018-queue-spill/spec.md) added the spill in the status (`R-STA-23`).
- [023](../specs/023-review-findings/spec.md) added the freeze and the readiness at a start without a state file, the advice from the running counts and the forced drain kept across a clearing of the timeline (`R-PRX-100`, `R-PRX-102`, `R-STA-24`), with `D-270`, `D-272` and `D-275`.
- [024](../specs/024-security-review/spec.md) added the bounded list of failed batches and the removal of the reports of gone nodes (`R-STA-25`, `R-STA-26`), and restated `R-PRX-52` for the shutdown's counts, with `D-282`, `D-283` and `D-288`.
- A review during 025 corrected how long the first round of `R-PRX-100` takes: within the readiness timeout, not about one capture interval (user input).
- [026](../specs/026-durable-replication/spec.md) added the outboxes, the routes, the peers and the direct sends to the status (`R-STA-28` to `R-STA-34`), with `D-308`, and restated `R-STA-8` for the outbox.
- [029](../specs/029-node-departure/spec.md) kept the departing process's final direct-send counts under `R-STA-34`.
- [027](../specs/027-proxy-high-availability/spec.md) split the proxy into public proxies and a single controller (`CA-28`): it added desired-state distribution and proxy membership (`R-PRX-117` to `R-PRX-131`), the freeze, release and lost-queue status (`R-STA-35` to `R-STA-38`) and the controller's listeners and the proxy's identification page (`R-PRX-142` to `R-PRX-144`, `R-STA-39`); restated the state file for the controller in format version 3 (`R-PRX-15`, `R-PRX-28` to `R-PRX-35`, `R-PRX-51`, `R-PRX-100`), the lifecycle (`R-PRX-49`, `R-PRX-50`, `R-PRX-52`), the status JSON with schema version 2 and per-proxy write counts (`R-STA-1`, `R-STA-18`), the status page (`R-STA-2`, `R-STA-19`) and the timeline (`R-STA-16`, `R-STA-17`, `R-STA-21`, `R-STA-22`); withdrew `A-5` and the status fields `writes.refused` and `writes.since`, and superseded `D-60`, `D-130` and `D-180`; with `D-312`, `D-316` and `D-319`.
- During 027, the readiness refactor folded the initial freeze decision into the controller's state readiness and removed the redundant freeze-readiness check from public proxies (`R-PRX-49`, `R-PRX-100`).
- [038](../specs/038-coordinated-shutdown/spec.md) added coordinated shutdown (`R-PRX-145` to `R-PRX-151`) and restated `R-PRX-50`, `R-PRX-124`, `R-PRX-125` and `R-PRX-131`; `D-353` to `D-356` span those requirements and remain in the decision log.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added recording, recovery, clone readiness and the next switch to the status (`R-STA-41`, `R-STA-42`, `R-STA-44`, `R-STA-46`, `R-STA-48`), the trend of outstanding work, the capped counts and the backlog above the limit (`R-STA-43`, `R-STA-45`, `R-STA-47`); restated the state file's recovery with routing generations (`R-PRX-28`, `R-PRX-29`, `R-PRX-100`), the failed batches without resync bodies (`R-STA-1`), the stalled outbox (`R-STA-8`), a proxy applying a change (`R-STA-19`), the lost queue (`R-STA-37`), the lifecycle's log lines (`R-PRX-52`) and the spill without parked keys (`R-STA-23`); withdrew `R-STA-34`; and folded `D-379` into `R-STA-45` and `D-382` into `R-STA-8`.
  The fold of T-440 also restated `R-STA-2`, `R-STA-22` and `R-STA-25`, which the 031 spec left stale: the direct-send table, the batches a restart lost and the resync body in the log.
- [040](../specs/040-final-endings/spec.md) added the parked groups, receipts and listed attempts to the status (`R-STA-49`), and restated the spill in the status without the state behind it (`R-STA-23`, `D-394`) and the diagnostics view without the dropped items (`R-STA-13`).
- [041](../specs/041-final-endings-follow-ups/spec.md) added the removal of the list of failed batches (`R-STA-50`), the queue's admission and its rates in the status (`R-STA-51`, `R-STA-52`); restated `R-STA-1` without the list and `R-STA-23` without the failed batches and with the spill off; withdrew `R-STA-25`, with `D-282` and `D-283` kept in its text; and folded `D-401` into `R-STA-52`.
