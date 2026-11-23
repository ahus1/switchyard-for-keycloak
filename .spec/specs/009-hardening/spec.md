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
- Pausing Keycloak's workflows while Switchyard records, which needs the events that start or advance them buffered and replayed on the serving cluster afterwards (`L-28`); a future idea.

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHEN an operator asks for a preflight check, and before every wake and cutover, THE proxy SHALL check both clusters and report each check with its status, `OK`, `WARN` or `ERROR`, and for a check that is not `OK` the next step: the extension is loaded in the same version on every node, the shared secret and the encryption key ID match, the health endpoint answers, forwarded headers are trusted, `BLUE` and `GREEN` don't share a cache cluster, judged by the members of the reported views and not by the cache clusters' names, which the two often share on purpose, and the nodes' clocks agree with the proxy's.
  The preflight check blocks nothing: a wake or cutover proceeds whatever its result, and the status and the advice show it.
  Why: blocking would need an override for a check that misjudges a deployment, and an override would need its own authentication and audit; blocking with an override is a future idea.
  This deviates from `C-16`, which asks Switchyard to refuse a wake, drain or switch while a check fails; the plan records it as a deviation.
- WHEN a cluster runs a Keycloak minor release that no Switchyard test covers, THE preflight check SHALL warn, naming the version and the tested minor releases, without refusing a wake or cutover.
  A patch release of a tested minor release passes without a warning, and the extension captures on any version as on a tested one: Switchyard supports a minor release with all its patches and does not bring out a release for each patch.
  Why only a warning for a minor release: operators want to try Switchyard with a new Keycloak minor release before Switchyard tests it; an option to refuse it is a future idea.
- WHEN the preflight check runs, THE extension SHALL report through its preflight endpoint the enabled workflows of each realm that could run twice or not at all across a switch (`L-28`), and THE preflight check SHALL warn, naming the realm, the workflow and why, without refusing a wake or cutover.
  Problematic: a workflow with a step whose `after` is a positive duration, such as disabling inactive users after 90 days, a workflow with a `schedule.after`, which activates it periodically for all eligible resources on each cluster, and a workflow with scheduled steps in `WORKFLOW_STATE`; a workflow whose steps all run at once after an event runs on the serving cluster only.
  The extension reads them through Keycloak's `WorkflowProvider.getWorkflows()`, `Workflow.getSteps()` with `WorkflowStep.getAfter()`, the workflow's configuration and `WorkflowStateProvider.hasScheduledSteps()`, the same in 26.6.4 to 26.8.2; these are in Keycloak's private SPI, so the extension's tests cover them on each version.
  A workflow without a delay still writes a row to `WORKFLOW_STATE` for each step and removes it at the end; a step that fails leaves its row behind, and the scheduled task runs it again on either cluster, so the check reports the rows too.
  Why only a warning: the operator decides whether to disable a workflow for the window, or to accept a step that runs twice or not at all.
- THE preflight check SHALL take each fact from one of two sources:
  - what the extension holds itself and can differ between nodes, such as the Switchyard version, the encryption key ID, the Keycloak version, the dispatch timeout and the node's clock, its time when it sends the report, which the proxy compares with its own on receipt, from the per-node reports below, so that every node is checked, not only the one a request reaches;
  - what lies outside the extension and is shared by the cluster, in its database, such as the workflows, from a new read-only endpoint of the extension, the preflight endpoint, which the proxy calls with the shared secret as a bearer token and any node answers.

  Why two sources: the proxy reaches one node per request behind a cluster's load balancer, so an endpoint alone would check a random node, while the reports already reach the proxy from every node; facts in the database are the same on every node, and reading them at every report interval would load the database for nothing.
- WHEN the preflight check runs, THE preflight check SHALL also report how the deployment fits Switchyard, as `WARN` with the limitation or the guide's section: custom providers of the SPIs the extension wraps, the user provider, the federated storage and the event store, and whether the wrapper is bypassed by selecting one by option; user-managed access in use in a realm, while `L-26` is open; Keycloak workflows, as above; and a database other than PostgreSQL, on which Switchyard's tests do not run.
  The facts shared by the cluster come from the preflight endpoint, and the providers each node loads from its report.
  Why: the extension can be installed asleep, without any effect on Keycloak, so the same check serves as a fit check before an operator plans an upgrade, and the status page shows it; a separate command or a checklist alone would duplicate it.
