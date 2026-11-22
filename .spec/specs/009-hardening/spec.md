# 009 Hardening

Status: draft, a conversation starter; not reviewed.

## Goal

Every operator is a first-time operator, and the upgrade has to work the first time (`C-16`, `D-128`): Switchyard checks the setup before it acts and says what to do next.
An operator under pressure sees why a cluster falls behind and can act on it, and a security reviewer can approve Switchyard for production without conditions that only code changes can meet.
The findings come from the stakeholder walkthroughs after Milestone 2e, by an on-call SRE, a security reviewer, a Keycloak maintainer and a migration consultant.

## Scope

In scope: changes to the extension's and the proxy's behaviour, with their tests and docs, and the emergency path when the proxy fails while Switchyard records, a forced rollback or a bypass at the load balancer, moved from [008](../008-adoption/spec.md).

Out of scope:

- Documentation that needs no code change, the readiness check through the extension's endpoint and the status page's self-refresh ([008](../008-adoption/spec.md)).
- CI, release signing and the supply chain ([007](../007-release/spec.md)).
- Metrics, in Milestone 2g ([011](../011-metrics/spec.md)).

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHEN an operator asks for a preflight check, and before every wake and cutover, THE proxy SHALL check both clusters and report each failed check with the next step: the extension is loaded in the same version on every node, the shared secret and the encryption key ID match, the health endpoint answers, forwarded headers are trusted, `BLUE` and `GREEN` don't share a cache cluster, both Keycloak versions are supported, and the clocks agree; a wake or cutover refuses while a check fails.
- THE proxy's status page SHALL show, for the current state, what the operator can do next and what is blocking it, with the command for each step: for example "GREEN is ready and 0 batches are pending: you can switch", "BLUE is not ready: check its health endpoint", "3 batches were rejected: read the authenticated status to resync them", or a failed preflight check with its fix.
  The page stays read-only: it shows the commands to copy and has no buttons that act.
  It keeps the self-refresh of [008](../008-adoption/spec.md), and its link to turn the refresh off lets an operator copy a command.
  The page runs no preflight check itself; it shows the result of the last one.
- THE status page SHALL show the counters of each cluster next to its pending batches: delivered, in flight, failed, rejected, dropped items, held requests and hold timeouts, and the age of the oldest pending batch.
  Like today (`D-84`), the page needs no credentials, so it shows no batch or user IDs, realms, reasons, errors or versions; the advice points to the authenticated status JSON for them, which carries the same advice with the details.
- WHEN a cluster's extension reports a Switchyard version other than the proxy's (`R-STA-9` of [008](../008-adoption/spec.md)), THE proxy SHALL refuse to wake capture and to start a cutover with `409`, naming both versions, and SHALL refuse batches from that extension, so its log names both versions (`D-168`).
- WHEN the proxy refuses a request with `409` or `503`, THE answer SHALL name the reason and the next step.
- THE status JSON and every refusal SHALL carry a stable, documented code for each state, piece of advice and refusal reason, and the status JSON a schema version, so automation keeps working across Switchyard releases.
- THE proxy SHALL keep a timeline of the upgrade, each change of mode and capture state with its time, the duration of each drain and the counters at each switch, and the status JSON SHALL show it, so an operator can hand a report to the sign-off.
- WHEN a cluster applies the single-use record of a used client assertion or JWT authorization grant from a Keycloak version with the other key format (`L-29`), THE extension SHALL store it under the keys its own version looks up: a bare token ID from 26.6 under each validator's prefix on 26.7 and later, and a prefixed one without its prefix on 26.6.
- WHILE the mode is `BLUE` or `GREEN`, WHEN the proxy accepts a batch, THE proxy SHALL answer the SPI once it has queued the batch, and deliver it to the target in the background, instead of after the target applied it; WHILE draining, it SHALL keep delivering before it answers, as today (`D-67`).
  Why: the SPI's dispatch timeout of 300 ms then covers only the way to the proxy, not the target's database latency, its JVM and the batches queued before it, so a slow or busy target no longer costs a change when the timeout runs out, and the caller and the race guard's lock no longer wait for the target's apply.
  It amends `C-8`, which delivers before it answers, bounded by the forward timeout, and moves `D-67` from Milestone 3 to 009.
  Why not while draining: both clusters serve traffic then, and the per-request hold covers only the sessions of queued batches, not a fresh login after a password change, bearer-token and admin REST calls, or single-use records such as device codes, `request_uri`, action tokens and CIBA; delivering before answering keeps these causal without widening the hold.
  A failed delivery then shows in the proxy's log and status, not next to the request in Keycloak's log, so the batch ID and the trace have to link them.
