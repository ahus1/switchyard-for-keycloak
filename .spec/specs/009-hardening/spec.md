# 009 Hardening

Status: draft, a conversation starter; not reviewed.

## Goal

Every operator is a first-time operator, and the upgrade has to work the first time (`C-16`, `D-128`): Switchyard checks the setup before it acts and says what to do next.
An operator under pressure sees why a cluster falls behind and can act on it, and a security reviewer can approve Switchyard for production without conditions that only code changes can meet.
The findings come from the stakeholder walkthroughs after Milestone 2e, by an on-call SRE, a security reviewer, a Keycloak maintainer and a migration consultant.

## Scope

In scope: changes to the extension's and the proxy's behaviour, with their tests and docs.

Out of scope:

- Documentation that needs no code change ([008](../008-adoption/spec.md)).
- CI, release signing and the supply chain ([007](../007-release/spec.md)).
- Metrics, in Milestone 2g ([011](../011-metrics/spec.md)).

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- WHEN an operator asks for a preflight check, and before every wake and cutover, THE proxy SHALL check both clusters and report each failed check with the next step: the extension is loaded in the same version on every node, the shared secret and the encryption key ID match, the health endpoint answers, forwarded headers are trusted, `BLUE` and `GREEN` don't share a cache cluster, both Keycloak versions are supported, and the clocks agree; a wake or cutover refuses while a check fails.
- THE proxy's status page SHALL show, for the current state, what the operator can do next and what is blocking it, with the command for each step: for example "GREEN is ready and 0 batches are pending: you can switch", "BLUE is not ready: check its health endpoint", "3 batches were rejected: read the authenticated status to resync them", or a failed preflight check with its fix.
  The page stays read-only: it shows the commands to copy and has no buttons that act.
  It refreshes itself and shows when it last read the state, in UTC, so an operator can tell a current page from a stale one: every 2 seconds while draining, every 60 seconds while both clusters sleep, and every 10 seconds otherwise; a link turns the refresh off, so an operator can copy a command.
  The page needs no JavaScript: the proxy renders it, and an HTML `meta` refresh reloads it.
  The page runs no preflight check itself; it shows the result of the last one.
- THE proxy SHALL consider a cluster ready while the last authenticated `GET` of the extension's capture report on the cluster's URL answered `200` within the readiness timeout, the request it already sends on each readiness tick, and need no management URL of the cluster; THE extension SHALL read its capture record from the database for that answer and respond `503` if the database does not answer in time, so a cluster that has lost its database is not ready, as with `/health/ready`.
  Why: a deployment may keep Keycloak's management port to a management network or inside its Kubernetes cluster, where the proxy cannot reach `/health/ready`, while the proxy has to reach the cluster's URL anyway.
  It amends `C-8`, which gates delivery on `/health/ready`, and the precondition of `C-14` that both clusters expose it, and replaces `/health/ready` in `R-DLV-1` and `R-PRX-38`; the preflight check and the status page then speak of the capture endpoint instead of the health endpoint.
  Alternatives: `/health/ready` unless no management URL is set (two ways to check, to document and test); a separate readiness endpoint in the extension (a second request per tick for the same answer).
- THE status page SHALL show the counters of each cluster next to its pending batches: delivered, in flight, failed, rejected, dropped items, held requests and hold timeouts, and the age of the oldest pending batch.
  Like today (`D-84`), the page needs no credentials, so it shows no batch or user IDs, realms, reasons, errors or versions; the advice points to the authenticated status JSON for them, which carries the same advice with the details.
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
- WHEN an operator forces a rollback while the target's queue is not empty, THE proxy SHALL switch traffic, keep the queue, and report what was not yet applied, so the operator can resync it.
- THE operations guide SHALL say how to set the extension's dispatch timeout and the proxy's forward timeout when a cluster is far from the proxy, as in a switchover between regions, for each of the two phases: in modes `BLUE` and `GREEN` the dispatch timeout has to exceed the round trip between a Keycloak node and the proxy and the wait for the race guard's lock; while draining, it also has to exceed the forward timeout, for each cluster, since a switch reverses the directions.
- THE extension SHALL send its dispatch timeout with each batch, and THE preflight check SHALL report a cluster whose dispatch timeout leaves too little time over the round trips the proxy observed and, for the draining phase, the proxy's forward timeout, with the setting to raise (`C-16`).

## Open questions

- Workflows (`L-28`): workflows that an event starts directly may be fine, since they run once on the serving cluster, but scheduled steps are the problem.
  Could Switchyard pause workflows on both clusters while it records, only record the events that would start or advance them, and let the serving cluster run them once the window ends?
  Or pause only the scheduled task that runs due steps, replicate the rows of `WORKFLOW_STATE` like other user data, and let the serving cluster catch up afterwards?
  How does a pause interact with Keycloak's own scheduling, and with steps that are due for hours, such as disabling inactive users?

- Which preflight checks can the proxy run itself, and which need a new read-only endpoint in the extension, such as one that reports its version, the key ID, the cache cluster's name and the node's clock?
- Can an operator override a failed preflight check, and how?
  An override would need to name the check and be logged with the caller (`D-128`).
- Is there a read-only fit check that runs against a deployment before Switchyard is installed, for example a command that lists custom providers of the types Switchyard wraps, user-managed access in use, and the database, or is that a documented checklist?
- Readiness through the capture endpoint: is one primary-key read per readiness tick and cluster, about one per second, acceptable where `D-78` answers from memory, and does Keycloak answer on a realm endpoint only after its startup and database migration have finished, on every supported version, as `/health/ready` does?
- Does the timeline survive a restart of the proxy, in the state file?
- Does the age of the oldest pending batch need a timestamp per queued batch, which the queue does not keep today?

- A forced rollback breaks the guarantee that the target holds all changes before it gets traffic: is it worth it, or is bypassing the proxy at the load balancer, as documented in 008, the emergency path?
- How does an operator find the users to resync after a rejected batch, when the proxy cannot read the encrypted items (`D-97`) and the source logged nothing: does the source extension log the user IDs of each batch, and at which level, given that they are personal data?
- SAML single logout: Keycloak keeps the progress of a front-channel logout chain in the user session while it redirects the browser from one application to the next, and removes the session at the end.
  Does a switch mid-chain work with the replicated notes, given that the session is being removed, or does the proxy have to send the chain's steps back to where it started, like a login?
  Does a back-channel SOAP logout from an application behave like an OIDC back-channel logout?
- What is the minimum length of the shared secret, and does the check count bytes of a Base64 value like the encryption key?
- Does the extension refuse to capture, or only warn, on a Keycloak version that no test covers?
- Does the status page get an option to require the secret, or to turn it off?
- Does a node that dies between its commit and its dispatch need a mitigation, or only a known limitation?