- THE proxy's status page SHALL show, for the current state, what the operator can do next and what is blocking it, with the command for each step: for example "GREEN is ready and 0 batches are pending: you can switch", "BLUE is not ready: check its health endpoint", "3 batches were rejected: read the authenticated status to resync them", or a failed preflight check with its fix.
  The page stays read-only: it shows the commands to copy and has no buttons that act.
  It keeps the self-refresh of [008](../008-adoption/spec.md), and its link to turn the refresh off lets an operator copy a command.
  The page runs no preflight check itself; it shows the result of the last one.
- THE status page SHALL show the counters of each cluster next to its pending batches: delivered, in flight, failed, rejected, dropped items, held requests and hold timeouts, and the age of the oldest pending batch.
  The queue keeps the time it accepted each batch, in memory like the batch, and the age is that of the first open batch of the cluster's queue; the plan drops the age if this proves more than a field set at enqueue.
  Like today (`D-84`), the page needs no credentials, so it shows no batch or user IDs, realms, reasons, errors or versions; the advice points to the authenticated status JSON for them, which carries the same advice with the details.
- WHERE an operator turns on the option to require the secret for the status page, which is off by default, THE proxy SHALL show a request without the secret only the name Switchyard, the logo and that the proxy runs, and nothing about the environment: no clusters, modes, versions, counters, advice or timeline.
  With the secret as a bearer token, the page shows in full.
  Why: the page is public by default, as today (`D-84`), so an operator can open it in a browser without a token; where the proxy's management port is reachable by others, the option hides what the page tells about the deployment.
- WHEN a cluster's extension reports a Switchyard version other than the proxy's (`R-STA-9` of [008](../008-adoption/spec.md)), THE proxy SHALL refuse to wake capture and to start a cutover with `409`, naming both versions, and SHALL refuse batches from that extension, so its log names both versions (`D-168`).
- WHEN the proxy refuses a request with `409` or `503`, THE answer SHALL name the reason and the next step.
- THE status JSON and every refusal SHALL carry a stable, documented code for each state, piece of advice and refusal reason, and the status JSON a schema version, so automation keeps working across Switchyard releases.
- THE proxy SHALL keep a timeline of the upgrade, each change of mode and capture state with its time, the duration of each drain and the counters at each switch, and the status JSON SHALL show it, so an operator can hand a report to the sign-off.
  THE proxy SHALL keep the timeline in its state file, so it survives a restart, and keep it across sleeps and wakes; WHEN an operator clears it through the authenticated management interface, THE proxy SHALL start a new timeline whose first entry records the clearing, with the caller's address.
  Why not clear it at each sleep: the timeline is what an operator analyzes after an upgrade, also after a rollback days later, and a sleep would lose it before then.
  THE proxy SHALL keep at most the latest 1,000 entries, drop the oldest beyond that, and show how many it dropped since the last clearing.
  Why 1,000: an upgrade adds a few entries, so the limit holds hundreds of upgrades and only bounds a timeline that nobody clears, such as one of a test environment that switches in a loop, at a state file of a few hundred kilobytes.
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
- WHEN the proxy or the extension starts with a shared secret shorter than 32 bytes in UTF-8, THE component SHALL refuse to start, naming the option and the minimum.
  Why 32: it is the length of an AES-256 key, as of the encryption key (`D-97`), so both components share one constant; the secret is compared as text and never decoded, so the check counts the bytes of the value as given, not of a decoded Base64 or hex value.
  The guides' `openssl rand -hex 32` gives 64 characters, 256 bits of randomness; the minimum rejects a short password typed by hand, and a value of 32 hex characters still carries 128 bits.