- THE end-to-end tests SHALL await replication explicitly, since the proxy's answer no longer implies it outside draining: with Awaitility on the target's state, or through a flush endpoint on the proxy's management interface that returns once every batch pending at that time has been applied at its target or failed; the plan chooses.
- WHEN a delivery to a cluster fails with a status other than `204` or `422`, or times out, THE proxy SHALL log a `WARN` with the cluster, the status and the sequence ID, at most once per cluster and status for a given time, instead of only at `DEBUG`.
- WHEN a request to the proxy's management interface or to the extension's endpoint fails authentication, THE receiver SHALL log a `WARN` with the caller's address, rate-limited.
- WHEN a cutover, sleep, wake, capture or purge succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state, so an audit can tell who acted.
- WHEN the proxy or the extension starts with a shared secret shorter than an agreed minimum, THE component SHALL refuse to start.
- WHEN the extension's proxy URL or the proxy's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` at startup.
- THE end-to-end tests SHALL cover TLS between the extension, the proxy and the clusters, and on the proxy's public port.
- THE end-to-end tests SHALL cover a SAML client like the OIDC ones: a login on one cluster, the session used across the switch on the other, single logout, and a rollback.
- WHEN a SAML single logout spans several applications and the switch happens between its steps, THE chain SHALL complete on either cluster, or the operations guide SHALL name the limitation.
- WHEN an operator requests `GREEN` while the mode is `BLUE`, or `BLUE` while it is `GREEN`, THE proxy SHALL enter the draining mode toward the requested cluster and switch to it once a configurable drain time has passed, 60 seconds by default, under the same refusals as today (`R-PRX-12`).
  A request for the mode it came from during the drain returns at once; the explicit draining modes stay available.
  The status shows the drain and the time left, the timeline records it, and the state file keeps the deadline, so a restarted proxy finishes the drain.
  A login still open on the drained-from cluster when the drain ends starts again on the requested one.
  Why a fixed time: it is simple to explain and to show in a demo; ending the drain once no request was routed back by a login marker for a while was considered and left for later.
- WHILE both clusters sleep, THE proxy SHALL add no markers to the `AUTH_SESSION_ID` cookie or to authorization codes, and keep stripping the markers of requests, so that once the logins started while it recorded have ended, the operator can remove the proxy from the traffic path without breaking a login.
- THE proxy SHALL keep in its state file when the capture state last changed, apart from the mode, and the status SHALL show it as recording or sleeping since that time.
  The advice uses it twice: after a wake, it says to clone a cluster's database only once the capture refresh interval has passed; after a sleep, which is also when the last marker was issued, it says when removing the proxy is safe, once Keycloak's login timeout has passed.
- WHEN a node acts on a capture state, at startup, after the cluster event of a change and at each capture refresh interval, THE extension SHALL report to the proxy its node name, its capture state and its view of the cache cluster, with the view's ID and its members; and THE status SHALL show per cluster how many nodes record out of all the members of the reported views, and name the members that have not reported or report another state.
  The advice then says to clone a cluster's database once all its members record, instead of after one capture refresh interval, and a cutover can refuse while a member does not record.
  Why: a node follows a change within a second, through one cluster event and one database read, but nothing shows it today, so the guides ask the operator to wait the full interval, 60 seconds by default, to cover a lost event.
  Why each node's view: the proxy reaches one node per request behind a cluster's load balancer and does not know how many nodes there are, so the reported states alone do not show a node that never reported; the views name the nodes to expect, and the proxy assembles them.
  Why not a row per node in `SERVER_CONFIG`: it would leave data behind in a sleeping cluster, and stale rows of nodes that are gone.
  Alternative: each node keeps its state in a replicated Keycloak cache under its node name, and the node that answers the capture report returns every member with its state, so no node reports to the proxy; it depends on Keycloak's internal caches, and in a split brain it shows only one partition.
  A node whose report is older than two refresh intervals counts as not reporting.
  WHEN the nodes of a cluster report different views, THE status SHALL show the cluster as split, with the nodes of each view, and advise not to clone or switch until the cache cluster has merged.
  Why: in a split brain, each partition sees only its own members, and a missed capture change is most likely then.
- WHEN an operator forces a rollback while the target's queue is not empty, THE proxy SHALL switch traffic, keep the queue, and report what was not yet applied, so the operator can resync it.
- THE operations guide SHALL say how to set the extension's dispatch timeout and the proxy's forward timeout when a cluster is far from the proxy, as in a switchover between regions, for each of the two phases: in modes `BLUE` and `GREEN` the dispatch timeout has to exceed the round trip between a Keycloak node and the proxy and the wait for the race guard's lock; while draining, it also has to exceed the forward timeout, for each cluster, since a switch reverses the directions.
- THE extension SHALL send its dispatch timeout with each batch, and THE preflight check SHALL report a cluster whose dispatch timeout leaves too little time over the round trips the proxy observed and, for the draining phase, the proxy's forward timeout, with the setting to raise (`C-16`).
- WHEN the proxy is asked to stop, THE proxy SHALL report not ready on a readiness endpoint of its management interface and keep serving for a shutdown delay, 1 second by default, then stop accepting connections and let the requests in flight finish within a shutdown timeout, between 10 and 25 seconds by default, before it stops.
  Why: a load balancer or a Kubernetes Service takes a moment to stop sending requests to an instance that is stopping, so without the delay these requests fail, and without the timeout a stop cuts off logins and token requests in flight.
  The plan chooses the defaults within Kubernetes' default grace period of 30 seconds, and checks Quarkus' graceful shutdown, `quarkus.shutdown.delay-enabled`, `quarkus.shutdown.delay` and `quarkus.shutdown.timeout`, with its health extension for the endpoints.
- THE proxy SHALL offer liveness, readiness and startup endpoints on its management interface, without the shared secret, and THE Kubernetes example SHALL probe them instead of opening a TCP connection to the management port.
  Why: an open port shows only that the process listens, not that the proxy has read its state file and serves; health endpoints are what Kubernetes and load balancers expect from a cloud-native service.
  The readiness says whether the proxy serves public traffic, not whether the clusters are ready, so a cluster that is down does not take the proxy out of the load balancer.
- WHILE Switchyard sleeps, THE operator SHALL be able to replace the proxy with a rolling update, which starts the new instance and waits until it is ready before it stops the old one, so that public traffic sees no gap; the Kubernetes example SHALL use this strategy instead of `Recreate`, with a `ReadWriteMany` state volume, which both instances mount, so the new one reads the mode from the state file, and the operations guide SHALL say to update the proxy only while Switchyard sleeps, as today (`D-60`, `D-130`).
  Why: with `Recreate`, the old instance stops before the new one is ready, so every replacement of the proxy, such as its own upgrade between Keycloak upgrades, is a short outage of Keycloak; a zero-downtime upgrade tool must be upgradable without downtime itself.
  Why only while sleeping: a recording proxy holds the queue and sequences the batches, so two instances must not record at once.
- THE proxy SHALL close each pooled connection to a cluster once it has been open for a maximum lifetime, by default 2 minutes, set by an option such as `switchyard.connection-max-lifetime`, and finish the requests on it first.
  Why: a Kubernetes Service, like any TCP load balancer, picks a node per connection, and the proxy keeps its connections open, so a node that restarts or joins the cluster gets requests only once the proxy opens new connections; with a lifetime, the load spreads again within minutes.
  Why 2 minutes: the pool holds up to 256 connections per cluster, so it opens about two new connections per second at most, a negligible cost even with TLS.
  Alternatives: a headless Service with balancing by requests in flight in the proxy, which needs DNS refresh and health per node, and which a service mesh already offers; no lifetime, which leaves a new node idle under constant load.
- THE proxy's connection pool for deliveries to each cluster SHALL hold as many connections as `switchyard.delivery.concurrency` allows batches in flight.
  Why: the deliverer uses Vert.x's default pool of 5 connections per host, so with the default concurrency of 8 three batches wait in the client's queue, possibly against their timeout, and a concurrency above 5 has no effect.
  A test with a concurrency above 5 checks that as many deliveries reach a slow cluster at once.
- THE extension SHALL drop the option `--spi-events-listener--switchyard--default-capture-state`: a new installation always sleeps until the proxy sets a capture state.
  Why: the proxy keeps the desired capture state and sets it on each cluster, so the option is a second source of truth that only applies until then; no test, sandbox or guide relies on it, and one option fewer is one fewer to explain and to get wrong.
  It amends `R-CFG-7` of [004](../004-operating/spec.md); the option `capture-refresh-interval` stays.
  Alternative: keep it for a cluster that should record from its very first start, which the proxy already does once it reaches the cluster.
- WHEN the proxy sets a cluster to sleep, THE extension SHALL remove its capture record from `SERVER_CONFIG` instead of storing `SLEEPING`, and the other nodes SHALL read a missing record as sleeping.
  Why: with the default capture state gone, a missing record already means sleeping, so a sleeping cluster keeps nothing of Switchyard in its database, and removing Switchyard is to let it sleep and take the extension out.
  The capture report then shows a sleeping cluster without a record and without its age; the proxy's state file keeps since when it sleeps, as above.
  Alternative: keep a `SLEEPING` record, which shows its age on the status page, but leaves a row behind that an administrator has to find and delete by hand.
- WHEN the delivery of a batch keeps failing with an error, a timeout or a status other than `204` and `422` for longer than a maximum retry time, by default 5 minutes, set by an option such as `switchyard.delivery.max-retry-time`, THE proxy SHALL stop retrying it, count it as failed, and log a `WARN` with the resync body of its users and sessions, as for a batch dropped on a graceful stop.
  Only the time while the target is ready counts, so an outage of the target drops nothing.
  Why: today the proxy retries without limit, so a batch that always fails, for example with a `500` from a bug in the apply, blocks the later batches of its users and sessions for good, and a drain never ends; a failed batch shows on the status page and can be resynced once its cause is fixed.
  Why 5 minutes: longer than a node's restart behind a ready load balancer, and short enough that a blocked drain shows within one window.
  Alternative: a maximum number of attempts, which depends on the backoff and says less to an operator than a time.
- WHEN the proxy starts with a property `switchyard.*` or an environment variable `SWITCHYARD_*` that maps to no option, THE proxy SHALL refuse to start, name each unknown option and the closest valid one, and for an option that a release removed or renamed, say so and name its replacement.
  Why: a misspelled or outdated option is ignored today and its default applies, so a misconfiguration, such as a cluster URL or a timeout that does not take effect, shows only during the upgrade; refusing to start shows it when the operator sets it.
  The plan checks what SmallRye Config already rejects; environment variables need a check of their own, since a framework cannot map an unknown one back to a property name unambiguously.
  The end-to-end environment and the sandbox set only valid options.
- THE extension SHALL take the base URL of the proxy's management interface, such as `https://proxy:9000`, in an option such as `--spi-events-listener--switchyard--proxy-url`, and add the path of each endpoint itself, instead of the full URL of the events endpoint in `ingestion-url`.
  Why: the path `/q/switchyard/events` is fixed by Switchyard, so an operator has to copy it into every cluster's configuration and can get it wrong, and the per-node capture reports above need a second endpoint on the same proxy.
  It amends `R-CFG-3`; `ingestion-url` is removed, and the extension names its replacement when it finds it, as the check of unknown options below does for the proxy.
  Alternative: keep `ingestion-url` and derive the other endpoints from it, which keeps a path in the option that no operator can choose.
