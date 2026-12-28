# Preflight and hardening

Status: living; moved from the specs 009, 015, 018, 023 and 031 (`D-278`).

This is the current contract of what Switchyard checks before it is trusted with traffic, and of the log lines that protect it: the preflight check with its verdicts, its codes and the facts that a cluster's database holds, the checks that block a wake or a cutover, the audit lines and the failed authentication, the rate-limited and escaped log lines of refused and unknown writes, the identifiers that the lines of a failed batch and a forced cutover name instead of resync bodies, and the SAML coverage of the hardening.
Its code home is the proxy's `Preflight` (the checks and their codes), `NodeReports` (the per-node facts), `ManagementRoutes` (the refusals that the blocking checks cause and the audit lines), `RateLimitedLog`, `BearerCaller`, `WriteGate` and `WriteStats` (the lines about refused and unknown writes), `FailedBatch` (the identifiers of a failed batch) and `CutoverRun` (those of a forced cutover) in `switchyard-proxy`; the extension's preflight endpoint in `ApplyResource`, with `DatabaseFactsReader`, its line about a failed authentication and `RateLimit`, and `NodeReporter`, which reports the node's facts, in `switchyard-spi`; and `DatabaseFacts`, `NodeReport` and `LogValues` in `switchyard-common` ([code map](../../docs/development/code-map.md)).
The [threat model](../../docs/threat-model.md) holds the threats these requirements mitigate, chiefly `TM-7` (abuse of the management interface), `TM-13` (credential material in logs and status), `TM-17` (the status page without credentials) and `TM-22` (what a refused write tells its caller).
It collects the preflight requirements (`R-PRE-*`) and the logging requirements (`R-LOG-*`) of [009](../specs/009-hardening/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [023](../specs/023-review-findings/spec.md), [024](../specs/024-security-review/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md) and [031](../specs/031-recoverable-recording-and-replication/spec.md), as they hold now, and `R-SML-1` and `R-SML-2` of 009.
Where an older requirement below says the proxy runs the preflight check, the controller role now runs it, while each public proxy counts its own refused and unknown writes (`R-PRX-115` in [Routing and cutover](routing-and-cutover.md#the-proxy-and-the-controller)).
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRE-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Every operator is a first-time operator, and the upgrade has to work the first time (`C-16`, `D-128`): Switchyard checks the setup before it acts and says what to do next.
It blocks a wake or a cutover only where a switch would lose changes for certain, and warns about everything else with the next step, so the same check serves as a fit check before an operator plans an upgrade.
A security reviewer can approve Switchyard for production: every change of state and every failed authentication is logged with its caller, no caller can flood the log or forge a line, and no line holds a secret or a token.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who runs the preflight check before the first wake; the [on-call SRE](../personas.md#on-call-sre), who reads the refusals and warnings; the [security reviewer](../personas.md#security-reviewer), who checks the audit lines and what a log line can hold; the [team with custom extensions](../personas.md#team-with-custom-extensions), whose providers and endpoints the check names; and the [Keycloak maintainer](../personas.md#keycloak-maintainer), whose internals the check reads per version.

## Scope

In scope: the preflight check, its statuses, codes and next steps, the facts it takes from the per-node reports and from the extension's preflight endpoint, the checks that block a wake or a cutover, the audit lines of the management interface, the lines about a failed authentication and about `http` URLs, the counting, rate limiting and escaping of the lines about refused and unknown writes and their reference, the identifiers of a failed batch and a forced cutover, and the SAML coverage of the end-to-end tests with the SAML single logout across a switch.

Out of scope:

- The per-node reports themselves and the refusal of a cutover while a node does not record (`R-CAP-11` … `R-CAP-17`), which [Capture](capture.md) holds, as it holds the capture of a session's state without an event (`R-SML-3`).
- The options and their validation, such as the minimum length of the shared secret, the unknown options and the rules file (`R-CFG-9` … `R-CFG-14`), which [Configuration](configuration.md) holds.
- The classification of writes and the freeze that refuses them, with the refusal's body (`R-PRX-53` … `R-PRX-60`), which belong to the [write freeze capability](write-freeze.md) ([015](../specs/015-security-gaps/spec.md#classifying-writes-proxy)).
- The refusal of a mismatched Switchyard version (`R-STA-10`), the status page that requires the secret (`R-STA-12`), the refusals' reasons and codes (`R-STA-14`, `R-STA-15`), the advice that shows the preflight result (`R-STA-11`), the timeline (`R-STA-16`, `R-STA-17`, `R-STA-21`, `R-STA-22`) and the status's counts of refused writes and workflows (`R-STA-18` … `R-STA-20`), which belong to the state and the status ([009](../specs/009-hardening/spec.md#status-proxy), [015](../specs/015-security-gaps/spec.md#logging-and-status-proxy)).
- The lines of a failed or rejected delivery (`R-DLV-15`, `R-DLV-16`) and of the proxy's start and stop (`R-PRX-52`), which belong to the queue and the delivery and to the proxy's lifecycle ([009](../specs/009-hardening/spec.md)).
- The authentication of each endpoint with the shared secret, which each endpoint's requirement states, such as `R-CAP-6`, `R-CAP-15` and `R-PRE-8`, and the metrics, which [Observability](observability.md) holds, including their ban on secrets, tokens and IDs (`R-MET-20`).
- Blocking on a check other than those below, with an override that needs its own authentication and audit, and an option to refuse an untested Keycloak minor release; future ideas.
- Separate secrets between the extension and the proxy and for operators (`D-181`, which [Configuration](configuration.md) holds), and protecting the clear user and session IDs in the proxy's log (`D-179`); future ideas.

## Requirements

### Preflight check (proxy, extension)

- **R-PRE-1** WHEN an operator requests a preflight check through the controller's authenticated management API, and before every wake and every cutover, THE controller SHALL run the preflight check against both clusters and report each check with its status, `OK`, `WARN` or `ERROR`, and for each check that is not `OK` the next step; the authenticated status JSON SHALL show the last result with its time.
  WHEN either cluster changes from not ready to ready, including its first successful capture report after controller startup, THE controller SHALL also schedule a preflight check and publish its result through the existing status JSON and page.
  An unchanged ready observation SHALL NOT trigger another check, and reading the status page SHALL remain read-only.
  The automatic check SHALL run off the readiness event loop, with at most one automatic check running and one coalesced pending rerun, so another readiness transition during a run is not lost.
  The controller SHALL subscribe before capture monitoring begins, stop scheduling when it shuts down, and not run this service in the public proxy role.
  Automatic runs SHALL not change the existing checks or replace the fresh checks before a wake or cutover.
  Why: starting or recovering the standby should replace a stale preflight warning without an operator having to request it; periodic checks on every poll or page refresh add unnecessary database reads.
- **R-PRE-2** (restated, 031) THE preflight check SHALL block only four things, each as `ERROR`: a node whose extension runs a Switchyard version other than the proxy's, which refuses a wake and a cutover (`R-STA-10`), a node that does not record or has not reported while Switchyard records, which refuses a cutover (`R-CAP-11`), a node whose clock differs from the proxy's by more than the tolerance of `R-PRE-17`, which refuses a wake and a cutover (`D-276`), and a node whose Keycloak writes user sessions in batches, which refuses a wake and a cutover (`R-PRE-20`); every other check SHALL block nothing, and the status and the advice show it.
  Why: these make a switch lose changes for certain, while the others can misjudge a deployment, and blocking on them would need an override with its own authentication and audit.
  Disagreement resolved in the capability: 009 named two blocking checks; `D-276` added the clock in 023 and amended `DV-2`.
  It deviates from `C-16`, which asks Switchyard to refuse a wake, drain or switch while any check fails (`DV-2`).
  Since 023, `R-PRE-17` adds a third block, a node whose clock differs from the proxy's, which `DV-2` records (`D-276`); since 031, `R-PRE-20` adds a fourth, sessions written in batches.
- **R-PRE-3** (restated, 023) THE preflight check SHALL warn WHEN the encryption key IDs of the nodes differ, WHEN a cluster is not ready, and WHEN `BLUE` and `GREEN` share a member of a reported view, judged by the members and not by the cache clusters' names, which the two often share on purpose; the clock is checked, and blocks, under `R-PRE-17`.
  Why no check of the shared secret or of the trusted forwarded headers: the proxy cannot observe either without a probe of its own; a wrong secret shows as the failed authentication that both sides log (`R-LOG-2`).
  The clock's tolerance and its block are those of `R-PRE-17` since 023.
- **R-PRE-4** WHEN a cluster runs a Keycloak minor release that no Switchyard test covers, THE preflight check SHALL warn, naming the version and the tested minor releases; a patch release of a tested minor release SHALL pass without a warning, and the extension SHALL capture on any version as on a tested one.
  Why: Switchyard supports a minor release with all its patches and brings out no release for each patch, and operators want to try a new minor release before Switchyard tests it.
- **R-PRE-6** WHEN the preflight check runs, THE preflight check SHALL report how the deployment fits Switchyard, each as `WARN` with the limitation or the guide's section: custom providers of the SPIs the extension wraps (the user provider, the federated storage, the event store, the single-use store and the revoked token store), and a wrapper that an option bypasses; user-managed access in use in a realm while `L-26` is open; the workflows of `R-PRE-5`; and a database other than PostgreSQL, on which Switchyard's tests do not run.
  Why: the extension can be installed asleep without any effect on Keycloak, so the same check serves as a fit check before an operator plans an upgrade, and the status page shows it.
- **R-PRE-7** THE preflight check SHALL take each fact that the extension holds itself and that can differ between nodes, such as the Switchyard version, the encryption key ID, the Keycloak version, the dispatch timeout, the loaded providers and the node's clock, from the per-node reports (`R-CAP-12`), and each fact that the cluster's database holds, such as the workflows, user-managed access and the database vendor, from the preflight endpoint.
  Why two sources: the proxy reaches one node per request behind a cluster's load balancer, so an endpoint alone would check a random node, while the reports reach the proxy from every node; facts in the database are the same on every node, and reading them at every report would load the database for nothing.
  Why on a check rather than a poll: the preflight check reads the database's facts through one extension endpoint per cluster when requested, before a wake or cutover, or when a cluster becomes ready (`R-PRE-1`), because they are the same on every node and change rarely (`D-172`).
  Rejected: carrying them in every per-node report, which reads every realm's workflows on every node at each interval.
  Revisit: if a fact turns out to differ per node.
- **R-PRE-8** WHEN the extension receives an authenticated `GET` on its preflight endpoint, THE extension SHALL answer with the facts of `R-PRE-7` that its database holds, read-only; IF the request has a missing or wrong secret, THEN it SHALL answer `401` (`C-11`).
- **R-PRE-9** THE preflight check SHALL warn about a cluster whose dispatch timeout does not exceed the proxy's forward timeout, which the closing and entry steps need, naming the setting to raise.
  Why not against the round trips: the proxy cannot measure the way from a node to itself without the clocks' offset in it; the operations guide covers the round trip (`R-DOC-35`).
- **R-PRE-17** (restated by a fix outside a feature) WHEN the latest accepted report of a node proves that its clock is more than 2 seconds ahead of the controller's, because the controller received it more than 2 seconds before the time the node stamped on it, or WHEN it proves that the controller's clock is more than 2 seconds ahead of the node's, because the node received the controller's answer to its previous report more than 2 seconds before the time the controller stamped on that answer, THE controller SHALL refuse to wake capture and to start a cutover with `409` and the code `CLOCK_DIFFERS`, naming the nodes and by how many seconds at least they are ahead or behind, and the status and its advice SHALL show the nodes; the preflight check SHALL use the same rule (`R-PRE-3`).
  A subsequent accepted report that proves no difference beyond the tolerance SHALL clear the clock finding on the next check, without a confirmation interval.
  Why one-sided, as NTP bounds an offset by the times of a request and its answer: a delay on the way, such as a slow request or a paused controller, makes a report look older and an answer look newer, so it widens the bounds but never proves a difference that is not there, which avoids false positives due to slow requests; it can hide a difference up to its own length, which the next prompt report or answer shows.
  Rejected: the difference of the report's stamp from the controller's clock, plus half the time the controller took to receive the report, which measured the delay only from the controller's first handler, so a slow request or a paused controller refused a wake with clocks in sync; two consecutive reports at least five seconds apart (026, `D-307`), which cannot confirm with the tests' one-second report interval; a challenge from the controller, which needs another round trip and state.
  Report ordering follows `R-CAP-15`, so a newer sequence after a clock reset replaces the earlier report even when its timestamp decreases.
  A node sends a fresh report at once after a late one and after an answer that changes whether the controller's clock is ahead (`R-CAP-33`), so a finding appears and clears within seconds.
  Revisit: if operators report clock differences that the one-sided bounds miss for long, such as with reports that are always slow.
  Why: the apply's deadline (`R-DLV-18`) needs the clocks to agree within its margin of 5 seconds; a gate at 2 seconds leaves room for drift between two reports (user input).
  Why it blocks, as a version mismatch does, while the other checks still block nothing (`D-276`, amending `DV-2`): the fence of `D-265` holds only while the clocks agree within its 5 seconds, and a refusal before the migration is cheaper than failed batches during it; 2 seconds leave 3 for drift between two reports, which NTP keeps far below.
  Rejected: marking the node or its cluster not ready, as it would stop the deliveries to a cluster that is otherwise healthy, and the target's `503` already refuses each late batch.
  Revisit: if operators report refusals on clocks that NTP keeps in sync, such as on virtual machines that pause.
- **R-PRE-18** (amended in the capability, 031) THE preflight check SHALL report that each cluster writes outbox entries, as the extension does on every supported Keycloak version, and, when the direct route is chosen, the clock difference between the live nodes that their reports prove, failing when it exceeds half of the apply window.
  The proven difference is the largest lower bound of a node's offset to the controller's clock, from its report (`R-PRE-17`), less the smallest upper bound of another node's offset, from the answer to its previous report, and zero when no node has an upper bound yet; a delay only widens the bounds, which avoids false positives due to slow requests (restated by a fix outside a feature, as `R-PRE-17`).
  Before 031, a cluster on Keycloak 26.6 only logged its failed sends; since 031 every supported version captures through the extension's own outbox (`R-SPI-84`).
- **R-PRE-19** (031) WHEN the preflight check runs and a node reports that the feature `persistent-user-sessions` is disabled, THE preflight check SHALL warn about its cluster that online sessions do not replicate and their users sign in again after a switch, naming the feature to enable.
  Why: session obligations come from the session rows a transaction writes (`D-369`), and online sessions held only in memory write none; offline sessions and users still replicate, so an installation may accept signing its users in again (`L-54`).
  The node reports the feature among its facts (`R-PRE-7`); a node that does not report it raises no warning.
  Rejected: refusing to start, which would block such an installation; capturing in-memory sessions from events, a second capture path without the outbox's guarantees.
- **R-PRE-20** (031) WHEN the preflight check runs and a node reports that Keycloak writes user sessions in batches (`spi-user-sessions--infinispan--use-batches`, on 26.6), THE preflight check SHALL report `ERROR` for its cluster, naming the option to remove, and THE controller SHALL refuse a wake and a cutover while any node reports it.
  Why: the batch worker writes session rows outside the transaction of the change and of an inbound apply, so the capture can neither bind them to the change nor tell a mirrored write from a local one, and changes would be lost or echoed for certain; 26.7 and later removed the option.
  Rejected: refusing to start, which would stop Keycloak where the extension is installed asleep for a fit check; a warning, which would let a switch lose changes.
- **R-PRE-21** (031) WHEN the preflight check runs and a cluster's outbox holds more outstanding entries of the recording epoch than `switchyard.drain.max-backlog`, THE preflight check SHALL warn about that cluster with its exact counts of pending entries and dead letters, and name what brings it below the limit.
  Why: the status counts the outbox only up to one more than the limit on every refresh, so it tells that a switch will be refused but not by how much (`D-378`); the preflight runs on request, so an exact count there costs the database only then.
  Rejected: an `ERROR`, as the switch itself refuses the backlog (`R-PRX-162`) and `force` may skip it.

### Preflight check: workflows (extension, proxy)

- **R-PRE-5** WHEN the preflight check runs, THE extension SHALL report through its preflight endpoint, per realm, the enabled workflows that could run twice or not at all across a switch (`L-28`), and THE preflight check SHALL warn, naming the realm, the workflow and why: a step whose `after` is a positive duration, a `schedule.after`, which activates the workflow periodically on each cluster, or scheduled steps in `WORKFLOW_STATE`, including the rows of failed steps, which the scheduled task runs again on either cluster.
  A workflow whose steps all run at once after an event runs on the serving cluster only and passes.
  Why only a warning: the operator decides whether to disable a workflow for the window, or to accept a step that runs twice or not at all.
- **R-PRE-10** THE preflight warning about a workflow (`R-PRE-5`) SHALL name, for a delayed step, its position in the workflow, its type, such as `notify-user` or `disable-user`, and its `after`, and for a schedule, the setting `schedule.after` and its value, so the operator can judge what running the step twice or not at all would do; THE extension SHALL report these fields through its preflight endpoint.
- **R-PRE-11** THE next step of the warning SHALL ask the operator to decide whether a step of that type may run twice, or not at all after a switch, and SHALL not suggest disabling the workflow as a remedy, because a disabled workflow still lacks its state on the other cluster after a switch (`L-28`).

### Preflight check: endpoints, user-managed access and SSF (proxy, extension)

- **R-PRE-12** (restated, 027) WHEN the preflight check runs and a proxy's last report contains unknown writes, THE controller SHALL warn, naming their keys, that Switchyard will refuse them while it records and that a rule opens or freezes them.
  IF a known active proxy has not reported its counts or has lost contact, THEN THE preflight check SHALL warn that the unknown-write information is incomplete, identify that proxy and give the age of its last sample when available.
  A report is a sample, not a guarantee that no unknown writes occurred after it.
- **R-PRE-13** WHEN the preflight check runs and a node reports a realm resource provider or an admin realm resource provider that Keycloak does not ship, whose provider segment no rule classifies, THE preflight check SHALL warn, naming the provider's ID and the cluster, that Switchyard will refuse its writes while it records, and that a rule opens or freezes them; THE extension SHALL report the IDs of these providers, so the operator learns of a custom endpoint before any request reaches it.
  Why: the operator learns of a custom endpoint before Switchyard wakes, not only from requests while it sleeps (`R-PRE-12`) (user decision).
- **R-PRE-14** WHEN the preflight check runs and a realm has an SSF stream that delivers by poll, THE preflight check SHALL warn, naming the realm and the receiver's client, that the security event tokens pending on the drained-from cluster at a switch never reach the receiver (`L-36`), and the next step SHALL ask the operator to tell the receiver's owner, who decides whether the receiver needs to sync again after the switch.
  Rejected: a warning about pending organization invitations, because a leftover invitation fails on the other cluster without harm and an administrator cannot act on it, and about registered adapter nodes, whose loss is rare and acceptable (user decision).
- **R-PRE-15** THE next step of the warning about user-managed access (`R-PRE-6`) SHALL say that the proxy refuses the writes of `D-185` while Switchyard records and that permission requests made at the token endpoint during the window are lost (`L-26`), instead of asking to keep the window short.

### Preflight check: the spill (proxy)

- **R-PRE-16** WHILE the spill is on, WHEN the proxy runs the preflight check, IF the free space of the spill directory plus the bytes of the spill files in it is below `switchyard.queue.max-size`, or the proxy cannot read the free space, THEN THE preflight check SHALL report `SPILL_SPACE_LOW` as a `WARN` with the free space, the files' bytes and the option's value, and an `OK` entry otherwise, also with the spill off.
  Why: free space changes after the start, when the `WARN` line of `R-PRX-74` has scrolled away; the check runs before a wake and a cutover, the steps after which a cluster spills, and the status page shows it; the files count as space, as the spill reuses what they take (`D-234`).
  Why read at each run (`D-234`): operators see a shrinking disk at the steps where it matters, a wake or a cutover, on the status page, not only in the log at the start.
  Rejected: a gauge of the free space, which an alert would need to know the option for; refusing a wake or a cutover, as other files may share the volume and its space can still free up.

### Audit and authentication (proxy, extension)

- **R-LOG-10** WHEN a component records a lifecycle event, an operator's successful action or important diagnostic context without an outstanding problem, THE component SHALL log it at `INFO`.
  WHEN a problematic event is handled by rejection, retry or a safe fallback and requires no outstanding administrator action, THE component SHALL log it at `WARN`; repetitive per-attempt detail MAY remain at `DEBUG`, with the existing rate limits on warnings.
  WHEN a failure requires an administrator to restore configuration or storage, reconcile lost or unsafe changes, requeue or remove a dead letter, or clean up a membership, THE component SHALL log it at `ERROR`, naming the cause, consequence and required action.
  A successful end-user request SHALL NOT lower the severity of a replication failure that needs manual recovery.
  Automatic recovery, including a durable outbox, SHALL NOT be described as completed until it is acknowledged; exhausting recovery or failing to store it SHALL log at `ERROR`.
  Expected compatibility omissions and advisory risks remain `WARN` when they require no repair; expected refusals that enforce the freeze remain `INFO`, and ordinary requests and successful per-batch sends remain `DEBUG`.
  Why: `INFO` explains the lifecycle, `WARN` identifies handled problems, and `ERROR` identifies work left to an administrator (user decision).
  Rejected: choosing severity from the HTTP status or exception type alone, logging every retry at `ERROR`, or leaving manual resync at `WARN`.
- **R-LOG-11** (restated, 031) WHEN a proxy, controller or extension starts, begins its graceful shutdown or completes it, a proxy registers or confirms departure, or a component recovers its connection, THE component SHALL log the transition at `INFO`, with its role and available instance, incarnation and version identifiers.
  WHEN a component loses contact and retries while retaining safe state, THE component SHALL log the transition at `WARN`, and SHALL NOT repeat it for each poll.
  WHEN a proxy's departure is not confirmed within its shutdown wait, or its registration is permanently rejected and it stops polling, THE proxy SHALL log at `ERROR` with the action to restore registration or verify fencing and clean up its membership, distinguishing a proxy without configuration from one that keeps serving its last applied configuration.
  Lifecycle and failure lines SHALL include the relevant mode, capture state, target, state version, operation or batch identifier and configured wait budget where available and needed to diagnose the event, and SHALL preserve the existing restrictions on secrets, user data, escaping and rate limiting.
  A normal state-file write or poll SHALL NOT produce an `INFO` line per operation.
- **R-LOG-1** WHEN a cutover, sleep, wake, capture change, purge, clearing of the timeline or clearing of the failed batches succeeds or is refused, THE proxy SHALL log the caller's address with the old and the new state.
  (As restated by 024, which added the clearing of the failed batches, `R-PRX-107`.)
- **R-LOG-2** (amended in the capability, 027) WHEN a request to the controller's regular interface, from an operator to its management API or from a proxy to the controller, or to the extension's endpoints fails authentication, THE receiver SHALL log a `WARN` line with the caller's address, at most once per address in an interval that the plan sets.
  The interval is one minute (`D-178`).
- **R-LOG-3** (amended in the capability, 027) WHEN the extension's `controller-url` or the controller's cluster URLs use `http` rather than `https`, THE component SHALL log a `WARN` line at startup.
  Since 027 the extension sends to the controller's regular interface and the controller holds the shared secret toward the clusters; a public proxy's cluster URLs carry only public traffic and get no such line.
- **R-LOG-7** THE extension's line about a request that failed authentication (`R-LOG-2`) SHALL name the endpoint, `apply`, `capture` or `preflight`, not the request's path, which a caller can fill with any decoded character, and SHALL log the caller's address escaped as in `R-LOG-6`, since Keycloak can take it from a `Forwarded` header; THE proxy SHALL log the extension's version in the line about a refused batch, its `Switchyard-Version` header (`R-STA-9`), escaped the same way.
  Why: the extension's line logged its request's decoded path, which a caller on the internal network can fill with a line break, and the proxy's line about a refused batch logs a header; the rest of the log lines hold socket addresses, values parsed into enums, or values from authenticated components (user decision, `CA-24`).

### Refused and unknown writes (proxy)

- **R-LOG-4** THE proxy SHALL count and log unknown writes under the key of their method and provider segment, such as `POST /admin/realms/{realm}/my-extension/…`, not under the full path, so path parameters do not multiply the warnings; it SHALL log a key at most once per interval (`D-178`), with the number of writes since the last line, SHALL warn about a forwarded write only when the cluster did not answer `404` or `405`, so a path that matches no endpoint does not warn, and SHALL keep at most a bounded number of keys, logging one line when it drops one.
  Why 1,000 keys, with a new key beyond them counted under `other` and logged once (`D-196`): the count is bounded in memory while the preflight check keeps every key the operator has not covered yet.
  Rejected: evicting old keys, since the preflight check would forget a key the operator has not covered.
  Revisit: if operators hit the cap with real traffic.
  A forwarded unknown write logs at `ERROR` and a refused one at `INFO`: only the forwarded unknown write leaves an operator to add a rule before waking Switchyard (`R-LOG-10`, superseding the severity in `D-197`).
- **R-LOG-5** THE proxy SHALL log each refused write at most once per rule or key and interval, with the number of refusals since the last line.
- **R-LOG-8** THE proxy SHALL derive a reference of 8 lowercase hexadecimal digits from the rule's name or the unknown write's key, keyed with a secret that it draws at each start, append it to the refusal's message in parentheses, such as `(reference 3f9a2c1d)`, and name it in each line of `R-LOG-5`, so a caller can quote it to an administrator, who finds the rule in the log, without the caller learning which rule refused the write; THE proxy SHALL also log each refusal at `DEBUG` with its reference, method, path and the caller of `R-LOG-6`, so an operator who needs the exact request turns that level on while investigating.
  Why a reference per rule rather than per refusal: it needs no store of refusals, since the throttled line of the rule names it in each interval, and a line per refusal at `INFO` would let a caller flood the log (`D-205`, with the refusal's body of `R-PRX-59`).
  Why a key drawn at each start: a caller's reference leads to the rule in the log line of that run, and the metrics carry the rule's name or the key, never the reference, so nothing needs a stable reference or a second secret; the optional secret of `D-207` was withdrawn before it was built.
- **R-LOG-6** WHEN a refused write (`R-LOG-5`) or a forwarded unknown write (`R-LOG-4`) that the proxy logs carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL add the `azp` and `sid` claims of its payload to the line, marked as unverified, without verifying the signature, as the hold reads tokens (`R-PRX-20`), each value cut to a bounded length, as one JSON object whose strings escape quotes, backslashes, control characters and every character outside ASCII, so a crafted value can neither forge a log line nor reorder the text a terminal shows, and SHALL log neither the token nor any other claim; the line names the caller of the write that it logs, and the writes it counts since the last line may come from other callers.
  Why: an administrator can hunt down who called the API, the client and the administrator's session, reason about the edit and tell the caller why it was refused or which rule it needs; the proxy holds no realm keys, so the values are marked as unverified, and an encrypted or opaque token adds nothing; anyone can send such a token, so the values are bounded and logged as a JSON object (user decision, `CA-24`).
  Why escaped and not filtered (`D-203`): escaping keeps the value an administrator searches for, such as a client ID that is a URL, while no byte of it can break the line, and tools can parse it.
  Rejected: an allow-list of characters that replaces or drops the others, since the logged value would then match no client.

### A cluster behind its spill (proxy, withdrawn in 040)

- **R-LOG-9** (withdrawn, 040) A `USER_DELETE` of the cluster that is not serving is an end like any other, which wins on both clusters (`R-APL-40`); the line warned of a deletion that rests on stale state, which depends on who deletes, not on the spill, and the controller keeps no state behind the spill (`D-394`).
  (The 031 text logged an `ERROR` line with the source cluster, the batch ID, the realm, the user ID and the trace ID when the controller forwarded a `USER_DELETE` from a cluster behind its spill.
  Its why: the counter by item type and action (`R-MET-24`), with its alert, shows that the cluster writes, and the stored user and admin events, which reach the serving cluster, show who did what, so the items refused, forwarded or echoed need no line; a delete from a cluster hours behind cannot be undone and may rest on stale state, such as a workflow that deletes users it finds inactive, so the operator sees each one (user input).)
  (Since 031, the lines for dropped single-use puts and for a resync that gives up are gone, as the controller drops no put and asks no resync; 040 withdrew `R-PRX-164` and `R-MET-24`.)

### Failed batches and forced cutovers (controller)

- **R-LOG-13** (031) WHEN reporting replication failures, THE SYSTEM SHALL retain diagnostic identifiers, failure reasons and available trace IDs without emitting resync request bodies in logs or failed-batch status.
  Direct operators to the source outbox, not to replay requests from logs.
- **R-LOG-14** (031) WHEN a forced cutover leaves pending batches, THE controller SHALL identify the source, realm, epoch, affected users and sessions and corresponding source outbox entry IDs in the diagnostic logs, without payloads or resync bodies.
  Retain the same identifiers for a forced cutover in authenticated `forcedCutover` status, not on the public page.
  The controller logs them at `ERROR` and lists at most 1,000 outbox entries, counting the rest; the status keeps them until the next cutover that is not forced or a restart.
  The outbox entries that the controller had not yet accepted when a forced entry step passed them (`R-PRX-162`) carry no users or sessions, as the controller has not read them: it logs them at `WARN` by source, realm and epoch with their entry IDs, and lists them per source under `outbox` in `forcedCutover`.
  Use the IDs accepted by the existing outbox administration calls (`R-APL-33`), not a controller sequence number.

### SAML

- **R-SML-1** THE end-to-end tests SHALL cover a SAML client like the OIDC ones: a login on one cluster, the session used across the switch on the other, single logout, and a rollback.
- **R-SML-2** WHEN a SAML single logout spans several applications and the switch happens between its steps, THE chain SHALL complete on either cluster, or the operations guide SHALL name the limitation.
  The plan starts with an investigation of the front-channel chain, whose progress Keycloak keeps in the user session that it removes at the end, and of a back-channel SOAP logout from an application.
  Why the pin (`D-182`): while draining, the proxy pins a SAML `LogoutResponse` to the cluster that started the logout by the `AUTH_SESSION_ID` marker, because Keycloak keeps a front-channel logout's progress only on that cluster; a chain then fails only when it is still open as draining ends, which the operations guide names (`L-34`), and the capture of a session's state without an event narrows that to user sessions kept only in memory (`R-SML-3`, `D-184`).
  Rejected: replicating the user session's logout state, since the progress also lives in an authentication session, which Switchyard does not replicate (`D-133`).
  Revisit: with the replication of authentication sessions.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-178` Rate-limited lines log at most one line per key per minute, including lines promoted from `WARN` to `ERROR` by `R-LOG-10`, and the preflight's clock check allowed 5 seconds.
  Why: logs stay readable under a flood, and a clock off by more than a few seconds already shows in tokens' times.
  Rejected: an option per setting, which is more to explain.
  Revisit: if operators ask for other values.
  It shapes `R-LOG-2`, `R-LOG-4`, `R-LOG-5` and the delivery's lines (`R-DLV-15`); the clock's tolerance is 2 seconds since `D-276` (`R-PRE-17`).

## Assumptions

- **A-64** Keycloak's workflows are read through `WorkflowProvider.getWorkflows()`, `Workflow.getSteps()`, `WorkflowStep.getAfter()`, the workflow's configuration and `WorkflowStateProvider.hasScheduledSteps()`, the same in 26.6.4 to 26.8.2; these are Keycloak's private SPI, so the extension's tests cover them on each supported version.

## Verification

The logging alignment has focused coverage for severity, diagnostic context and bounded lifecycle transitions.
There is no end-to-end assertion of every startup or shutdown line, and the existing state-write refusal tests do not assert every promoted log level.

| Requirements | Verified by |
|---|---|
| `R-LOG-10`, `R-LOG-11` | `RoleStartupTest` (confirmed, unconfirmed, failed and timed-out departure, the completed shutdown of each role), `ControllerClientTest` (registration, first configuration, failure and recovery, rejection and no poll spam), `ProxyMembershipTest` (arrival and departure), `PreflightTest` (summary levels), `DispatcherTest` (manual resync and connectivity transitions), `SwitchyardConfigTest` (missing configuration), `WriteGateTest`, `RateLimitedLogTest`, `CutoverRunTest` and the queue logging tests below; the startup and shutdown-start lines and each state-write failure's level have no dedicated assertion |
| `R-PRE-1` … `R-PRE-4`, `R-PRE-6`, `R-PRE-7`, `R-PRE-9` | `PreflightTest` (each check from reports and facts, statuses, codes, the tested minor releases), `PreflightIT` step 3 |
| `R-PRE-1` readiness trigger | `AutomaticPreflightTest` (transitions, coalescing, failures and shutdown), `AutomaticPreflightRunTest` (first readiness, stable polls and recovery), `RoleConfigTest` (no controller probes in the public proxy role), `PreflightTest` (last-result publication order) |
| `R-PRE-5`, `R-PRE-8`, `A-64` | `PreflightIT` (a workflow with a delayed step, one with `schedule.after`, one that passes; `401` without the secret), on each supported version in the upgrade-path matrix |
| `R-PRE-10` … `R-PRE-15` | `PreflightTest` (each warning and next step), `PreflightIT` (the workflow fields, the providers and an SSF poll receiver from real nodes) |
| `R-PRE-12` (027) | `PreflightTest` (the keys of each proxy's last report, a proxy without a sample or without contact named with the age of its sample), `ProxyCountersTest`, `StatusWritesTest`, `WriteGateTest` (a forwarded unknown write in the proxy's report) |
| `R-PRE-16` | `PreflightTest` (`SPILL_SPACE_LOW`: below, enough, the files counted as space, an unreadable free space, the spill off), `SpillStartTest` |
| `R-PRE-17` | `PreflightTest` (a report that arrives before it was sent shows the node ahead, an answer that arrived before the controller sent it shows the node behind, a slow report or answer proves no difference), `NodeReporterTest` (the controller's lead measured from its answer, a fresh report when the finding changes), `WireContractTest` (`controllerAheadMillis`, `repliedAt`), `PreflightTest` and `CutoverTest` (the wake and the start of a cutover refused with `CLOCK_DIFFERS`, recovery on a fresh report), `AdviceTest`; `CaptureIT`, `FullFidelityIT`, `ApplyIT`, `OperatingIT`, `OutboxIT`, `ResyncIT` wait for fresh reports after a clock reset or controller pause |
| `R-LOG-1` … `R-LOG-3` | `ManagementLogTest`, `FailedClearTest` (the caller's address in the clearing's line), `ApplyIT` (the extension's line for a wrong secret), `SwitchyardConfigTest` (the `http` warning for `controller-url`), `ConfigTest` (selects the `http` cluster URLs that the controller warns about); gap: no test checks the controller's `http` line itself, or the line for a proxy's call to the controller that fails authentication |
| `R-LOG-4` … `R-LOG-7` | `RateLimitedLogTest`, `WriteGateTest` (no warning after `404` or `405`, the key cap, the caller in the line), `BearerCallerTest`, `LogValuesTest`, `ApplyIT` (the endpoint named, not a path with an encoded line break), `ManagementLogTest` (the version header quoted) |
| `R-LOG-8` | `WriteGateTest` (the same reference for the same rule and another for another rule, the reference in the log line, the line at `DEBUG` per refusal) |
| `R-LOG-9` | Withdrawn in 040 |
| `R-LOG-13` | `DeliveryTest`, `StatusTest` and `CutoverTest` (entry, user and session IDs and no request body or `resync` field in the lines and the status), `WireContractTest` (`BatchSummary`), `DrainingIT` (a rejected batch requeued by the entries that `failedBatches` and the `ERROR` line name) |
| `R-LOG-14` | `CutoverRunTest` (a forced cutover's pending changes by user, session and entry, at most the limit of entries and the rest counted), `SwitchEntryTest` (`force` lists the blockers of every page), `DrainingIT` (removes exactly the entries that `forcedCutover` names from the source's outbox) |
| `R-SML-1`, `R-SML-2` | `SamlIT` |
| `R-PRE-17` (026) | `PreflightTest`, `OutboxIT`, `SamlIT` |
| `R-PRE-18` | `PreflightTest` (the direct route counts only the difference that the reports prove) |
| `R-PRE-2` (031), `R-PRE-19`, `R-PRE-20` | `PreflightTest` (sessions in memory or written in batches named per node in a cluster of mixed nodes, nothing for a node that reports neither, a wake and a cutover refused with `SESSIONS_IN_BATCHES`), `CutoverTest`, `AdviceTest`, `NodeReporterTest` (the use-batches option from the factory's operational info) |
| `R-PRE-21` | `PreflightTest` (the exact count above the limit), `DispatchStoreTest` (the capped count of a refresh), `SourceCutIT` (the exact count's cost) |

## History

- [009](../specs/009-hardening/spec.md) added the preflight check (`R-PRE-1` to `R-PRE-9`), the audit and authentication lines (`R-LOG-1` to `R-LOG-3`) and the SAML coverage (`R-SML-1`, `R-SML-2`), with `D-172`, `D-178`, `D-182` and `DV-2`.
- [015](../specs/015-security-gaps/spec.md) added the workflow fields and the warnings about unknown writes, custom endpoints, SSF streams and user-managed access (`R-PRE-10` to `R-PRE-15`), and the lines about refused and unknown writes (`R-LOG-4` to `R-LOG-8`), with `D-196`, `D-197`, `D-203`, `D-205` and `CA-24`.
- [018](../specs/018-queue-spill/spec.md) added the spill's space check (`R-PRE-16`, `D-234`) and the lines of a cluster behind its spill (`R-LOG-9`).
- [023](../specs/023-review-findings/spec.md) added the clock gate (`R-PRE-17`, `D-276`), amending `DV-2`.
- [024](../specs/024-security-review/spec.md) restated `R-LOG-1` for the clearing of the failed batches.
- [026](../specs/026-durable-replication/spec.md) added the outbox and the clock difference of the direct route to the preflight check (`R-PRE-18`), and restated `R-PRE-17` to count two reports in a row, with `D-307`.
- [027](../specs/027-proxy-high-availability/spec.md) restated `R-PRE-12` for the unknown writes that each public proxy reports to the controller, with a warning while a proxy's sample is missing (`D-319`, in the decision log as it spans the status too), and added to `R-PRE-1` the controller's automatic preflight check when a cluster becomes ready.
  In the capability, `R-PRE-1` was amended so that the controller runs the preflight check through its management API, and `R-LOG-2` and `R-LOG-3` to name the controller's regular interface and `controller-url`.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the warnings about sessions kept only in memory and about an outbox above the backlog limit and the block of sessions written in batches (`R-PRE-19` to `R-PRE-21`), and the identifiers of a failed batch and a forced cutover in place of resync bodies (`R-LOG-13`, `R-LOG-14`); it restated `R-PRE-2` with the fourth block, `R-LOG-9` for the controller without the lines of dropped puts and resyncs, and `R-LOG-11` with the completed shutdown, citing `D-369` and `D-378`, which stay in the decision log.
  In the capability, `R-PRE-18` was amended, as every supported version writes outbox entries.
- [040](../specs/040-final-endings/spec.md) withdrew the line about a `USER_DELETE` from a cluster behind its spill (`R-LOG-9`, `D-394`).
- A fix outside a feature amended `R-PRE-17`: a node sends a fresh report at once after a late one (`R-CAP-33`), which replaces the rejected quicker retry.
- A fix outside a feature, after slow requests refused wakes with clocks in sync, restated `R-PRE-17` and `R-PRE-18` to flag only a clock that a report or an answer proves ahead, with the controller's answer stamped with its clock and the node's measurement in its next report (`R-CAP-33`).
