# Capture

Status: living; moved from the specs 001 to 006, 009, 011, 023, 026, 027, 029, 030, 031, 040 and 041 (`D-278`).

This is the current contract of how the Switchyard extension records the changes on the cluster where they happen and sends them to Switchyard's controller or, on the direct route, to the other cluster: the capture state and the per-node reports, the recording cycle with its epoch and clone-ready marker, the obligations that each transaction commits in the outbox and their dispatch, the race guard, and what the extension captures from events, from the wrapped user provider, its user models and federated storage, from the single-use store, the revoked tokens and the event store.
Its code home is the module `switchyard-spi`: the packages `org.keycloak.switchyard.spi.capture` (the writer's capture `WriterCapture` with its row listener `WriterRowListener`, the dispatch of groups `GroupDispatch`, `KeycloakDispatch` and `DirectDelivery`, the `Dispatcher`, the `Guard`, the capture switch `CaptureSwitch`, the node's drain `RecordingDrain`, `QueueRecovery`, the `NodeReporter`, the `PeerProbe`, the other cluster's readiness on the direct route `PeerReadiness`, the releases `Releases` and the administrator's `Resync`), `org.keycloak.switchyard.spi.store` (the outbox and its attempts `DispatchStore`, the capture record `StateStore`, the cycle `CycleStore` and `Cycles`, the clone barrier `CloneBarrier`, the switch's cut `SourceCut`, the releases `ReleaseStore`, the stripes of single-use keys `KeyStripes` and the serving cluster `Serving`), `Settling` of `org.keycloak.switchyard.spi.apply`, which also settles replaced obligations at recording,, whose entities live in `org.switchyardforkeycloak.spi.store` (`D-367`), `org.keycloak.switchyard.spi.user`, `org.keycloak.switchyard.spi.singleuse` and `org.keycloak.switchyard.spi.events` (the wrappers), and the entry point `org.keycloak.switchyard.spi` (the event listener's factory and the configuration); the controller's side of the capture state is its `CaptureMonitor`, `CaptureOperations`, the freeze barrier `CaptureBarrier`, the clone barrier `CloneBarrier`, the epoch's evidence `EpochProof` and its node reports `NodeReports` in `switchyard-proxy`.
Since [027](../specs/027-proxy-high-availability/spec.md), the controller, not a public proxy, receives the batches and node reports, keeps the desired capture state and talks to the clusters' capture endpoints (`CA-28`); where a requirement below that 027 did not restate says "the proxy" as the receiver of batches, reports or capture requests, it means the controller.
It collects the capture requirements (`R-CAP-*`, and the `R-SPI-*` that record and dispatch) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [005](../specs/005-completeness/spec.md), [006](../specs/006-federated-users/spec.md), [009](../specs/009-hardening/spec.md), [011](../specs/011-metrics/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md), [029](../specs/029-node-departure/spec.md), [030](../specs/030-event-type-compatibility/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [040](../specs/040-final-endings/spec.md) and [041](../specs/041-final-endings-follow-ups/spec.md), as they hold now, with the latest restatement of each, and `R-SML-3` of 009.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-SPI-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every change to users, sessions, single-use records, revoked tokens and stored events that a cluster commits while Switchyard records commits an obligation in the same transaction, and reaches the other cluster, through the controller or directly, in the order in which the cluster committed it, and the obligation stays until the other cluster confirms it or a later change that replaces it settles it; nothing else does.
A cluster that sleeps captures nothing and keeps nothing of a recording cycle in its database, only the committed routing decision, so an operator wakes Switchyard for a migration and lets it sleep afterwards.
The capture never changes what Keycloak does, except that a write whose obligation cannot be stored fails: a failed dispatch costs the request nothing, as the relay sends the obligation again until the other cluster confirms it or it becomes a dead letter, on every supported Keycloak version.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who wakes Switchyard and clones a database once the active cluster is clone-ready, the [on-call SRE](../personas.md#on-call-sre), who reads the outbox's counts and dead letters, and the [team with custom extensions](../personas.md#team-with-custom-extensions), whose providers the wrappers must not change.

## Scope

In scope: the capture state of the extension and the proxy and the per-node reports, the configuration the capture needs, the writer's capture and its dispatch, the race guard, the capture from events, from the wrapped user provider, its user models and the wrapped federated storage, from the single-use store, the revoked tokens and the event store, the contents of the user and session items the extension reads, and the encryption of the items it sends; the recording cycle with its epoch, the node's drain and the clone-ready marker; the transactional outbox with its obligations, attempts, relay, dead letters, parked groups, the settling of replaced obligations and the releases, the receipts that a clone makes of the copied obligations, and the direct route with the node's check of the other cluster.

Out of scope:

- The envelope, the item types and their fields as they travel, which [Wire format](wire-format.md) holds.
- The apply of a batch on the target, its receipts and the resync, which belong to the apply and the resync (`R-APL-*`, `R-RSY-*`).
- The committed routing decision in `SWITCHYARD_STATE` (`R-CAP-30`), which [Routing and cutover](routing-and-cutover.md) holds.
- The metrics and the traces of the capture, which [Observability](observability.md) holds, including the dispatch failure's counter (`R-SPI-12`, `R-MET-6`).
- The ingestion, ordering and delivery of a batch in the proxy (`R-ING-*`, `R-DLV-*`).
- Login failures, which wait for Keycloak (`L-38`, `KF-16`, `D-208`); [016](../specs/016-login-failures/spec.md) is a draft.
- Structural edits, such as clients, which Switchyard freezes (`C-14`); their capture is a later idea (`D-105`).

## Requirements

### Capture state (extension)

- **R-CAP-1** (restated, 031) WHEN the extension receives an authenticated request on its capture endpoint with a capture state that differs from the stored one, THE extension SHALL store the capture record in Switchyard's own table `SWITCHYARD_STATE` instead of Keycloak's `SERVER_CONFIG`: `RECORDING` with the current time and the cycle's identity, its recording epoch and active source (`R-CAP-25`), or `SLEEPING` without them, notify the other nodes of its cluster, and respond with its capture report.
  THE record SHALL distinguish recording from clone readiness: the clone-ready marker of `R-CAP-26` is stored next to the epoch only once the barrier has passed.
  WHEN a request changes the route while recording, THE extension SHALL store the new route with the capture state and time, and act on it and notify the other nodes after commit; a request without a route keeps the stored route, or uses `proxy` when there is none (`D-304`).
  Why its own table: the record also holds the committed routing decision (`R-CAP-30`), which a sleep keeps, while the cycle's obligations and receipts are removed (`R-SPI-85`), so their cleanup cannot erase the routing history; a sleeping cluster keeps nothing of the cycle.
  Why an epoch now: a clone inherits the record, so the epoch and its marker tell today's clone from yesterday's standby (`R-CAP-27`); the controller stays the single writer, as the public proxies push no capture state (`CA-28`), and one record under a key that names no cluster still lets a cluster started on a clone of the recording cluster record from its first request (`D-72`).
  Until 031 the record had no epoch, the last write won (`D-71`), and a sleep removed it.
  Rejected: a capture state per cluster with the clone starting asleep (`D-14`).
  Why the notification: the node notifies its cluster with Keycloak's `ClearCacheEvent` under the task key `switchyard-capture`, and each node re-reads the record, which stays the only source, because Keycloak 26 gives providers no supported way to register a schema for cluster events (`D-74`).
  Rejected: an event type of Switchyard's own; the refresh interval alone, which is too slow to wake.
  Revisit: if Keycloak lets providers register cluster event types, or stops registering `ClearCacheEvent`.
- **R-CAP-2** WHEN a node starts, THE SPI SHALL read the capture record before Keycloak serves requests; WHEN it receives the notification of `R-CAP-1`, it SHALL read the record again; and it SHALL read it again at least every capture refresh interval.
- **R-CAP-3** (restated, 031) WHILE a node's capture state is `SLEEPING`, THE SPI SHALL capture nothing, send nothing and take no race guard, and SHALL reject incoming replication batches rather than apply them (`R-APL-36`).
  Why: the node keeps its capture state in one volatile field that the `Dispatcher` exposes as `recording()`, and every capture entry point returns at once while it is `false`, since every capture path already takes the dispatcher; the listener factory reads the record in `postInit` with `JpaConnectionProvider` and `ClusterProvider` in `dependsOn`, which runs the schema update first (`D-75`).
  Rejected: a check per listener and wrapper; a read on `PostMigrationEvent`.
  Revisit: when a capture path is added that does not take the dispatcher.
- **R-CAP-4** (restated, 009) WHEN the database has no capture record, THE extension SHALL sleep, so a new installation sleeps until the proxy wakes it.
- **R-CAP-5** (restated, 031) WHEN the extension receives an authenticated `GET` on its capture endpoint, THE extension SHALL respond with its capture report, with the stored epoch, the clone readiness and the node's local protection capability alongside the capture state and its age, where the age of a stored record is measured by the node's own clock, and a sleeping cluster without a committed routing decision reports no record and no age.
  Why the endpoint: `GET` and `POST /realms/master/switchyard/capture` on the existing realm resource, with the apply endpoint's bearer secret, and other realms answer `404`, because the state is installation-wide, `master` always exists, and the resource brings the authentication and the proxy's public block of `/realms/*/switchyard*` (`D-73`).
  Rejected: a path under every realm; a management-interface endpoint, for which Keycloak has no SPI.
  Revisit: if Keycloak offers provider endpoints on its management interface.
- **R-CAP-6** IF a capture request has a missing or wrong secret, THEN THE SPI SHALL respond `401` (`C-11`).
- **R-CAP-12** (restated, 027) WHEN a node acts on a capture state, at its start, after the cluster event of a change and at each capture refresh interval, THE extension SHALL send to the controller's regular HTTP interface, authenticated with the shared secret, its per-node report: its node name, its capture state, the name of its cache cluster, its view of the cache cluster with the view's ID and its members, the cache clusters that share its database with their members, and the facts of `R-PRE-7`, with its clock at sending.
  Why: a node follows a change within a second, but nothing shows it today, so the guides ask the operator to wait a full capture refresh interval to cover a lost event; the views name the nodes to expect, which the reported states alone cannot.
  Why each node pushes: the proxy, since 027 the controller, reaches only one node per request behind a cluster's load balancer (`D-171`).
  Rejected: the controller polling each node, which needs each node's address; one node collecting the reports through Keycloak's cluster, which fails in a split.
  Revisit: if the reports' load on the controller shows in its metrics.
- **R-CAP-33** (restated by a fix outside a feature) WHEN the controller accepts a node's report more than 1 second after the node stamped it with its clock, or WHEN the controller's answer changes whether the controller's clock is more than 2 seconds ahead of the node's compared with the report just sent (`R-PRE-17`), THE extension SHALL send a fresh report at once, but not again after a fresh report that is itself late or changes the finding; a departure SHALL NOT be sent again.
  The extension SHALL measure the controller's lead as the time the controller stamped on its answer less the time the node received it, by Keycloak's clock, carry it in its next report, and log a change of the finding, at `WARN` when the controller is ahead and at `INFO` when it no longer is.
  Why: a late report can hide a node's clock that is ahead (`R-PRE-17`), and the controller learns the node's view of its clock only with the next report, a capture refresh interval later, 60 seconds by default; a fresh report at once lets a finding appear and clear within seconds, as the first report after a start, slowed by the connection's setup and class loading, is often late.
  Why only once: a second late report shows a slow way to the controller, not a first-request delay, and the next refresh sends again.
  Rejected: a challenge from the controller, which needs another round trip and state; a shorter refresh interval, which adds load at every node; only longer retries in the tests, which hide the delay from operators, who would wait as long.
- **R-CAP-13** THE extension SHALL take the node name from Keycloak's node info and the view from the transport of its embedded cache manager, whose members carry the same names; WHERE a node has no transport, with the local caches of a single node or only an external Infinispan, it SHALL report itself as the only member, and the advice falls back to waiting one capture refresh interval.
- **R-CAP-14** THE extension SHALL read the cache clusters that share its database, and their members, from Keycloak's membership table `JGROUPS_PING`, read-only, ignoring rows older than 60 seconds; WHERE the table has no column `last_update`, as in 26.6, or no rows, as with a discovery other than JDBC_PING, it SHALL report only its own cache cluster.
  Why the table: with multi-cluster v2 (the feature `stateless`), several Keycloak clusters, each with its own cache cluster, share one database, and `BLUE` or `GREEN` is then all of them behind the one URL the proxy knows; no Keycloak API lists the other cache clusters.
- **R-CAP-19** WHEN a configured Keycloak process shuts down orderly, THE extension SHALL attempt to notify the proxy of that process's departure, including when the process has no cache cluster.
  The attempt SHALL be bounded and a failure SHALL NOT prevent Keycloak from shutting down.
  Why: an import process can report independently of the serving node and then exit, leaving no shared cache view that can report its departure.
- **R-CAP-21** WHEN sending an orderly departure, THE extension SHALL make a bounded best-effort attempt to let in-flight work and earlier node-report requests finish, and SHALL still attempt the departure if they have not finished within that bound.
  Why: node reports are periodic, not a transactional record of work, so the maintainer accepts a departure concurrent with either request rather than requiring an indefinite wait (`D-310`, user input).
  An earlier report may arrive after the departure and temporarily reappear; a later report from another process or the existing silent-node and removal rules address it.
  Rejected: indefinite waiting; an immediate departure without a chance to finish; tombstones and persistent ordering for arbitrarily late messages.
  Revisit: if a deployment observes delayed reports after departure or needs a stronger guarantee.
- **R-CAP-31** (031) WHEN reporting node state, THE SPI SHALL confirm recording for an epoch only after Keycloak's bootstrap has completed on that node and every local transaction that decided not to record before the node switched to recording has completed, and SHALL report the number and age of the oldest such transaction while it waits.
  A transaction registers before it reads the capture view, so none can slip past the switch; it leaves at completion, whether it commits, rolls back or fails.
  Why: Keycloak's reported transaction timeout bounds when a transaction can start its commit, not when it ends, and bootstrap, import and some scheduled tasks run with longer timeouts (T-407); the node knows its open transactions exactly.
  Rejected: waiting the reported timeout, which a started commit outlives and which makes every demonstration wait five minutes by default.
- **R-CAP-27** (031) WHEN the standby starts, THE SPI SHALL read the inherited recording state, epoch and marker before serving, and report them without copying a missing marker from the controller or manufacturing one locally.
  Why: pushing the desired epoch to both clusters would make yesterday's standby indistinguishable from today's clone.

### Capture state and node reports (controller)

- **R-CAP-7** (restated, 031) WHEN the controller receives an authenticated `POST /q/switchyard/capture` with a capture state, THE controller SHALL write it as the desired capture state to the state file (`R-PRX-31`), send a wake only to the capture endpoint of the active cluster and a sleep to both clusters, and respond with the capture status of both clusters.
  A recording start waits for the distributed freeze and can be pending and cancelled as `R-CAP-23` and `R-CAP-24` specify.
  The controller SHALL release the freeze only after recording has stopped, and SHALL refuse to stop recording while a known proxy has not applied a return from a drain (`R-PRX-140`).
- **R-CAP-8** (restated, 031) WHILE a cluster that a capture change addresses reports a capture state that differs from the desired one, or cannot be reached, THE controller SHALL send the desired capture state to the cluster again with backoff until the cluster stores it; it SHALL retry a wake only on the original active source and never stamp a standby into the cycle.
- **R-CAP-9** THE PROXY SHALL read each cluster's capture report when it starts, after each capture change, and at least every capture refresh interval.
  Why: the proxy's `CaptureMonitor` reads each cluster's capture report on the readiness monitor's tick, posts the desired state with the delivery's backoff while a cluster differs or does not answer, and the capture change posts to both clusters at once; the report comes from memory, so the request is cheap, and the cutover checks readiness and capture state equally fresh without a new option (`D-78`).
  Rejected: polling at the reported refresh interval.
  Revisit: if the requests show up in Keycloak's load.
- **R-CAP-10** (restated, 027) IF a capture change is requested while the mode is draining or in its closing step, THEN THE controller SHALL reject it with `409` and the reason.
  A pending recording start can be cancelled as `R-CAP-24` specifies.
- **R-CAP-23** (027) BEFORE making a Keycloak cluster record, THE controller SHALL wait for every known proxy to apply the freeze or be safely gone.
  BEFORE releasing the freeze, THE controller SHALL establish that recording has stopped (user decision).
- **R-CAP-24** (027) WHEN an operator requests recording and the controller is waiting for proxies to apply the freeze, THE controller SHALL return a pending status promptly, show which proxies block recording, and allow the operator to cancel the pending start (user decision).
  Recording starts only after the freeze barrier clears.
  Why a persisted, cancellable operation (`D-315`): an isolated proxy can hold the freeze barrier indefinitely, so the operator's request must return, and the pending start survives a controller restart.
  Rejected: starting capture before every proxy acknowledged the freeze, which lets a write that is not replicated reach one cluster; leaving the request open until the barrier clears.
  Revisit: if the API adopts a common operation resource.
- **R-CAP-11** (restated, 031) IF a cutover is requested and a cluster does not report `RECORDING`, or a member of a reported view of either cluster does not report `RECORDING` or has not reported, THEN THE proxy SHALL refuse it with `409`, naming the cluster and the nodes (`C-9`); a cutover with a cluster that sleeps is refused too, because nothing was captured for the other one (as `CutoverCheck` does; before this, the text said "while Switchyard records"); today it refuses only while the node that answers the capture report does not record.
  WHEN checking recording before a switch, THE controller SHALL also require the evidence of `R-PRX-153`.
- **R-CAP-15** (restated, 031) WHEN the proxy receives a per-node report, THE proxy SHALL keep it in memory until a newer one of the node replaces it, an orderly departure removes it (`R-CAP-20`), or the rules of `R-STA-26` remove it, and count a node whose last report is older than two capture refresh intervals as not reporting; IF the report has a missing or wrong secret, THEN it SHALL answer `401` and keep nothing.
  Within the same process incarnation, THE controller SHALL order reports by the node's report sequence, which increases with each report of the process, not their clock timestamp, and SHALL NOT replace a report or refresh its receipt time for a duplicate or lower sequence.
  WHERE either report lacks an incarnation, or the incarnations differ, THE controller SHALL retain timestamp ordering; sequences from different processes SHALL NOT be compared.
  Why: a clock adjustment must not make a live node appear silent, while a delayed report must not overwrite newer capture state.
  Rejected: accepting every arrival, which allows reordered requests to restore stale state, and refreshing liveness for rejected reports, which hides stale facts.
  Restated in 031, as the direct-send counts that carried the sequence are gone (`R-SPI-95`); the report keeps the incarnation and the sequence on their own (caught by the T-440 fold).
- **R-CAP-16** THE status SHALL show per cluster, grouped by cache cluster, how many nodes record out of all the members of the reported views, and a cache cluster that shares the database but from which no node has reported as not reporting; THE authenticated status JSON SHALL name the members that have not reported or report another state.
  Why the names only in the status JSON: node names can be internal host names, and the page needs no credentials (`D-84`).
- **R-CAP-17** WHEN the nodes of one cache cluster report different views, THE status SHALL show that cache cluster as split, the status JSON with the nodes of each view, and the advice SHALL say not to clone or switch until it has merged; different views of different cache clusters are expected.
- **R-CAP-18** (restated, 031) THE controller SHALL keep in its state file when the capture state last changed, and the status SHALL show it as recording or sleeping since that time; after a wake, the advice SHALL say to clone the active cluster's database only once `R-CAP-26` has stored the clone-ready marker, never on elapsed time alone; after a sleep, it SHALL say that removing the proxy is safe once Keycloak's login timeout has passed since then.
- **R-CAP-20** (restated, 031) WHEN the proxy receives an authenticated orderly departure, THE proxy SHALL promptly remove the node report only if it belongs to the departing process, from the status and from the checks that use node reports.
  A node that another live report still names as a member SHALL remain subject to the existing checks for an expected node that has not reported.
  The departure is a marked node report with the process UUID on the existing authenticated endpoint (`D-309`).
  The clause on the accumulated direct-send totals of `R-STA-34`, and with it the final counts of a departure, went with that requirement in 031.
- **R-CAP-22** IF a departure is not received, THEN THE proxy SHALL retain the existing treatment of a node that stops reporting, including the silent-node timeout and removal by the rules of `R-CAP-16` and `R-STA-26`.
  IF a departure has a missing or wrong secret, THEN THE proxy SHALL reject it and change no node report.

### Recording cycle and clone readiness

- **R-CAP-25** (031) WHEN a new wake passes the existing proxy freeze barrier, THE controller SHALL persist a fresh epoch and the identity of the active source and start recording on that cluster only.
  Repeated wake requests, retries, controller restarts, cutovers and rollbacks within the cycle keep that epoch.
- **R-CAP-26** (031) BEFORE advising the operator to clone, THE controller SHALL have the active cluster persist the clone-ready marker alongside the epoch in its database only after fresh reports confirm recording for that epoch from every known active member.
  Where membership views exist, require all members of each view to confirm and the views within each cache cluster to agree (`R-CAP-17`).
  Where nodes report no transport view (`R-CAP-13`), require at least one such report and also wait one full capture refresh interval from wake.
  On PostgreSQL, after the last required node's first confirmation of recording in this epoch, take the database's next transaction ID and store the marker only once no older transaction is still in progress (`A-102`).
  This covers a commit that the database completes after Keycloak gave up on it, and needs no privileges and no work on each write.
  On other databases, store the marker after the confirmations, but report readiness as unverified for commits that the database completes after Keycloak gave up on them, so that the operator checks the database before cloning (`R-DOC-66`).
  Repeated confirmations do not restart the barrier, and the no-view refresh wait may run concurrently.
  Why: the node's drain (`R-CAP-31`) covers every transaction the node still waits for, and only the database knows about a commit that outlives its client.
  Rejected: a row lock that every write takes and the barrier waits for, which costs every write while recording; database-specific barriers for the untested databases.
  Elapsed time never substitutes for a missing or stale report from a known member, a missing cache cluster, a conflicting view or a node not recording the current epoch.
  A copy taken after wake but before this marker must not qualify merely because its nodes later report recording.
- **R-CAP-28** (031) WHEN sleep ends a cycle, THE SYSTEM SHALL invalidate its authority to replicate or switch, including for a cluster that was offline at sleep, and require a new wake and clone before the next switch.
  An operator can wake and sleep with only the active cluster running.
  Sleep ends all remaining obligations for the cycle and clears pending entries and dead letters as each source receives `SLEEPING` (`R-SPI-85`).
- **R-CAP-32** (031) WHEN a returning cluster reports an epoch that a committed decision has ended, THE controller SHALL instruct that cluster to sleep for the obsolete epoch without granting it the current epoch or changing the serving cluster's state.
  A delayed instruction must not put a newer cycle to sleep.
  A missing report or an epoch mismatch alone is not proof that a cycle ended.
- **R-CAP-29** (031) WHEN the standby restarts on its existing database or, before it first serves public traffic, is rebuilt from a fresh consistent clone of the active database, THE controller SHALL accept the same recording epoch without requiring a standby instance identifier or another wake.
  The operator must stop the previous standby before taking the new clone and keep it stopped.
  The usual clone-ready, catch-up and cutover checks still apply.

### Configuration

- **R-SPI-16** (restated, 027; severity amended by `R-LOG-10`) IF the extension has no shared secret, no cluster name or no controller URL configured, THEN THE extension SHALL capture nothing, reject every apply request and log one `ERROR` at startup that names the missing options (`C-11`, `R-CFG-3`); `R-CFG-8` covers the encryption key.
  (009 named the proxy URL; `R-SPI-97` covers the removed `proxy-url` option.)
  Sending batches to `controller-url` is `R-SPI-96` in [Ingestion and nodes](ingestion-and-nodes.md), and the removed `proxy-url` is `R-SPI-97` in [Configuration](configuration.md).

### Capture context and dispatch

- **R-SPI-8** (restated, 031) WHEN capturing a protected change, THE SPI SHALL record its obligation in the triggering transaction (`R-SPI-101`), and read the model data of a rereadable snapshot and serialize the batch only when it sends, under the race guard (`R-SPI-28`, `CA-8`); only the user ID of a session that an administrator removes is read before the commit, from the session's stored row (`R-SPI-21`, `D-21`).
  Why: the restatement in 009 left out the lookup of `D-21`, which the code and the architecture guide keep, as the row is gone after the commit.
- **R-SPI-9** WHEN the same entity is captured more than once within one transaction, THE SPI SHALL keep one item with the latest state at the position of its first capture, and keep each `USER_UPSERT` ahead of any `SESSION_SYNC` for the same user (`C-4`).
- **R-SPI-10** (restated, 031) WHEN the triggering transaction commits and the batch is not empty, THE SPI SHALL, on the proxy route, send the batch as one HTTP `POST` to the controller's ingestion endpoint synchronously, before the client receives the response, with the configured dispatch timeout (default `300ms`) (`R-SPI-102`), and, on the steady direct route, deliver it in the background (`R-SPI-118`).
  Why: Keycloak commits before it writes the response, verified in `CloseSessionFilter` (`D-5`), and answers only after the after-completion callbacks have run (`A-63`).
- **R-SPI-102** (031) WHEN a protected transaction commits on the proxy route, including during a drain, THE SPI SHALL attempt the existing bounded synchronous post-commit dispatch before answering the client when ordering and readiness permit, and leave outstanding obligations available to the relay without depending on that callback running.
  The original transaction never waits for a network acknowledgement.
- **R-SPI-118** (031) WHILE the steady direct route is active, THE SPI SHALL deliver protected changes in the background without making the original request wait for a dispatch lock, a worker slot or a peer response.
  Make committed work immediately eligible for its first ordered attempt, even if the post-commit notification is lost.
  Aim for a few hundred milliseconds of scheduling delay under normal load, not a guaranteed delivery deadline or a new operator setting.
  Keep the existing ordering, readiness, retry and confirmation rules.
  Why the database schedules (`D-375`): commit signals coalesce into one scan after 250 ms, a scan every second finds lost signals, a freed slot refills at once, and a refused, cancelled or failed group waits 250 ms; a scan moves its bucket cursor past the last group it examined, only deferred work that held back admission triggers a back-off scan, and a busy owner's work waits for the refill of its owner's slot.
  The pool has a fixed number of threads and admission bounds its queue to the slots; closing waits a bounded time, then interrupts, and the fences of the interrupted attempts protect their groups.
  Rejected: a queue of preclaimed work, which a restart loses and a busy owner blocks; retrying a refused group at once, which loops hot against a held peer.
  Revisit: if a node's scans contend on the dispatch index.
- **R-SPI-11** WHEN the triggering transaction rolls back, THE SPI SHALL discard the batch without sending it.
- `R-SPI-12`: a dispatch that fails, times out or is rejected lets the request complete, is counted and keeps its obligation for retry; [Observability](observability.md#extension) holds its text, next to the counter of `R-MET-6`.
- **R-SPI-25** (withdrawn, 031) Every captured change has a durable obligation, so a dispatch failure no longer needs a logged resync request.
- **R-SPI-45** WHEN the SPI builds a batch, including a resync batch, THE SPI SHALL set `sourceVersion` to the Keycloak version of its node (`D-65`).
  Why: the SPI that applies the batch can then decide on conversions between versions, like the one for single-use objects, while only the proxy saw the source's version before; the header `Switchyard-Keycloak-Version` stays for the proxy's status (`D-65`).
  Rejected: the proxy forwarding the header on delivery, which ties the version to the transport instead of the batch, and is lost for a batch that a later JDBC queue stores.
- **R-SPI-4**, **R-SPI-5** and **R-SPI-59**, the guard that keeps an apply from being captured again (`C-7`), live in the [apply and resync capability](apply-and-resync.md).
- **R-SPI-13** (withdrawn) WHEN the SPI prepares a batch, THE SPI SHALL take a JVM-local lock for each of the batch's user IDs, in a fixed order, before reading any snapshot, and release them only after the proxy has acknowledged the batch, the dispatch has failed or timed out, or the transaction has rolled back (`C-3`).
  Removed in 003: the guard replaces the JVM-local user locks (`D-31`).
- **R-SPI-14** (withdrawn) WHEN two transactions on the same node capture the same user, THE SPI SHALL send their batches in the order in which they read their snapshots, so that the later snapshot receives the higher `seqId` (`C-3`, `C-4`).
  Withdrawn in 009: the row locks of the race guard replace the lock per user on one node (`D-31`).
- **R-SPI-15** (withdrawn) IF a capture waits longer than the dispatch timeout for a user lock, THEN THE SPI SHALL proceed without the lock, log one `WARN` and increment a lock-timeout counter (`C-5`).
  Withdrawn in 009: `R-SPI-31` covers a lock that times out (`D-31`).

### Race guard

- **R-SPI-28** (restated, 006) WHEN the transaction that captured a batch has committed, THE SPI SHALL start a new transaction, lock the stored rows of the batch's users, first the rows in `USER_ENTITY` in ID order, then, for users without import, the federated user rows in ID order, and then those of its online and offline sessions in ID order, without waiting (`D-38`), read the users' and sessions' snapshots in that transaction, send the batch, and end the transaction only after the dispatch has completed, failed or timed out (`CA-8`, `D-29`, `D-99`, `D-116`).
  Why a lock of the rows: the spike measured the race, a password change racing a profile update differed in 50 of 50 runs and a logout racing a refresh in 2 of 50, and the prototype removed every difference (`D-29`).
  Why always on: production clusters with one node are rare, and the row lock also orders the batches of one node, so one mechanism is simpler than two, and the guard replaces the JVM-local user locks of `D-6` (`D-31`).
  Rejected: off by default as an option for clusters with more than one node; a switch with a measurement of the cost; keeping the JVM-local locks for unguarded batches (`L-18`).
  Revisit: with a switch if users report that the guard slows logins or refreshes.
  Why the federated user row: `JpaUserFederatedStorageProvider.createIndex` inserts the row of `FEDERATED_USER` before every write to federated storage, and Keycloak deletes it only with the user, the provider or the realm, so one row per user serializes only that user's changes and needs nothing that Switchyard creates; a `USER_DELETE` whose row is already gone is guarded like a stored user's delete (`D-99`, `A-49`).
  Rejected: a fixed set of lock rows in `SERVER_CONFIG`; a table of Switchyard's own; the user's session rows with a fallback to the provider's `COMPONENT` row; the `FED_USER_*` and `BROKER_LINK` tables, which hold several rows per user or none.
  Revisit: if a write to federated storage reaches a snapshot without creating the row, or when `FederatedUser` or `JpaUserFederatedStorageProvider.createIndex` change (`C-2`).
  Why this order: locks that do not wait cannot deadlock across the groups, and the existing query stays unchanged (`D-116`).
  Rejected: one ordered sequence across both tables.
  Revisit: if the locks start to wait (`D-38`).
  Why the session provider first: before it enlists its after-completion step, the SPI creates Keycloak's user session provider (`session.sessions()`), so the `InfinispanTransactionProvider` that writes persistent sessions commits first, and the guard never reads a session before Keycloak has written it (`D-62`, `A-35`).
  Rejected: relying on the order of the flows, which already touched the session provider first.
- **R-SPI-29** WHEN none of a batch's users and sessions has a stored row, THE SPI SHALL send it unguarded with the `unguarded` flag and count it.
  This happens for users of a user federation without import, which have no stored row (`A-33`), when the batch names none of their live sessions.
- **R-SPI-30** (restated, 031) THE SPI SHALL take the lock through JPA with a pessimistic write lock that does not wait, and retry it with bounded backoff and jitter, until the dispatch timeout has passed since the commit for a live dispatch on the proxy route, and within the relay attempt budget for background work.
  Keep the independent defaults of `300ms` each for lock acquisition and live dispatch, `200ms` for controller forwarding and `5s` for relay dispatch.
  Why: the guard runs after the commit in a new transaction per attempt and locks with a JPQL pessimistic write lock that does not wait, retried with backoff and full jitter; NOWAIT never blocks a Keycloak thread and cannot deadlock, and JPQL is portable across Keycloak's databases (`D-38`).
  Rejected: a lock timeout above zero, which is not portable; the spike's native SQL.
- **R-SPI-31** (withdrawn, 031) A lock that times out leaves the obligation for retry instead of sending without the lock and logging a resync request.
- **R-SPI-32** WHEN the SPI reads a snapshot under the guard and the user or session no longer exists, THE SPI SHALL drop that item, unless the item records a removal that the capturing transaction made, which it sends as captured.
- **R-SPI-43** (restated, 005) WHEN all items of a batch are single-use records, revoked tokens or stored events, THE SPI SHALL send it without a lock and without the `unguarded` flag, because it carries only the state that its transaction captured and names no user or session, and a stored event is immutable once Keycloak writes it, so no later write can overtake it; a batch with a removal or a logout takes the lock, so it is sent after every snapshot read before its commit (`A-34`, `D-37`, `CA-17`).
  A logout stays final by its unconfirmed obligation in its cluster's outbox (`R-APL-40`, `R-SPI-124`), not by its place in the controller's queue, as 040 revised `D-37`.
  (Amended in the 040 fold.)

### Sessions from row writes

- **R-SPI-1** (restated, 031) WHEN a transaction in any realm inserts, updates or deletes a row of a user session or of one of its client sessions, online or offline, a change of its timestamps only included, THE SPI SHALL record an obligation for a `SESSION_SYNC` of that user session in that transaction (`R-SPI-101`), and no user item (`D-100`, `D-369`); a deleted user session row seals a `SESSION_LOGOUT` instead (`R-SML-3`), and a session gone when its group is sent goes as a `SESSION_LOGOUT` (`R-SPI-78`).
  This covers logins, code-to-token exchanges, refreshes, logouts, offline tokens, revoked tokens and grants, an administrator's removal of sessions, a stored session of a client-credentials login and a refresh token's reuse alike, which the extension took from Keycloak's events until 031.
  Restated in 031 from the capture of `LOGIN` and `CODE_TO_TOKEN` events, as events add no obligations since `D-369` (caught by the T-440 fold).
  Why one global listener: the extension's event listener is global (`isGlobal()`), so Keycloak creates it in the requests of every realm, and it sends a transaction's groups when the request's Keycloak session closes (`D-184`); the proxy routes every realm and a realm left out would lose its sessions at the switch; realms must not list `switchyard`, as Keycloak rejects a realm's events configuration that names a global listener (`D-20`, `D-27`).
  Rejected: enablement per realm; an option that excludes realms.
  Revisit: if an operator needs to exclude a realm.
  Why no user item: the wrapped user provider, the wrapped federated storage and their user models sit under every local write, so the other user capture paths only repeated what they capture, with fewer and smaller batches, no user row lock at a login or refresh and less credential material in transit (`D-100`).
  Trade-off: a login no longer heals a lost user change; since 031 the user's own obligation stays until confirmed (`R-SPI-103`).
  Rejected: keeping the event paths as a safety net, which keeps their cost and their internal wrapper.
  Revisit: if a check finds writes outside the proxies.
- **R-SPI-2** (withdrawn, 031) WHEN a `REFRESH_TOKEN` event succeeds, THE SPI SHALL add a `SESSION_SYNC` for the event's user session to the current transaction's batch.
  Withdrawn in 031: a refresh writes the session's rows, which `R-SPI-1` captures (caught by the T-440 fold).
- **R-SPI-3** (withdrawn, 031) WHEN a `LOGOUT` event succeeds, THE SPI SHALL add a `SESSION_LOGOUT` for the event's session ID and user ID to the current transaction's batch.
  Withdrawn in 031: a logout deletes the user session's row, which seals the `SESSION_LOGOUT` under `R-SML-3` (caught by the T-440 fold).
- **R-SPI-23** (withdrawn, 031) WHEN a `CODE_TO_TOKEN` or `REFRESH_TOKEN` event succeeds for an offline token, THE SPI SHALL add a `SESSION_SYNC` with the offline flag for the event's offline session, in addition to what `R-SPI-1` and `R-SPI-2` capture for the online session, and a `SESSION_LOGOUT` for the online session instead if it no longer exists (`A-23`).
  Withdrawn in 031: the offline session's rows carry the offline flag, and `R-SPI-1` captures each form from its own rows (caught by the T-440 fold).
- **R-SPI-20** (withdrawn, 031) WHEN an administrator signs a user out of all sessions, THE SPI SHALL add a `USER_LOGOUT` for that user to the current transaction's batch; the new not-before time reaches the batch through `R-SPI-56` or `R-SPI-61`.
  Withdrawn in 031: the extension no longer records a `USER_LOGOUT`; the sign-out deletes each session's row, which seals its `SESSION_LOGOUT` (`R-SML-3`), and the not-before time still reaches the batch through `R-SPI-56` or `R-SPI-61` (caught by the T-440 fold).
- **R-SPI-21** (restated, 031) WHEN an administrator removes a single user session, online or offline, THE SPI SHALL record a sealed `SESSION_LOGOUT` with that session's ID, offline flag and user ID, taken from the deleted row, in the removing transaction (`R-SML-3`).
  With online sessions kept only in memory there is no row, and nothing is captured (`L-54`).
  Restated in 031 from the capture of the admin event, which named only the session and needed a lookup of its user (`D-21`, `A-20`), as the deleted row names both (caught by the T-440 fold).
  Why: the user ID was resolved from the stored row before the commit and left empty when there was none, and the batch always declares the session ID (`D-21`).
- **R-SPI-22** (withdrawn, 031) WHEN a grant is revoked, by the user with `REVOKE_GRANT` from the account console or by an administrator who removes a user's consent, THE SPI SHALL add a `GRANT_REVOKE` with the user ID and client ID to the current transaction's batch, with the `online` flag of the 002 spec; the removed consent reaches the batch through `R-SPI-56` or `R-SPI-61`.
  The `GRANT_REVOKE` carries an `online` flag when, at the end of the transaction, no online user session of the user has a client session of that client, because Keycloak then also signed the user out of that client (002).
  Withdrawn in 031: the extension no longer records a `GRANT_REVOKE`; the removed consent reaches the batch through `R-SPI-56` or `R-SPI-61`, and the client sessions and offline sessions that the revocation ends are row writes that `R-SPI-1` and `R-SML-3` capture (caught by the T-440 fold).
- **R-SPI-26** (withdrawn, 031) WHEN a `REVOKE_GRANT` event succeeds for a revoked token, which the event's refresh token ID tells apart from a revoked grant, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`.
  Withdrawn in 031: revoking a token writes or deletes the session's rows, which `R-SPI-1` and `R-SML-3` capture in their own form (caught by the T-440 fold).
- **R-SPI-27** (withdrawn, 031) WHEN a `LOGOUT` event with the `revoked_client` detail succeeds, which ends a user's sessions of one application in the account console, THE SPI SHALL add for the event's session, in both its online and its offline form, a `SESSION_SYNC` if it exists, otherwise a `SESSION_LOGOUT`, because the event does not say the form and Keycloak may only have detached the client (`L-10`, `KF-11`).
  Withdrawn in 031: detaching a client deletes a client session row and ending the session deletes the user session row, which `R-SPI-1` and `R-SML-3` capture in their own form, so the event's missing form no longer matters (caught by the T-440 fold).
- **R-SPI-33** (withdrawn, 031) WHEN a `REFRESH_TOKEN` error event reports a refresh token that exceeded its allowed reuse, THE SPI SHALL add a `SESSION_SYNC` for the event's session, in the form of the refresh token, to a batch of its own, and send it as for a successful event (`L-9`, `KF-12`).
  Why: the error event commits before the request ends and before Keycloak's after-rollback detach, so the listener hands the session target to the request's listener provider through a per-thread list, and that provider sends it under the guard from `close()`, after the detach (`D-44`).
  Rejected: capturing in the event's transaction, which sends the state before the detach; a timer, which keeps no order.
  Withdrawn in 031: the reuse count is a write of the client session's row in the transaction that commits it, which `R-SPI-1` captures, and the send reads the state when the group goes, after the detach (caught by the T-440 fold).
- **R-SPI-51** (restated, 031) WHEN Keycloak stores the user session of a `CLIENT_LOGIN`, THE SPI SHALL record a `SESSION_SYNC` for it through its rows (`R-SPI-1`), as for its later refreshes (`D-86`).
  Restated in 031 from the capture of the `CLIENT_LOGIN` event (caught by the T-440 fold).
  Why: the capture of `REFRESH_TOKEN` already replicates these sessions after their first refresh, so closing the gap before it costs little; the user snapshot carries no service-account link (`D-86`, `A-44`).
  Rejected: dropping the support as a limitation, which leaves a first refresh token failing after a switch; carrying the service-account link in the snapshot, which matters only when the target lacks the user, and `C-14` freezes the clients that own these users.
  Revisit: when Keycloak removes the setting that stores these sessions; the capture then becomes dead code.
  Until 031 the SPI captured a `CLIENT_LOGIN` only when the event had the detail `refresh_token_type`, because Keycloak issues a refresh token exactly when it stores the session (`D-91`); the stored session's row now shows this itself.
- **R-SPI-52** (restated, 031) WHEN the user session of a `CLIENT_LOGIN` is transient, THE SPI SHALL record nothing for it, as Keycloak writes no row for it.
  Restated in 031 from the capture of the `CLIENT_LOGIN` event (caught by the T-440 fold).
- **R-SPI-98** (withdrawn, 031) WHILE Switchyard records, WHEN Keycloak emits a built-in user event used to capture a session or logout, THE extension SHALL capture it under the existing rules on both the supported Keycloak 26 versions and a 27 version containing the merged `EventType` change ([keycloak/keycloak#55858](https://github.com/keycloak/keycloak/pull/55858)).
  Why: the Keycloak nightly turns `EventType` from an enum into an interface, and a `switch` compiled against the 26 enum fails there with `IncompatibleClassChangeError`, so the event listener missed the sessions; `EventTypes` compares the event's type by identity with Keycloak's built-in constants, which both shapes export, and the extension still compiles against the oldest supported version as one JAR (`C-2`, `D-332`, which stays in the decision log because it shapes the apply too).
  Withdrawn in 031: no user event captures a session or a logout since `D-369`; `R-SPI-99` keeps the event types of stored events working on both shapes (caught by the T-440 fold).
- **R-SPI-100** (withdrawn, 031) WHEN Keycloak emits a custom user event, THE extension SHALL NOT treat its name as one of the built-in session-capture events unless it is that built-in event.
  Why: a custom type must not take a built-in capture path based on its name alone, so only the actual built-in constant takes that path (`D-332`).
  Rejected: dispatch by the event type's name.
  Withdrawn in 031: no built-in event takes a capture path since `D-369`, so a custom one cannot take it either (caught by the T-440 fold).
- **R-SML-3** (restated, 031) WHEN a request changes the state or the notes of a user session that Keycloak stores in its database, or the action of one of its client sessions, THE extension SHALL record the user session's obligation in the transaction that writes the row (`R-SPI-1`), so a logout started on one cluster continues on the other, also after draining ends.
  Restated in 031 from a send after the request's transaction, in a batch of its own, as the row's write now records the obligation (caught by the T-440 fold).
  Why: Keycloak fires no event when a front-channel or brokered logout starts (`KF-17`), so a Hibernate listener that the extension adds to Keycloak's persistence unit sees each write of a user session's row and its client sessions' rows; the apply marks its writes so they are not sent back (`C-7`, `D-184`).
  Rejected: a wrapped `UserSessionProvider`, as Keycloak casts the default session provider to its own class (`KF-16`); proxies of the session models as for users, as Keycloak casts them to its own adapter; comparing timestamps too, which change with every refresh.
  Sessions kept only in memory have no rows and keep `L-34`.
  Revisit: with the replication of authentication sessions (`D-133`), `KF-16` or `KF-17`.
  Why a deleted row seals a logout (`D-380`): when a transaction deletes a user session's row, online or offline, the extension seals a `SESSION_LOGOUT` and records no snapshot of that session in that transaction, while a deleted client session's row stays a snapshot, as it detaches a client and ends no session; a snapshot is read only when its group is sent, and an inbound `SESSION_SYNC` that an apply commits in between re-creates the row under the same ID, so the send found a session, no logout left and the session stayed alive on both clusters (T-437); the sealed logout leaves whatever the read finds, and while it is unconfirmed the apply refuses the other cluster's crossing sync (`R-APL-40`), so no session is re-created.
  Keycloak removes a user session's row only with an entity delete (`JpaUserSessionPersisterProvider.removeUserSessionFromDatabase`, verified in 26.6.4, 26.8.3 and main), so the row event sees every single logout.
  Rejected: re-reading under the guard and taking a session that a mirror wrote after the delete as absent, which needs the writer of each row and misreads a session the other cluster legitimately created; holding the apply of a session until the source's group is sent, which couples both directions; tombstones in the extension's tables, as the unconfirmed logout in the outbox is that tombstone (`R-APL-40`).
  Revisit: if Keycloak deletes a user session's row with a bulk statement on a path that the freeze does not cover.
  (Why amended in the 040 fold; it relied on the controller's echo of `R-PRX-27`, withdrawn in 040.)
- **R-SPI-17** (withdrawn) WHEN an admin event succeeds that creates, updates or acts on a user, or changes a user's credentials, role mappings, group memberships, organization memberships, organization group memberships, identity provider links or consents, or WHEN Keycloak publishes a model event for a user that joins or leaves a group or an organization, is granted or loses a role, or gains or loses an identity provider link, THE SPI SHALL add a `USER_UPSERT` for that user to the current transaction's batch.
  Withdrawn in 006: the SPI no longer adds user items for admin events or model events (`D-100`).
- **R-SPI-18** (withdrawn) WHEN one of the user events `REGISTER`, `UPDATE_PROFILE`, `UPDATE_EMAIL`, `VERIFY_EMAIL`, `VERIFY_PROFILE`, `UPDATE_PASSWORD`, `UPDATE_TOTP`, `REMOVE_TOTP`, `UPDATE_CREDENTIAL`, `REMOVE_CREDENTIAL`, `RESET_PASSWORD`, `FEDERATED_IDENTITY_LINK`, `REMOVE_FEDERATED_IDENTITY`, `FEDERATED_IDENTITY_OVERRIDE_LINK`, `IDENTITY_PROVIDER_LINK_ACCOUNT`, `GRANT_CONSENT`, `UPDATE_CONSENT`, `CUSTOM_REQUIRED_ACTION`, `EXECUTE_ACTION_TOKEN` or `USER_DISABLED_BY_PERMANENT_LOCKOUT` succeeds, THE SPI SHALL add a `USER_UPSERT` for the event's user to the current transaction's batch.
  Withdrawn in 006: the SPI no longer adds user items for user events (`D-100`).
- **R-SPI-42** (withdrawn) WHERE Keycloak's user cache is disabled, which is always the case with the `stateless` feature (`A-32`), WHEN a `REFRESH_TOKEN` event occurs, THE SPI SHALL add a `USER_UPSERT` for the user before the `SESSION_SYNC`, as a stop-gap where invalidations are missing (`D-35`).
  Withdrawn in 006: the SPI no longer adds user items for refreshes (`D-35`, `D-45`, `D-100`).

### Item contents

- **R-SPI-6** WHEN the SPI builds a `USER_UPSERT`, THE SPI SHALL include the user ID, username, email, email-verified flag, first name, last name, enabled flag, creation timestamp, not-before time, federation link, all stored attributes, required actions, all stored credentials in the user's order (ID, type, user label, created date, `secretData`, `credentialData`), identity provider links (alias, user ID, username, stored token), the names of directly assigned realm roles, directly assigned client roles by client ID and role name, group memberships by group path without organization groups, organization memberships by organization alias with the membership type (managed or unmanaged), organization group memberships by organization alias and group path within the organization, and consents by client ID with their granted client scope names.
- **R-SPI-7** WHEN the SPI builds a `SESSION_SYNC`, THE SPI SHALL include the session ID, user ID, login username, IP address, auth method, remember-me flag, user session start time, last refresh time, user session notes, and for each client session the client ID (not UUID), redirect URI, action, start time, timestamp and notes.
- **R-SPI-71** WHEN the SPI reads a user's consents, THE SPI SHALL tell a client from a client scope by the kind of the stored grant, not by its name, so a client whose ID equals a scope's name replicates as a client.
  Why: the consent snapshot carries the client's own grant as a flag instead of the client's ID among the scopes, as a string list cannot tell the client from a scope of the same name (`D-267`).
  Rejected: a prefix on the client's entry, as a scope's name may contain it.

### Users through the user provider and its user models

- **R-SPI-56** (restated, 006) WHEN a Keycloak transaction writes through the wrapped user provider (`R-SPI-47`) a change to a user with a stored row, for example adding the user, an identity provider link, a consent or the not-before time, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`).
  The plan lists the write methods per supported Keycloak version.
  Why: Keycloak sends no invalidations without the user cache, so these changes otherwise reach the other cluster only with the user's next login, refresh or a resync (`L-21`), and the same handler covers them; the proxy adds a reflective call per method, far below a database round trip (`D-98`).
  Rejected: accepting `L-21` for these writes.
  Revisit: if Keycloak casts the user model to its JPA adapter, which the proxy would break.
  Why the lists: every method of the wrapped `UserProvider`, `UserModel` and federated storage is listed per version as a read, a write naming the user, or a structural write that captures nothing; the provider proxies capture only listed writes and log one startup `ERROR` per method in none of the lists, so a new version's methods show before a test misses them (`D-109`, `R-LOG-10`).
  Rejected: capturing every unlisted provider method with a `UserModel` argument.
  Revisit: with each new supported version, by reading its `ERROR` lines.
- **R-SPI-57** THE SPI SHALL wrap each `UserModel` that the wrapped user provider returns, alone or in a stream or collection, in a user model proxy that implements every interface the returned model implements, including those of its superclasses, and delegates every call to it, so its own implementation runs, its exceptions pass through unchanged, and equality, hash code and every cast to an interface behave as without the proxy (`A-46`).
  Why: `UserProviderProxy` wraps each returned `UserModel`, alone or in a `Stream`, `List`, `Set` or `Collection`; `equals`, `hashCode` and `toString` delegate, proxies are not wrapped twice, arguments pass unchanged, and a write is recorded only after the delegate returns, so a write that throws leaves no target; the cache, federation providers and `UserManager` all receive these models, and delegating `equals` keeps the JPA adapter's ID equality symmetric (`D-110`).
  Rejected: unwrapping arguments; wrapping only `getUserById`, which misses the admin console's searches.
  Revisit: if `A-46` breaks.
- **R-SPI-58** WHEN a Keycloak transaction calls a method of a user model proxy that the plan does not list as a read, for example a setter, `setAttribute`, `addRequiredAction`, `grantRole`, `joinGroup` or their removals, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch; a method that a later Keycloak version adds counts as a write until the plan lists it as a read.
  Why: the user model proxy treats every method that is not a read as a write (`D-98`, `D-109`).
- **R-SPI-19** (restated, 006) WHEN a Keycloak transaction removes a user through the wrapped user provider, or calls `preRemove(realm, user)` of federated storage (`R-SPI-62`), THE SPI SHALL add a `USER_DELETE` for the user ID to that transaction's batch, and drop any other item for that user from the batch.
- **R-SPI-46** WHEN a Keycloak transaction makes a credential write for a user with a stored row and the write takes effect, THE SPI SHALL add a `USER_UPSERT` for that user to that transaction's batch, which the race guard sends after the commit with the user's snapshot (`R-SPI-28`, `D-54`).
  Why: Keycloak writes a used HOTP or recovery code and a WebAuthn signature counter when it validates them, so in a login that the user abandons or fails no event follows, and without the user cache no invalidation either (`L-21`); the wrapper also covers a credential's label and position (`L-8`) (`D-54`).
  Rejected: a Hibernate entity listener as in Keycloak's `AsyncCommitIntegrator`, which sees all entity writes but not bulk queries, depends on Hibernate's internal event API, and needs the echo guard for the apply's own writes; keeping `L-21` accepted.
  Revisit: if Keycloak emits `UPDATE_CREDENTIAL` for these writes (`KF-13`).
- **R-SPI-47** THE SPI SHALL capture credential writes by wrapping the user provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction`.
  Why: `SwitchyardUserProviderFactory` wraps Keycloak's user provider through `Wrapping`, created per session, so the capture enlists in the writing session, including `runJobInTransaction` (`D-89`).
- **R-SPI-48** THE SPI SHALL wrap the user provider in a dynamic proxy that implements every interface the wrapped provider implements, including those of its superclasses, and delegates every call to the wrapped provider, so its own implementation runs, default methods included, and every cast of the user provider to an interface behaves as without the wrapper; exceptions of the wrapped provider pass through unchanged (`A-41`).
  Why: every cast to an interface behaves as without the wrapper, including casts that a later Keycloak version or an extension adds, and Keycloak casts the user provider to no class; the proxy is the plain JDK `Proxy`, as a reflective call costs nanoseconds next to the database or cache behind each call (`D-54`); it unwraps `InvocationTargetException`, answers `equals`, `hashCode` and `toString` itself and makes `close` a no-op (`D-89`).
  Rejected: a generated delegate with Byte Buddy, which would need shading; a hand-written delegate with the proxy as a fallback.
  Revisit: if tracing shows the proxy's cost.
- **R-SPI-49** WHERE the wrapped user provider offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL delegate it and capture the write only when it returns `true` (`D-61`).
  Why: otherwise the interface's non-atomic default runs on versions that have the method, which loses the atomicity that keycloak/keycloak#55030 adds for the password re-hash, and on 27.0, where the default goes, Keycloak cannot call the wrapper (`D-61`); the proxy captures it by its name, four parameters and a `Boolean.TRUE` result, with no compile-time reference, at the cost of one condition (`D-90`).
  Rejected: parking the capture until a release ships the method.
  Revisit: add it to the end-to-end scenario once 26.8.3 or later ships it.
- **R-SPI-50** (restated, 009) THE SPI SHALL wrap the user provider that Keycloak would otherwise select also when it does not implement `UserCredentialStore`, because every user capture goes through the wrapper (`D-100`).
- **R-SPI-37** (withdrawn) WHEN Keycloak's user cache on a node of the source cluster sends an invalidation for a user to the other nodes of its cluster, and the same Keycloak transaction's batch has no `USER_UPSERT` or `USER_DELETE` for that user, THE SPI SHALL send a batch with a `USER_UPSERT` for that user, or a `USER_DELETE` if it no longer exists, read and sent under `R-SPI-28` (`L-13`).
  Withdrawn in 006: the SPI no longer adds user items for user cache invalidations (`D-34`, `D-57`, `D-100`).
- **R-SPI-38** (withdrawn) THE SPI SHALL see these invalidations by wrapping the `ClusterProvider` that Keycloak would otherwise select, so it sees only the invalidations that the node itself sends, once per change and cluster, with an embedded or an external Infinispan; it SHALL not track invalidations sent while applying a batch (`C-7`, `D-34`).
  Withdrawn in 006: the SPI no longer wraps the `ClusterProvider` (`D-100`).
- **R-SPI-39** (withdrawn) Removed in 003 by `D-57`: the SPI ignores an invalidation of all cached users of a realm or of all realms, which follows only a cache clear or a frozen structural change.
- **R-SPI-40** (withdrawn) WHERE Keycloak's user cache is disabled, THE SPI SHALL log one `INFO` line at startup that user changes without events reach the other cluster only with the user's next login or refresh (`L-21`).
  Withdrawn in 006: the message about refreshes no longer holds (`D-100`).
- **R-SPI-65** (withdrawn) BEFORE the withdrawn paths are removed, THE test suite SHALL run the end-to-end tests with a test-only check that fails when one of those paths would add a user item for a user whose change none of `R-SPI-56`, `R-SPI-58`, `R-SPI-61` and `R-SPI-62` captured in the same transaction; the check is removed with the paths.
  Withdrawn in 009: the check ran until the withdrawn paths were removed, and went with them.

### Users without import

- **R-SPI-24** (restated, 006) WHEN the user of a capture has no row in `USER_ENTITY`, THE SPI SHALL send a `FEDERATED_USER_UPSERT` for that user if it has a federated user row, and no user item otherwise, because the user then has no local data (`D-99`); it SHALL capture the user's sessions as for any other user.
  Why no item without the row: a write that reaches only the federation, such as an LDAP attribute, never passes the proxies, and a removal does not create the row, so an unguarded empty snapshot could arrive after another node's first write (`D-99`).
  Why one capture kind: the read in the guard's transaction picks `USER_UPSERT`, `FEDERATED_USER_UPSERT` or no user item, because `UserStorageManager` routes by user ID, so the wrapper that sees a write does not know which snapshot is needed (`D-112`).
  Rejected: a kind per wrapper.
  Revisit: if a user with a `USER_ENTITY` row can also have federated data.
- **R-SPI-60** THE SPI SHALL wrap the federated storage that Keycloak would otherwise select in a dynamic proxy that implements every interface the wrapped provider implements and delegates every call to it, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that makes the write, including sessions that Keycloak opens with `runJobInTransaction` (`A-47`).
  Why: `SwitchyardFederatedStorageProviderFactory` wraps the `userFederatedStorage` SPI with the same mechanism and startup check as the user provider, `UserCredentialStore` included, handing its writes to the node's `WriterCapture` in the transaction of the calling session (`D-111`).
  Rejected: a subclass of `JpaUserFederatedStorageProvider`.
  Revisit: if Keycloak casts federated storage to its JPA class.
- **R-SPI-61** WHEN a Keycloak transaction writes a user's attributes, required actions, role mappings, group memberships, credentials, identity provider links, consents or not-before time to federated storage, or removes one of them, and the write takes effect, THE SPI SHALL add a `FEDERATED_USER_UPSERT` for that user to that transaction's batch; WHERE federated storage offers the compare-and-swap `updateCredential(realm, user, oldCredential, newCredential)`, THE SPI SHALL capture it only when it returns `true` (`D-61`).
- **R-SPI-62** WHEN a Keycloak transaction calls `preRemove(realm, user)` of federated storage, which Keycloak does when it removes a user without import, THE SPI SHALL add a `USER_DELETE` for that user to that transaction's batch and drop any other item for that user from the batch (`R-SPI-19`).
- **R-SPI-63** THE SPI SHALL capture nothing for the other `preRemove` methods of federated storage, which follow frozen structural edits (`C-14`, `CA-14`).
- **R-SPI-64** WHEN the SPI builds a `FEDERATED_USER_UPSERT`, THE SPI SHALL read every field from the source's federated storage, not through the user federation provider, so building it never calls the federation, for example LDAP.

### Verifiable credentials

- **R-SPI-68** WHERE the source's Keycloak version stores verifiable credentials, WHEN the SPI builds a `USER_UPSERT` or a `FEDERATED_USER_UPSERT`, THE SPI SHALL include the user's verifiable credentials (ID, client scope ID, revision, created and updated dates, user attributes) and the credentials issued from them (ID, verifiable credential ID, client ID, revision, issued and expiry times); WHERE it does not, THE SPI SHALL leave both fields out of the item.
  Why: the feature is a preview in 26.8.2, but an operator who reads that Switchyard replicates a user's credentials assumes all of them, and both wrappers already see these writes (`D-103`).
  Rejected: leaving them out as a known limitation; rejecting the item on a target that cannot store them, which would block a rollback to an earlier version.
  Revisit: when the feature changes its storage or becomes supported.
- **R-SPI-69** WHEN a Keycloak transaction adds, updates or removes a user's verifiable credential, or adds or removes an issued credential, through the wrapped user provider or the wrapped federated storage, and the write takes effect, THE SPI SHALL add a `USER_UPSERT` or a `FEDERATED_USER_UPSERT` for the credential's user to that transaction's batch, also when the call names only the issued credential's ID; the plan says how the SPI finds that credential's user (`A-52`).
  Why: `VerifiableCredentials` reaches the 26.8.2 methods and entities by reflection, resolved once at startup, because the SPI compiles against 26.6.4; a removal by issued credential ID first reads the user with JPQL by entity name (`D-113`).
  Rejected: a second module compiled against 26.8.2 for one class.
  Revisit: with a 26.7 baseline, `KF-15`, or a second version-specific API, which moves to modules per Keycloak minor version packaged into one provider JAR.
- **R-SPI-70** THE SPI SHALL capture nothing for the removal of expired issued credentials, which each cluster's scheduled task runs on its own.

### Single-use records and revoked tokens

- **R-SPI-34** WHEN a Keycloak transaction writes a single-use record with `put`, `putIfAbsent` or `replace` and the write takes effect, THE SPI SHALL add a `SINGLE_USE_PUT` with the record's state after the write to that transaction's batch, and WHEN it removes a record, a `SINGLE_USE_REMOVE`, except for records whose key starts with `code:` or `refreshLock:` (`A-30`, `D-32`); a record whose key ends with `.revoked` becomes a `TOKEN_REVOKE` of the ID before the suffix instead (`A-31`, `D-40`); the item names a pushed authorization request by `par:<key>`, without the realm ID that 26.8 adds to the key (`D-51`).
  Why the exceptions: the code marker keeps a code's redemption on its issuing cluster, where a missing record rejects the code, and a refresh lock matters for 15 seconds on one cluster only (`D-32`).
  Rejected: replicating all records, which adds an item to every login and refresh; an allow list of key formats, which needs an update for every new Keycloak flow.
  Revisit: when Keycloak adds records that matter on one cluster only.
  Why the realm: single-use and revoked-token items join the batch of the context's realm, or of the admin realm without one, because the apply endpoint is per realm while both stores are global (`D-43`).
  The name `par:<key>` is part of the wire format, where [Wire format](wire-format.md) holds `D-51`.
- **R-SPI-35** THE SPI SHALL capture single-use records by wrapping the provider that Keycloak would otherwise select, without changing that provider's behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the record, including sessions that Keycloak opens with `runJobInTransaction`.
  Why: wrapper factories with ID `switchyard` and an order above Keycloak's wrap the single-use and revoked-token providers, and later the user provider, the federated storage and the event store, delegate to the supported factory with the highest order, and log an `ERROR` line if Keycloak selects another provider, because Keycloak picks the highest order as default and no Keycloak code casts these providers (`D-39`, `A-25`, `R-LOG-10`).
  Rejected: replacing Keycloak's factories, which breaks across versions.
- **R-SPI-41** WHEN a Keycloak transaction adds an entry to `RevokedTokenProvider` and the entry is new, THE SPI SHALL add a `TOKEN_REVOKE` with the entry's ID and expiry time to that transaction's batch, by wrapping the provider that Keycloak would otherwise select, where Keycloak has `RevokedTokenProvider`; a batch holds one `TOKEN_REVOKE` per token ID, also when both this wrapper and `R-SPI-34` see the revocation (`A-31`, `D-33`, `D-40`).
  Why: with Keycloak's `stateless` feature, revoked tokens bypass the single-use store, and capturing them at one place covers both modes (`D-33`); 26.6.4 and 26.8 without `stateless` keep revoked tokens in the single-use store only, so keys ending with `.revoked` become `TOKEN_REVOKE` too, and the batch keeps one item per token ID (`D-40`, revising `D-33`).
  Rejected: capturing them only in the single-use store, which misses the `stateless` feature; reading the table `REVOKED_TOKEN`, which needs native SQL and has no event.
  Revisit: if Keycloak adds another writer of `.revoked` keys.
  Why stubs: the SPI compiles its revoked-token wrapper against stub copies of `RevokedTokenProvider` and its factory, which the shaded JAR leaves out, so it keeps compiling against 26.6.4 (`D-41`, `D-1`).
  Rejected: compiling against 26.8.2; a separate module.
- **R-SPI-44** (restated in the 040 fold) WHEN a Keycloak transaction rolls back after it wrote single-use records or revoked tokens, which Keycloak applies to its cache at once and the rollback leaves in place, THE SPI SHALL record each of these writes, as `R-SPI-34` maps them and in the order of their capture, in a transaction of its own after the rollback, settling what they replace (`R-SPI-123`), and nothing else (`CA-11`, `D-52`).
  (The 003 text sent a batch with the last of these writes per key, from `putIfAbsent`, `replace` or `remove`.)
  Why: Keycloak applies these writes at once, so the rollback leaves them in place; `WriterCapture` marks each single-use write as surviving a rollback and records the survivors after it, as it records every obligation (`D-52`).

### Stored events

- **R-SPI-53** WHEN a Keycloak transaction writes a user event to the event store, a success or an error event, THE SPI SHALL add a `STORED_EVENT` with the event as written to that transaction's batch, and WHEN it writes an admin event, a `STORED_ADMIN_EVENT` with the event as written and the representation only if Keycloak stores it.
  Why without an option: the realm's event settings alone decide which events Keycloak stores and so which ones reach the other cluster, and what Switchyard replicates is not configurable elsewhere (`D-87`).
  Rejected: an option, enabled by default, for operators who store many error events, for example during an attack on passwords, as each error event is a batch of its own.
  Revisit: if the volume of error events during an attack overloads the queue.
- **R-SPI-54** THE SPI SHALL capture stored events by wrapping the event store that Keycloak would otherwise select, without changing its behavior or its configuration, and enlist the capture in the transaction of the Keycloak session that writes the event, including the transaction of its own in which Keycloak stores an error event immediately (`A-42`).
  Why: `SwitchyardEventStoreProviderFactory` wraps Keycloak's JPA store with a subclass of `JpaEventStoreProvider`, and any other store with a delegating class, both overriding only the two `onEvent` methods, which write first and then capture a copy, because `JpaEventStoreProviderFactory.invalidate` casts the session's event store to `JpaEventStoreProvider` to clear expired admin events (`D-92`).
  Rejected: a plain wrapper; a dynamic proxy; an event listener.
  Revisit: when Keycloak drops the cast (`KF-14`).
- **R-SPI-55** THE SPI SHALL not add the user ID or session ID of a stored event to the envelope's `userIds` or `sessionIds`, so a stored event neither orders nor holds anything (`R-PRX-19`).
- **R-SPI-99** (030) WHEN Keycloak stores a built-in or custom user event while Switchyard records, THE extension SHALL capture its type name and fields without failing the event store write because `EventType` is an interface.
  Why: the same extension must capture stored events and must not break Keycloak requests when the event type changes (`C-2`, `C-5`, `R-SPI-53`); the event store's exceptions are outside the listener's catch, so a capture linkage error after the write turned a request into HTTP 500 on the nightly.
  `EventTypes` reads the name through the public `name()` method, resolved once by reflection and cached, so no bytecode assumes a class or an interface, and an unexpected failure of that call is reported through the capture's error path rather than taken for an unknown type (`D-332`).
  Rejected: a direct call compiled for one shape.
  Revisit: if Keycloak changes its built-in constants or the public `name()` and `valueOf(String)` methods.

### Encryption on send

- **R-SPI-66** WHEN the SPI sends a batch, THE SPI SHALL encrypt each item's body with AES-256-GCM under the configured key, with a fresh random 96-bit nonce per item and the authenticated data of `R-WIRE-16`, and set the batch's `keyId` to the ID of that key.
  [Wire format](wire-format.md) holds the decision on the encryption (`D-97`).
- **R-SPI-67** THE SPI SHALL derive a key's ID from the key with a one-way function, so the ID names the key without revealing it, and never send the key to the proxy.

### The transactional outbox

- **R-SPI-112** (031) ON every supported Keycloak version, THE SPI SHALL store obligations in a Switchyard-owned outbox table in the Keycloak database and supply a versioned Liquibase changelog to create and upgrade its schema and indexes.
  With Keycloak's default `update` migration strategy, Keycloak must apply the bundled changelog automatically at startup after installation or upgrade of the extension, even when the Keycloak version is unchanged.
  Respect Keycloak's `manual` and `validate` migration strategies rather than running a separate installer.
  A Switchyard upgrade while sleeping may recreate the outbox table instead of migrating its contents (`A-101`).
  A restart or a Keycloak upgrade with the same Switchyard version must preserve locally owned obligations of the active cycle (`R-SPI-87`).
  Neither sleep nor removal of the extension automatically drops the table.
  The changelog must not alter Keycloak's `OUTBOX_ENTRY` table.
  Why: Switchyard needs indexed checks for dispatch state, epoch and queue incarnation without depending on the fields and indexes of Keycloak's internal outbox.
- **R-SPI-101** (031) WHILE recording, WHEN a transaction commits a captured change, THE SPI SHALL commit its obligation in the same transaction, including during initial cloning, a drain and a controller outage.
  A rolled-back change leaves neither an obligation nor an outbound send.
  Single-use writes that Keycloak applies immediately and does not roll back retain their separate handling (`R-SPI-44`).
  Inbound mirror applies remain excluded.
- **R-SPI-114** (031) WHEN persisting an obligation, THE SPI SHALL apply the existing outbox confidentiality rules (`R-SPI-73`, `R-SPI-75`) from the first write through retry and dead-letter storage on every supported version.
  For reconstructible snapshots store only identifiers and delivery metadata, never the snapshot.
  Seal values that cannot be read again under the existing Switchyard item encryption key before persistence, retaining the authenticated fields needed for replay.
  Failure to seal a required value is a local persistence failure (`R-SPI-108`), never a reason to store plaintext.
  Neither payloads nor captured values may appear in logs, metrics, status, error details or administrative outbox responses.
- **R-SPI-108** (031) IF the SPI cannot store any required obligation in the original protected transaction, THEN THE SPI SHALL mark that transaction for rollback and propagate the exception to Keycloak.
  Why: committing the business change and merely logging a gap would break the recovery guarantee.
  An unreachable controller or peer is not a local outbox failure and does not prevent commit.
- **R-SPI-119** (031) WHILE recording, IF a transaction removes every session of a realm in one statement, THEN THE SPI SHALL mark that transaction for rollback and refuse the removal, pointing to signing the users out after the switch.
  Why: the bulk statement raises no row events, so nothing would replicate it, and the write freeze already rejects the administrator's sign-out of all sessions (`C-14`).
  Rejected: a realm-wide logout item, which delivered out of order with a later login could remove a session the other cluster should keep.
- **R-SPI-72** (restated, 031) WHEN a send of a batch to the controller or to the other cluster fails, times out or is rejected, or the race guard's lock of a batch is not taken in time, THE extension SHALL keep the original obligation that the capturing transaction committed (`R-SPI-101`) for retry, rather than first creating one after the failure, and SHALL neither log a resync body nor send without the lock.
  Why: every captured change has its obligation from its commit, so a failure has nothing left to write, and a durable obligation replaces an operator who reads the log and resends.
  Rejected: writing the entry in the guard's transaction after the failure, as 026 did, which loses the change when the node stops between the commit and the failure, and left Keycloak 26.6 with a logged resync body.
- **R-SPI-73** (restated, 031) THE obligation of a state snapshot SHALL name the entity and hold no state, and THE SPI SHALL read the entity's current state when it sends the obligation's group, under the race guard's lock, so a later send repairs an earlier one (`R-SPI-114`).
  Restated in 031 from the 026 outbox entry and relay (caught by the T-440 fold).
- **R-SPI-74** (restated, 031) THE obligation of a session SHALL name its user, and WHEN a group of that user is outstanding outside the claimed groups, THE SPI SHALL send the user's current state in the same batch, before the session, under an obligation ID of its own; a user without an outstanding group SHALL NOT be sent with the session (`R-SPI-76`, `D-373`).
  Restated in 031 from sending both outbox entries and deleting both on the acknowledgement (caught by the T-440 fold).
  Why: the target refuses a session whose user does not exist, which happens only when the user's send has not been applied; the race guard locks both, so the obligations of other entities need no order.
  Rejected: sending the user with every session, which sends credentials again on every retry.
- **R-SPI-75** (restated, 031) THE items that cannot be read again, a single-use record, a revoked token, a stored event, a user's removal and a session's logout, SHALL be written to their obligation in their wire form, sealed under the extension's item key (`R-SPI-66`) together with the batch header fields that the sealing authenticates, and SHALL stay there until confirmed (`R-SPI-103`, `R-SPI-114`).
  Restated in 031 from the 026 outbox entry, kept until acknowledged (caught by the T-440 fold).
  Why: the entity no longer holds them, and the item key is shared by every node and survives a restart.
- **R-SPI-76** (restated, 040) WHEN an earlier attempt for an entity in a batch or the user of one of its sessions is in flight, THE SPI SHALL defer the whole batch so neither live dispatch nor relay overtakes that work.
  An attempt is in flight from the moment it may have been sent until it resolves or its retry fence expires; a reserved but unsent attempt defers nothing, and overlapping reservations that defer to each other never drain (T-408).
  A parked group is not in flight and defers nothing, except a later group with an item of the same single-use key (`R-SPI-122`, `R-SPI-121`).
  For a rereadable snapshot the later sender reads the current state under the guard, so it carries every earlier change.
  A sealed value cannot be read again, so the later send does not carry it, but it may still overtake one: a terminal item's effect shows in that current state as an absent entity, which the send ends too, and the item stays safe to apply late or twice; an insert-only item changes no state that a snapshot writes.
  Both hold only while every sealed kind is terminal or insert-only (`R-SPI-75`); an end's key may be reused, as a user or session can be created again under the ID of one that ended, so an unconfirmed end, also as a dead letter, holds back later sends of the updates of what it covers (`R-SPI-124`, `D-366` as 040 revised it); a single-use key is the exception, as a put can replace a record and a removal can follow it, so its sealed items keep their order under `R-SPI-121`.
  Unresolved obligations that are due are claimed into the batch rather than overtaken, up to the claim bound.
  Do not count the transaction's own entries as earlier work.
  Once the current target queue accepts the earlier work, the controller enforces ordering: dispatch later changes through that queue without waiting for the confirmation callback, including synchronously during a drain.
  Acceptance by a replaced queue does not establish order in its successor, and queue acceptance alone never authorizes a direct send that bypasses pending work.
  Why the whole batch: it keeps its atomic apply (`C-6`) and causal order (`C-4`).
  Why only while in flight (`D-373`): later work on a shared owner waits only while an attempt is in flight or unanswered before its fence, or accepted into another queue, and a session carries its user's current state, under a fresh obligation ID, while a group of that user is outstanding outside the claim; a rejected or unsent attempt cannot apply later, and a later send carries the current state, so it holds nothing back, while holding back on it let a hot user's groups, split by the claim limit, wait on each other for the longest backoff.
  Rejected: blocking a session behind its user's outstanding group, which deadlocks with overlapping reservations as T-408 showed; holding back on any failed attempt until its retry.
  Revisit: if an item other than a snapshot or a terminal one needs its predecessor applied first.
  (The 031 text had no parked groups and took an end's key as never reused.)
- **R-SPI-77** (restated, 031) WHEN completing a relay attempt, THE SPI SHALL retire only confirmed obligations under `R-SPI-103`, not entries merely accepted by the controller.
  Hold the race guard through the send, which ends within `--spi-events-listener--switchyard--outbox-send-timeout`, `5s` by default, but allow the scheduling row lock to end at claim commit when a durable attempt reservation prevents competing sends through the entire attempt and retry fence.
  A stale outcome must not change the result of a newer claim or an administrative action.
  Why: one entity has at most one attempt at a time across all nodes, and work recorded meanwhile is sent by the next attempt.
  Until 031 one transaction held the race guard's lock of one entity only and deleted the claimed entries on the acknowledgement (`D-302`); an attempt now claims due groups up to the claim bound (`R-SPI-76`).
  Why per realm, in job transactions (`D-374`): a multi-realm attempt is sent per realm in order and marked once, the groups of a realm that is gone retire, a sealed item is resealed only when its header differs from the batch's, and each step of the attempt runs in a job transaction of its own, which suspends a surrounding JTA transaction.
  Rejected: one batch across realms, which the wire binds to one realm; running inside the request's transaction, whose locks and rollback would leak into the send.
  Revisit: if Keycloak's job transaction stops suspending the outer one.
- **R-SPI-78** (restated, 031) WHEN the entity of a snapshot's obligation no longer exists at the time of the send, THE SPI SHALL send a user as a removal and a session as a sign-out, as the resync does (`R-RSY-1`).
  Restated in 031 from the 026 outbox relay (caught by the T-440 fold).
  Why: the other cluster may still hold it, and a terminal item is safe to apply late or twice.
- **R-SPI-79** (restated, 031) THE SPI SHALL read a user, including one of a user federation without import, through the user provider by its ID, and a session through the session provider, so any node of the cluster can send any obligation of it.
  Restated in 031 from the 026 outbox relay (caught by the T-440 fold).
- **R-SPI-80** (restated, 031) THE relay of each node SHALL claim due groups without waiting for rows that another node holds, send them to the destination the node uses at that time, the other cluster or the controller, retry them with the backoff of `R-SPI-113`, from `100ms` up to `1m`, and send nothing while that destination is not ready.
  Restated in 031 from a doubling backoff of outbox entries (caught by the T-440 fold).
  A cluster is ready when its capture report answers `200`, as the proxy decides it today, and the proxy is ready when it answers the extension's calls; `/health/ready` is not used, as it is served on Keycloak's management port, which a load balancer or Kubernetes probes and the extension may not reach.
- **R-SPI-81** (restated, 031, 041) IF a group keeps failing for `--spi-events-listener--switchyard--outbox-max-retry-time`, `1h` by default, while its destination is ready, THEN THE extension SHALL move its obligations to dead letters (`R-SPI-113`) and log them at `ERROR` with the reason and the action to requeue or remove them; THE relay SHALL restart that time whenever it finds the destination not ready, and SHALL take the controller as not ready from an answer `503` with the code `QUEUE_FULL` until a check finds its queue accepting again (`R-SPI-128`).
  Restated in 031 from single outbox entries (caught by the T-440 fold).
  Why: the time counts only while a send could succeed; a restart is simpler than a pause, and a destination that flaps without end never dead-letters, which is accepted.
  Why in memory (`D-303`): the time counts from the later of the obligation's creation and the time the node last found the destination ready, which the node keeps in memory, so the relay writes nothing per round, and a node that restarts only counts more leniently.
  Rejected: a time stored in the row, which needs a write for each entry whenever the destination goes down.
  Revisit: if nodes disagree visibly on dead letters.
  Why `QUEUE_FULL` is not ready: the controller refuses the batch only because its queue for the cluster is full, which the cluster's return or a purge ends, not the batch; a dead letter after the hour would need an administrator's requeue for a change that needs no repair (user decision), and the withdrawn `R-SPI-120` treated the controller behind its spill the same way.
  Rejected: a limit of its own for a full queue, which would still turn changes into dead letters after an outage that outlasts it.
  Consequence: during a catch-up the queue refuses and accepts again in cycles (`R-DLV-36`), and each refusal restarts the time, so a group that keeps failing, such as one with `missing_reference`, becomes a dead letter only once the catch-up has ended and the hour has passed; it is still sent at each opening, and nothing is lost (user decision).
  Rejected for now: a `QUEUE_FULL` that closes the gate without restarting the time, so that only reachability restarts it and a refused group gathers no time, which keeps the hour during a catch-up but gives readiness two meanings; revisit if operators wait for such dead letters during long catch-ups.
  (The 031 text restarted the time only for a destination it found not ready.)
- **R-SPI-82** (withdrawn, 031) WHEN the destination answers `422`, THE outbox relay SHALL mark the entry as a dead letter at once, with the reason of the answer, and log the administrator action at `ERROR` as in `R-SPI-81`; THE relay SHALL retry every other failure, a `5xx`, a `409` and a timeout among them.
  Why: a `422` does not change with a retry, as the proxy treats it today (`C-8`).
  Withdrawn in 031: `R-SPI-113` settles an attempt as a whole, a `422` dead-letters every group of it, and every other failure retries (`D-372`) (caught by the T-440 fold).
- **R-SPI-83** (restated, 040, 041) THE extension SHALL keep a dead letter until an administrator requeues or removes it or its recording epoch ends (`R-SPI-85`); a dead letter of an update SHALL NOT hold back later sends of its entity (`R-SPI-76`) and SHALL be settled when an apply or a later transaction replaces it (`R-APL-42`, `R-SPI-123`), a later update of the same user or session on the same cluster included, and a dead letter of an end SHALL hold back later sends of the updates of what it covers (`R-SPI-124`).
  Restated in 031 with the end of the epoch (caught by the T-440 fold); the 031 text let no dead letter hold back a later send and settled none.
  (The 040 text settled a dead letter of an update only by the other cluster's apply or by a later end or `SINGLE_USE_PUT`; since 041 a later update of the same cluster settles it too.)
  Why: the metrics, the status and the cutover see it, and a newer snapshot goes ahead and may repair it (`C-8`); an end that became a dead letter stays final on both clusters until an administrator sends it again or removes it (`R-APL-40`).
- **R-SPI-84** (restated, 031) THE SPI SHALL use transactional capture on every supported version, in its own outbox table (`R-SPI-112`), without an option, without a log-only fallback and without a dependency on Keycloak's own outbox.
- **R-SPI-85** (restated, 040) WHILE the capture state is `SLEEPING`, THE extension SHALL send nothing to the other cluster; WHEN a recording epoch is known to have ended, THE SPI SHALL automatically remove its obligations, parked groups, dead letters, receipts, lists of `R-APL-43` and releases, including rows committed after the initial cleanup, without removing the persisted routing decision or requiring another wake.
  (The 031 text had no parked groups, lists and releases.)
  Why: a clone made while Switchyard sleeps then carries none.
- **R-SPI-86** (withdrawn, 031) THE outbox entry's kind SHALL name the cluster that wrote it, and THE outbox relay SHALL send only entries of its own cluster's kind.
  Withdrawn in 031: Switchyard's own table records each obligation's source and epoch, and `R-SPI-116` and `R-SPI-105` replace the kind (caught by the T-440 fold).
- **R-SPI-87** (restated, 031) WHEN a node starts, THE SPI SHALL preserve the local obligations of the active cycle and turn the other source's copies into receipts under `R-SPI-105`, logging their number at `INFO` when it is above zero; a node that receives `RECORDING` SHALL NOT delete entries.
  Why: a clone made while Switchyard records inherits the source's entries, and the entries of a cluster's own source are pending work.
- **R-SPI-93** (restated, 031) WHEN checking the outbox for a switch, THE SPI SHALL determine from current database state whether any blocker of `R-PRX-156` or `R-PRX-159` exists for the applicable backlog, and answer `503` if the read fails, so that the controller takes the cluster as not ready.
  A switch must not depend on an exact backlog count or on sampled statistics.
  Why (`D-306`): the outbox is the cluster's, so any node can read it, and an outbox the controller does not see would let a cutover through; the capture report counts only up to one more than the backlog limit (`D-378`).
  The maintainer accepted a query per poll, every second by default, and that a slow database makes the cluster look not ready.
  Rejected: counting only when the cutover asks, which leaves the status ten seconds behind and needs two report paths; a shorter interval of the relay's read, which narrows the gap but keeps it.
  Revisit: if the count loads the database during a long outage, or a slow database stops delivery too often.
- **R-SPI-103** (restated, 040) WHILE recording, THE source SHALL retain each protected obligation until confirmed or settled, including after queue acceptance, spill, controller purge, loss of a reply or process restart.
  A confirmation covers only the work it identifies, never a later change to the same key.
  Dead letters remain visible for operator action; explicit administrative removal or ending the cycle abandons recovery, not a successful apply.
  Settling (`R-APL-42`, `R-SPI-123`) retires an obligation, as the change that replaced it carries its state.
  (The 031 text retired an obligation only by its confirmation.)
- **R-SPI-104** (031) WHEN a source node or controller restarts or connectivity returns, THE relay SHALL automatically resume outstanding work for its own source and epoch without requiring a list of affected users, a fresh clone or a surviving controller queue.
  An unavailable peer during preparation must not exhaust the retry budget or cause unbounded duplicate queue growth.
- **R-SPI-105** (031) WHEN starting on a database clone, THE standby SHALL turn the original source's copied outbox entries, including dead letters, into receipts for their epoch, source, realm and obligation ID, in one transaction before it accepts batches, without sending them.
  The clone already holds each copied entry's change, because an entry commits with its change; the original source remains responsible for delivery, and the standby acknowledges these obligations as applied when they arrive.
  This relies on each transaction inserting its own obligation, never merging into an obligation of another transaction.
- **R-SPI-116** (031) WHEN relaying work, checking switch blockers or reporting outbox statistics and recovery rates, THE SYSTEM SHALL consider only obligations belonging to the local source and its active recording epoch.
  Exclude obsolete work even before cleanup completes, without hiding a stale cluster's capture state or counting cleanup as successful delivery.
- **R-SPI-106** (031) WHEN a protected source receives `queued`, THE SPI SHALL associate the outstanding work with the target queue's accepting incarnation and avoid resending it merely because the peer has not confirmed it yet.
- **R-SPI-117** (031) WHEN a fresh node report response indicates that the target is ready and its delivery direction is idle (`R-ING-11`), THE source SHALL make outstanding obligations still marked `queued` for that epoch and queue incarnation eligible for ordered relay retry, even if the incarnation has not changed.
  Only retry an attempt already recorded as queued before the report was sent and still in that same state when claimed.
  Ignore stale responses and recheck eligibility under the existing relay claims, ordering, backoff and retry fences so concurrent reports cannot duplicate a retry or revive confirmed or dead-lettered work.
  Keep the original obligation IDs for receipt checks.
  An idle report never confirms delivery or retires an obligation.
- **R-SPI-107** (031) WHEN the source learns of a new incarnation of its target's queue, THE SPI SHALL promptly make unconfirmed work queued by earlier incarnations of that queue in the current epoch eligible for ordered redelivery, without waiting for a new user request or an operator action.
  A delayed response from an earlier incarnation must not undo recovery or supersede a newer acceptance.
- **R-SPI-115** (031) WHEN dispatching to the controller, THE SPI SHALL send the expected target queue incarnation ID used to check ordering for that attempt, including live, relay and resync sends.
  If the ID is unknown, obtain it from a node report response before dispatch.
  On mismatch, treat the rejection as retryable and recheck ordering under `R-SPI-107` and `R-SPI-76` before sending with the returned ID.
  Never just substitute a new ID on an attempt cleared for the previous queue.
  Direct sends to the peer do not use queue incarnation IDs.
- **R-SPI-109** (031) IF a direct or controller dispatch fails, times out or is rejected, THEN THE source SHALL durably mark the outstanding obligation as failed rather than leave it indistinguishable from a new entry.
  A retry does not restart the initial grace period or clear a failure merely by starting.
  Successful application, acceptance by the current queue or transition to a dead letter replaces the failed state.
- **R-SPI-110** (031) WHEN a committed entry still awaiting its initial dispatch outcome reaches the configured `direct-apply-window` in age (`5s` by default), THE source SHALL classify it as stale and eligible for recovery on either route.
  This grace period governs recovery of a missing initial outcome, not scheduling the first direct attempt or permission to start a drain.
  Measure age from the entry's original creation time across source nodes, not from the last poll or process start.
  A known failure blocks switching immediately and need not wait for the grace period before recovery.
  Neither path bypasses claims, ordering or the retry fence of `R-SPI-90`.
- **R-SPI-111** (031) WHEN sending a batch to the controller, THE SPI SHALL set `Switchyard-Accept-By` to the send time plus `direct-apply-window`, including on relay and resync attempts.
  The deadline limits admission, not the caller's wait or the lifetime of accepted work.
- **R-SPI-113** (restated in the 040 fold) WHEN a delivery fails permanently or exhausts its retry budget, THE source SHALL move the affected outstanding obligations to dead letters with the reason, whether notified by the controller or sending directly.
  For an unchanged batch this covers the entire batch.
  The negative outcome identifies the obligations of the failed delivery.
  Do not dead-letter obligations that an apply or a later transaction settled (`R-APL-42`, `R-SPI-123`), a group that the other cluster returned (`R-SPI-122`) or a successful separate delivery, or confirm the original batch while any obligation remains unresolved (`R-DLV-30`).
  A failed spill write returns the original obligations to automatic retry under `R-SPI-109`.
  Neither outcome confirms the batch or creates replacement obligations.
  Repeated or late outcomes must not undo a requeue, a newer attempt or a successful confirmation, including when a negative outcome arrives before `queued`.
  (The 031 text named the controller's suppression and the items it deliberately superseded; since 040 the controller drops and supersedes nothing, as `R-PRX-24` and `R-PRX-84` are withdrawn.)
  Why an attempt settles as a whole (`D-372`): a `2xx` answer retires it, `queued` records the queue, `422` dead-letters it as the destination can never accept it, `409` with the code `CROSSING_CHANGE` returns it (`R-SPI-122`), `409` with the code `missing_reference` retries it with the backoff and the retry time and is not dead-lettered at once (`R-SPI-127`), and any other answer, an unsent batch or no answer reschedules it; the backoff equals the time the group has been failing, from 100 ms to one minute, the retry budget counts only the time the destination was ready, and its end dead-letters only the groups that failed for all of it; the reason column keeps a short code, such as `rejected 503` or `no answer`, with the detail in the log.
  Rejected: dead-lettering single items of a batch the destination applies in one transaction (`D-364`); a free-text reason that overflows the column.
  Revisit: if the destination answers `422` for a condition that can pass.
- **R-SPI-120** (withdrawn, 040) No controller answers `BEHIND_SPILL`; a refused group parks (`R-SPI-122`), and its wait does not count towards `outbox-max-retry-time`.
- **R-SPI-121** (031) WHILE a group that holds an item of a single-use key is neither confirmed, accepted into the current queue of its target, nor a dead letter, THE extension SHALL NOT send a group recorded later that holds an item of the same key, neither before it nor in the same request.
  Why: a single-use put and its removal are sealed (`R-SPI-75`), so the later send cannot carry the earlier one's state as a snapshot does (`R-SPI-76`); a removal sent before its put leaves the record on the other cluster for the rest of its lifespan, as when the serving cluster refuses the put (`R-APL-41`) or the controller returns it (`R-DLV-34`) and the removal goes at once (user decision; the 031 example, the controller's refusal behind its spill of `R-PRX-164`, was withdrawn in 040).
  A claim orders its groups by their random IDs, not by the time they were recorded, which is why a later group cannot join the earlier one's request either.
  Groups of different keys, and snapshots, keep the order of `R-SPI-76`, so a refused put holds back nothing but its own key.

### Returned batches, settling and releases

- **R-SPI-122** (040) WHEN a batch comes back refused with `CROSSING_CHANGE`, on either route, THE SPI SHALL, under the locks of `Guard` of the batch's entities:
  - settle the batch's obligations that `R-APL-42` or `R-SPI-123` marked, whether the refusal names them or not;
  - send again, in groups of their own, the batch's obligations that the refusal does not name, its ends among them: at once the first time, and with the backoff of `R-SPI-80` after a further refusal;
  - send again, with the backoff of `R-SPI-80`, a refused update whose attempt `R-APL-42` listed without replacing it, or for which it holds the receipts of all the items that refused it, as it then reads the update after its cluster applied them;
  - and park the other refused updates.
  WHEN the SPI applies an item from the other cluster, it SHALL make its parked groups of the item's entity and of what the item covers due again, after `R-APL-42` settled what the item replaces.
  THE SPI SHALL send a parked group again at most once per capture refresh interval otherwise.
  Why this pace: the timer only covers the rare case of a waking change that never arrives, so one refused batch per parked group and interval costs little, and a minute's delay in that case is acceptable (user decision).
  Neither the wait of a parked group nor a refusal counts towards `outbox-max-retry-time` (`R-SPI-81`), and a parked group never becomes a dead letter.
  A parked group holds back no later send of its entities (`R-SPI-76`), except a later group with an item of the same single-use key (`R-SPI-121`), and does not count as outstanding when `R-SPI-74` decides whether to send a user's state with a session.
  Why: a parked group waits for a change of the other cluster that is on its way and that settles it, so sending it sooner only adds load (user input); the retry once per refresh interval covers a change that never arrives, such as one that an administrator removed from the dead letters, and a receipt that its release deleted before the refusal came back; the ends go at once, so an end never waits for an update; a parked user group that made `R-SPI-74` attach the user's state to each resend of a session would have the serving cluster refuse each attached copy, park another obligation and send the session again at once, round after round, until the serving cluster's change arrived, which can take hours behind a spill; the backoff after the first resend bounds any other such loop.
  Rejected: retrying a refused batch in the controller's lane (`R-DLV-5`), which deadlocks when both clusters delete a user while each holds an earlier unconfirmed update of it: each refuses the other's update, and each deletion waits in the lane behind its own refused update; refusing only the crossing updates and applying the rest of the batch, which gives up applying a transaction's batch as a whole; waking parked groups when the other cluster's confirmation arrives, which the source does not see.
  Why a state of the dispatch table (`D-392`): a parked group is the state `PARKED` of `SWITCHYARD_DISPATCH`, due at the next capture refresh interval, and a split moves the unnamed obligations into new groups that keep their positions, as the claim already selects due groups, so the timer costs nothing extra.
  `DispatchStore.returned` handles a returned batch on both routes; a lock of `Guard` not taken is a certain failure on the direct route and a `503` on the proxy route, so the controller reports the outcome again.
  The backoff of a returned group counts from the latest of its creation, the time its destination was last found ready and its last return, which the column `RETURNED_AT` keeps (T-461, instead of the plan's counter of returns).
  Rejected: a table of parked groups; retrying in the controller's lane (above).
- **R-SPI-123** (restated, 040, 041) WHEN a transaction records an update, an end or a `SINGLE_USE_PUT`, THE SPI SHALL settle, in that transaction, its own obligations that the item replaces and that have no open send, dead letters included, and mark those that it replaces and that have an open send to be settled when their outcome arrives, unless it is a confirmation, or when it turns out unknown, instead of being sent again.
  Why updates too: a later update reads the entity's state when it is sent (`R-SPI-76`), so it carries what an earlier obligation of the same entity would send, and a dead letter of the earlier one stayed until an administrator removed it, while the other cluster's update already settles it (`R-APL-42`, user input).
  Why: the end removes what they would send, and a later put overwrites an earlier one; two clusters that each hold a single-use put parked ahead of their own removal of the same key (`R-SPI-121`) would otherwise wait for each other; an earlier put that comes back refused would otherwise be sent again after a later put of the same key that went on in the lane (`R-DLV-34`).
  `WriterCapture` settles through `Settling` in the recording transaction, also for the single-use writes that a rollback leaves in place (`R-SPI-44`).
  `CrossingRefusals.replacesAtRecording` decides what an update replaces: a user kind replaces an obligation of either user kind, and a sync only one of its session in the same readable form, online or offline (`A-106`).
  Why an unreadable form is kept (`D-403`): the apply errs on refusing and counts an obligation whose form cannot be read as the same session, while settling errs on sending and keeps it, as a form that cannot be read is a corrupt row, which its dead letter shows.
  (The 040 text settled only by an end or a `SINGLE_USE_PUT`.)
- **R-SPI-124** (040) WHILE an end's obligation is not confirmed, also as a dead letter, THE SPI SHALL not send a later obligation of an update of what the end covers.
  Why: a user or session created again under the ID of one that ended reaches the other cluster only after the end, which there removes the ended user's sessions too; a sign-out or deletion that became a dead letter holds that user or session on both clusters (`R-APL-40`) until an administrator sends it again or removes it.
  Keycloak creates an offline session under the ID of the online session it comes from, and creates it again under the same ID when a later request of that online session asks for offline access after the offline session ended (`PersistentUserSessionProvider.createOfflineUserSession`, `UserSessionManager`, verified on Keycloak's main branch at `46fcf1233b8`).
  Rejected: settling a stored end whose user or session exists again (earlier draft), which leaves the deleted user's sessions on the other cluster, attached to the user created again.
- **R-SPI-125** (040) WHEN the SPI has retired an obligation, sent or not, by a confirmation, settling or an administrator's removal, and has no open send of it, and the other cluster released every item whose stored list of `R-APL-42` names one of its attempts, THE SPI SHALL release it to the other cluster, in batches, by the route its batches take, authenticated with the shared secret, and send the release again until the other cluster acknowledges it.
  A dead letter is not retired, and the other cluster acknowledges a release of an obligation it holds no receipt of.
  WHEN the SPI cannot tell whether a copy can still be applied, such as an attempt with an unknown outcome or one in the queue or spill of a controller that stays unreachable, THE SPI SHALL count it as an open send and keep the release back until it can, or until the recording epoch ends.
  Why: keeping the receipts and lists of such edge cases is safe and rare, as long as releases remove most of them (user decision).
  Why: the target deletes a receipt only when no copy of its obligation can still be applied (`A-103`), and only the source knows that; an unsent obligation may have a receipt on a clone (`R-SPI-105`); a release that overtook the confirmation listing its attempt would leave the list's entry at the other cluster until Switchyard sleeps, and the other cluster releases its item only after that confirmation arrived (`R-APL-43`).
  When an outcome is unknown and when it ends follows `D-387`: an answer counts as the target extension's only with `Switchyard-Version` and a known code; an unknown outcome ends at the retry fence of `R-SPI-90`, a controller's lost queue at its new incarnation seen plus the request timeout, and a group of single-use items only is never released.
  Why calls of their own (`D-391`): `Releases` sends up to 100 obligations of a realm per call, by the route of the batches, through the controller, which passes them on without storing them (`R-PRX-165`); each capture refresh interval starts a loop that sends the next call at once, after a full call only, while more are due, and backs off from the group's retry fence on a failure; `ReleaseStore` claims due release rows with `SKIP LOCKED`, skips obligations that a local receipt list still names, and moves their due time past the send timeout, and a release row's due time starts at its group's retry fence.
  The node report reaches only the controller, not the other cluster on the direct route, and the controller needs no state for a release that its source repeats until acknowledged; at 50 items per second about 3,000 obligations retire per minute, so one call per interval would fall behind, while 100 per call keeps each of the target's transactions short (user input).
  Rejected: releases in the node report; releases piggy-backed on batches, which stop when no traffic flows; one larger call per interval, which falls behind at a high rate and holds long transactions on the target.
  Revisit: if releases lag behind retirements during long recordings.
- **R-SPI-127** (041) WHEN the other cluster answers a group with `missing_reference`, on the direct route or as the outcome the controller returns (`R-DLV-35`), THE SPI SHALL retry the group with the backoff of `R-SPI-80`, count the time towards `outbox-max-retry-time` (`R-SPI-81`), and log once per group at `WARN` the realm, the kind and the name of the missing object, the cluster that lacks it and the action: make both clusters agree, by creating it on the cluster that lacks it or by removing it on this one too; WHEN the controller forwards a batch during a cutover (`C-8`) and the target answers `missing_reference`, THE controller SHALL answer the source `queued` and report the outcome with the code by the call of outcomes, as for a forwarded `CROSSING_CHANGE`, and THE SPI SHALL retry the group the same way; a batch refused with `CROSSING_CHANGE` is handled by `R-SPI-122`, even when it also names a missing object.
  Why: an operator who makes an urgent structural edit on both clusters makes it on one first, so a change of a user that names the new role, client or group reaches the other cluster before the role does, and became a dead letter at once, which the operator then had to requeue (user input); the retry ends with a dead letter as before when the object never comes, after `outbox-max-retry-time`, so a missing object that the operator does not create costs a delay, not a change.
  Why the same limit: one limit is simpler to explain and to size than a second one for this cause (user decision).
  Why no hold-back of later groups: a later change of the same user or session replaces the retrying group, which then settles instead of being sent again, also when the refusal arrives after the later group went on in the controller's lane (`R-SPI-123`), so no older state arrives after a newer one; a group that depends on the retrying one, such as the session of a user whose creation waits for a role, gets `missing_reference` for the user and retries too (`R-APL-7`), on both routes, without the source knowing what the controller has queued; a session whose user is really gone becomes a dead letter after an hour instead of at once (user decision).
  This amends `C-8` (`CA-37`): a refusal for a missing object is no longer final.
  Rejected: holding back the later groups of the retrying group's users and sessions, which the controller's queue may already hold when the refusal arrives, and which `R-SPI-76` does not do for a group that waits for its retry.
  Why the advice names both ways: the object may be missing on the other cluster because it was removed there on purpose, which a recreation would undo.
  Why the forward answers `queued` (`D-395`): the same path as a forwarded `CROSSING_CHANGE`, so `DeliveryOutcome` and `IngestResponse` keep their values and the extension has one mapping; a queued batch needs the path through the call of outcomes anyway, so the source has one input to test.
  Rejected: an outcome `returned` with the code in `IngestResponse`, which adds a second path to the same retry.
  Revisit: if the outcome call's delay shows in the cutover's latency.
  Why the warning once per group and node (`D-397`): a bounded in-memory set of group IDs remembers it, as a column of its own needs a schema change for a log line; a second node or a restart logs it once more, which is harmless.
  Rejected: logging every retry, which repeats every backoff for an hour.
  Revisit: if operators see the line too often across nodes.
  A missing reference ranks between a queued answer and a returned crossing, so a crossing in another realm of the batch wins; on the proxy route the call of outcomes settles it as a limited retry with the same backoff and expiry (`DispatchStore.RetryLimit`), while the batch's other failures keep the plain retry; the dead letter's reason is `missing_reference <kind> <name>`.
  (The spec's text had the SPI retry a synchronous answer; the plan restated the clause so that the forward answers `queued` and the outcome follows by the call.)

### Direct sending

- **R-SPI-88** WHILE the direct route is on and the capture state is `RECORDING`, THE extension SHALL send its batches to the other cluster's apply endpoint, with the shared secret, instead of the proxy, and SHALL send to the proxy otherwise.
- **R-SPI-89** (restated, 031) THE extension SHALL send the header `Switchyard-Apply-By` with every direct send, calculated from the send's time rather than the capture's, plus `--spi-events-listener--switchyard--direct-apply-window`, `5s` by default, without making the originating user request wait for delivery (`CA-22`).
  Why: the target's fence then covers the send (`architecture.md`, the apply's fence); a larger window only pushes the next attempt later.
- **R-SPI-90** (restated, 031) WHEN a send has an uncertain result, a timeout or a reset connection among them, THE SPI SHALL defer its retry until at least the attempt's `Switchyard-Apply-By` for direct delivery or `Switchyard-Accept-By` for controller ingestion plus the clock-skew margin, including after a restart of the source.
  Expiry rules out new admission of that attempt, not earlier acceptance with a lost reply.
  Why: the first request may still run in the target and must not apply after a newer snapshot.
  Why the fence starts at the reservation (`D-371`): the reservation's fence is the later of the lock deadline plus window and skew and the send bound, narrowed at the mark to the later of the mark plus window and skew and the send deadline; a cancellation before any I/O restores the prior attempt and fence, a failure keeps the attempt ID, so a late confirmation still retires the groups, and an unanswered failure keeps its fence and retries no earlier, while a certain one drops it.
  The live dispatch claims due groups and unattempted ones before their grace; the relay claims only due ones, so later work waits for its own grace.
  Rejected: a new fence at the cancellation, which would shorten one an earlier send still needs; clearing the attempt on failure, which would let a late confirmation of a delivered batch go unmatched.
  Revisit: if the skew between nodes outgrows the configured bound.
- **R-SPI-91** IF a direct send fails, THEN THE extension SHALL NOT send the batch to the proxy.
  Why: the proxy's queue could hold an older snapshot of the entity that would overtake a newer direct send.
- **R-SPI-92** THE node report SHALL show the route each node uses and whether the node reaches the other cluster's apply endpoint, which the node checks when the route changes and while it records.
  Why the capture report (`D-305`): the node checks the other cluster with that cluster's capture report, which shows both reachability and readiness, with the shared secret that the apply also checks.
  Rejected: `/health/ready`, which may be on the management port.
  Revisit: none.
- **R-SPI-94** THE node report SHALL distinguish a configured peer URL from an absent one, independently of whether a peer check has run or succeeded.
- **R-SPI-95** (withdrawn, 031) The extension no longer counts its direct send attempts: the outbox's counts, its committed and confirmed rates and its dead letters show both routes' health (`R-STA-45`, `R-MET-27`); the node report keeps the process's incarnation and a report sequence (`R-CAP-15`).

- **R-SPI-126** (040) WHILE the route is direct, THE SPI SHALL send a batch or a release to the other cluster, live after a commit or by the relay, only while its last check of the other cluster succeeded and found it eligible (`R-SPI-92`, `R-CAP-27`); WHEN a send gets no answer from the other cluster's extension, THE SPI SHALL count the other cluster as not ready and check it again with the backoff of `R-SPI-80`, sending again only after a check succeeds.
  Why: a send into an outage ends as a timeout or an intermediate proxy's error, whose unknown outcome keeps its attempt open, with its receipts and lists, until the recording epoch ends (`A-103`), so a check that sends nothing to apply keeps them few (user input); `R-SPI-80` already sent nothing while the destination was not ready, but on the direct route the code used the check only for the retry time until 040.
  Why one gate (`D-393`): `PeerReadiness` takes over `Dispatcher`'s readiness and decides in one place whether a direct send of a batch or a release may go; after an unanswered direct send it checks the other cluster from 100 ms up to once a minute and wakes the replication when a check succeeds, and direct sends wait until both clusters store the same epoch and clone-ready marker.

### The gate of the controller's route

- **R-SPI-128** (041) WHILE the route is through the controller, THE SPI SHALL send batches to the controller, live after a commit or by the relay, only while its last check of the controller (`R-PRX-167`) found the controller's queue for the other cluster accepting batches, and SHALL send releases only while its last check found the other cluster ready, whether or not the queue accepts; WHEN the controller answers a batch with `QUEUE_FULL` or a send gets no answer from it, THE SPI SHALL count the controller as not ready, keep the groups in its outbox, read no due groups, and check the controller, one check at a time per node, with the backoff of `R-SPI-80`, from 100 ms up to once a minute; WHEN a call of the controller's outcomes (`R-APL-37`) says that the queue accepts batches again (`R-WIRE-21`), THE SPI SHALL check at once instead of at the end of the backoff; WHEN a check finds the queue accepting, THE SPI SHALL count the controller as ready and wake its relay; an answer to any other call, such as a node report, SHALL show the controller reachable but not open the gate.
  Why: without a gate each waiting group retries on its own backoff, so a full queue keeps every node's delivery slots and database busy with claims and refusals, and every login waits for a refusal, for as long as the queue stays full, which `R-SPI-81` no longer ends with dead letters (user input); a refill closes the gate again, which paces the catch-up by the controller's room.
  Why a check of its own: a group as the check needs a group the node can claim, so a node whose first due group another node holds, or that has only releases due, would never check; and a refused check would upload a batch of up to 16 MB; the check carries no body and leaves no open attempt, as the check of the direct route (`R-SPI-126`) does (user decision).
  Why the outcome call only starts a check: a delivery frees room, but the controller keeps refusing until its queue falls below three quarters of its limit (`R-DLV-36`), so a node woken by any delivery would send into a refusal; the controller alone knows when it accepts again, and as its queue falls below three quarters only by delivering, a call of outcomes follows soon after, so the nodes send again within one call instead of after up to a minute of backoff, which shortens the catch-up of `A-107`; a call built before a later refusal of the same node would reopen the gate on stale news if it opened it, so only a fresh check opens it; each call reaches one node, later calls during the catch-up reach others, and a node that receives none finds the room with its next check.
  Why releases wait only for the other cluster: the controller passes a release on to that cluster without storing it, so a release cannot go while that cluster is not ready, and the queue's room does not matter to it.
  Rejected: holding releases back while the queue refuses as well, because they rank below batches; it gives no gain for an extra rule (user decision).
  Why the held-back groups need nothing of their own: they stay pending obligations in the outbox, so `max-backlog` (`BACKLOG_TOO_LARGE`), the outbox status and the entry cut of a switch count them; a switch requested without `force` while the queue toward its target refuses is refused with `QUEUE_FULL` before its entry step (`R-PRX-168`).
  Why no reads while closed: the relay's scan reads pages of due groups every second, which over an outbox of millions of entries costs the database for nothing while no send can go.
  Rejected: pacing each group's backoff alone, which stays proportional to the backlog; a gate shared by the nodes, which needs a store of its own; the next due group as the check, for the reasons above.
  Why `ControllerReadiness` (`D-398`): a gate per node, closed at start, that probes `GET /q/switchyard/admission` only when a sender asks for it, mirrors `PeerReadiness` of `R-SPI-126`, and a `GET` without a body costs the controller one store read; a `413` with `BATCH_TOO_LARGE` is a failure of the group and leaves the gate open (`R-DLV-37`); while the gate is closed the retry time does not run, and its opening wakes the relay and the delivery.
  Rejected: a gate shared through the database.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-80` The test environments and the sandbox wake Switchyard through the proxy right after `BLUE` starts and before they clone its database, and keep the report that showed `BLUE` asleep without a record.
  Why: the push and the clone's inheritance run in every test run, and existing tests keep their batches.
  Rejected: the SPI default `RECORDING` in tests.
  Revisit: if the sandbox should start asleep like a new installation.
- `D-96` Users of a user federation without import (`L-24`) got their own milestone, 2e, after 2d: a snapshot and an apply through `UserFederatedStorageProvider`, the dynamic proxy of `D-89` around it for credential writes without events, their resync and their removal.
  Why: `L-24` weakened security guarantees, so it had to close before Milestone 2 ended, and it needed its own spec, a second wrapper and a user federation in the test environment.
  Rejected: adding it to 2d, which reopens an approved spec mid-implementation; after the former 2e, which leaves a security limitation behind work that can wait.
- `D-105` Capturing structural edits, starting with clients, through wrapped providers and model proxies as 2e does for users, gets a future milestone of its own, not scheduled.
  Why: Keycloak reaches clients through `session.clients()` and `ClientModel`, so wrappers would see every write, and fewer frozen edits shorten the migration window; open for that milestone are the references of clients, the migration of clients at startup by a newer Keycloak, and the order of a new client role before the mappings that use it.
  Rejected: adding it to Milestone 2e, which closes the gaps for users.
  Revisit: once the user model proxies prove reliable, or when users keep the migration window open longer and ask for more entities, such as clients and groups, to be replicated.
- `D-176` The closing step of a drain relies on Keycloak answering a request only after the extension's post-commit dispatch (`A-63`).
  Why: it ends a drain without a grace period.
  Rejected: waiting one dispatch timeout after the last request in flight, which lengthens every switch and stays the fallback.
  Revisit: if an endpoint answers before the dispatch.

## Assumptions

- **A-2** Persistent user sessions (the default in Keycloak 26) are enabled on both clusters.
  The operations guide tells operators to keep online sessions in the database during the migration window: with sessions only in memory, the clone holds no online sessions, and an administrator's removal of one session names no user, so the race guard does not protect the session.
- **A-3** Success events reach event listeners inline, in the request's transaction; only error events run in a separate transaction by default (`EventBuilder` in 26.8.2).
  `R-SPI-1` … `R-SPI-3` capture only success events.
  It applied to the event capture of sessions, which 031 replaced with row writes (`D-369`) (caught by the T-440 fold).
- **A-9** The plan implements the user locks of `R-SPI-13` with a fixed number of lock stripes selected by user ID, so memory stays bounded; a stripe collision only adds contention.
  The locks are not owned by a thread, because the prepare hook and the post-commit step are not guaranteed to run on the same thread.
  It applied to the withdrawn `R-SPI-13`.
- **A-12** Admin events reach the event listeners of the administered realm whether or not the realm stores admin events (`AdminEventBuilder.send` in 26.8.2), and they run in the request's transaction, so `C-3` holds for them as for user events (`A-3`).
- **A-13** An administrator signing a user out removes the user's online sessions with `backchannelLogout`, which emits no `LOGOUT` event (`UserResource.logout` in 26.8.2); only the admin event names the user, so `R-SPI-20` sends one `USER_LOGOUT` instead of a `SESSION_LOGOUT` per session.
  It applied to the withdrawn `R-SPI-20`; since 031 each removed session's row seals its own logout (`R-SML-3`) (caught by the T-440 fold).
- **A-14** Keycloak creates an offline session with the ID of the online session it comes from (`PersistentUserSessionProvider.createOfflineUserSession` in 26.8.2).
- **A-20** Keycloak removes a session in the transaction's change log and writes the removal to the cache and the database only at the commit, while admin event listeners run before the commit (`PersistentSessionsChangelogBasedTransaction` and `RealmAdminResource.deleteSession` in 26.6.4 and 26.8.2).
  The session's stored row is readable with `UserSessionPersisterProvider.loadUserSession` until the commit; the end-to-end test verifies this.
  It applied to the admin event capture of `R-SPI-21`; since 031 the deleted row names the user (caught by the T-440 fold).
- **A-21** Keycloak publishes model events synchronously in the request's transaction (`KeycloakSessionFactory.publish`), so `C-3` holds for them as for user events.
- **A-22** Some user changes have no event that names them; [Keycloak follow-ups](../keycloak-follow-ups.md) lists them with the improvements that would let the SPI capture them.
- **A-23** When a login was made only to get an offline token, Keycloak removes the online session in the same code exchange, and the `CODE_TO_TOKEN` event does not say so (`FIRST_OFFLINE_ACCESS` in `OAuth2GrantTypeBase` in 26.6.4 and 26.8.2, `KF-10`).
  The `LOGIN` event's batch has already created the online session on the target, so the code exchange's batch removes it again (`R-SPI-23`).
  It applied to the withdrawn `R-SPI-23`; since 031 the removal deletes the online session's row, which seals its logout (`R-SML-3`) (caught by the T-440 fold).
- **A-24** Each write to `SingleUseObjectProvider` that matters across clusters runs in a Keycloak transaction, and the provider's own write takes effect only at the commit (`InfinispanSingleUseObjectProviderFactory`, `RemoteInfinispanSingleUseObjectProviderFactory`, `JpaSingleUseObjectProvider` in 26.8.2).
- **A-25** Keycloak resolves the single-use store through `session.getProvider(SingleUseObjectProvider.class)` (`DefaultDatastoreProvider` in 26.8.2), so a provider of higher order can wrap the provider that would otherwise be selected.
- **A-26** `UserCacheSession` sends its invalidations from its `commit()`, after the database commit, with one call to `session.getProvider(ClusterProvider.class).notify(…)` on the node that made the change (`UserCacheSession` and `CacheManager` in 26.8.2); this holds for the embedded and the external Infinispan, so a provider of higher order can wrap it as in `A-25`.
  It also sends them after a rollback, which is harmless, because the SPI reads the current state.
  It applied to the withdrawn `R-SPI-37` and `R-SPI-38`.
- **A-27** (withdrawn) A periodic user federation sync invalidates each user it changes by ID, not the whole realm; verified for LDAP in 26.6.4 (`LDAPStorageProviderFactory` evicts each updated or removed user from the user cache), and `R-SPI-39` covers the other case.
  Withdrawn in 006: the SPI no longer reads the user cache's invalidations (`D-100`, which superseded `D-34` and `D-57`); a sync's changes to imported users go through the wrapped user provider and its user models, which capture them like any other write (`R-SPI-56`, `R-SPI-58`), and removing or unlinking the imported users of a user federation is frozen (`CA-14`).
- **A-29** The guard's lock waits behind Keycloak's own writes to the same user row, including its deletes, so a snapshot read under the guard includes every change that committed before it.
- **A-30** Two kinds of single-use records matter only on the cluster that wrote them (`OAuth2CodeParser` and `AbstractRefreshTokenProvider` in 26.8.2):
  - `code:` records hold an authorization code's data; the code marker routes its redemption to the issuing cluster while draining (`R-PRX-7`), and a cluster without the record rejects the code, so not replicating it allows no replay;
  - `refreshLock:` records serialize concurrent refreshes of one client session on one cluster for at most 15 seconds, and Keycloak removes them in a transaction of their own.
- **A-31** From 26.7, Keycloak records revoked tokens and used action tokens through `RevokedTokenProvider` (`TokenRevocationEndpoint`, `AuthenticationManager.finishedRequiredActions` and `Organizations` in 26.8.2), which `session.getProvider(RevokedTokenProvider.class)` resolves (`DefaultDatastoreProvider`), so a provider of higher order can wrap it as in `A-25`.
  Without the `stateless` feature, its provider stores them in the single-use store as `putIfAbsent(<id>.revoked, …)` (`InfinispanRevokedTokenProvider`); 26.6.4 has no `RevokedTokenProvider` and writes the same keys to the single-use store directly (verified).
  Without the `stateless` feature, its provider stores each entry in the single-use store with the key suffix `.revoked` (`InfinispanRevokedTokenProvider`); with it, a JPA provider writes the entry to the table `REVOKED_TOKEN` and bypasses the single-use store (`JpaRevokedTokenProvider`).
  No other Keycloak code writes keys with the suffix `.revoked`, so capturing at `RevokedTokenProvider` covers both modes once.
- **A-32** The `stateless` feature disables Keycloak's user cache, and enabling the user cache with it is an invalid configuration, so with `stateless` there are never user invalidations (user statement).
- **A-33** A user of a user federation without import, for example LDAP with import off, has no row in Keycloak's user table, while a live user session has a row in the session table, because persistent user sessions are enabled (`A-2`).
- **A-34** Keycloak never reuses the ID of an online session, and Keycloak's delete of a session row, by a local logout or by an applied one, waits for a pessimistic lock that another transaction holds on that row; so a snapshot read under the guard is either sent before the logout's batch or finds the session gone.
  A `SESSION_SYNC` of the other cluster that crossed a local logout would re-create the session under the ID that the logout deleted, so the logout is sealed when its row is deleted, not read again when sent, and the apply refuses such a sync while the logout is unconfirmed (`R-APL-40`) and lists it once confirmed (`R-APL-43`) (`D-380`, found in T-437 of [031](../specs/031-recoverable-recording-and-replication/plan.md)).
  An offline session takes the ID of the online session it comes from (`UserSessionManager.createOrUpdateOfflineSession`), so a new offline grant from the same online session after a revoke reuses the ID; the new offline session's sync waits until the logout is confirmed (`R-SPI-124`), so it survives on both clusters (added in the review of [018](../specs/018-queue-spill/spec.md); amended in the 040 fold, as the logout removed or dropped the new offline session until 040).
- **A-35** Keycloak commits the after-completion steps of a transaction in the order they were enlisted, and its user session provider enlists the step that writes persistent sessions when it is created; verified in 26.6.4 and 26.8.2 (`DefaultKeycloakTransactionManager`, `DefaultInfinispanTransactionProviderFactory`, `D-62`).
- **A-36** (obsolete, 031) Keycloak's `ServerConfigStorageProvider` stores a value in the database that survives a restart of the cluster, and a clone of the database carries it (available since 26.2, `D-14`).
  Obsolete since 031: the capture state lives in Switchyard's own `SWITCHYARD_STATE` table (`R-CAP-1`), which a clone carries as any table (caught by the T-440 fold).
- **A-38** A provider factory's `postInit` runs before Keycloak serves requests, so a node reads its capture record before it captures anything (`R-CAP-2`).
- **A-40** Keycloak writes the stored credentials of a user with a stored row only through the `UserCredentialStore` of the user provider (`UserCredentialManager.getStoreForUser`), verified in 26.6.4 and 26.8.2; a user's credentials removed with the user (`removeUser`) need no capture, as the `USER_DELETE` removes them on the target.
- **A-41** Keycloak casts the user provider only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: to `UserCredentialStore` (`UserCredentialManager`) and to `PartialEvaluationStorageProvider` (`GroupAdapter`, and `JpaOrganizationProvider` in 26.8.2); the experimental SCIM of 26.6.4 asks for the JPA provider by its ID and only reads through it.
  Extensions of the operator do not cast the user provider to a class, such as `JpaUserProvider`, which the dynamic proxy cannot offer.
- **A-42** Keycloak writes a success user event and an admin event to the event store in the transaction of the request, and an error user event immediately in a transaction of its own (`EventBuilder.send`, `AdminEventBuilder`), and the event store keeps the event's ID and time (`JpaEventStoreProvider`), verified in 26.6.4 and 26.8.2.
  030 found the same order and transactions in the Keycloak nightly built from `keycloak/keycloak` commit `ae9c6a33bb01a4e0e7249f610c6d97111388458b`, where Keycloak invokes the event store before the listeners.
- **A-44** The client credentials grant stores its user session only when the client enables refresh tokens for the grant (`ClientCredentialsGrantType`, verified in 26.6.4 and 26.8.2); the service-account user and its client exist on both clusters, as the database clone copies them and `C-14` freezes clients.
  The admin console's help for the setting cites RFC 6749 section 4.4.3, which says a refresh token should not be issued for this grant; 26.8.2 also logs a warning for each such token request that the setting is deprecated and will be removed ([`ClientCredentialsGrantType`](https://github.com/keycloak/keycloak/blob/26.8.2/services/src/main/java/org/keycloak/protocol/oidc/grants/ClientCredentialsGrantType.java#L121-L124)), 26.6.4 does not.
- **A-46** Keycloak casts the user models that the user provider returns only to interfaces, not to a class, verified in 26.6.4 and 26.8.2: the JPA `UserAdapter` implements `UserModel` and `JpaModel<UserEntity>`, and no code casts to it or to `JpaModel`, or checks for them; the casts to `CachedUserModel`, the cache's `UserAdapter` and `LightweightUserAdapter` apply to models that the user provider does not return.
  Extensions of the operator do not cast a user model to `org.keycloak.models.jpa.UserAdapter`.
- **A-47** Keycloak reaches federated storage only through `session.getProvider(UserFederatedStorageProvider.class)`, verified in 26.6.4 and 26.8.2: `DefaultDatastoreProvider.userFederatedStorage`, `UserStorageUtil.userFederatedStorage` (used by `UserStorageManager` and `AbstractUserAdapterFederatedStorage`) and `ExportUtils`; `UserCredentialManager.getStoreForUser` writes the credentials of a user without import there.
- **A-49** `JpaUserFederatedStorageProvider.createIndex` inserts the federated user row before every write to federated storage and not for removals, and Keycloak deletes it only with the user, its provider or its realm, verified in 26.6.4 and 26.8.2 (`D-99`).
- **A-50** The bulk JPQL writes of `JpaUserProvider` and `JpaUserFederatedStorageProvider` that bypass the wrappers' per-user methods, for example `grantToAllUsers` and the `preRemove` methods for realms, roles, clients, groups and components, run only in database migrations or frozen structural edits (`C-14`, `CA-14`); the plan verifies them per supported version.
- **A-51** A first-login import of a federated user and a first broker login add the user through the wrapped user provider before the `LOGIN` event, so the batch carries the user's `USER_UPSERT` before its `SESSION_SYNC`; the plan verifies this per supported version.
- **A-52** In 26.8.2, Keycloak writes verifiable credentials only through the `UserProvider` and `UserVerifiableCredentialFederatedStorage` methods that name the user or the issued credential, and removes expired issued credentials only through `removeExpiredIssuedVerifiableCredentials`; a verifiable credential's client scope is a structural object that the freeze covers (`C-14`); the plan verifies this per supported version.
- **A-63** Keycloak sends a request's response only after the transaction's after-completion callbacks have run, so the extension's dispatch completes before the client sees the answer; the plan verifies this per supported version (`R-PRX-44`).
- **A-65** The node name of Keycloak's node info is the transport's `localNodeName()`, the string of the node's own address, so it matches the members of the transport's view, also with `jboss.node.name` set and with any JGroups stack, verified in 26.6.4 to 26.8.2 with Infinispan 16.0.
- **A-66** Keycloak's table `JGROUPS_PING` names each member with its cache cluster, and from 26.7 its last update; it is Keycloak's internal schema, so the extension's tests cover it on each supported version.
- **A-82** (restated, 031) The obligations of one entity grow while a destination is down for days, one for each transaction that changes it, which is expected and ends when they are confirmed.
  Restated in 031 from rows written on failure (caught by the T-440 fold).
- **A-83** (obsolete, 031) Concurrent failures for one entity are rare, so several nodes writing the entries of one entity do not contend in practice.
  Obsolete since 031: each transaction inserts its own obligation, so writers never contend on another's row (caught by the T-440 fold).
- **A-85** (obsolete, 031) A first version favours a correct result over speed: a send of an entity that has an entry waits for the relay, and a relay that holds a lock delays the next send.
  Obsolete since 031: a send waits only for an attempt in flight on a shared owner (`R-SPI-76`), and direct sends run in the background (`R-SPI-118`) (caught by the T-440 fold).
- **A-86** (obsolete, 031) Keycloak's own drainer, its retention purges and its cleanup act only on rows of their own `ENTRY_KIND`.
  Obsolete since 031: Switchyard no longer writes Keycloak's `OUTBOX_ENTRY` table (`R-SPI-112`) (caught by the T-440 fold).
  Verified by: the source of 26.8 (`OutboxStore.lockDueForDrain`, `promoteStaleQueuedToDeadLetter` and the purges take the kind), and a run of 26.8.2 with the shared signals feature on (the plan's investigation 2); `OutboxIT` keeps it tested.
- **A-87** Keycloak calls the extension's shutdown lifecycle for both a serving node and a separate import process.
  Verified by: `NodeDepartureIT` observes both processes report and depart on Keycloak 26.6.4 and 26.8.2, with each import running alongside a serving process while Switchyard sleeps.
- **A-99** (031) Each supported Keycloak version can persist obligations and receipts atomically with the changes it captures and applies respectively.
  Verified by: `WriterBoundaryIT` for the source side on 26.6.4, 26.7.5 and 26.8.3 ([source boundary evidence](../specs/031-recoverable-recording-and-replication/plan.md#source-boundary-evidence-t-405)); for the target side on the same versions for the apply's own transaction, while session writes that Keycloak defers past the commit keep Keycloak's semantics ([target application evidence](../specs/031-recoverable-recording-and-replication/plan.md#target-application-evidence-t-406)).
- **A-100** (031) Source nodes have clocks synchronized closely enough to measure the initial dispatch grace period (`R-SPI-110`).
  Verified by: `R-PRE-17` checks reported clock offsets at wake and cutover, not continuously during delivery.
- **A-102** (031) On PostgreSQL, a transaction with an uncaptured write that its node no longer waits for holds a transaction ID until its commit is visible, so a snapshot taken after the node's confirmation shows it as in progress.
  Verified by: T-407; the configured transaction timeout bounds only the start of a commit, not its end, so the timeout is not the bound.
- **A-106** (041) An update of a user or session read when it is sent carries everything that an earlier obligation of the same entity would send, so settling the earlier one loses nothing: an update replaces only an obligation of the same user, or of the same session in the same form, online or offline; and a user's send reads at that moment whether it sends a `USER_UPSERT`, a `FEDERATED_USER_UPSERT` or no item (`R-SPI-24`), as the earlier obligation would have; sealed items, such as a `TOKEN_REVOKE`, are not updates and are not settled.
  Verified by: the plan checked it against the kinds that `CrossingRefusals.replaces` matches, and settling at recording uses `CrossingRefusals.replacesAtRecording`, which keeps an obligation whose form cannot be read (`R-SPI-123`); `SettleTest`, `WriterCaptureTest`.

## Verification

| Requirements | Verified by |
|---|---|
| `R-CAP-1` … `R-CAP-6` | `CaptureSwitchTest` for the record, route and post-commit notification; `StateStoreTest`, `CaptureStateViewTest`, `OperatingIT` steps 1–3, `ApplyIT` |
| `R-CAP-7` … `R-CAP-11` | `RoutingDecisionsTest`, `CloneEvidenceTest`, `CutoverTest`, `CaptureAdoptionTest`, `CaptureBarrierTest` (the pending start, the release after recording stopped), `CutoverRunTest` (refusing to stop recording before every proxy applied a return, `R-PRX-140`) |
| `R-CAP-25`, `R-CAP-28`, `R-CAP-29`, `R-CAP-32` | `DecisionWriterTest`, `RoutingDecisionsTest`, `CycleStoreTest`, `StateStoreTest`, `RouteRecoveryTest`, `SwitchRecoveryIT`, `CaptureIT`, `OperatingIT`, `OutboxIT` |
| `R-CAP-26`, `R-CAP-27`, `R-CAP-31` | `CloneBarrierTest` (extension and controller, `aClusterOfTheEpochWithoutTheSourcesMarkerIsNotEligible`), `CloneEvidenceTest`, `CloneMarkerIT`, `CloneBoundaryIT`, `RecordingDrainTest`, `WriterCaptureTest` (`aTransactionThatStartedAsleepHoldsTheConfirmationUntilItCompletes`), `AdviceTest` |
| `R-CAP-23`, `R-CAP-24` | `CaptureBarrierTest` (the start pending and frozen until every proxy applied the freeze, a joining or unavailable proxy, cancelling, a restart keeps the pending start, the release only after the stop was answered), `StatusResponseTest` (the blocking proxies), `ManagementLogTest` (`aFenceThroughTheEndpointLetsAStartBlockedByASilentProxyFinish`), `ProxyHaIT` (`aControllerWithoutItsStateReadoptsRecordingAndBothProxiesReconnect`) |
| `R-CAP-12` … `R-CAP-17` | `NodeReportsTest`, `NodeReporterTest`, `MultiNodeIT` step 2, `StatelessIT` |
| `R-CAP-33` | `NodeReporterTest` (a late report and a late fresh report, a report on time, the controller's lead measured from its answer, a changed finding) |
| `R-CAP-15` report ordering | `NodeReportsTest` (backward clock with a newer sequence, duplicates and reordered reports without refreshing liveness, timestamp fallback across a restart or without metadata) |
| `R-CAP-18` | `StatusTest`, `StatusPageTest`, `StateFileTest`, `AdviceTest`, `OperatingIT` |
| `R-CAP-19`, `R-CAP-21`, `A-87` | `NodeReporterTest`, `WireContractTest`, `NodeDepartureIT` (serving and import processes on both supported versions) |
| `R-CAP-20`, `R-CAP-22`, `R-CAP-15` | `NodeReportsTest` (matching, absent and mismatched departures, authentication and the silent fallback), `RouteRoutesTest`, `NodeDepartureIT` |
| `R-SPI-16` | `SwitchyardConfigTest` (`missingOptionDisablesSwitchyard`, `controllerUrlIsTheBaseOfTheEndpoints`) |
| `R-SPI-8` … `R-SPI-11`, `R-SPI-102`, `R-SPI-118` | `CaptureIT`, `WriterCaptureTest`, `GroupDispatchTest`, `DispatcherTest`, `DirectDeliveryTest`, `DirectDeliveryIT`, `DirectRouteIT`, `GuardIT` |
| `R-SPI-45` | `ResyncTest` |
| `R-SPI-4`, `R-SPI-5`, `R-SPI-59` | `ApplyIT`, `OperatingIT` step 5 |
| `R-SPI-28` … `R-SPI-32`, `R-SPI-43` | `GuardTest`, `GuardIT`, `MultiNodeIT`, `GuardedDispatchIT` |
| `R-SPI-1` … `R-SPI-3`, `R-SPI-9`, `R-SPI-19` … `R-SPI-23`, `R-SPI-26`, `R-SPI-27` | `CaptureIT`, `WriterCaptureTest`, `FullFidelityIT` steps 4–7, `CompletenessIT`, `FederatedUsersIT` step 6 |
| `R-SPI-33` | `FlowsIT` step 1, `SingleUseWritesTest` |
| `R-SPI-51`, `R-SPI-52` | `CompletenessIT` steps 3–4 |
| `R-SML-3` | `SamlIT`, `CaptureIT`, `WriterCaptureTest` (`deletingAUserSessionRowSealsItsLogout`) |
| `R-SPI-6`, `R-SPI-7`, `R-SPI-71` | `FullFidelityIT`, `CaptureIT`, `ApplyIT` |
| `R-SPI-46` … `R-SPI-50` | `UserProviderProxyTest`, `CompletenessIT` steps 1–2, `StatelessIT`, `FlowsIT` |
| `R-SPI-56` … `R-SPI-58` | `UserProviderProxyTest`, `UserModelProxyTest`, `FederatedUsersIT` step 5, `StatelessIT` |
| `R-SPI-24`, `R-SPI-60` … `R-SPI-64` | `FederatedStorageProxyTest`, `FederatedUsersIT` steps 1–4 and 8, `LdapIT` |
| `R-SPI-68` … `R-SPI-70` | `VerifiableCredentialsIT`, `FederatedUsersIT` step 7 |
| `R-SPI-34`, `R-SPI-35`, `R-SPI-41`, `R-SPI-44` | `FlowsIT` steps 2–3, `StatelessIT`, `SingleUseWritesTest` |
| `R-SPI-53` … `R-SPI-55` | `StoredEventsTest`, `CompletenessIT` step 5 |
| `R-SPI-98` … `R-SPI-100` | `EventTypesTest` (the compiled `EventTypes` loaded with an enum and with an interface `EventType`: built-in identity, a non-enum custom type named like a built-in, names, lookups and an unexpected failure); `NightlyEventsIT` with the pinned nightly (login, refresh and logout with their stored fields in both directions, a custom event stored through Keycloak's event store, its rollback, and no session item for it); the existing capture tests on the pinned nightly (`R-TST-22`); the [030 plan](../specs/030-event-type-compatibility/plan.md#versions-and-evidence) records the runs |
| `R-SPI-66`, `R-SPI-67` | `ItemCipherTest`, `FederatedUsersIT` steps 10–11 |
| `R-SPI-112`, `R-SPI-84`, `R-SPI-87` | `SchemaIT`, `SwitchyardSchemaTest`, `OutboxIT` |
| `R-SPI-101`, `R-SPI-108`, `R-SPI-114`, `R-SPI-119`, `R-SPI-72` | `WriterCaptureTest` (`refusesToRemoveAllSessionsOfARealmOnlyWhileRecording`, `aRolledBackWriterLeavesNoCollectorBehind`), `WriterBoundaryIT`, `ItemCipherTest`, `OutboxIT` |
| `R-SPI-73` … `R-SPI-75`, `R-SPI-78` … `R-SPI-83` | `GroupDispatchTest`, `DispatchStoreTest`, `GuardedDispatchIT`, `DispatchClaimIT`, `OutboxIT` |
| `R-SPI-76`, `R-SPI-77`, `R-SPI-90`, `R-SPI-109` … `R-SPI-111`, `R-SPI-113` | `GroupDispatchTest` (`aDirectSendWaitsForAQueuedChangeOfItsOwnerUntilItIsConfirmed`, `aQueuedChangeThatTheControllerLostIsSentDirectlyBeforeTheLaterChangeOfItsOwner`), `DispatchStoreTest`, `DispatcherTest`, `GuardedDispatchIT`, `DispatchClaimIT`, `OutcomeResourceTest`, `OutboxIT` |
| `R-SPI-103`, `R-SPI-104` | `RecoveryIT`, `SwitchRecoveryIT`, `OutboxIT` |
| `R-SPI-105`, `R-SPI-116`, `R-SPI-85`, `R-SPI-86` | `CycleStoreTest` (a sleep removes every cycle's entries, dead letters and a late commit included), `DispatchStoreTest`, `SchemaIT`, `OperatingIT` (a sleep removes `GREEN`'s receipts), `OutboxIT` |
| `R-SPI-106`, `R-SPI-107`, `R-SPI-115`, `R-SPI-117` | `DispatcherTest`, `DispatchStoreTest`, `GroupDispatchTest`, `NodeRepliesTest`, `NodeReportsTest`, `OutcomeResourceTest`, `RecoveryIT` |
| `R-SPI-121` | `DispatchStoreTest` (`aSingleUseKeysLaterGroupWaitsForTheEarlierOneUntilItIsResolved`, `aParkedGroupHoldsBackOnlyALaterGroupOfItsSingleUseKey`), `SpillIT` |
| `R-SPI-122`, `R-SPI-124`, `R-SPI-76`, `R-SPI-83` | `GroupDispatchTest` (settle, split, resend with backoff, park, wake by apply, refresh pace, no dead letter, no retry time), `DispatchStoreTest` (`anUnconfirmedEndHoldsBackTheLaterUpdatesOfWhatItCovers`, `aReturnedBatchSettlesTheMarkedSendsTheUnnamedAtOnceAndParksTheRefused`, `anApplyWakesOnlyTheParkedGroupsOfItsEntities`), `OutcomeResourceTest`, `FinalEndingsIT` |
| `R-SPI-123`, `R-SPI-83`, `A-106` | `SettleTest`, `WriterCaptureTest` (`aRecordedLogoutSettlesOrMarksTheEarlierSyncsOfItsSession`; an update settles a dead letter and an unsent obligation of the same user or session, marks an open send, and keeps the other form, a sealed kind and an unreadable form), `RecoveryCostIT` (the read of `replaceable` by owner key stays on its index at 1,000,000 entries), `SwitchRecoveryIT` (a further change on `GREEN` repairs a dead letter without a requeue) |
| `R-SPI-127`, `R-SPI-81` | `GroupDispatchTest` (retry with backoff and retry time, the `WARN` once, the dead letter after the limit, a crossing first, the same retry from an outcome call and from a direct answer), `DispatcherTest` (the direct `409`), `OutcomeResourceTest` and `DispatchStoreTest` (the limited retry on the proxy route), `FinalEndingsIT` (a user change naming a role made on `BLUE` only applies once the role is created on `GREEN`), `FreezeIT` |
| `R-SPI-128`, `R-SPI-81` | `ControllerReadinessTest` (one check per backoff, a check at once on an accepting call and none on a refusing one, only a check opens, releases gated on the peer only), `DispatcherTest` (`QUEUE_FULL`, no answer and `413`), `ReplicationTest` (no candidates read while closed, a wake on opening, a node whose first due group another node holds), `QueueFullIT` (no upload and no dead letter past the retry time, the delivery once the cluster is back) |
| `R-SPI-125` | `ReleaseTest`, `ReleaseIT` on PostgreSQL, `ReleaseRouteTest`, `GroupDispatchTest` (`aSingleUseOnlyGroupWithAnUnknownOutcomeIsNeverReleased`) |
| `R-SPI-126` | `PeerReadinessTest`, `ServingTest`, `DirectRouteIT`, `DirectDeliveryIT` |
| `R-SPI-88` … `R-SPI-92` | `DirectRouteIT`, `DirectDeliveryTest`, `DirectDeliveryIT`, `DispatcherTest` |
| `R-SPI-93` | `SourceCutTest`, `CutResourceTest`, `SourceCutCheckTest`, `SourceCutIT`, `ApplyResourceTest` |
| `R-SPI-94` | `PeerProbeTest`, `NodeReporterTest`, `DispatcherTest` (`reportsKeepTheProcessIdentityAndIncreaseTheirSequence`), `NodeReportsTest` |
| `A-99` | `WriterBoundaryIT` on 26.6.4, 26.7.5 and 26.8.3 |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the capture of logins, refreshes and logouts, the capture context and the dispatch (`R-SPI-1` to `R-SPI-16`), with `D-5`; the JVM-local user locks (`R-SPI-13` to `R-SPI-15`, `D-6`) went with the race guard.
- [002](../specs/002-single-upgrade/spec.md) added the full user snapshot and the capture from admin, user and model events (`R-SPI-6`, `R-SPI-17` to `R-SPI-27`), with `D-20`, `D-21` and `D-27`.
- [003](../specs/003-multi-node/spec.md) added the race guard (`R-SPI-28` to `R-SPI-32`, removing `R-SPI-13`), single-use records and revoked tokens (`R-SPI-33` to `R-SPI-35`, `R-SPI-41`, `R-SPI-43`, `R-SPI-44`) and the capture of user cache invalidations (`R-SPI-37` to `R-SPI-40`, `R-SPI-42`), with `D-29`, `D-31` to `D-33`, `D-38` to `D-41`, `D-43`, `D-44`, `D-51`, `D-52` and `D-62`.
- [004](../specs/004-operating/spec.md) added the capture state (`R-CAP-1` to `R-CAP-11`) and the source version (`R-SPI-45`), with `D-65`, `D-71` to `D-75`, `D-78` and `D-80`.
- [005](../specs/005-completeness/spec.md) added credential writes through the wrapped user provider, service-account sessions and stored events (`R-SPI-46` to `R-SPI-55`), and restated `R-SPI-25` and `R-SPI-43`, with `D-54`, `D-61`, `D-86`, `D-87` and `D-89` to `D-92`.
- [006](../specs/006-federated-users/spec.md) added the user provider's writes and the user model proxies, users without import, verifiable credentials and the encryption (`R-SPI-56` to `R-SPI-70`), restated `R-SPI-1`, `R-SPI-19`, `R-SPI-20`, `R-SPI-22`, `R-SPI-24` and `R-SPI-28`, and withdrew the event, invalidation and refresh paths (`R-SPI-17`, `R-SPI-18`, `R-SPI-37`, `R-SPI-38`, `R-SPI-40`, `R-SPI-42`), with `D-96`, `D-98` to `D-100`, `D-103`, `D-105`, `D-109` to `D-113` and `D-116`.
- [009](../specs/009-hardening/spec.md) added the per-node reports (`R-CAP-12` to `R-CAP-18`) and the capture of a session's state without an event (`R-SML-3`), restated `R-CAP-1`, `R-CAP-4`, `R-CAP-5`, `R-CAP-11`, `R-SPI-8`, `R-SPI-16` and `R-SPI-50`, and withdrew `R-SPI-14`, `R-SPI-15` and `R-SPI-65`, with `D-171`, `D-176` and `D-184`.
- [011](../specs/011-metrics/spec.md) restated `R-SPI-12`, which [Observability](observability.md) holds.
- [023](../specs/023-review-findings/spec.md) added `R-SPI-71` and restated `R-SPI-8`, with `D-267`.
- [026](../specs/026-durable-replication/spec.md) added the failure outbox and the direct route (`R-SPI-72` to `R-SPI-95`), with `D-302`, `D-303`, `D-305` and `D-306`, and restated `R-SPI-12`, which [Observability](observability.md) holds.
  It also added route changes to the capture record (`D-304`); `R-CAP-1` now states how nodes learn them after commit.
- [027](../specs/027-proxy-high-availability/spec.md) moved the capture state's receiving side to the controller (`CA-28`): it added the freeze barrier before recording and its pending, cancellable start (`R-CAP-23`, `R-CAP-24`) and restated `R-CAP-7`, `R-CAP-10`, `R-CAP-12`, `R-CAP-18` and `R-SPI-16`, with `D-315`.
- [029](../specs/029-node-departure/spec.md) added orderly node departure (`R-CAP-19` to `R-CAP-22`, `A-87`), with `D-309` and `D-310`, and restated `R-CAP-15`.
- [030](../specs/030-event-type-compatibility/spec.md) added the capture with either shape of Keycloak's `EventType` (`R-SPI-98` to `R-SPI-100`) and amended `A-42` with the nightly's event store; `D-332` stays in the decision log, as it shapes the apply too.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) replaced the failure outbox with a transactional outbox in Switchyard's own table, recording cycles and clone readiness: it added `R-CAP-25` to `R-CAP-29`, `R-CAP-31`, `R-CAP-32`, `R-SPI-101` to `R-SPI-121`, `A-99`, `A-100` and `A-102`, restated `R-CAP-1`, `R-CAP-3`, `R-CAP-5`, `R-CAP-7`, `R-CAP-8`, `R-CAP-11`, `R-CAP-18`, `R-CAP-20`, `R-SPI-8`, `R-SPI-10`, `R-SPI-30`, `R-SPI-72`, `R-SPI-76`, `R-SPI-77`, `R-SPI-84`, `R-SPI-85`, `R-SPI-87`, `R-SPI-89`, `R-SPI-90` and `R-SPI-93`, and `R-SPI-12`, which [Observability](observability.md) holds, and withdrew `R-SPI-25`, `R-SPI-31` and `R-SPI-95`.
  The fold also caught requirements that 031 made false without restating them: it restated `R-CAP-15`, `R-SPI-1`, `R-SPI-21`, `R-SPI-51`, `R-SPI-52`, `R-SML-3`, `R-SPI-73` to `R-SPI-75`, `R-SPI-78` to `R-SPI-81`, `R-SPI-83` and `A-82`, withdrew `R-SPI-2`, `R-SPI-3`, `R-SPI-20`, `R-SPI-22`, `R-SPI-23`, `R-SPI-26`, `R-SPI-27`, `R-SPI-33`, `R-SPI-82`, `R-SPI-86`, `R-SPI-98` and `R-SPI-100`, as sessions come from row writes (`D-369`) and the 031 outbox replaces the 026 one, and marked `A-36`, `A-83`, `A-85` and `A-86` obsolete and `A-3`, `A-13`, `A-20` and `A-23` as applying to the event capture.
  It folded `D-371` into `R-SPI-90`, `D-372` into `R-SPI-113`, `D-373` into `R-SPI-76`, `D-374` into `R-SPI-77`, `D-375` into `R-SPI-118` and `D-380` into `R-SML-3`; `D-357` to `D-369` and `D-376` stay in the decision log, as they span requirements.
- [040](../specs/040-final-endings/spec.md) added the parked groups of a returned batch, the settling of replaced obligations at recording, the end that holds back later updates of what it covers, the releases of receipts and the gate of direct sends on the check of the other cluster (`R-SPI-122` to `R-SPI-126`), restated `R-SPI-76`, `R-SPI-83`, `R-SPI-85` and `R-SPI-103`, withdrew `R-SPI-120` and revised `D-37` and `D-366`.
  The fold also restated `R-SPI-44` and `R-SPI-113`, which 031 and 040 made false without restating them, amended `R-SPI-43` and `A-34` and the Whys of `R-SML-3`, `R-SPI-60` and `R-SPI-121`, and folded `D-392` into `R-SPI-122`, `D-393` into `R-SPI-126` and the extension's part of `D-391` into `R-SPI-125`; `D-387` and `D-391` stay in the decision log, as they span the capture, the apply and the controller.
- [041](../specs/041-final-endings-follow-ups/spec.md) added the retry of a missing reference (`R-SPI-127`), amending `C-8` (`CA-37`), the gate of the controller's route (`R-SPI-128`) and `A-106`, and restated the settling at recording for updates (`R-SPI-123`, `R-SPI-83`) and the retry time, which a `QUEUE_FULL` restarts (`R-SPI-81`); the fold amended the Why of `R-SPI-113` and took the plan's restatement of `R-SPI-127` for a forwarded batch; it folded `D-395` and `D-397` into `R-SPI-127`, `D-398` into `R-SPI-128` and `D-403` into `R-SPI-123`.
- A fix outside a feature, after a CI run on `main` that refused a wake with `CLOCK_DIFFERS` after a late first report, added the fresh report after a late one (`R-CAP-33`) and restated the rejected quicker retry of `R-PRE-17`.
- A fix outside a feature, after slow requests refused wakes with clocks in sync, restated `R-CAP-33` to measure the controller's lead from its answer and to send a fresh report when that changes the clock finding (`R-PRE-17`).