- THE extension SHALL report its unknown options `spi-events-listener--switchyard--*` as far as Keycloak lets a provider see them, best effort.
  The plan checks what Keycloak offers, such as the provider's declared configuration metadata; without support, this requirement is dropped rather than worked around.

## Open questions

- Workflows (`L-28`): workflows that an event starts directly may be fine, since they run once on the serving cluster, but scheduled steps are the problem.
  Could Switchyard pause workflows on both clusters while it records, only record the events that would start or advance them, and let the serving cluster run them once the window ends?
  Or pause only the scheduled task that runs due steps, replicate the rows of `WORKFLOW_STATE` like other user data, and let the serving cluster catch up afterwards?
  How does a pause interact with Keycloak's own scheduling, and with steps that are due for hours, such as disabling inactive users?

- Which preflight checks can the proxy run itself, and which need a new read-only endpoint in the extension, such as one that reports its version, the key ID, the cache cluster's name and the node's clock?
- Can an operator override a failed preflight check, and how?
  An override would need to name the check and be logged with the caller (`D-128`).
- Is there a read-only fit check that runs against a deployment before Switchyard is installed, for example a command that lists custom providers of the types Switchyard wraps, user-managed access in use, and the database, or is that a documented checklist?
- Does the timeline survive a restart of the proxy, in the state file?
- Does the age of the oldest pending batch need a timestamp per queued batch, which the queue does not keep today?

