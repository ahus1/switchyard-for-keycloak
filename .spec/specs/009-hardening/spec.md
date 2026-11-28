# 009 Hardening

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [capture](../../capabilities/capture.md), [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [preflight and hardening](../../capabilities/preflight-and-hardening.md), [queue and delivery](../../capabilities/queue-and-delivery.md), [routing and cutover](../../capabilities/routing-and-cutover.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [state and status](../../capabilities/state-and-status.md) capabilities; this spec is history, with the review's decisions.

## Goal

Every operator is a first-time operator, and the upgrade has to work the first time (`C-16`, `D-128`): Switchyard checks the setup before it acts and says what to do next.
An operator under pressure sees why a cluster falls behind and can act on it, and a security reviewer can approve Switchyard for production without conditions that only code changes can meet.
A switch is one request, and every drain ends the same way, without a refusal for batches that are still in flight.
The findings come from the stakeholder walkthroughs after Milestone 2e, by an on-call SRE, a security reviewer, a Keycloak maintainer and a migration consultant.

This spec serves these [personas](../../personas.md): the administrator new to Switchyard (preflight check, advice), the on-call SRE (status, logging, emergency path), the security reviewer (secrets, authentication and audit logging, threat model), the Keycloak maintainer (per-node reports, Keycloak internals per version) and the migration consultant (timeline, automatic drain).

## Scope

In scope: changes to the extension's and the proxy's behaviour, with their tests and docs, and the emergency path when the proxy fails while Switchyard records, a forced rollback or a bypass at the load balancer, moved from [008](../008-adoption/spec.md).

Out of scope:

- Documentation that needs no code change, the readiness check through the extension's endpoint and the status page's self-refresh ([008](../008-adoption/spec.md)).
- CI, release signing and the supply chain ([007](../007-release/spec.md)).
- Metrics, in Milestone 2g ([011](../011-metrics/spec.md)).
- Pausing Keycloak's workflows while Switchyard records, which needs the events that start or advance them buffered and replayed on the serving cluster afterwards (`L-28`); a future idea.
- Blocking on a preflight check other than the two below, with an override that needs its own authentication and audit; a future idea.
- An option to refuse an untested Keycloak minor release; a future idea.
- Separate secrets between the extension and the proxy and for operators on the proxy's management interface (`D-181`); a future idea, a breaking change of the configuration.
- Protecting the clear user and session IDs in the proxy's log, by deterministic encryption or a keyed hash; a future idea (`D-179`), see `R-DLV-16`.
- Ending a drain once no request was routed back by a login marker for a while; a future idea.
- A status page that shows more with the secret than without it, beyond the option of `R-STA-12`.

## Terms

- **Preflight check**: the checks that the proxy runs against both clusters on request and before every wake and cutover, each with the status `OK`, `WARN` or `ERROR`.
- **Preflight endpoint**: the extension's read-only, authenticated endpoint for the facts that a cluster's database holds, which any node answers.
- **Per-node report**: what each node of a cluster sends to the proxy about itself: its name, capture state, cache cluster, view and the facts of the preflight check.
- **Drain time**: how long a drain lasts before it ends on its own; 60 seconds by default, or the time named in the cutover request.
- **Closing step**: the end of every drain, in which the proxy sends nothing more to the drained-from cluster and waits for its requests in flight and the target's queue.
- **Entry step**: the start of every cutover, in which the proxy delivers before it answers and waits for the batches queued toward the target before it enters the drain.
- **Timeline**: the proxy's record of the changes of mode and capture state of an upgrade, with times and counters, kept in its state file.
- **Advice**: what the status says the operator can do next and what blocks it, each with a stable code and the command to copy.

## Requirements

Requirements use EARS and continue the numbering of the 001 … 008 specs.
Where this spec changes an earlier requirement, it restates it with the same ID; the restated text replaces the earlier text.
Breaking changes to options, endpoints and modes are allowed until Milestone 2 is done, so none of them needs a migration.

### Preflight check (proxy, extension)

- **R-PRE-1** WHEN an operator requests a preflight check through the authenticated management interface, and before every wake and every cutover, THE proxy SHALL run the preflight check against both clusters and report each check with its status, `OK`, `WARN` or `ERROR`, and for each check that is not `OK` the next step; the authenticated status JSON SHALL show the last result with its time.
- **R-PRE-2** THE preflight check SHALL block only two things, each as `ERROR`: a node whose extension runs a Switchyard version other than the proxy's, which refuses a wake and a cutover (`R-STA-10`), and a node that does not record or has not reported while Switchyard records, which refuses a cutover (`R-CAP-11`); every other check SHALL block nothing, and the status and the advice show it.
  Why: these two make a switch lose changes for certain, while the others can misjudge a deployment, and blocking on them would need an override with its own authentication and audit.
  It deviates from `C-16`, which asks Switchyard to refuse a wake, drain or switch while any check fails; the plan records the deviation.
- **R-PRE-3** THE preflight check SHALL warn WHEN the encryption key IDs of the nodes differ, WHEN a cluster is not ready, WHEN `BLUE` and `GREEN` share a member of a reported view, judged by the members and not by the cache clusters' names, which the two often share on purpose, and WHEN a node's clock differs from the proxy's by more than a tolerance that the plan sets.
  Why no check of the shared secret or of the trusted forwarded headers: the proxy cannot observe either without a probe of its own; a wrong secret shows as the failed authentication that both sides log (`R-LOG-2`).
- **R-PRE-4** WHEN a cluster runs a Keycloak minor release that no Switchyard test covers, THE preflight check SHALL warn, naming the version and the tested minor releases; a patch release of a tested minor release SHALL pass without a warning, and the extension SHALL capture on any version as on a tested one.
  Why: Switchyard supports a minor release with all its patches and brings out no release for each patch, and operators want to try a new minor release before Switchyard tests it.
- **R-PRE-5** WHEN the preflight check runs, THE extension SHALL report through its preflight endpoint, per realm, the enabled workflows that could run twice or not at all across a switch (`L-28`), and THE preflight check SHALL warn, naming the realm, the workflow and why: a step whose `after` is a positive duration, a `schedule.after`, which activates the workflow periodically on each cluster, or scheduled steps in `WORKFLOW_STATE`, including the rows of failed steps, which the scheduled task runs again on either cluster.
  A workflow whose steps all run at once after an event runs on the serving cluster only and passes.
  Why only a warning: the operator decides whether to disable a workflow for the window, or to accept a step that runs twice or not at all.
- **R-PRE-6** WHEN the preflight check runs, THE preflight check SHALL report how the deployment fits Switchyard, each as `WARN` with the limitation or the guide's section: custom providers of the SPIs the extension wraps (the user provider, the federated storage, the event store, the single-use store and the revoked token store), and a wrapper that an option bypasses; user-managed access in use in a realm while `L-26` is open; the workflows of `R-PRE-5`; and a database other than PostgreSQL, on which Switchyard's tests do not run.
  Why: the extension can be installed asleep without any effect on Keycloak, so the same check serves as a fit check before an operator plans an upgrade, and the status page shows it.
- **R-PRE-7** THE preflight check SHALL take each fact that the extension holds itself and that can differ between nodes, such as the Switchyard version, the encryption key ID, the Keycloak version, the dispatch timeout, the loaded providers and the node's clock, from the per-node reports (`R-CAP-12`), and each fact that the cluster's database holds, such as the workflows, user-managed access and the database vendor, from the preflight endpoint.
  Why two sources: the proxy reaches one node per request behind a cluster's load balancer, so an endpoint alone would check a random node, while the reports reach the proxy from every node; facts in the database are the same on every node, and reading them at every report would load the database for nothing.
- **R-PRE-8** WHEN the extension receives an authenticated `GET` on its preflight endpoint, THE extension SHALL answer with the facts of `R-PRE-7` that its database holds, read-only; IF the request has a missing or wrong secret, THEN it SHALL answer `401` (`C-11`).
- **R-PRE-9** THE preflight check SHALL warn about a cluster whose dispatch timeout does not exceed the proxy's forward timeout, which the closing and entry steps need, naming the setting to raise.
  Why not against the round trips: the proxy cannot measure the way from a node to itself without the clocks' offset in it; the operations guide covers the round trip (`R-DOC-35`).

### Per-node reports and the capture record (extension, proxy)

- **R-CAP-1** (restated) WHEN the extension receives an authenticated request on its capture endpoint with a capture state that differs from the stored one, THE extension SHALL store `RECORDING` with the current time as the capture record in `SERVER_CONFIG`, or remove the record for `SLEEPING`, notify the other nodes of its cluster, and respond with its capture report.
  Why remove it: a sleeping cluster then keeps nothing of Switchyard in its database, and removing Switchyard is to let it sleep and take the extension out; a `SLEEPING` record of an earlier release stays until the next wake replaces it and the next sleep removes it.
- **R-CAP-4** (restated) WHEN the database has no capture record, THE extension SHALL sleep, so a new installation sleeps until the proxy wakes it.
- **R-CAP-5** (restated) WHEN the extension receives an authenticated `GET` on its capture endpoint, THE extension SHALL respond with its capture report, where the age of a stored record is measured by the node's own clock, and a sleeping cluster reports no record and no age.
- **R-CAP-11** (restated) IF a cutover is requested while Switchyard records and a member of a reported view of either cluster does not report `RECORDING` or has not reported, THEN THE proxy SHALL refuse it with `409`, naming the cluster and the nodes (`C-9`); today it refuses only while the node that answers the capture report does not record.
- **R-CAP-12** WHEN a node acts on a capture state, at its start, after the cluster event of a change and at each capture refresh interval, THE extension SHALL send to the proxy's management interface, authenticated with the shared secret, its per-node report: its node name, its capture state, the name of its cache cluster, its view of the cache cluster with the view's ID and its members, the cache clusters that share its database with their members, and the facts of `R-PRE-7`, with its clock at sending.
  Why: a node follows a change within a second, but nothing shows it today, so the guides ask the operator to wait a full capture refresh interval to cover a lost event; the views name the nodes to expect, which the reported states alone cannot.
- **R-CAP-13** THE extension SHALL take the node name from Keycloak's node info and the view from the transport of its embedded cache manager, whose members carry the same names; WHERE a node has no transport, with the local caches of a single node or only an external Infinispan, it SHALL report itself as the only member, and the advice falls back to waiting one capture refresh interval.
- **R-CAP-14** THE extension SHALL read the cache clusters that share its database, and their members, from Keycloak's membership table `JGROUPS_PING`, read-only, ignoring rows older than 60 seconds; WHERE the table has no column `last_update`, as in 26.6, or no rows, as with a discovery other than JDBC_PING, it SHALL report only its own cache cluster.
  Why the table: with multi-cluster v2 (the feature `stateless`), several Keycloak clusters, each with its own cache cluster, share one database, and `BLUE` or `GREEN` is then all of them behind the one URL the proxy knows; no Keycloak API lists the other cache clusters.
- **R-CAP-15** WHEN the proxy receives a per-node report, THE proxy SHALL keep it in memory until a newer one of the node replaces it, and count a node whose last report is older than two capture refresh intervals as not reporting; IF the report has a missing or wrong secret, THEN it SHALL answer `401` and keep nothing.
- **R-CAP-16** THE status SHALL show per cluster, grouped by cache cluster, how many nodes record out of all the members of the reported views, and a cache cluster that shares the database but from which no node has reported as not reporting; THE authenticated status JSON SHALL name the members that have not reported or report another state.
  Why the names only in the status JSON: node names can be internal host names, and the page needs no credentials (`D-84`).
- **R-CAP-17** WHEN the nodes of one cache cluster report different views, THE status SHALL show that cache cluster as split, the status JSON with the nodes of each view, and the advice SHALL say not to clone or switch until it has merged; different views of different cache clusters are expected.
- **R-CAP-18** THE proxy SHALL keep in its state file when the capture state last changed, and the status SHALL show it as recording or sleeping since that time; after a wake, the advice SHALL say to clone a cluster's database once all its members record, or, without views, once one capture refresh interval has passed; after a sleep, it SHALL say that removing the proxy is safe once Keycloak's login timeout has passed since then.

### Cutover and drain (proxy)

- **R-PRX-11** (restated) THE proxy SHALL accept from an operator only a request for `BLUE` or `GREEN`; a request for the other cluster's mode SHALL start a cutover through the draining mode toward it, and a request for the mode it came from during the drain or its closing step SHALL return to that mode at once, under the refusals of `R-PRX-12`.
- **R-PRX-12** (restated) IF a cutover request names a disallowed transition, would route regular traffic to a cluster that is not ready, or meets a refusal of `R-STA-10`, `R-CAP-11` or `R-DLV-13`, THEN THE proxy SHALL respond `409` with the reason and the next step, and keep the current mode.
- **R-PRX-42** WHEN a cutover enters the draining mode, THE proxy SHALL end the drain through the closing step once the drain time has passed, 60 seconds by default and set by an option; a request MAY name its own drain time, such as `drain=300s`, and a new request for the same target during the drain SHALL move the deadline to its own drain time from now, so `drain=0s` ends the drain at once.
  THE status SHALL show the drain and the time left, the timeline records it, and the state file keeps the deadline, so a restarted proxy finishes the drain.
  Why a fixed time: it is simple to explain and to show in a demo.
- **R-PRX-43** IF an operator requests a draining mode, THEN THE proxy SHALL respond `400`, naming the cluster's mode to request instead; the draining modes stay states that the status and the timeline show.
  Why: one request per switch, every drain ends through the closing step, and the guides and the advice explain fewer states.
- **R-PRX-44** WHEN a drain ends, THE proxy SHALL enter the closing step: send no request to the drained-from cluster, also none that a login marker would route back, keep delivering before it answers and keep the per-request hold as while draining, and switch to the target's mode once the requests in flight to the drained-from cluster have finished and the target's queue is empty.
  Why: the extension dispatches after the commit and Keycloak answers only after the dispatch (`A-63`), and while draining the proxy answers only once the target applied the batch, so once the drained-from cluster's requests in flight have finished, their batches are applied or failed open; the end of a drain then needs no refusal for pending batches and no global hold.
  A login still open on the drained-from cluster starts again on the target.
- **R-PRX-45** WHILE the target's queue does not empty in the closing step, such as for a delivery that keeps failing, THE proxy SHALL stay in the closing step without routing to the drained-from cluster, and the status SHALL say why it waits; the maximum retry time of `R-DLV-5` ends the wait.
- **R-PRX-46** WHEN an operator requests a cutover with `force=true`, THE proxy SHALL skip only the waits and refusals for pending batches toward the target, before the drain and in its closing step, drain for the request's drain time, keep delivering the queue in the background, log the users and sessions of the pending batches as a resync body, keep them in the authenticated status JSON, and record the forced cutover with the pending count in the timeline.
  Why, though it breaks the guarantee that the target holds all changes before it gets traffic: it is the emergency procedure, and the operator or SRE on duty may have no access to the load balancer to bypass the proxy.
  A batch delivered after the switch can overwrite a change that the target made to the same user since (`L-32`); the operator can purge the queue and resync from the logged body instead.
- **R-PRX-47** WHILE both clusters sleep, THE proxy SHALL add no markers to the `AUTH_SESSION_ID` cookie or to authorization codes, and keep stripping the markers of requests, so that once the logins started while it recorded have ended, the operator can remove the proxy from the traffic path without breaking a login.
- **R-PRX-48** THE proxy SHALL close each pooled connection to a cluster, for public traffic and for deliveries, once it has been open for a maximum lifetime, 2 minutes by default and set by an option, after the requests on it have finished.
  Why: a Kubernetes Service, like any TCP load balancer, picks a node per connection, so without a lifetime a node that restarts or joins gets no requests while the proxy keeps its connections; with up to 256 connections per cluster, 2 minutes means about two new connections per second at most.

### Delivery (proxy)

- **R-DLV-5** (restated) IF the delivery fails in any other way, THEN THE proxy SHALL keep the batch queued and retry it with bounded exponential backoff before sending any later batch that shares a user ID, a session ID or a single-use key hash with it, until the batch has failed for longer than a maximum retry time, 5 minutes by default and set by an option, counting only the time while the target is ready; THEN it SHALL stop retrying it, count it as failed, and log a `WARN` line with the resync body of its users and sessions, as for `R-DLV-16`.
  Why: a batch that always fails, for example with a `500` from a bug in the apply, would otherwise block the later batches of its users and sessions for good, and a drain would never end; 5 minutes is longer than a node's restart behind a ready load balancer.
- **R-DLV-8** (restated) WHILE the mode is `BLUE` or `GREEN`, WHEN the proxy accepts a batch, THE proxy SHALL answer the extension once it has queued the batch, and deliver it under `R-DLV-2` … `R-DLV-5` in the background; WHILE draining, in the closing step and in the entry step, it SHALL deliver the batch before it answers, and answer with outcome `queued` once the forward timeout (default `200ms`) expires (`CA-22`, `D-67`).
  Why: the dispatch timeout then covers only the way to the proxy, not the target's database, its JVM and the batches queued before it, so a slow or busy target no longer costs a change when the timeout runs out; while draining, both clusters serve traffic, and delivering before answering keeps a fresh login after a password change, bearer-token and admin REST calls and single-use records causal without widening the hold.
- **R-DLV-12** WHEN an operator requests a cutover to the other cluster, THE proxy SHALL enter the entry step: keep routing to the active cluster, deliver each new batch before it answers, and enter the draining mode once the batches that were queued toward the target at the request have been applied or failed.
  Why: under load, the queue of a background delivery is rarely empty, so a refusal of any pending batch would refuse the cutover again and again; once new batches are delivered before the answer, the queue only shrinks.
- **R-DLV-13** IF a batch queued toward the target is older than 10 seconds at the request, by the time the proxy accepted it, or the batches queued at the request are not applied within 10 seconds, THEN THE proxy SHALL return to answering after queueing, keep the active cluster's mode, refuse the cutover with `409` naming the pending count, and record the attempt in the timeline.
  Why: a queue that old shows a target that is behind rather than one that keeps up under load.
- **R-DLV-14** THE proxy's connection pool for deliveries to each cluster SHALL hold as many connections as the delivery concurrency allows batches in flight.
  Why: the deliverer uses Vert.x's default pool of 5 connections per host, so a concurrency above 5 has no effect today.
- **R-DLV-15** WHEN a delivery to a cluster fails with a status other than `204` or `422`, or times out, THE proxy SHALL log a `WARN` line with the cluster, the status and the `seqId`, at most once per cluster and status in an interval that the plan sets.
- **R-DLV-16** WHEN the target's extension rejects a batch with `422`, THE proxy SHALL log in its `WARN` line, with the reason, the user IDs and the user session IDs of the batch's items, read from their clear fields (`R-WIRE-16`), as a resync body, and keep them with the rejected batch in the authenticated status JSON.
  Why the IDs: Keycloak's user and session IDs are usually random UUIDs that identify no one without the database, though a user of a federation without import has an ID `f:<provider>:<external ID>`, whose external ID can be the LDAP username; they are the only way to find the users to resync, and usernames, emails and other attributes stay out of the log, the status page and the traces.

### Status (proxy)

- **R-STA-10** WHEN a node reports a Switchyard version other than the proxy's (`R-STA-9`), THE proxy SHALL refuse to wake capture and to start a cutover with `409`, naming both versions, and SHALL refuse batches from that extension, so its log names both versions (`D-168`).
- **R-STA-11** THE status page SHALL show the advice for the current state, what the operator can do next and what blocks it, with the command for each step, such as "GREEN is ready and 0 batches are pending: you can switch", and the result of the last preflight check with its next steps; the page SHALL stay read-only, keep the self-refresh of `R-STA-8` with its link to turn it off, and run no preflight check itself.
- **R-STA-12** WHERE an operator turns on the option to require the secret for the status page, off by default, THE proxy SHALL show a request without the secret only the name Switchyard, the logo and that the proxy runs; with the secret as a bearer token, the page shows in full.
  Why: the page is public by default (`D-84`), so an operator can open it in a browser without a token; where the management port is reachable by others, the option hides what the page tells about the deployment.
- **R-STA-13** THE status page SHALL show per cluster, next to its pending batches, the batches delivered, in flight, failed and rejected, the dropped items, the held requests and hold timeouts, and the age of the oldest pending batch, by the time the proxy accepted it; it SHALL show no batch, user or node IDs, realms, reasons, errors or versions, and its advice SHALL point to the authenticated status JSON for them.
- **R-STA-14** WHEN the proxy refuses a request with `409` or `503`, THE answer SHALL name the reason and the next step.
- **R-STA-15** THE status JSON and every refusal SHALL carry a stable, documented code for each state, piece of advice and refusal reason, and the status JSON a schema version.
- **R-STA-16** THE proxy SHALL keep a timeline of each change of mode and capture state with its time, the duration of each drain and the counters at each switch, in its state file and across sleeps and wakes, and the authenticated status JSON SHALL show it; it SHALL keep at most the latest 100 entries and show how many it dropped since the last clearing.
  Why 100: one upgrade with a rollback adds a few dozen entries at most, and the state file, which the proxy reads at each start, stays at a few tens of kilobytes.
- **R-STA-17** WHEN an operator clears the timeline through the authenticated management interface, THE proxy SHALL start a new timeline whose first entry records the clearing with the caller's address; THE proxy SHALL NOT clear the timeline on its own, also not at the start of a migration.
  Why not at each sleep: the timeline is what an operator analyzes after an upgrade, also after a rollback days later.

### Logging and audit (proxy, extension)

- **R-LOG-1** WHEN a cutover, sleep, wake, capture change, purge or clearing of the timeline succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state.
- **R-LOG-2** WHEN a request to the proxy's management interface or to the extension's endpoints fails authentication, THE receiver SHALL log a `WARN` line with the caller's address, at most once per address in an interval that the plan sets.
- **R-LOG-3** WHEN the extension's proxy URL or the proxy's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` line at startup.

### Proxy lifecycle

- **R-PRX-49** THE proxy SHALL offer liveness, readiness and startup endpoints on its management interface without the shared secret; the readiness SHALL say whether the proxy has read its state file and serves public traffic, not whether the clusters are ready.
- **R-PRX-50** WHEN the proxy is asked to stop, THE proxy SHALL report not ready and keep serving for a shutdown delay, then stop accepting connections and let the requests in flight finish within a shutdown timeout, before it stops; the plan sets both within Kubernetes' default grace period of 30 seconds.
- **R-PRX-51** THE proxy SHALL write its state file through a temporary file whose name is unique to the instance, and probe the state directory at startup with such a name, so that two instances that share the directory do not overwrite or delete each other's temporary file.
  Why no lock: each write replaces the whole file by an atomic rename, so the last write wins, and a sleeping proxy writes only when an operator changes the mode or capture state; two instances in a rolling update can drop each other's timeline entry (`L-33`).
- **R-PRX-52** THE proxy SHALL log a `WARN` line WHEN it shuts down while a cluster records or a queue is not empty, naming the pending batches it loses; WHEN it starts with a state file in which a cluster records, saying that this is expected only after a restart of the single instance; and WHEN the capture state that the nodes report after its start differs from its state file's, naming the cluster, the nodes and both states, until it has pushed its own state.
  Why warnings only: a restart of the single instance while recording, for example after a crash, is legitimate, and the proxy cannot tell it from a second instance.

### Configuration

- **R-CFG-3** (restated) THE extension SHALL take as Keycloak SPI options its cluster name (`BLUE` or `GREEN`), the base URL of the proxy's management interface, such as `https://proxy:9000`, to which it adds the path of each endpoint itself, the shared secret, the dispatch timeout, the maximum number of entries in a resync request, and the encryption key, a base64-encoded 256-bit key; it takes no previous key (`D-97`).
  Why: the endpoints' paths are fixed by Switchyard, and the per-node reports need a second endpoint on the same proxy.
- **R-CFG-7** (restated) THE proxy SHALL take as configuration the state directory, which defaults to `data` relative to the proxy's working directory, whether the state file is enabled, which it is by default, the drain time (`R-PRX-42`), the maximum retry time (`R-DLV-5`), the connections' maximum lifetime (`R-PRX-48`) and whether the status page requires the secret (`R-STA-12`), in addition to `R-CFG-1`; THE extension SHALL take the capture refresh interval and no default capture state.
  Why no default capture state: the proxy keeps the desired capture state and sets it on each cluster, so the option was a second source of truth.
- **R-CFG-9** WHEN the proxy starts with a property `switchyard.*` or an environment variable `SWITCHYARD_*` that maps to no option, THE proxy SHALL refuse to start, naming each unknown option and the closest valid one, and for an option that a release removed or renamed, its replacement.
- **R-CFG-10** THE extension SHALL report its unknown options `spi-events-listener--switchyard--*`, and name the replacement of a removed one such as `ingestion-url`, as far as Keycloak lets a provider see them; without support, the plan drops this requirement rather than working around it.
- **R-CFG-11** WHEN the proxy or the extension starts with a shared secret shorter than 32 bytes in UTF-8, THE component SHALL refuse to start, naming the option and the minimum; the secret is compared as text and never decoded.
  Why 32: enough for a random secret, and the guides' `openssl rand -hex 32` gives 64 characters; each component keeps its own constant, since the secret shares only the number with the encryption key's length.

### Apply (extension on the target cluster)

- **R-APL-29** WHEN a cluster applies the single-use record of a used client assertion or JWT authorization grant from a Keycloak version with the other key format (`L-29`), THE extension SHALL store it under the keys its own version looks up: a bare token ID from 26.6 under each validator's prefix on 26.7 and later, and a prefixed one without its prefix on 26.6.

### SAML

- **R-SML-1** THE end-to-end tests SHALL cover a SAML client like the OIDC ones: a login on one cluster, the session used across the switch on the other, single logout, and a rollback.
- **R-SML-2** WHEN a SAML single logout spans several applications and the switch happens between its steps, THE chain SHALL complete on either cluster, or the operations guide SHALL name the limitation.
  The plan starts with an investigation of the front-channel chain, whose progress Keycloak keeps in the user session that it removes at the end, and of a back-channel SOAP logout from an application.
- **R-SML-3** WHEN a request changes the state or the notes of a user session that Keycloak stores in its database, or the action of one of its client sessions, THE extension SHALL send the user session with its state after the request's transaction and before the response, unless the request's batch already sends it, so a logout started on one cluster continues on the other, also after draining ends.

### Tests

- **R-TST-1** THE end-to-end tests SHALL await replication explicitly outside draining, since the proxy's answer no longer implies it (`R-DLV-8`).

### Documentation and examples

- **R-DOC-35** THE operations guide SHALL say how to set the extension's dispatch timeout and the proxy's forward timeout when a cluster is far from the proxy, as in a switchover between regions: in modes `BLUE` and `GREEN` the dispatch timeout has to exceed the round trip between a node and the proxy and the wait for the race guard's lock; while draining and in the closing and entry steps, it also has to exceed the forward timeout, for each cluster.
- **R-DOC-36** THE operations guide SHALL describe the bypass at the load balancer when the proxy fails while Switchyard records and cannot be restarted: send all traffic to the active cluster, which loses the queue toward the other one and the routing of logins in progress, and restart the migration by cloning the active cluster's database again, as for `L-4`.
- **R-DOC-37** THE operations guide SHALL tell the operator to clear the timeline before each new migration, after handing the last one's report to the sign-off, and to update the proxy only while Switchyard sleeps and without changing the mode or capture state during the update (`D-60`, `D-130`).
- **R-DOC-38** THE threat model SHALL cover, in the same change as each, the extension's preflight endpoint, the proxy's endpoint for the per-node reports, the forced cutover, the option of `R-STA-12`, and the user and session IDs in the proxy's log.
- **R-K8S-3** THE Kubernetes example SHALL replace the proxy with a rolling update instead of `Recreate`, with a `ReadWriteMany` state volume that both instances mount, and probe the proxy's health endpoints instead of its management port.
  Why: with `Recreate`, every replacement of the proxy, such as its own upgrade between Keycloak upgrades, is a short outage of Keycloak; the CI job runs on a single-node minikube, whose default storage class binds a claim for `ReadWriteMany` to a directory of its node (`D-170`).

### Restated and withdrawn from earlier specs

Later decisions changed these requirements of earlier specs without restating them; a withdrawn requirement no longer applies.

- **R-SPI-8** (restated) THE SPI SHALL only record capture targets during the triggering transaction, and read the model data and serialize the batch after the commit, in the transaction of the race guard (`R-SPI-28`, `CA-8`).
- **R-SPI-14** and **R-SPI-15** (withdrawn): the row locks of the race guard replace the lock per user on one node, and `R-SPI-31` covers a lock that times out (`D-31`).
- **R-SPI-16** (restated) IF the extension has no shared secret, no cluster name or no proxy URL configured, THEN THE extension SHALL capture nothing, reject every apply request and log one `WARN` at startup that names the missing options (`C-11`, `R-CFG-3`); `R-CFG-8` covers the encryption key.
- **R-SPI-50** (restated) THE SPI SHALL wrap the user provider that Keycloak would otherwise select also when it does not implement `UserCredentialStore`, because every user capture goes through the wrapper (`D-100`).
- **R-SPI-65** (withdrawn): the check ran until the withdrawn paths were removed, and went with them.
- **R-PRX-10** (restated) WHEN the proxy accepts a cutover request (`R-PRX-11`), THE proxy SHALL respond `200` with the mode and, when the request starts or moves a drain, the drain's deadline.
- **R-PRX-23** (restated) WHILE the mode is draining, THE proxy SHALL route the protocol steps of the 003 spec's routing table as it states, a SAML `LogoutResponse` and the confirmation of an OIDC logout by the `AUTH_SESSION_ID` marker (`R-SML-2`, `D-182`, `D-183`), and every other request under `R-PRX-7`.
- **R-PRX-36** (restated) THE proxy SHALL not discard queued batches when the capture state or the mode changes, or while their target cluster is unreachable or gone; it removes a batch only when the target acknowledges it, when `R-PRX-24` drops it, when `R-DLV-5` gives it up after the maximum retry time and counts it as failed, or on an explicit purge (`R-PRX-37`).
- **R-CFG-1** (restated) THE proxy SHALL take the configuration of the 003 spec, with one base URL per cluster and no management base URL (`D-158`).
- **R-STA-2** (restated) WHEN the proxy receives `GET /` on its management port, THE proxy SHALL respond with a minimal HTML page titled "Switchyard" that shows the current mode, the desired capture state and, for each cluster, its URL, its readiness, its reported capture state, its number of pending batches, its nodes and its verdict, without the secret unless `R-STA-12` asks for it.
- **R-SBX-10** (restated) THE SYSTEM SHALL provide scripts under `dev/` that, like those of `R-SBX-5`, put Switchyard to sleep, wake it, purge the queue of a named cluster and run the preflight check (`R-PRE-1`) through the proxy, and print the proxy's answer.
- **R-DOC-1** (restated) as in the 002 spec, with what happens with refresh token rotation on instead of a hint to pause it (`CA-13`).
- **R-DOC-2** (restated) as in the 003 spec, with the capture through the wrapped user provider and its limits (`L-21`) instead of the tracking of user changes without events and the larger refreshes of the withdrawn `R-SPI-42`.
- **R-DOC-3** (restated) as in the 004 spec, with waiting until the status shows that every node of the running cluster records (`R-CAP-12` … `R-CAP-16`) instead of one capture refresh interval before cloning its database.
- The scenarios of the 001 to 003 specs that switch through a draining mode read as a request for the cluster's mode, which drains on its own (`R-PRX-43`).

## Delivery order

1. Small, local changes: `R-LOG-1` … `R-LOG-3`, `R-CFG-11`, `R-PRX-51`, `R-PRX-52`, `R-DLV-14` … `R-DLV-16`, `R-STA-14`, `R-PRX-47`, `R-PRX-48`.
2. Options and the capture record: `R-CFG-3`, `R-CFG-7`, `R-CFG-9`, `R-CFG-10`, `R-CAP-1`, `R-CAP-4`, `R-CAP-5`.
3. Proxy lifecycle and the example: `R-PRX-49`, `R-PRX-50`, `R-K8S-3`.
4. Status, codes and timeline: `R-STA-11` … `R-STA-13`, `R-STA-15` … `R-STA-17`, `R-CAP-18`.
5. Per-node reports and the preflight check: `R-CAP-11` … `R-CAP-17`, `R-PRE-1` … `R-PRE-9`, `R-STA-10`.
6. Cutover and drain: `R-PRX-11`, `R-PRX-12`, `R-PRX-42` … `R-PRX-46`, `R-DLV-5`.
7. The answer after queueing: `R-DLV-8`, `R-DLV-12`, `R-DLV-13`, `R-TST-1`.
8. `R-APL-29`, then SAML: `R-SML-1`, `R-SML-2`, `R-SML-3`.
9. Documentation: `R-DOC-35` … `R-DOC-38`, with each step's own docs.

Each step leaves a working system.

## End-to-end scenario

1. With an extension of another Switchyard version on `GREEN`, a wake is refused with both versions named, and the preflight check reports it as `ERROR`.
2. With both clusters recording, the status names every node of each cluster as recording, and a stopped node of `GREEN` shows as not reporting after two refresh intervals and refuses a cutover.
3. A preflight check with a workflow that disables inactive users after 90 days warns, naming the realm and the workflow, and the cutover proceeds.
4. A request for `GREEN` with `drain=5s` drains, closes and switches without a further request; a login started on `BLUE` before the switch finishes on `BLUE` during the drain, and one still open after it starts again on `GREEN`.
5. A request for `DRAINING_TO_GREEN` answers `400`, naming `GREEN`.
6. Under a steady load of logins in mode `BLUE`, a request for `GREEN` enters the drain after the entry step, without a refusal.
7. With `GREEN` failing every delivery with `500`, a cutover to `GREEN` stays in the closing step until the maximum retry time, set short in the test, drops the batch with a `WARN` line and its resync body.
8. A forced cutover back to `BLUE` with batches pending toward `BLUE` switches, logs the resync body and records it in the timeline.
9. A used client assertion on 26.6.4 cannot be used again on 26.8.2 after a switch.
10. A SAML login on `BLUE` keeps its session on `GREEN` after a switch, and its single logout ends it on both; a front-channel logout started on `BLUE` and still open when the drain to `GREEN` ends finishes on `GREEN`.

## Assumptions

- **A-63** Keycloak sends a request's response only after the transaction's after-completion callbacks have run, so the extension's dispatch completes before the client sees the answer; the plan verifies this per supported version (`R-PRX-44`).
- **A-64** Keycloak's workflows are read through `WorkflowProvider.getWorkflows()`, `Workflow.getSteps()`, `WorkflowStep.getAfter()`, the workflow's configuration and `WorkflowStateProvider.hasScheduledSteps()`, the same in 26.6.4 to 26.8.2; these are Keycloak's private SPI, so the extension's tests cover them on each supported version.
- **A-65** The node name of Keycloak's node info is the transport's `localNodeName()`, the string of the node's own address, so it matches the members of the transport's view, also with `jboss.node.name` set and with any JGroups stack, verified in 26.6.4 to 26.8.2 with Infinispan 16.0.
- **A-66** Keycloak's table `JGROUPS_PING` names each member with its cache cluster, and from 26.7 its last update; it is Keycloak's internal schema, so the extension's tests cover it on each supported version.

## Open questions

None.

## Constitution amendments

- **CA-22** `C-8` delivers before it answers the extension only while draining and in the closing and entry steps; in modes `BLUE` and `GREEN` the proxy answers once it has queued the batch and delivers in the background (`R-DLV-8`, `D-67`); and the proxy stops retrying a batch after a maximum retry time and counts it as failed (`R-DLV-5`).

## Known limitations

- `L-32`: after a forced cutover, a batch delivered to the new active cluster can overwrite a change that it made to the same user since (`R-PRX-46`).
- `L-33`: two proxy instances in a rolling update can drop each other's timeline entry (`R-PRX-51`).

This spec removes `L-29` (`R-APL-29`) and narrows `L-34` to user sessions that Keycloak keeps only in memory (`R-SML-3`).

## Traceability

| Constitution | Requirements |
|---|---|
| `C-8` | `R-DLV-5`, `R-DLV-8`, `R-DLV-12` … `R-DLV-16`, `R-PRX-44` … `R-PRX-46` |
| `C-9` | `R-CAP-11`, `R-PRX-11` |
| `C-11` | `R-PRE-8`, `R-CAP-15`, `R-CFG-11`, `R-LOG-2`, `R-STA-12` |
| `C-14` | `R-PRE-5`, `R-PRE-6` |
| `C-16` | `R-PRE-1` … `R-PRE-9`, `R-STA-10` … `R-STA-15`, `R-CAP-16` … `R-CAP-18`, `R-CFG-9`, `R-CFG-10` |