- WHEN the extension's proxy URL or the proxy's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` at startup.
- THE end-to-end tests SHALL cover TLS between the extension, the proxy and the clusters, and on the proxy's public port.
- THE end-to-end tests SHALL cover a SAML client like the OIDC ones: a login on one cluster, the session used across the switch on the other, single logout, and a rollback.
- WHEN a SAML single logout spans several applications and the switch happens between its steps, THE chain SHALL complete on either cluster, or the operations guide SHALL name the limitation.
  The plan starts with an investigation: Keycloak keeps the progress of a front-channel logout chain in the user session while it redirects the browser from one application to the next, and removes the session at the end; does a switch mid-chain work with the replicated notes, or does the proxy have to send the chain's steps back to where it started, like a login?
  It also checks whether a back-channel SOAP logout from an application behaves like an OIDC back-channel logout.
- WHEN an operator requests `GREEN` while the mode is `BLUE`, or `BLUE` while it is `GREEN`, THE proxy SHALL enter the draining mode toward the requested cluster and switch to it once a configurable drain time has passed, 60 seconds by default, under the same refusals as today (`R-PRX-12`).
  A request for the mode it came from during the drain returns at once; the explicit draining modes stay available.
  The status shows the drain and the time left, the timeline records it, and the state file keeps the deadline, so a restarted proxy finishes the drain.
  A login still open on the drained-from cluster when the drain ends starts again on the requested one.
  Why a fixed time: it is simple to explain and to show in a demo; ending the drain once no request was routed back by a login marker for a while was considered and left for later.
- WHILE both clusters sleep, THE proxy SHALL add no markers to the `AUTH_SESSION_ID` cookie or to authorization codes, and keep stripping the markers of requests, so that once the logins started while it recorded have ended, the operator can remove the proxy from the traffic path without breaking a login.
- THE proxy SHALL keep in its state file when the capture state last changed, apart from the mode, and the status SHALL show it as recording or sleeping since that time.
  The advice uses it twice: after a wake, it says to clone a cluster's database only once the capture refresh interval has passed; after a sleep, which is also when the last marker was issued, it says when removing the proxy is safe, once Keycloak's login timeout has passed.
- WHEN a node acts on a capture state, at startup, after the cluster event of a change and at each capture refresh interval, THE extension SHALL report to the proxy its node name, its capture state, the name of its cache cluster, its view of the cache cluster, with the view's ID and its members, the cache clusters that share its database, and the facts of the node that the preflight check needs, as above; and THE status SHALL show per cluster how many nodes record out of all the members of the reported views, and name the members that have not reported or report another state.
  With multi-cluster v2 (the feature `stateless`), several Keycloak clusters, each with its own cache cluster, share one database, and the nodes of each register in the database's membership table under their `cache-embedded-cluster-name`; `BLUE` or `GREEN` is then all the Keycloak clusters on its database, behind the one URL the proxy knows, so the proxy needs no configuration of its own for them.
  THE extension SHALL read the cache clusters that share its database, and their members, from Keycloak's membership table `JGROUPS_PING`, read-only, ignoring rows older than 60 seconds as Keycloak 26.8 does; with a discovery other than JDBC_PING, Keycloak's default, the table has no rows, and the node reports only its own cache cluster and view.
  Why the table: no Keycloak API lists the other cache clusters (explored in 26.6.4 to 26.8.2); `getNodeInfo()` names only the node's own; the table is Keycloak's internal schema, so the extension's tests cover it on each supported version, and its column `last_update` exists only from 26.7, which brought multi-cluster v2, so on 26.6 the extension reads no staleness and reports only its own cache cluster.
  THE status SHALL group the nodes of a cluster by cache cluster, and show a cache cluster that shares the database but from which no node has reported as not reporting.
  The advice then says to clone a cluster's database once all its members record, instead of after one capture refresh interval, and a cutover can refuse while a member does not record.
  Why: a node follows a change within a second, through one cluster event and one database read, but nothing shows it today, so the guides ask the operator to wait the full interval, 60 seconds by default, to cover a lost event.
  Why each node's view: the proxy reaches one node per request behind a cluster's load balancer and does not know how many nodes there are, so the reported states alone do not show a node that never reported; the views name the nodes to expect, and the proxy assembles them.
  Why not a row per node in `SERVER_CONFIG`: it would leave data behind in a sleeping cluster, and stale rows of nodes that are gone.
  Alternative: each node keeps its state in a replicated Keycloak cache under its node name, and the node that answers the capture report returns every member with its state, so no node reports to the proxy; it depends on Keycloak's internal caches, and in a split brain it shows only one partition.
  A node whose report is older than two refresh intervals counts as not reporting.
  Source, explored in Keycloak 26.6.4 to 26.8.2 with Infinispan 16.0: the node name is `InfinispanConnectionProvider.getNodeInfo().nodeName()`, and the view's ID and members come from the transport of the embedded cache manager, reached through one of Keycloak's caches, as `Transport.getViewId()` and `getMembers()`.
  The node name is the transport's `localNodeName()`, which is the string of the node's own address, so it matches the members' names; with `jboss.node.name` set, Infinispan names the JGroups node after it, so they still match.
  Any JGroups stack, such as the default JDBC_PING, a Kubernetes DNS discovery or a custom stack from a cache configuration file, has the same transport.
  A node without a transport, with the local cache of a single node or with only an external Infinispan, has no view: it reports itself as the only member, under a random name `node_<number>` unless `jboss.node.name` is set, and the status cannot name other nodes to expect, so the advice falls back to waiting one capture refresh interval.
  WHEN the nodes of one cache cluster report different views, THE status SHALL show that cache cluster as split, with the nodes of each view, and advise not to clone or switch until it has merged; different views of different cache clusters are expected.
  Why: in a split brain, each partition sees only its own members, and a missed capture change is most likely then.
- WHEN the target's extension rejects a batch with `422`, THE proxy SHALL log with the reason in its `WARN` line the user IDs and the user session IDs of the batch's items, which it reads from their clear fields (`D-106`), as a resync body like the one the source logs for a failed dispatch, and keep them with the rejected batch in the authenticated status JSON.
  Why the proxy: each item already carries its user ID and, for a session, the session ID in the clear next to its encrypted body, because the proxy orders and holds batches by them (`D-25`); the operator resyncs from the source, the active cluster, with that body.
  Why log the IDs: Keycloak's user and session IDs are usually random UUIDs that identify no one without the database, though a user of a federation without import has an ID of the form `f:<provider>:<external ID>`, whose external ID can be the LDAP username, and they are the only way to find the users to resync; usernames, emails and other attributes stay out of the log, the status page and the traces.
  If the clear IDs ever count as a leak, a future idea is to protect them while the proxy can still order by them, which needs the same ID to give the same value each time:
  - encrypted deterministically, without a random nonce, with a key derived from the encryption key, using a mode made for it such as AES-SIV (RFC 5297) or AES-GCM-SIV (RFC 8452), so the extension can decrypt the IDs of a resync body that the proxy logs, while the operator and the proxy see only ciphertext;
  - or salted and hashed with such a key, which cannot be reversed, so the source would need to keep a map from hashes back to IDs for the resync.

  Either way the proxy still sees which batches share a user or session, which the ordering needs.
- WHEN an operator forces a rollback while the target's queue is not empty, THE proxy SHALL switch traffic, keep the queue, and report what was not yet applied, so the operator can resync it.
  Why, though it breaks the guarantee that the target holds all changes before it gets traffic: it is the emergency procedure, and the operator or SRE on duty may have no access to the load balancer to bypass the proxy.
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
  On kind, the CI job's single-node cluster, the default storage class, Rancher's local-path provisioner, offers only `ReadWriteOnce`, and a claim for `ReadWriteMany` stays pending; `ReadWriteOnce` binds a volume to one node, not one pod, so both instances on the one node mount it, and the CI job patches the claim to `ReadWriteOnce`, while the example keeps `ReadWriteMany` for clusters with several nodes, where the new instance can start on another node.
- WHILE several proxy instances share the state directory, THE proxy SHALL write the state file through a temporary file of a name unique to the instance, and probe the directory at startup with such a name, so that one instance does not overwrite or delete another's temporary file.
  Why no lock: each write replaces the whole file by an atomic rename, so a reader never sees a partial file and the last write wins, and a sleeping proxy writes only when an operator changes the mode or capture state; today every instance uses the same temporary name, so a new instance's startup probe can delete the temporary file of the old one's write, which then fails.
  An instance reads the state file only at startup, so the operations guide SHALL say not to change the mode or capture state during a rolling update, since the instance that does not receive the change keeps its own mode until it is replaced.
- Nothing SHALL stop a rolling update or a second instance while Switchyard records; instead THE proxy SHALL log a `WARN` line:
  - WHEN it shuts down while a cluster records or a queue is not empty, naming the pending batches it loses;
  - WHEN it starts with a state file in which a cluster records, saying that this is expected only after a restart of the single instance, and that another instance that records would put the clusters in conflict;
  - WHEN, after its start, the capture state that the nodes report differs from its state file's, naming the cluster, the nodes and both states, until it has pushed its own state.

  Why warnings only: a restart of the single instance while recording, for example after a crash, is legitimate and must not be refused, and the proxy cannot tell it from a second instance; the warnings make the mistake visible in the logs of both instances.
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

- Does a node that dies between its commit and its dispatch need a mitigation, or only a known limitation?