- A forced rollback breaks the guarantee that the target holds all changes before it gets traffic: is it worth it, or is bypassing the proxy at the load balancer the emergency path?
  A bypass depends on the operator's load balancer, so the guide could only describe what to do around it: block the extension's endpoints, and resync what the queue held; the proxy itself can already be removed between upgrades.
- How does an operator find the users to resync after a rejected batch, when the proxy cannot read the encrypted items (`D-97`) and the source logged nothing: does the source extension log the user IDs of each batch, and at which level, given that they are personal data?
- SAML single logout: Keycloak keeps the progress of a front-channel logout chain in the user session while it redirects the browser from one application to the next, and removes the session at the end.
  Does a switch mid-chain work with the replicated notes, given that the session is being removed, or does the proxy have to send the chain's steps back to where it started, like a login?
  Does a back-channel SOAP logout from an application behave like an OIDC back-channel logout?
- What is the minimum length of the shared secret, and does the check count bytes of a Base64 value like the encryption key?
- Does the extension refuse to capture, or only warn, on a Keycloak version that no test covers?
- Does the status page get an option to require the secret, or to turn it off?
- Per-node capture reports: does Keycloak let a provider read the cache cluster's members, and the view's ID, with names that match the node names the nodes report, also with a cache stack other than JGroups' default, and does a cluster without a cache cluster, such as a single node, report itself as the only member?
- Rolling update of the proxy: does kind offer a `ReadWriteMany` volume for the example's CI job, and do two instances that share the state file need a lock, given that a sleeping proxy writes it only on a change of mode or capture state?
  And what stops a rolling update while Switchyard records: only the guide, or a proxy that refuses to start while another instance records?
- Does a node that dies between its commit and its dispatch need a mitigation, or only a known limitation?
