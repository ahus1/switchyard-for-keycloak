# Routing and cutover

Status: living; moved from the specs 001 to 004, 009, 013, 022, 023, 026, 027 and 031 (`D-278`), with the changes of 040.

This is the current contract of how Switchyard routes public traffic and switches it between `BLUE` and `GREEN`: the routing by mode, the login markers, the forwarded headers, the block of the extension's paths, the hold of a request while draining, the split between the public proxies and the controller, the routing decisions that the clusters' databases keep and their recovery, and the cutover with its endpoint, its transitions, the entry step with its check of the sources' backlog, the drain, the closing step with its check of the drained-from source and `force`.
Since [027](../specs/027-proxy-high-availability/spec.md), one or more public proxies route the traffic, each by the mode it has applied, and one controller decides the mode, runs the cutover and answers the proxies' hold calls (`CA-28`).
"The proxy" below is a public proxy; a requirement that names the controller holds for the controller.
A route of replication named `proxy` keeps its name, and goes through the controller.
Its code home is the module `switchyard-proxy`, package `org.keycloak.switchyard.proxy.routing`: `PublicRoutes`, `Routing`, `Markers`, `ForwardedParser`, `TrustedProxies`, `ExtensionPaths`, `RequestHold`, `HoldContext`, `ControllerHoldCaller` (the proxy's hold call), `ControllerHold` (the controller's answer), `CutoverCheck`, `CutoverRun`, `CutoverCoordination`, `DesiredStates`, `Cutover`, `ForcedCutover`, `RoutingReadiness`, `SwitchEntry`, `ClosingCheck`, `CutClient` and `SourceCutCheck` (the checks of the sources' backlog at the entry and closing steps), and `DecisionWriter`, `RouteRecovery` and `RoutingDecisions` (the routing decisions and their recovery); `ProxySnapshot` and `LocalAdmission` in `….proxy.state` hold a proxy's applied state and its in-flight counts; `Mode`, `Role`, `HttpClients` and `KeycloakPath`, shared with the freeze, sit in `….proxy.common`, and the controller's cutover endpoint in `ManagementRoutes` in the root package; the extension keeps the routing decision and its fence in `StateStore` and serves it in `DecisionResource`, and takes and checks a source's backlog in `SourceCut` and `CutResource`, in `switchyard-spi` ([code map](../../docs/development/code-map.md)).
It collects the routing and cutover requirements (`R-PRX-*`, and `R-DLV-12`, `R-DLV-13` and `R-DLV-19` of the entry step) of [001](../specs/001-walking-skeleton/spec.md), [002](../specs/002-single-upgrade/spec.md), [003](../specs/003-multi-node/spec.md), [004](../specs/004-operating/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [018](../specs/018-queue-spill/spec.md), [022](../specs/022-cutover-body/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md) and [040](../specs/040-final-endings/spec.md), as they hold now, with the latest restatement of each, and `R-CAP-30` of 031, the routing decision that the extension keeps.
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-PRX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

Users keep their sessions, tokens and logins in progress while an operator switches the traffic from one cluster to the other and back, with one request per switch (`C-10`), and the loss or restart of one public proxy does not stop them.
Before the target gets regular traffic, it holds every change that the other cluster made, and a login that started on the cluster being left finishes there while the switch drains.
While Switchyard sleeps, the proxy leaves no trace in cookies and codes, so an operator can take it out of the traffic path.

Personas: the [administrator](../personas.md#administrator-new-to-switchyard), who switches and rolls back, the [on-call SRE](../personas.md#on-call-sre), who watches a switch and forces one in an emergency, and the [security reviewer](../personas.md#security-reviewer), who checks that the public listener exposes none of Switchyard's endpoints and that a marker routes only what it must.

## Scope

In scope: the roles of the proxy and the controller in routing, the routing decisions that the controller commits in a cluster's database before it publishes them, and their recovery after the controller lost its state, the public listener, the routing by mode and while draining, the markers on the `AUTH_SESSION_ID` cookie and the authorization code, the forwarded headers it reads from a trusted proxy and sends to the clusters, the block of the extension's paths, the lifetime of pooled connections, the hold of a request while draining and the proxy's call to the controller for it, the cutover endpoint and its body, the transitions, the entry step with the evidence it requires and the check and limit of the sources' backlog, the drain with each proxy's local countdown, the closing step with its acknowledgement barrier and its check of the drained-from source, the return from a drain and the forced cutover; the route of replication, its choice, its switch and its handover to the controller in a drain.

Out of scope:

- The classification of public writes and their refusal while Switchyard records (`R-PRX-53` … `R-PRX-60`), which [Write freeze](write-freeze.md) holds; that check runs before the routing.
- The queue, the delivery, its order and retries, the hold's waiter inside the queue and the futures it waits on (`R-DLV-*`, `R-PRX-91` … `R-PRX-99`), which [Queue and delivery](queue-and-delivery.md) holds.
- The state file, the status JSON and page, the advice, the codes and the timeline (`R-PRX-28` … `R-PRX-35`, `R-STA-*`), and the desired state, its long poll, proxy membership and the controller's listeners (`R-PRX-117` … `R-PRX-131`, `R-PRX-142` … `R-PRX-144`), which [State and status](state-and-status.md) holds; this file names where a cutover writes to them.
- The ingestion of batches and the readiness of a cluster (`R-ING-*`, `R-DLV-11`), which [Ingestion and nodes](ingestion-and-nodes.md) holds, with the logout rules at ingestion (`R-PRX-24` … `R-PRX-27`) that 040 withdrew.
- The capture state and the refusal of a cutover while a node does not record (`R-CAP-11`), which [Capture](capture.md) holds, and the preflight check's blocks (`R-PRE-2`, `R-PRE-17`), which [Preflight and hardening](preflight-and-hardening.md) holds, as it holds the SAML logout across a switch (`R-SML-2`).
- The options of the proxy and the controller and the choice of role (`R-CFG-*`), which [Configuration](configuration.md) holds.
- A canary that routes chosen traffic to the other cluster (`D-129`), and signed markers (`D-132`), both ideas without a milestone.

## Requirements

### The proxy and the controller

- **R-PRX-115** (027) THE proxy SHALL route public traffic to `BLUE` and `GREEN`, enforce the freeze and call the controller for the hold; THE controller SHALL run the sequencer, queue, spill, state file and cutover state machine.
  Several proxies may serve at once, also while Switchyard records, and each routes by the mode it has applied; they can apply a new mode at slightly different times (`CA-28`).
  The roles run as separate instances of one image (`R-CFG-18`, `D-311`).
- **R-PRX-116** (027) WHEN a proxy receives state from a controller of a different Switchyard version, THE proxy SHALL assume Switchyard is sleeping and not enforce the freeze.
  Different versions may overlap only while Switchyard sleeps; other behaviour during a mismatch is undefined.
- **R-PRX-141** (027) WHILE not draining, loss of controller contact SHALL NOT by itself change the proxy's mode.
  An established proxy keeps serving with its last applied state (`R-PRX-122`).

### Routing decisions (controller, extension)

- **R-CAP-30** (031) WHEN recording or sleeping, THE SPI SHALL persist the capture state, committed routing generation and public traffic destination together in `SWITCHYARD_STATE` and return them in capture status, including the direction and deadline for a drain.
  The clone inherits the decision.
  Sleep retains the destination with a new generation, deactivates the epoch and clears clone readiness.
  Switchyard upgrades must preserve this state even when they recreate the outbox.
- **R-PRX-157** (031) BEFORE publishing a routing or capture state change to any proxy, THE controller SHALL durably commit the next generation through the SPI of the destination of that decision.
  When no committed routing generation exists, initialize `SWITCHYARD_STATE` from the decision the controller is about to publish, even if the route is unchanged.
  The same rule applies to first installation and upgrade.
  No separate startup migration is required, and repeating an unchanged publication does not advance the generation.
  Commit wake and sleep on the serving cluster, drain entry, deadline changes and completion on the drain target, and cancellation on the cluster traffic returns to.
  Copy routing changes to the other recording cluster and sleep to the peer on a best-effort basis without delaying publication or requiring its acknowledgement.
  Never propagate a wake to the standby or let a delayed copy replace a newer generation.
  Why: operators must be able to cancel a drain back to BLUE even when GREEN is unavailable (`R-PRX-140`).
  A proposed change is not a committed decision, and a generation must never identify two decisions.
- **R-PRX-161** (031) WHEN an operator cancels a drain or its closing step while a routing commit on the drain target is uncertain, THE controller SHALL allow cancellation without waiting for that target by committing the next higher generation on the cluster traffic returns to.
  The cancellation must outrank every attempted generation, including the uncertain one, and must itself be confirmed committed before publication.
  A delayed commit or reply for the superseded decision must not undo the cancellation.
  This does not authorize automatic failover or guessing a generation after state loss.
- **R-PRX-163** (031) WHEN the controller resolves a routing commit whose outcome is unknown, THE controller SHALL first fence that commit's generation at its commit site, so that the commit, if it arrives later, is refused, and only then read the site: a stored decision is settled, any other is abandoned.
  The extension refuses every commit and copy at or below the highest fenced generation, under the same lock as a commit, also before the cluster stores any decision.
  A fence that does not answer leaves the commit uncertain, and the controller fences again.
  Why: a read alone cannot tell a lost commit from a delayed one; a delayed wake that lands after the controller abandoned it starts an epoch that only a sleep naming it can end, so the cluster refuses every later decision and the controller is stuck, and a delayed sleep would stop recording while the controller believes it records.
  Rejected: sending a conditional sleep for an unknown epoch above the committed generation, which repairs only a late wake; resuming the proposal by committing it again, which a restart must not do (`R-PRX-158`).
- **R-PRX-160** (031) WHEN recovering without a controller state file and only one cluster is reachable after cloning, THE controller SHALL restore `SLEEPING` and route to that cluster if a fresh read of its persisted decision confirms `SLEEPING` with itself as the destination.
  A cached report, a default sleeping state without a committed generation or a copy naming the absent peer does not suffice.
  Why: the next wake must commit on the serving cluster before any further switch, so its own sleeping decision cannot survive that wake.
- **R-PRX-158** (031) WHEN recovering from controller state loss with fresh reports from both clusters, THE controller SHALL recover the destination and capture state from the highest committed generation, even across epochs.
  A newer sleeping decision supersedes an older recording report from a peer that missed sleep.
  A newer wake does not authorize replication to a stale peer.
  Resume replication between the clusters only when both report `RECORDING` with the same active epoch and matching clone-ready marker.
  Never infer the route from queue contents.
  Before the drain is committed, keep the previous route and require a new switch request to repeat entry checks.
  Once committed, resume the drain toward its recorded destination or enter closing if its deadline has passed, even if publication was interrupted.
  Recovery does not waive proxy coordination, readiness or catch-up checks.
  If the latest decision cannot be established, including conflicting decisions at the same generation, remain unready and report the conflict rather than guessing a route.

### Public routing and the forwarded headers

- **R-PRX-1** (restated, 002) THE proxy SHALL reverse-proxy every public request to exactly one cluster chosen by the current mode, preserve the request's method, path, query, body, `Host` header and cookies, and send the client's address, protocol and host in the forwarded headers of `R-PRX-61`.
  It replaces any `Forwarded` and `X-Forwarded-*` headers it receives, and takes the client from them only for a trusted proxy (`R-PRX-17`), because it is the trust boundary in front of Keycloak (`C-11`).
- **R-PRX-2** WHILE the mode is `BLUE`, THE proxy SHALL route all public requests to `BLUE`; WHILE the mode is `GREEN`, to `GREEN`.
- **R-PRX-14** WHEN the mode changes, THE proxy SHALL let requests already in progress finish on their original upstream (`C-10`).
  The proxy reads the mode once per request, when it routes the request and counts it as in flight to the chosen cluster in one step (`R-PRX-44`).
- **R-PRX-16** THE proxy SHALL, on a best-effort basis, handle requests without blocking the Vert.x event loop or holding a worker thread while it waits for an upstream, a delivery before the answer (`R-DLV-8`) or a retry backoff, and SHALL stream public request and response bodies without buffering them.
  The exceptions are form bodies up to `switchyard.token-body-limit`, 64 KiB by default: those of token requests, to read and remove the code marker (`R-PRX-6`) and for the hold, and while draining those of revocation, introspection and logout requests, for the hold (`R-PRX-20`), and those of requests to a realm's SAML endpoint, to route a `LogoutResponse` (`R-PRX-23`).
  A larger body is streamed unchanged, routed by the mode and not held; a form without `Content-Length` is read as `R-PRX-103` states.
  Rewriting `AUTH_SESSION_ID` cookies and `Location` headers (`R-PRX-3` … `R-PRX-5`) touches headers only.
- **R-PRX-103** WHEN a token request, or while draining a revocation, introspection, logout or SAML request, has a form body without `Content-Length`, THE proxy SHALL read the form up to the size limit of the token body, as it does for a form with a length, and stream the body untouched only once the limit is passed.
  Such a form comes over HTTP/2 or as chunked HTTP/1.1; the proxy reads what arrives up to `switchyard.token-body-limit`, and past it forwards what it read followed by the rest of the stream, and skips the marker and the hold as for a larger form with a length (`R-PRX-16`).
  Why (`D-274`): HTTP/2 and chunked requests need no length, so refusing them would break clients, and streaming them skipped the hold and left the code marker on the code of a token request; browsers send a length (`A-80`), so a form without one mostly comes from a scripted client.
  Rejected: refusing a form without a length; streaming it unread.
- **R-PRX-166** WHEN an upstream response has a known length, THE proxy SHALL end the response to the client with its last piece of body, so that over HTTP/2 the last `DATA` frame carries `END_STREAM`, and a response without a body ends with its `HEADERS` frame; a response of unknown length SHALL be relayed as before.
  Why: vertx-http-proxy ends every body with a separate empty `DATA` frame; curl 7.76 then often closes the connection with a reset, and since the netfilter change that keeps an established entry for 5 minutes after a reset with a mismatched sequence number, a later connection from the same local port reached a removed proxy Pod and hung ([#65](https://github.com/ahus1/switchyard-for-keycloak/issues/65)); Keycloak itself ends a response with its last frame.
  Rejected: a fixed local port per request in the Kubernetes rollout test, which hides the effect only there; documenting it for operators, who cannot change their clients or kernels; waiting for an upstream fix, tracked in [#68](https://github.com/ahus1/switchyard-for-keycloak/issues/68).
- **R-PRX-9** (restated, 027) THE proxy SHALL expose no Switchyard endpoint on its public listener; ingestion and control endpoints are on the controller's regular HTTP interface (`C-11`, `R-PRX-142`).
  Before 027, the proxy's own management interface served them.
- **R-PRX-17** WHEN the peer of a public connection is a trusted proxy, THE proxy SHALL take the client from the received headers of the type that `switchyard.proxy-headers` sets (`R-CFG-15`), `forwarded` or `xforwarded`:
  - the address is the first `for` or `X-Forwarded-For` value, walking from right to left, that is not a trusted proxy, or the leftmost one if all are;
  - `proto` and `host` come from the same `Forwarded` element, or from the last `X-Forwarded-Proto` and `X-Forwarded-Host` values, with `R-PRX-63`.

  Trusted proxies are IP literals or CIDR ranges in `switchyard.trusted-proxies`; the proxy never resolves names.
- **R-PRX-18** IF the peer is a trusted proxy and the received headers are missing or malformed, such as a `for` that is not an IP literal, THEN THE proxy SHALL use the peer as the client, as for an untrusted peer.
- **R-PRX-61** THE proxy SHALL send the client's address, protocol and host to the clusters in the headers of the type that `switchyard.proxy-headers` sets (`R-CFG-15`), in the form that Keycloak's Quarkus reads:
  - for `forwarded`, one RFC 7239 `Forwarded` element with `for`, `proto` and `host`, with the port within `host`;
  - for `xforwarded`, one value each of `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, with the port within `X-Forwarded-Host`, and no `X-Forwarded-Port`.

  It SHALL keep removing every `Forwarded` and `X-Forwarded-*` header it receives, whatever the type, and send the client alone, not the chain of proxies, because Keycloak takes these values only from a peer it trusts (`A-4`, `A-71`).
- **R-PRX-62** WHERE the type is `xforwarded`, WHEN the peer is a trusted proxy that sent `X-Forwarded-Prefix`, THE proxy SHALL send its first value on, so a load balancer that strips a path prefix keeps working through the proxy.
- **R-PRX-63** WHEN the proxy takes the client from the `X-Forwarded-*` headers of a trusted proxy (`R-PRX-17`), it SHALL also read `X-Forwarded-Port`, which replaces the port within the host, and `X-Forwarded-Ssl: on`, which sets the protocol to `https` even over `X-Forwarded-Proto`, as Quarkus does, so Keycloak sees the same client through the proxy as without it (`A-71`).
- **R-PRX-48** THE proxy SHALL close each pooled connection to a cluster, for public traffic and for deliveries, once it has been open for a maximum lifetime, `switchyard.connection.max-lifetime`, 2 minutes by default, after the requests on it have finished.
  Why: a Kubernetes Service, like any TCP load balancer, picks a node per connection, so without a lifetime a node that restarts or joins gets no requests while the proxy keeps its connections; with up to 256 connections per cluster, 2 minutes means about two new connections per second at most.

### Login markers

- **R-PRX-3** WHEN an upstream response sets the `AUTH_SESSION_ID` cookie, THE proxy SHALL append a marker that names that upstream to the cookie value and leave all cookie attributes unchanged, so the marker shares the cookie's lifecycle (`D-9`, `A-6`).
  The marker follows a separator that is neither part of the base64url alphabet nor `.`, which Keycloak uses for its own route suffix.
  Browser authentication flow steps always run in the browser, so this works for every client type.
- **R-PRX-4** WHEN a public request carries an `AUTH_SESSION_ID` cookie with a known marker, THE proxy SHALL remove the marker before forwarding, in every mode.
- **R-PRX-5** WHEN an upstream redirect response carries an authorization `code` in the `Location` query or fragment, and carries neither an `id_token` nor a `response` (JARM) parameter, THE proxy SHALL append a marker that names the upstream to the code.
  Hybrid flows bind the original code through `c_hash`, and JARM responses are signed, so these and `form_post` responses stay unchanged and fall back to the mode's default routing.
  Why a suffix like the cookie's (`code~sy-blue`, not `sy-blue~code`): one format is easier to recognize in logs and to explain, and nothing depended on the code marker being a prefix (`D-17`).
  Rejected: keeping the prefix, which made no functional difference.
- **R-PRX-6** WHEN a token request with `grant_type=authorization_code` carries a code with a known marker, THE proxy SHALL remove the marker before forwarding, in every mode.
- **R-PRX-7** WHILE the mode is draining, THE proxy SHALL route a request to the drained-from cluster when it is a flow continuation request whose `AUTH_SESSION_ID` cookie marker names that cluster, or when it is a token request whose code marker names that cluster, and route every other request to the drained-to cluster, except as `R-PRX-23` and `R-PRX-44` state.
  A flow continuation request is a request whose path starts with `/realms/{realm}/login-actions/` or `/realms/{realm}/broker/`; `R-PRX-23` adds the confirmation of a logout and a SAML `LogoutResponse`.
  Why only flow continuations: Keycloak keeps the cookie for the whole browser session, so pinning every request with it kept new logins, for example after a page refresh, on the drained-from cluster, and the drain never finished for that browser (`D-16`).
  The trade-off: a second tab whose flow started on the drained-from cluster may see "page expired" when a new flow in another tab replaces the cookie; Keycloak's check of logins in other tabs restarts it through `login-actions/restart`, a continuation that follows the current cookie.
  No test covers two tabs, as it needs a real browser with JavaScript, and the case is rare and has no security impact.
  Rejected: pinning by cookie on every path, the original rule, which drains too slowly; tracking flows by `tab_id` in the proxy, which keeps state in the proxy.
  Revisit: if users report expired login pages during draining.
  A client can put the drained-from cluster's marker on a request on purpose; the threat model accepts this for the drain time (`TM-5`), and signed markers would narrow it (`D-132`).
- **R-PRX-47** WHILE Switchyard sleeps, by the desired capture state that the proxy keeps (`R-CAP-7`), THE proxy SHALL add no markers to the `AUTH_SESSION_ID` cookie or to authorization codes, and keep stripping the markers of requests, so that once the logins started while it recorded have ended, the operator can remove the proxy from the traffic path without breaking a login.

### The extension's paths

- **R-PRX-8** WHEN a public request targets a path under `/realms/{realm}/switchyard/`, THE proxy SHALL respond `404` without contacting any upstream (`C-11`).
- **R-PRX-39** WHEN a public request targets a path under `/admin/realms/{realm}/switchyard/`, THE proxy SHALL respond `404` without contacting any upstream, as it does for the extension's endpoints under `/realms/{realm}/switchyard/` (`R-PRX-8`).
- **R-PRX-40** THE proxy SHALL apply `R-PRX-8` and `R-PRX-39` to every form of a path that Keycloak resolves to an endpoint of the extension, including percent-encoded characters, dot segments, repeated slashes and path parameters, and SHALL answer `400` without contacting any upstream for a path whose percent-encoding does not decode as UTF-8.
  Why on the path as Keycloak resolves it: nothing outside needs the extension's endpoints, and a match on the raw path lets encoded or dot-segment variants through; administrators send a resync to the cluster's URL on the internal network (`D-85`).
  Rejected: keeping the resync public, as an admin token suffices; rejecting all encoded slashes and path parameters.
  Revisit: when administrators need the resync from outside, or when the extension adds a path outside these prefixes.

### Routing while draining

- **R-PRX-23** (restated, 009) WHILE the mode is draining, THE proxy SHALL route the protocol steps of the table below as it states, and every other request under `R-PRX-7`.
  A step that falls back to the mode goes to the drained-to cluster, where it works because the state it needs is replicated (`C-10`).

  | Step | Attributed by | Works on the drained-to cluster because |
  |---|---|---|
  | Browser authentication flow, broker callback | `AUTH_SESSION_ID` marker (`R-PRX-7`) | attributed |
  | Authorization code redemption | code marker (`R-PRX-5`, `R-PRX-6`) | attributed |
  | Refresh, revocation, introspection, user info, logout | falls back | sessions are replicated |
  | Device authorization: verification and polling | falls back | the device and user code records are replicated (`R-SPI-34`) |
  | CIBA: callback and polling | falls back | the request and result records are replicated (`R-SPI-34`) |
  | Pushed authorization request, then authorization | falls back | the request record is replicated, with its key translated between the versions (`D-51`); the authorization request starts a browser flow on the drained-to cluster |
  | SAML artifact resolution | falls back | the artifact record and the client session note that holds the response are replicated |
  | Confirmation of an OIDC logout without an ID token hint, `/realms/{realm}/protocol/openid-connect/logout/logout-confirm` | `AUTH_SESSION_ID` marker | attributed (`D-183`) |
  | SAML single logout: an application's `LogoutResponse` to the realm's SAML endpoint, with `SAMLResponse` in the query or the form | `AUTH_SESSION_ID` marker | attributed (`D-182`, `R-SML-2`); a front-channel logout that outlasts the drain with sessions kept only in memory fails at its next application (`L-34`) |
  | Action token link from an email | `AUTH_SESSION_ID` marker (`R-PRX-7`) if the browser has one, otherwise falls back | attributed, or the token is signed with the shared keys (`C-14`) and its single-use record is replicated; a token bound to an authentication session (`asid`) that only the other cluster has starts a new flow there, or fails for an account link (`L-16`) |

  Why the logout confirmation: it needs the logout's authentication session, which only the cluster that showed the page has, so without the pin a logout confirmed after the drain started fails and the user stays signed in, for any drain time (`D-183`).
  Rejected: naming it as a limitation, since the fix is the routing rule of a login.
  Revisit: with the replication of authentication sessions (`D-133`).

### The hold

- **R-PRX-19** (restated, 027) WHILE the proxy's applied mode is draining or in its closing step, WHEN a public request names a user or a session that a batch still queued for the request's target cluster also names, THE proxy SHALL consult the controller and hold the request until no such batch is queued or the hold timeout `switchyard.hold.timeout`, 2 seconds by default, expires, and then forward it (`C-5`).
  WHEN the controller is known unreachable, the proxy bypasses the hold as `R-PRX-135` specifies.
  Oversized keys and hold calls follow `R-PRX-132`.
  This removed `L-2`, a request routed to a cluster before a queued batch it depends on.
  The hold orders a request after the batches queued before it; when both clusters change the same user or session at the same moment, the last write wins on each and they disagree until the next change or a resync (`L-37`).
- **R-PRX-20** THE proxy SHALL take the names from the payload of the `KEYCLOAK_IDENTITY` cookie (`sub`, `sid`), and for token, revocation, introspection and logout requests from the payload of the `refresh_token`, `token` or `id_token_hint` parameter (`sub`, `sid`) in the form body, or for a logout also in the query, without verifying signatures, because they serve only to delay a request (`D-47`, `A-28`).
- **R-PRX-21** (restated, 027) IF the number of requests held for a target at a proxy reaches `switchyard.hold.max-requests`, 1000 by default, THEN THE proxy SHALL forward further requests without holding them and count them as `holdOverflows`.
  The controller's status JSON and page SHALL show each proxy's last reported count per target, with its sample's availability (`R-STA-18`).
  A held request that ends before its batch, because its hold timed out or its client disconnected, frees its slot at once, but leaves a small registration on the batch until the batch ends (`L-42`, `R-PRX-98`).
- **R-PRX-22** (restated, 027) EACH proxy SHALL count held requests and requests whose hold timed out per target cluster, as `held` and `holdTimeouts`.
  THE controller's status JSON and page SHALL show each proxy's last reported counts per target, with their sample's availability (`R-STA-18`).
  Before 027, the single proxy showed its own counts in the status.
- **R-PRX-64** WHILE the mode is draining, WHEN a token request polls with a `device_code`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target puts or removes the single-use record whose key is `dc.<device_code>`, found by that key's hash in the batch's envelope (`D-97`, `A-72`).
- **R-PRX-65** WHILE the mode is draining, WHEN a token request has the `grant_type` `urn:openid:params:grant-type:ciba`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target names the poll's realm, the realm of its path `/realms/{realm}/…`, and puts or removes any single-use record (`A-72`).
  Why a key per realm, `r:` and the realm's name, which the store adds to a batch's hold keys only, and only when the batch has a single-use key: `SwitchyardEventStore.blocking` keeps its signature, so the seam of `C-12` and a later persistent store need nothing new, and batches of one realm still deliver in parallel, as the delivery order keeps the keys of `C-8` (`D-210`).
  Rejected: a query by realm in the store; the realm key among the ordering keys, which would serialize every batch with a single-use record in a realm.
  Revisit: if a persistent store is planned again (`D-206`) and needs the hold keys in its index.
- **R-PRX-66** WHILE the mode is draining, WHEN a request to one of Keycloak's administrative APIs names a user or a session in its path, in any form that Keycloak resolves (`R-PRX-58`), THE proxy SHALL hold it as `R-PRX-19` does for that user or session:
  - the admin API and the realm's admin extensions, such as the admin console's `ui-ext` and attack detection: every pair of segments `users/{id}` below `/admin/realms/{realm}/`, and `/admin/realms/{realm}/sessions/{id}`;
  - the admin API v2, `/admin/api/{realm}/…`, by the same pairs of segments `users/{id}` and `sessions/{id}` below the realm, so that a later version's resource for users or sessions is held without a change, although 26.6.4, 26.7.5 and 26.8.2 have none (`A-73`; user input: hold it now);
  - the SCIM API's `/realms/{realm}/scim/v2/Users/{id}`.

  Why every pair `users/{id}` and not a list of endpoints: the admin API, the admin console's `ui-ext`, attack detection and an extension's own endpoints all name a user this way, and a segment such as `count` after `users` names no user of a batch (`D-212`).
  Rejected: a list of user paths per version (`D-201`), which an extension's endpoints would miss.
  Revisit: when the admin API v2 adds users.
- **R-PRX-67** WHILE the mode is draining, WHEN a request carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL take `sub` and `sid` from its payload without verifying it, as it does for logging (`R-LOG-6`), and hold the request as `R-PRX-19` does; an opaque, encrypted, malformed or oversized token names nothing.

The hold's timeout, its maximum (`R-PRX-21`) and its span (`R-TRC-8`) apply to every hold; an ID read from a path or a token is unverified, like the cookie's, so a forged one only delays the request.

- **R-PRX-132** (027) WHILE a drain or its closing step is active, WHEN a public request names keys covered by the hold, THE proxy SHALL ask the controller whether a batch for those keys is still on its way to the request's target, and SHALL wait for the answer within the hold timeout.
  IF an extracted key exceeds 4 KiB in UTF-8, THE proxy SHALL omit that key, continue the hold for the remaining keys, and log a warning without the key or token.
  IF the serialized hold call exceeds 1 MiB in UTF-8, THE proxy SHALL forward the request without waiting for the hold and log a warning without keys or tokens.
  EACH warning SHALL identify the scenario and its consequence, measured size and limit, target cluster, request method and endpoint category, and trace ID when available, without logging keys or tokens.
  It SHALL include a sanitized path when the endpoint is recognized, replacing request-supplied path segments with placeholders and omitting the query and fragment; otherwise it SHALL omit the path.
  The warning for an oversized key SHALL also name its source, such as a cookie, token parameter, bearer token or path.
  The proxy admits requests locally and calls the controller only for the queue-dependent hold, so routing goes on while the controller is lost and the queue keeps its indexes (`D-314`).
  Rejected: copying queue keys to the proxies; synchronous calls to the controller for all routing.
  Revisit: with [017](../specs/017-in-flight-hold/spec.md).
- **R-PRX-133** (027) WHILE the mode is steady, THE proxy SHALL NOT call the controller for the hold, whether replication uses the `proxy` or `direct` route.
  Why: the hold applies during the drain and closing step, not during steady routing.
- **R-PRX-134** (027) WHEN a hold call times out, THE proxy SHALL forward the request, as a hold that times out does (`R-PRX-19`).
- **R-PRX-135** (027) WHILE the proxy has established that the controller is unreachable, THE proxy SHALL forward requests without waiting for a hold call (user decision).
  AFTER a successful authenticated long poll, THE proxy SHALL apply the received state before resuming holds where that state requires them.
  A silently dropped connection may take a timeout to detect, and a request forwarded without a hold may see a change that has not yet reached its target.
  A poll or a hold call that cannot reach the controller establishes the outage: it fails to connect, gets no complete reply in time, gets an invalid reply, or gets a status other than `200`, `400` or `413`.
  A hold that the controller answers with a timeout while waiting for a batch, a call that it refuses as malformed or too large (`400`, `413`), and a call that the proxy cancels because the request's connection closed or its hold timeout passed say nothing about reachability and establish no outage.
  A hold call that fails after a poll was applied since the call started establishes no outage either.
  Only an applied long poll of `R-PRX-131` ends the outage; the proxy sends no separate connectivity check (`D-316`).

### The cutover endpoint

Since 027, the controller serves the cutover endpoint and runs the cutover; where the requirements of this section and of the transitions, the entry step, the drain and the route of replication below name the proxy as the one that answers, refuses, waits, delivers or changes the mode, they hold for the controller, and each public proxy follows the mode it has applied.

- **R-PRX-10** (restated, 027) WHEN the controller receives `POST /q/switchyard/cutover` on its regular interface with a valid secret, a mode in its body (`R-PRX-87`) or, until 1.0, in the query parameter `mode` (`R-PRX-89`), and an allowed transition (`R-PRX-11`), THE controller SHALL publish that desired mode to proxies and respond `200` with the `mode` and, when the request starts or moves a drain, its deadline as `drainDeadline`.
  IF the controller cannot write the new state to its state file, THEN it answers `503` and keeps the mode (`R-PRX-32`).
  Each proxy routes requests under its applied mode until it applies the new one.
- **R-PRX-87** WHEN the proxy receives `POST /q/switchyard/cutover` with a body `{"mode": "<mode>", "drain": "<duration>", "force": true}`, of which `drain` and `force` are optional, THE proxy SHALL handle it as it handles the query parameters of the same names, with the same answers and refusals.
  `drain` is a duration as the option `switchyard.drain.time` takes it, such as `0s` or `5m`; `force` is a JSON boolean.
  Why the body: every management call that changes something takes its values as a JSON body, as a REST API does, so operators and scripts write each call the same way (user input).
  Why whatever the `Content-Type`: the proxy reads the body as JSON as it does for the capture and the purge calls, so one rule holds for all management calls, and refusing a body without the header would break `curl --data` without `-H` for no gain, as the endpoint takes only JSON (`D-253`).
  Rejected: answering `415` without `application/json`, as the capture and purge calls would then differ again.
  Revisit: if a management call takes a second format.
- **R-PRX-88** IF the body of a cutover request is not a JSON object, names a field other than `mode`, `drain` and `force`, or has a field of the wrong type, or the mode is missing or unknown, or `drain` is not a duration of zero or more, THEN THE proxy SHALL answer `400` with the reason and change nothing.
  Why unknown fields too: a typo such as `"drian"` would otherwise switch with the default drain time.
- **R-PRX-89** WHEN a cutover request has no body and has the query parameter `mode`, THE proxy SHALL handle it as before and log a `WARN` line for each such request that the query parameters are deprecated and removed in 1.0, naming the body that replaces them; IF a request has both a body and any of the query parameters `mode`, `drain` or `force`, THEN THE proxy SHALL answer `400` and change nothing (`A-78`).
  Why both refused: the proxy would otherwise have to pick one, and the operator would not know which.
  The query parameters stay through the 0.x releases, and 1.0 removes them; each 0.x release's notes say so under Upgrading, and 1.0's notes say they are gone (user input).
  Why a line per request: an operator who reads the log after an upgrade finds the warning next to the call that caused it, and cutovers are rare, so the lines don't flood the log (`D-254`).
  Rejected: once per start, as a script that runs weeks after the start would leave no trace.
- **R-PRX-90** THE proxy SHALL write the cutover call with a body wherever it prints one, such as in the status page's advice and in the `next` text of a refusal.
- **R-PRX-13** IF a cutover request has a missing or wrong secret, THEN THE proxy SHALL respond `401` and keep the current mode (`C-11`).

### Transitions and refusals

- **R-PRX-11** (restated, 027) THE controller SHALL accept from an operator only a request for `BLUE` or `GREEN`; a request for the other cluster's mode SHALL start a cutover through the entry step (`R-DLV-12`) and the draining mode toward it, a request for the drained-to cluster's mode during the drain or its closing step SHALL move the drain's deadline (`R-PRX-42`), and a request for the mode it came from during the drain or its closing step SHALL return to that mode at once, under the refusals of `R-PRX-12`.
  The modes and their transitions: `BLUE`→`DRAINING_TO_GREEN`→`GREEN`, `GREEN`→`DRAINING_TO_BLUE`→`BLUE`, and from each draining mode back to the mode it came from.
  The return ends drain protections immediately and retains the acknowledgement barrier of `R-PRX-140` (027).
- **R-PRX-43** IF an operator requests a draining mode, THEN THE proxy SHALL respond `400`, naming the cluster's mode to request instead; the draining modes stay states that the status and the timeline show.
  Why: one request per switch, every drain ends through the closing step, and the guides and the advice explain fewer states.
- **R-PRX-12** (restated, 031) IF a cutover request names a disallowed transition, such as the mode the proxy is in, would route regular traffic to a cluster that is not ready, or, when it starts a cutover, meets a refusal of `R-STA-10`, `R-PRE-17`, `R-PRE-20`, `R-CAP-11`, `R-DLV-13`, `R-PRX-154` or `R-PRX-162`, THEN THE proxy SHALL respond `409` with the reason, the code (`R-STA-15`) and the next step (`R-STA-14`), and keep the current mode; AND IF it starts a cutover while a target has spilled batches, THEN THE proxy SHALL respond `409` with the code `BACKLOG_SPILLED`, naming the target and its spilled batches, also for a forced request.
  The refusals of a request that starts a cutover are checked before the entry step; a request during the drain is refused only for a target that is not ready, as the closing step waits for the queue.
  Why `BACKLOG_SPILLED`: the drain needs the keys of every queued batch, which the spill does not keep in memory, so the hold (`R-PRX-19`) meets only batches in memory; and a switch never leaves the cluster that served the users without the other cluster's changes; the operator waits until the spill is read back, as the cutover already waits for a backlog.
  (The 018 text named the echo of logouts, `R-PRX-27`, as a second rule of the drain that met only batches in memory; 040 withdrew the echo.)
  Since 031, the controller parks no keys and asks no resync of them, so the refusal names spilled batches only; since 040 it refuses no cluster behind its spill either (`R-PRX-164`, withdrawn).
- **R-PRX-101** WHILE a cutover request waits in its entry step, THE proxy SHALL refuse every other cutover request, forced or not, with `409` and the code `ENTRY_STEP_RUNNING`; WHEN a request leaves its entry step and the mode changed meanwhile, THE proxy SHALL refuse it with `409` and the code `MODE_CHANGED_CONCURRENTLY`.
  The entry step lasts from its start until the request has changed the mode, or has been refused or abandoned, so it covers the preflight and the refusals that the request checks again after the wait (`R-DLV-19`, `R-PRX-104`); the check comes before a request's own preflight and refusals.
  A request whose change of the mode loses to another change in the state store is refused with `MODE_CHANGED_CONCURRENTLY` as well.
  Why (`D-271`): one cutover request at a time from the start of its entry step to its mode change, and a request that waited applies only to the mode it saw, as a forced request that overtook a waiting one changed the state that the waiting one had checked, which then applied against the changed mode and could clear the force.

### The entry step

- **R-DLV-12** (restated, 031) WHEN an operator requests a cutover to the other cluster, THE proxy SHALL enter the entry step: keep routing to the active cluster, deliver each new batch for the target before it answers (`R-DLV-8`), and enter the draining mode once the batches that were queued toward the target at the request have been applied or failed; the request answers once the drain begins.
  WHEN a pre-entry obligation reaches the destination queue during entry, THE controller SHALL include it in the existing entry delivery checks even though it was not queued at the request.
  Why: under load, the queue of a background delivery is rarely empty, so a refusal of any pending batch would refuse the cutover again and again; once new batches are delivered before the answer, the queue only shrinks.
  The entry step is memory only, as no mode keeps it (`D-173`); IF the caller closes the connection, THEN the proxy abandons the request, logs a `WARN` line and keeps the mode.
- **R-DLV-13** IF a batch queued toward the target is older than 10 seconds at the request, by the time the proxy accepted it, or the batches queued at the request are not applied within 10 seconds, THEN THE proxy SHALL return to answering after queueing, keep the active cluster's mode, refuse the cutover with `409` naming the pending count, with the code `BACKLOG_TOO_OLD` or `BACKLOG`, and record the attempt in the timeline.
  Why: a queue that old shows a target that is behind rather than one that keeps up under load.
- **R-DLV-19** THE proxy SHALL keep delivering each new batch before it answers until the mode has changed to the draining mode, also while the switch's preflight runs after the entry step (`R-DLV-12`).
  The request that leaves its entry step changes the mode before the entry step ends, so a batch accepted between the end of the wait and the mode change is not answered before it is delivered.
- **R-PRX-104** WHEN a cutover's preflight has run, THE proxy SHALL check the clusters' readiness and capture states again before it changes the mode.
  The proxy runs the preflight first and computes the refusals of `R-PRX-12` after it, so a cluster that becomes not ready, or a node that stops recording, during the preflight refuses the cutover; a request that waited in its entry step runs both again after the wait.

- **R-PRX-153** (031) BEFORE routing the first public request to the destination of a switch in either direction, THE controller SHALL require fresh evidence of the matching clone-ready epoch, recording, transactional capture and receipt support on both clusters, and passage of the queue and outbox checks under `R-PRX-156`.
  Keep the existing bounded entry step, readiness, route handover and freeze checks.
- **R-PRX-154** (031) IF that evidence is unavailable or recovery is incomplete, THEN THE controller SHALL refuse the switch with `409`, identify the blocker and leave traffic on the serving cluster.
  Neither `force` nor a cached report from a previous cycle may bypass the epoch or protected recovery checks, except that `force` skips the backlog limit and the wait for the entry cuts under `R-PRX-162`.
  A controller restart alone does not authorize a switch.
- **R-PRX-156** (restated, 040) WHEN cutover or rollback entry begins, THE controller SHALL require every obligation committed on either source before entry to be applied, deliberately superseded or accepted by the current target queue before starting the drain, except that an update obligation of the cluster that is not serving counts only when applied or deliberately superseded, not when accepted by the current target queue, and a parked group counts as neither (`R-APL-41`).
  The controller reads the cut of the cluster that is not serving without a queue incarnation and without matching in-flight attempts; the serving cluster's cut keeps both.
  Why: the serving cluster refuses a crossing update of the cluster that is not serving until its own change has reached that cluster and settled it there, so an update that a queue accepted can still be refused and parked; the entry waits until it ended, so a crossing change of the serving cluster wins on both clusters across the drain (`R-APL-41`).
  Wait for missing initial outcomes even within the dispatch grace period, including when the source node crashed before sending.
  Failed attempts, dead letters and acceptance by an obsolete queue incarnation remain blockers.
  Later commits do not extend this fixed backlog and remain subject to the existing live delivery and handover rules.
  Do not require an empty outbox or wait for confirmation callbacks for work already accounted for by the current queue.
  If the controller cannot establish this within the existing entry deadline, refuse the switch under `R-PRX-154` without restarting the deadline.
  (The 031 text let acceptance by the current target queue count for both sources.)
- **R-PRX-162** (031) IF a source's outstanding obligations of the epoch exceed `switchyard.drain.max-backlog`, by default 100,000, THEN THE controller SHALL refuse a cutover or rollback with `409 BACKLOG_TOO_LARGE`, naming the source, its exact count and the limit, before any node leaves the direct route.
  Refuse on the nodes' reports when they already exceed the limit, otherwise on an exact count of the source's outstanding obligations before the take, and finally on the take's own count, invalidating that cut.
  Do not apply the limit to a choice of the route, to the closing cut of `R-PRX-159` or to the return to the direct route.
  A request with `force` skips the limit and the wait for the entry cuts; the obligations left in them are delivered later, logged and kept in `forcedCutover` under `R-LOG-14` (`L-32`).
  Why a limit (`D-377`): a backlog that large already points to a problem, the exact count, 54 ms at 1,000,000 on PostgreSQL, tells the operator how large it is, and the entry stays within its budget; the check pages the blocking dispatch rows of the source and epoch through an index on (`SOURCE_CLUSTER`, `EPOCH`, `STATE`, `INCARNATION`, `GROUP_ID`) and keeps only the cut's members, so its cost grows with the blockers, not the cut: 6 ms instead of 8 s at 1,000,000 without a blocker, as PostgreSQL plans the member join from statistics older than the cut.
  `force` delivers the skipped obligations later, as it already does for the controller's queue, and never skips the epoch, recording, spill or proxy checks.
  Rejected: `ANALYZE` after the take, which Keycloak's database user may not be allowed to run; `pg_class.reltuples`, which only PostgreSQL has and only as fresh as its statistics; a bounded `OFFSET` probe, which gives no exact number; a warning instead of a refusal; applying the limit to route choices or the closing cut, which would trap a switch half done; dead-lettering the skipped obligations under `force`, which leaves resync to the operator.
  Revisit: if the take itself grows beyond the entry budget below the limit, or a database plans the blocker query badly.

### The drain and the closing step

- **R-PRX-42** (restated, 027) WHEN a cutover enters the draining mode, THE controller SHALL end the drain through the closing step once the drain time has passed, `switchyard.drain.time`, 60 seconds by default.
  A request MAY name its own drain time, such as `"drain": "300s"`, and a new request for the same target during the drain or its closing step SHALL move the deadline to its own drain time from now, so `"drain": "0s"` ends the drain at once.
  THE status SHALL show the drain and the time left, the timeline records it, and the controller's state file keeps the deadline, so a restarted controller resumes the drain or goes on to the closing step if the deadline has passed (`D-173`).
  Proxies receive the remaining time and enforce the local countdown of `R-PRX-136` to `R-PRX-138`.
  Why a fixed time: it is simple to explain and to show in a demo.
- **R-PRX-44** (restated, 031) WHEN a drain ends, THE controller SHALL enter the closing step and publish it to the proxies.
  Each proxy SHALL send no new request to the drained-from cluster, also none that a login marker would route back, and SHALL keep the per-request hold as while draining; the controller SHALL keep delivering before it answers.
  THE controller SHALL switch to the target's mode once the acknowledgements and bounded in-flight wait of `R-PRX-139` are satisfied, the drained-from source check of `R-PRX-159` passes, the target's queue is empty and the target is ready.
  The switch need not wait for the full timeout when the in-flight counts reach zero sooner.
  WHEN the chosen replication route is `direct`, the nodes return to it as the closing step ends, without a handover of the controller's own (`R-PRX-114`, `D-384`); the clause of 027 that began a direct-route handover without a gap in delivery before the answer is withdrawn.
  Why: the extension dispatches after the commit and Keycloak answers only after the dispatch (`A-63`, `D-176`), and while draining the controller answers only once the target applied the batch, so once the drained-from cluster's requests in flight have finished, their batches are applied or failed open; the end of a drain then needs no refusal for pending batches and no global hold.
  Since 027, the wait for those requests is bounded (`R-PRX-139`), so a request that runs longer can still commit on the drained-from cluster after the switch.
  A proxy counts a request as in flight at the moment it routes it, so no request reaches the drained-from cluster without being counted (`R-PRX-14`).
  A login still open on the drained-from cluster starts again on the target.
  After a switch between Keycloak versions, an Admin Console or Account Console open in a browser can fail to load parts of the other version or have its tokens refused (`L-30`).
- **R-PRX-45** (restated, 031) WHILE the target's queue does not empty in the closing step, such as for a delivery that keeps failing, THE proxy SHALL stay in the closing step without routing to the drained-from cluster, and the status SHALL say what it waits for: requests in flight, pending batches or a target that is not ready; the maximum retry time of `R-DLV-5` ends the wait for a failing batch.
  WHILE the drained-from source's backlog of `R-PRX-159` is unresolved or cannot be checked, THE controller SHALL remain in closing and report the affected source, blocker and next action.
- **R-PRX-46** (restated, 031) WHEN an operator requests a cutover with `force`, THE controller SHALL skip only the waits and refusals for pending batches toward the target, the entry step (`R-DLV-12`, `R-DLV-13`), the backlog limit and the wait for the entry cuts (`R-PRX-162`) and the closing step's wait for the target's queue, drain for the request's drain time, keep delivering the queue in the background, report the pending changes under `R-LOG-14` instead of supplying resync bodies, keep them as `forcedCutover` in the authenticated status JSON, and record the forced cutover with the pending count in the timeline.
  It still refuses a target that is not ready, a node that does not record, a spilled backlog (`R-PRX-12`) and the evidence of `R-PRX-154`, and the closing step still observes `R-PRX-139` and the check of the drained-from source (`R-PRX-159`).
  A forced request for the same target during a drain or its closing step makes that switch forced, and a later request without `force` makes the closing step wait for the queue again.
  Why, though it breaks the guarantee that the target holds all changes before it gets traffic: it is the emergency procedure, and the operator or SRE on duty may have no access to the load balancer to bypass the proxy.
  A batch delivered after the switch can overwrite a change that the target made to the same user since (`L-32`); the operator inspects the source outbox entries that `R-LOG-14` names, removes the obsolete ones by ID and resyncs from the authoritative cluster (`R-DOC-66`).
- **R-PRX-136** (027) WHILE draining, THE controller SHALL send the remaining drain time with its state updates, and EACH proxy SHALL keep a local countdown from the last update (user decision).
- **R-PRX-137** (027) WHEN the drain time changes, THE controller SHALL publish the updated time as a new configuration (user decision).
- **R-PRX-138** (027) WHEN the countdown expires, THE proxy SHALL stop routing new requests to the drained-from cluster, even if the controller is unreachable, and SHALL continue the hold as in the closing step.
  The controller remains responsible for completing the cutover.
  Regular requests already go to the drained-to cluster from the start of the drain; the countdown mainly bounds authentication flow continuations routed back to the drained-from cluster.
- **R-PRX-139** (restated, 031) DURING the closing step, THE controller SHALL wait until each known proxy has applied the closing state and reported its in-flight count to the drained-from cluster under that state, or is safely gone, before completing the cutover (user input).
  It SHALL also wait for those counts to reach zero, but for no longer than the controller's `switchyard.hold.timeout` after the drain deadline, `2s` by default.
  The timeout does not excuse a missing closing-state acknowledgement or count, even if the proxy is unreachable.
  A moved drain deadline moves this bound, and a controller restart uses the persisted drain deadline rather than starting the wait again.
  IF the controller completes the cutover with a nonzero count after that bound, THEN it SHALL log a warning naming the drained-from and drained-to clusters, each reporting proxy and its count, and the risk that a late write may overwrite a newer change.
  A request can still run and commit on the drained-from cluster after the switch; its batch can arrive after the hold ends and overwrite a newer change on the target, or the clusters can disagree until a later change or resync.
  As before 027, work may also run in Keycloak after a request is no longer visible to its proxy.
  The bound reuses the hold timeout rather than adding an option (`D-320`); the part of `D-320` that carried delivery before the answer into the direct-route handover is replaced by `D-384`, and 031 withdrew the sentence on the handover delivering before it answers (`R-PRX-114`).
- **R-PRX-140** (027) WHEN an operator returns a drain or its closing step to the mode it came from, THE controller SHALL end drain-time delivery protections immediately and MAY restore the direct route without waiting for all proxies to apply the return (user decision).
  THE controller SHALL answer that no hold is needed to a proxy that still asks about the ended drain.
  THE status SHALL warn about each known proxy that has not applied the return, and THE controller SHALL refuse to stop recording until every known proxy has applied it or is safely gone.
  The operator repairs or fences a missing proxy to make the return effective everywhere.
  Why (`D-317`): the operator reverses routing promptly, and repairs or fences a stale proxy without silently losing its subsequent changes.
  Rejected: retaining protections until every proxy reconnects; permitting sleep while an old proxy still routes.
  Revisit: if operators need a stronger return guarantee.

- **R-PRX-155** (031) WHILE a drain allows requests to finish on both clusters, THE SYSTEM SHALL keep capturing each source's writes under the same epoch, including requests begun before the drain, without requiring a single writer or a global pause in logins.
- **R-PRX-159** (031) WHEN the proxies have stopped routing new requests to the drained-from cluster and the bounded in-flight wait of `R-PRX-139` is satisfied, THE controller SHALL check a fixed backlog of obligations committed by that cluster through that point before completing the switch.
  Require application, deliberate supersession or acceptance by the current destination queue, as `R-PRX-156` does for the serving cluster, including changes committed during the wait and entries still within dispatch grace.
  (Amended at the fold of 040: the 031 text said "as at entry"; since 040 the entry no longer counts the acceptance of a queue for the cluster that is not serving, while the closing check still counts it for the drained-from source, whose crossing changes give way to the drain target's.)
  Then complete the existing destination queue and readiness checks.
  A controller restart or queue replacement invalidates evidence from the old queue; recheck the backlog before completing the switch.
  Neither later commits nor the destination's own outbox extend this backlog.
  Keep serving the destination while waiting, without requiring either outbox to empty or waiting for delayed positive confirmations.

### The route of replication

- **R-PRX-110** THE operator SHALL choose the route of replication on the proxy, since 027 the controller, `proxy`, as today and the default, or `direct`; WHEN the operator chooses `direct`, THE proxy SHALL accept it only when both clusters are ready and the node report shows every node of both reaching the other cluster, and SHALL refuse it otherwise with the nodes that do not (`C-16`); THE proxy SHALL NOT change the chosen route on its own, and SHALL change the route the nodes use only for the drain, to `proxy` when it starts and back to the chosen route when its closing step ends (`R-PRX-111`, `R-PRX-112`), and while it switches them to `direct` (`R-PRX-114`).
- **R-PRX-111** (restated, 031) WHEN the operator starts the drain while the route is `direct`, THE controller SHALL have every node of both clusters return to the proxy route and confirm the pre-switch backlog settled under `R-PRX-153`, and SHALL start routing users to the drained-to cluster only when the node report shows every node sending to the proxy.
  Before acknowledging the proxy route, each node must stop new direct attempts and account for in-flight attempts, including work started during handover.
  Settle or fence them before allowing dependent proxy sends or starting the drain.
  IF this does not hold within the bound of the entry step, THEN THE controller SHALL refuse the drain under `R-PRX-154` with the nodes and the blockers it waited for; it does not require an empty outbox (`R-PRX-156`).
  Why: the hold then knows each change in flight from the queue alone, without a list of keys.
- **R-PRX-112** (restated, 031) WHEN entering a switch, a rollback included, THE controller SHALL refuse the outbox blockers of `R-PRX-156` on either cluster, reporting the affected source and remedy, such as the calls of `R-APL-33` for a dead letter; THE controller SHALL NOT make the drain's closing step wait for the destination's own outbox or for an entry that the drained-from source committed after the check of `R-PRX-159`; WHEN the closing step ends, THE controller SHALL restore the route the operator chose.
  Why: an obligation that is neither applied, superseded nor accepted by the target's current queue could reach the target after the switch and overwrite newer changes of the new source (`L-6`), while an obligation the current queue accepted is ordered behind it (`R-SPI-76`); before 031 the refusal waited for an empty outbox, which stays non-empty under any traffic until the peer confirms (`R-STA-8`).
  A failing send does not hold the closing step for the outbox's whole retry time; the operator sees such an entry in the status and the alerts, and the next cutover refuses until it is sent or removed.
- **R-PRX-113** (restated, 031) WHEN the proxy checks the outboxes for the start of a cutover, THE proxy SHALL read each cluster's capture report at that time (`R-SPI-93`); IF a current capture report cannot be obtained, THEN THE controller SHALL NOT substitute a cached report to authorize a switch.
  Why: with the counts of the relay's last read, a cutover right after an outbox emptied was refused, and a cached report could hide a blocker that arose since (`R-PRX-154`); before 031 the proxy fell back to the report it last observed when the call failed.
- **R-PRX-114** (restated, 031) WHEN the operator chooses the route `direct`, THE controller SHALL commit it and have the nodes send directly without waiting for its queues to empty and without delivering batches before it answers; it SHALL answer once the node report shows every live node of both clusters using `direct`, and otherwise keep the route `proxy` and refuse the choice with `ROUTE_NOT_CONFIRMED` and the nodes that do not use it within the bound of the entry step; WHILE a choice of `direct` waits, it SHALL refuse another choice of the route and a cutover with `ROUTE_CHANGE_RUNNING`.
  WHEN the drain's closing step ends with the route `direct`, or the nodes return from `direct` to `proxy`, THE controller SHALL change the route the nodes use without a handover of its own.
  The `ERROR` line for a batch answered before it was applied while the nodes switch between the routes, the wait for empty queues and its refusal `QUEUE_NOT_EMPTY` are withdrawn.
  Why: the extension sends no change of an entity while an earlier change of it is in flight or accepted by a queue and not yet confirmed (`R-SPI-76`), in the cluster's shared database, so a batch in the controller's queue cannot arrive after a newer direct send, whichever route each node uses (`L-50` removed, maintainer decision).
  Why the extension alone keeps the order (`D-384`): the controller's two steps, emptying its queues and delivering before it answered, guarded the same order twice, cost a refusal (`QUEUE_NOT_EMPTY`) while a cluster caught up, and slowed ingestion while the nodes moved; this replaces the part of `D-320` that carried delivery before the answer into the direct-route handover.
  Rejected: keeping the handover as a second guard, which hides a defect of `R-SPI-76` rather than showing it; also dropping the wait for the nodes' reports, which would answer the operator before the route is in effect (maintainer decision).
  Revisit: if a test shows a direct send passing a queued batch of the same owner, for example after the controller lost the queue that accepted it.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-9` The markers are the suffix `~sy-blue` or `~sy-green` on the `AUTH_SESSION_ID` value and on the authorization code (`R-PRX-3` … `R-PRX-6`, `D-17`).
  Why: `~` is neither base64url nor `.`, which Keycloak uses for its own route suffix, so a marker is found and stripped without parsing the value, and the routing keeps no per-flow state (`A-5`, `A-6`).
- `D-47` The hold reads `sub` and `sid` from the identity cookie and the token parameters without checking the signature (`R-PRX-19`, `R-PRX-20`).
  Why: the names serve only to delay a request, so a forged one costs its sender at most the hold timeout.
  It first polled the store every 25 ms until no open batch for the target shared a key; the hold now waits for the future of the latest batch that names its keys (`D-257`, `R-PRX-91`).
  Rejected at first: completion listeners per key, which `D-257` adopted in a form that runs outside the store's lock.
- `D-173` A cutover runs as one state machine on the proxy, `CutoverRun`, with an entry step, the drain and a closing step, and only the drain is a mode that the state file keeps, with its deadline (`R-DLV-12`, `R-PRX-42`, `R-PRX-44`).
  Why: a restarted proxy repeats the entry step's checks on the next request, and the closing step follows from the deadline.
  Since 027, the state machine runs on the controller, and the proxies follow the drain by their applied state and a local countdown (`R-PRX-136`).
  Rejected: persisting every step; keeping the draining modes as operator requests.
  Revisit: if a restart during a cutover confuses operators.
- `D-129` A future milestone, not scheduled, lets the proxy route chosen traffic to the cluster that does not serve the rest, as a canary: by client IP address, a special cookie, a user ID or chosen session IDs ([012](../specs/012-canary/spec.md)).
  Why: before the switch, an operator or an application team wants to try the new version with real users and applications, and since sessions replicate in both directions, a canary user can return to the serving cluster without signing in again.
  Rejected: a canary by percentage of traffic, which spreads one user across both versions; testing only in a staging environment, which misses the production data and integrations.
  Revisit: when the tests of 008 show how applications verify a new version today, or when `keycloak/keycloak#50802` settles on an upgrade mode in Keycloak.
- `D-132` A future enhancement, not scheduled, signs the cluster markers on the `AUTH_SESSION_ID` cookie and the authorization code with an HMAC over the marker and the value it marks, under a key that the proxy generates at each start and keeps only in memory, so only a marker that the proxy issued routes a request back to the drained-from cluster.
  Why: it narrows `TM-5` from any client to one that started a login on the drained-from cluster before the drain; a restart of the proxy only makes the open logins start again.
  Rejected: none; unsigned markers stay, with the drain bounded in time (`R-PRX-42`).
  Revisit: if the window of `TM-5` grows (user decision on the marker review).
  Since [027](../specs/027-proxy-high-availability/spec.md) runs several public proxies, a key in one proxy's memory no longer fits: a login can pass through another proxy, so the key would come from the controller and every proxy would accept the markers of the others.

## Assumptions

- **A-4** Both clusters are configured with the same full `--hostname` and with `--proxy-headers` set to the type of `switchyard.proxy-headers` (`R-CFG-15`), so `iss` and cookie attributes do not depend on which upstream served a request.
  001 assumed `forwarded`; 013 added `xforwarded`.
- **A-6** Clients treat authorization codes as opaque strings, and browsers return cookie values unchanged, so markers that the proxy adds and removes are invisible to clients, browsers and Keycloak.
  In Keycloak 26.8.2 the `AUTH_SESSION_ID` value is `base64url(id.signature)` with an optional `.route` suffix, and the companion cookie `KC_AUTH_SESSION_HASH` is computed on the server from the decoded ID, so it does not see the marker.
- **A-28** The payloads of the `KEYCLOAK_IDENTITY` cookie and of refresh, access and ID tokens are JWTs whose `sub` and `sid` the proxy can read without a key (`AuthenticationManager` in 26.8.2); lightweight access tokens and some grants omit `sid`, and requests without these names are not held.
- **A-71** Keycloak 26.6.4, 26.7.5 and 26.8.2 map `--proxy-headers=xforwarded` to Quarkus's `allow-x-forwarded`, `enable-forwarded-host` and `enable-forwarded-prefix`, and `forwarded` to `allow-forwarded` and `enable-forwarded-host` (`ProxyPropertyMappers`); Quarkus 3.33 and 3.40 (`ForwardedParser`) read from `Forwarded` the first `for`, `proto` and `host`, with the port within the host, and no prefix, and from `X-Forwarded-*` the first value of `-For`, `-Proto`, `-Host` with the port within it, `-Port`, which overrides that port, `-Ssl: on` as `https`, and `-Prefix`; the plan of 013 confirmed it for the Quarkus of 26.6.4, 3.33.2.1, which was not compared directly.
- **A-72** Keycloak 26.6.4, 26.7.5 and 26.8.2 store a device authorization under `dc.<device_code>`, without the realm (`OAuth2DeviceCodeModel.createKey`), and the code is random; a CIBA request under `dc.<id>`, where the ID is the `jti` of the request, while the poll's `auth_req_id` is that request encrypted under the realm's AES key (`CIBAAuthenticationRequest.serialize`), so the proxy cannot derive the record's key from a CIBA poll.
- **A-73** In Keycloak 26.6.4, 26.7.5 and 26.8.2, the admin API names a user as `users/{id}` under `/admin/realms/{realm}/`, and so do the admin extensions that name one, such as `ui-ext/effective-roles/users/{id}`, `ui-ext/role-mapping-delete/users/{id}` and `attack-detection/brute-force/users/{id}`, while the admin API v2 has only clients (`AdminApi` in 26.8.2) or is missing (26.6.4).
- **A-78** No script sent both a body and the query parameters to the cutover before 022; the proxy ignored the cutover's body then, so a script that sent one did so by accident.
- **A-98** (031) The source databases survive process replacement and operators fence replaced instances, including the single controller.
  Verified by: still open for the restart scenarios; recovery of recording and routing must not require a surviving controller state file, queue or spill files.
- **A-80** Browsers send `Content-Length` with a form, also over HTTP/2, so a form without a length (`R-PRX-103`) comes from scripted clients rather than from users' browsers.

## Verification

| Requirements | Verified by |
|---|---|
| `R-PRX-1` … `R-PRX-9`, `R-PRX-16`, `R-PRX-23` | `RoutingTest`, `MarkerTest` |
| `R-PRX-1`, `R-PRX-17`, `R-PRX-18` | `RoutingTest`, `TrustedProxiesTest`, `ForwardedParserTest` |
| `R-PRX-61`, `R-PRX-62` | `ForwardedHeadersTest`, `XForwardedIT` |
| `R-PRX-63`, `A-71` | `ForwardedParserTest`, `XForwardedRoutingTest` |
| `R-PRX-166` | `ResponseRelayTest` (HTTP/2 frames of a response with a length, without a body, of `HEAD` and of unknown length) |
| `R-PRX-39`, `R-PRX-40` | `RoutingTest`, `KeycloakPathTest`, `PublicBlockIT` |
| `R-PRX-47` | `MarkerTest` |
| `R-PRX-48` | `RoutingTest`, `DeliveryTest` |
| `R-PRX-19` … `R-PRX-22` | `HoldTest`, `RequestHoldTest`, `FlowsIT` |
| `R-PRX-19`, `R-PRX-132` … `R-PRX-135` | `ControllerHoldTest` (UTF-8 key and call limits at and over the boundary, multibyte keys, partial omission, safe warning context and path templates, timeout, bypass), `RoleRoutesTest` (bounded hold body, no hold outside a drain, trace context to the controller), `ControllerClientTest` (the bypass begins with a failed poll or hold call and ends only when a poll is applied), `ProxyHaIT` (bypass while the controller is down and recovery) |
| `R-PRX-21`, `R-PRX-22` | `RequestHoldTest`, `ControllerHoldTest`, `HttpControllerTransportTest`, `ProxyCountersTest`, `StatusTest`, `StatusPageTest` (per-proxy per-target counts with their availability) |
| `R-PRX-115`, `R-PRX-9` | `RoleConfigTest`, `RoleRoutesTest` (control functions only on the controller's regular listener, none on the proxy's routes) |
| `R-PRX-116` | `ControllerClientTest` (a controller of another version makes the proxy assume sleeping without a freeze) |
| `R-PRX-141` | `ControllerClientTest` (an established proxy keeps its snapshot while isolated), `ProxyHaIT` |
| `R-PRX-136` … `R-PRX-139`, `R-PRX-42`, `R-PRX-44`, `R-PRX-46` | `CutoverRunTest` (closing barrier, bound at and beyond the hold timeout, missing or stale samples, fencing, deadline moves and restart), `ControllerClientTest` (countdown expiry while isolated), `ClosingCheckTest` (since 031, the closing step's cut walk: late admissions, readiness lost, a replaced queue, a failed spill write), `CutoverTest` (the closing step through the API), `DrainingIT`, `ProxyHaIT` (drain expiry during controller loss, the bound for a reported in-flight request, a missing closing acknowledgement across a restart) |
| `R-PRX-140`, `R-PRX-10`, `R-PRX-11` | `CutoverRunTest`, `CutoverTest`, `RouteHandoverTest`, `ProxyHaIT` (an isolated proxy blocks stopping after a return until it reconnects; switch and rollback through both proxies) |
| `R-PRX-64`, `R-PRX-65`, `A-72` | `RequestHoldTest`, `InMemoryEventStoreTest`, `FlowsIT`, `DrainingIT` |
| `R-PRX-66`, `R-PRX-67` | `RequestHoldTest`, `FlowsIT`, `DrainingIT` |
| `R-PRX-10` … `R-PRX-14`, `R-PRX-42` … `R-PRX-46` | `CutoverTest`, `DrainingIT` |
| `R-PRX-44`, `A-63` | `DrainingIT`, on each supported version |
| `R-DLV-12`, `R-DLV-13` | `IngestionTest`, `SwitchEntryTest` (since 031, the entry's cut), `CutoverTest` (the entry step through the API), `DrainingIT` |
| `R-PRX-101`, `R-DLV-19`, `R-PRX-104` | `SwitchEntryTest` (since 031, the deadline of the entry step), `CutoverTest` (a forced request during an entry step is refused; a request whose mode changed during its entry step is refused; a batch ingested during the preflight after the entry step is delivered before it is answered; a cluster that becomes not ready during the preflight refuses the cutover) |
| `R-PRX-103` | `HoldTest` (a token request over HTTP/2 without a length is held and its marker stripped; a form past the limit arrives whole) |
| `R-PRX-87` … `R-PRX-89` | `CutoverTest` |
| `R-PRX-90` | `AdviceTest`, `ManagementLogTest` |
| `R-PRX-110` | `RouteRoutesTest` (including a member named by a live view without a report), `NodeDepartureIT` (an independent import departs without holding the direct route back) |
| `R-PRX-111`, `R-PRX-112` | `CutoverCheckTest`, `DirectRouteIT` |
| `R-PRX-113` | `SwitchEntryTest` (the backlog from the reports at that time, a source that fails briefly asked again), `CutoverTest` (a reported backlog above the limit refuses the start) |
| `R-PRX-114` (031) | `RouteRoutesTest` (a choice of `direct` while a queue holds a batch; answered once queued while the nodes switch), `CutoverRunTest` (the nodes leave the direct route at once for an entry step and learn it again without waiting for the queues), `IngestionTest` (answered once queued as soon as the closing step ends on the direct route), `GroupDispatchTest` (a direct send waits for a queued change of its owner until it is confirmed), `dev/ci.sh compose kubernetes` |
| `R-CAP-30` | `StateStoreTest`, `DecisionResourceTest`, `SchemaIT` (the state survives a restart and the upgrades, the initial publication) |
| `R-PRX-157`, `R-PRX-158`, `R-PRX-160`, `R-PRX-161`, `R-PRX-163` | `DecisionWriterTest` (commit before publication, best-effort copy, uncertain commit, cancellation above it, a resolve that fences before it reads), `RouteRecoveryTest` (an intact or lost state file, the highest generation, a sleeping cluster alone, a committed drain resumed, an equal-generation conflict), `StateStoreTest` (a fenced generation refused before and after the first decision), `FileStateStoreTest`, `RoutingDecisionsTest`, `RecoveryIT`, `SwitchRecoveryIT` |
| `R-PRX-156` (040) | `SwitchEntryTest` (the cut of the cluster that is not serving read without an incarnation, the serving cluster's against its peer's queue), `CutResourceTest`, `SourceCutIT` (a group the queue accepted still blocks the cut read without an incarnation) |
| `R-PRX-153`, `R-PRX-154`, `R-PRX-156`, `R-PRX-162`, `R-PRX-111` … `R-PRX-113`, `R-DLV-12` (031) | `SwitchEntryTest` (delayed positives, late admissions, the deadline, a replaced queue, negative outcomes, the backlog on the reports and on the exact count, `force`), `CutClientTest`, `SourceCutTest`, `CutResourceTest`, `SourceCutCheckTest`, `OutcomeLedgerTest`, `CutoverTest`, `SourceCutIT`, `RecoveryIT` |
| `R-PRX-155` | `GroupDispatchTest`, `DispatchStoreTest`, `GuardedDispatchIT`, `DirectRouteIT` |
| `R-PRX-159`, `R-PRX-44`, `R-PRX-45` (031) | `ClosingCheckTest` (a change of a request in flight holds closing in both directions, readiness, a replaced queue, a failed spill write, cancellation, an unanswered source), `SourceCutCheckTest` (closing held on a dead letter), `SourceCutIT`, `RecoveryIT`, `SwitchRecoveryIT` |
| `R-PRX-46` (031) | `CutoverRunTest` (the pending changes of a forced cutover by user, session and entry), `SwitchEntryTest` (`force` lists the blockers), `DrainingIT` (removes exactly the entries that `forcedCutover` names) |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the routing by mode, the markers, the block of `/realms/{realm}/switchyard/` and the cutover endpoint (`R-PRX-1` to `R-PRX-14`, `R-PRX-16`), with `D-9`, `D-16` and `D-17`.
- [002](../specs/002-single-upgrade/spec.md) added the trusted proxies (`R-PRX-17`, `R-PRX-18`) and restated `R-PRX-1`.
- [003](../specs/003-multi-node/spec.md) added the hold and the routing table of protocol steps (`R-PRX-19` to `R-PRX-23`), removing `L-2`, with `D-47`.
- [004](../specs/004-operating/spec.md) added the block of `/admin/realms/{realm}/switchyard/` in every form Keycloak resolves (`R-PRX-39`, `R-PRX-40`), with `D-85`.
- [009](../specs/009-hardening/spec.md) made the cutover one request per switch with the entry step, the drain time and the closing step (`R-PRX-42` to `R-PRX-46`, `R-DLV-12`, `R-DLV-13`), added the markers' rule while asleep and the connections' lifetime (`R-PRX-47`, `R-PRX-48`), and restated `R-PRX-10`, `R-PRX-11`, `R-PRX-12` and `R-PRX-23`, with `D-173`, `D-176`, `D-182` and `D-183`.
- [013](../specs/013-completeness/spec.md) added the `X-Forwarded-*` headers (`R-PRX-61` to `R-PRX-63`) and the holds of device and CIBA polls, admin paths and bearer tokens (`R-PRX-64` to `R-PRX-67`), with `D-210` and `D-212`.
- [018](../specs/018-queue-spill/spec.md) restated `R-PRX-12` with the refusal `BACKLOG_SPILLED`.
- [022](../specs/022-cutover-body/spec.md) moved the cutover's values into a JSON body (`R-PRX-87` to `R-PRX-90`) and restated `R-PRX-10`, with `D-253` and `D-254`.
- [023](../specs/023-review-findings/spec.md) allowed one cutover request at a time through the entry step and checked the clusters again after the preflight (`R-PRX-101`, `R-PRX-104`), kept delivering before the answer until the drain (`R-DLV-19`), and read forms without a length (`R-PRX-103`), with `D-271`, `D-274` and `A-80`.
- [026](../specs/026-durable-replication/spec.md) added the route of replication, its handover in a drain, the outbox's refusal of a cutover and the switch between the routes (`R-PRX-110` to `R-PRX-114`).
- [027](../specs/027-proxy-high-availability/spec.md) split the proxy and the controller: added their roles and the version mismatch (`R-PRX-115`, `R-PRX-116`), the controller's hold call with its limits and bypass (`R-PRX-132` to `R-PRX-135`), the local drain countdown, the closing step's acknowledgement barrier with its bounded in-flight wait, and the return from a drain (`R-PRX-136` to `R-PRX-140`), and the mode kept through a controller loss (`R-PRX-141`); it restated `R-PRX-9`, `R-PRX-10`, `R-PRX-11`, `R-PRX-19`, `R-PRX-21`, `R-PRX-22`, `R-PRX-42`, `R-PRX-44` and `R-PRX-46`, with `D-314`, `D-316`, `D-317` and `D-320` (`CA-28`).
- [029](../specs/029-node-departure/spec.md) restored the direct-route check for expected members without reports (`R-PRX-110`).
- [031](../specs/031-recoverable-recording-and-replication/spec.md) committed each routing decision in a cluster's database before publishing it and recovered the route from it after a lost controller state (`R-CAP-30`, `R-PRX-157`, `R-PRX-158`, `R-PRX-160`, `R-PRX-161`, `R-PRX-163`), checked the sources' backlog of obligations at the entry and closing steps with a limit on its size (`R-PRX-153` to `R-PRX-156`, `R-PRX-159`, `R-PRX-162`), and kept capturing both sources through a drain; it restated `R-PRX-12`, `R-PRX-44` to `R-PRX-46`, `R-PRX-111` to `R-PRX-114`, `R-PRX-139` and `R-DLV-12`, withdrawing the direct-route handover, the refusal `QUEUE_NOT_EMPTY` and the resync bodies of a forced cutover, and added `A-98`; `D-377` and `D-384` are folded into `R-PRX-162` and `R-PRX-114`.
- [040](../specs/040-final-endings/spec.md) restated `R-PRX-156`: an update of the cluster that is not serving counts at the entry only once applied or superseded, not once a queue accepted it, and a parked group counts as neither; at the fold, `R-PRX-12` lost the echo of logouts and `R-PRX-159` the words "as at entry", and the scope names the withdrawn logout rules; it folded no decision into this file.
- The fix of [#65](https://github.com/ahus1/switchyard-for-keycloak/issues/65), outside a feature, ended a response of known length with its last data frame (`R-PRX-166`).
