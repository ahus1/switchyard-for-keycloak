# 013 Completeness

Status: draft, a collection of ideas; not reviewed.

## Goal

Switchyard fits into the setups that operators already run, so that adding it, and removing it again, changes as little as possible around it, and closes the gaps that remain in the flows it supports.
This is Milestone 2i, after the parts of Milestone 2 that close correctness and security gaps.

Personas: the administrator new to Switchyard, who adds the proxy in front of running clusters, the on-call SRE, who may have to take the proxy out of the traffic path again, and the application owner, whose users should not notice the switch.

## Scope

In scope: options of the proxy and the extension that let Switchyard adapt to an existing setup, the operations guide's sections on them, the hold of requests that name neither a user nor a session (`L-19`), of requests that name them only in the admin API's path or a bearer token, and of requests while another one for the same user or session is in flight to the other cluster, and the replication of login failures where Keycloak persists them.

Out of scope:

- Hardening of existing behaviour ([009](../009-hardening/spec.md)).
- Metrics ([011](../011-metrics/spec.md)).
- Canary routing ([012](../012-canary/spec.md)).

## Ideas

### Forwarded headers towards Keycloak

- THE proxy SHALL send the client's address, protocol and host to the clusters in the headers of a configured type, `forwarded` (RFC 7239 `Forwarded`, the default) or `xforwarded` (`X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host`), and remove the other type, as it already accepts both types from a trusted proxy (`R-PRX-17`).
  Why: the proxy is then symmetric for incoming and outgoing traffic.
  A Keycloak that runs with `--proxy-headers=xforwarded` behind a load balancer that sends `X-Forwarded-*` keeps its setting when the proxy joins the traffic path, so the nodes need no restart for it.
  An administrator can then also take the proxy out again and route the load balancer to the serving cluster directly, without reconfiguring and restarting Keycloak.
- One option, `switchyard.proxy-headers`, SHALL set the type for both directions, for simplicity and consistency, and the proxy SHALL keep removing every `Forwarded` and `X-Forwarded-*` header it receives, whatever the type (user input).
  A proxy that faces the internet directly lists no trusted proxies, so it reads none of these headers and names the peer as the client; it still sends the configured type to Keycloak.
  It replaces `switchyard.trusted-proxy-headers` without an alias, as Switchyard may still break compatibility in this early phase (user input), and the release notes list the rename under Upgrading; the name follows Keycloak's `--proxy-headers`, whose value it must match.
- THE proxy SHALL send the headers that Keycloak's Quarkus reads, and in its form, following Keycloak and Quarkus (user input):
  - for `forwarded`, one element with `for`, `proto` and `host`, as it does already, with the port within `host`;
  - for `xforwarded`, one value each of `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, with the port within `X-Forwarded-Host`, and no `X-Forwarded-Port`;
  - for `xforwarded`, the `X-Forwarded-Prefix` that a trusted proxy sent, as Keycloak reads it then.

  Why: Keycloak 26.6.4, 26.7.5 and 26.8.2 map `--proxy-headers=xforwarded` to Quarkus's `allow-x-forwarded`, `enable-forwarded-host` and `enable-forwarded-prefix`, and `forwarded` to `allow-forwarded` and `enable-forwarded-host` (`ProxyPropertyMappers`).
  Quarkus 3.33 and 3.40 (`ForwardedParser.processForwarded`, `processXForwarded`) read from `Forwarded` the first `for`, `proto` and `host`, with the port within the host, and no prefix.
  From `X-Forwarded-*` they read the first value of `-For`, `-Proto`, `-Host` with the port within it, `-Port`, which overrides that port, `-Ssl: on` as `https`, and `-Prefix`, which prefixes the request's path.
  Keycloak takes these values only from a peer it trusts, so the proxy sends the client alone and not the chain of proxies.
  A load balancer that strips a path prefix and names it in `X-Forwarded-Prefix` works with Keycloak directly, and keeps working through the proxy.
- WHEN the proxy reads `X-Forwarded-*` from a trusted proxy, it SHALL also read `X-Forwarded-Port` and `X-Forwarded-Ssl` as Quarkus does, so Keycloak sees the same client through the proxy as without it.
- THE operations guide SHALL show both types, and say that the type sent to Keycloak must match its `--proxy-headers` setting.
  Its installation order SHALL restart the nodes for `--proxy-headers` only when the proxy's type differs from the nodes' setting (user input): the step that restarts `BLUE`'s nodes with `--proxy-headers=forwarded` when the proxy joins the traffic path, and the advice to keep the current setting when the extension is installed, apply only then, and the same holds for the step that takes the proxy out again.

### Hold of device and CIBA polls

- WHILE the mode is draining, WHEN a token request polls with a `device_code` or an `auth_req_id` whose record a batch still queued for the request's target creates, THE proxy SHALL hold the request as it holds one that names a user or a session (`R-PRX-19`), until no such batch is queued or the hold timeout expires.
  Why: a poll that comes before the record gets `invalid_grant`, which ends the flow, and the user starts it again (`L-19`).
  A poll that comes before the approval or the user session already heals, since Keycloak answers `authorization_pending`, so the hold covers only the record that creates the request.
- The proxy SHALL find a device poll's record by the hash of `dc.<device_code>`, which it compares with the single-use key's hash in each queued item's envelope (`D-97`).
  Keycloak 26.6.4, 26.7.5 and 26.8.2 store a device authorization under `dc.<device_code>` without the realm (`OAuth2DeviceCodeModel.createKey`), and the code is random, so the hash needs no realm.
  The hold is worth its state in the proxy for device codes, even though a backlog at the moment of a switch is rare, as the user would otherwise start the flow again on a second device (user input).
- A CIBA poll cannot be found this way: Keycloak stores a CIBA request as a device authorization under `dc.<id>`, where the ID is the `jti` of the request, and its user code under `<realm ID>.uc.<auth result ID>` (`BackchannelAuthenticationEndpoint.storeAuthenticationRequest`), but the poll's `auth_req_id` is that request encrypted under the realm's AES key (`CIBAAuthenticationRequest.serialize`), so the proxy cannot read the ID.
  The extension sees no `auth_req_id` either when it captures the record, as Keycloak stores it only in the ping mode.
  So the proxy SHALL hold a CIBA poll (`grant_type` `urn:openid:params:grant-type:ciba`) while a batch still queued for the request's target puts any single-use record in the poll's realm, so the envelope needs nothing new.
  The realm is known already: a single-use record joins the batch of the request's realm (`D-43`), whose header names the realm as the poll's path `/realms/{realm}/…` does, and the backchannel authentication endpoint runs in that realm.
  The hold is coarse, but CIBA polls and single-use records in the queue at a switch are both rare, so a poll seldom waits without need (user input).

### Hold by the admin API's path and by bearer tokens

- WHILE the mode is draining, WHEN a request to the admin API names a user or a session in its path, such as `/admin/realms/{realm}/users/{id}/…` or `/admin/realms/{realm}/sessions/{id}`, in any form that Keycloak resolves (`R-PRX-58`), THE proxy SHALL hold it as it holds a request that names them in a cookie or a token (`R-PRX-19`).
  Why: an administrator who opens or changes a user on the drained-to cluster then sees the batches already queued for it, instead of the state before them; and an administrator's write after them carries the final state to both clusters, which narrows the window in which both clusters change the same user at once and end up each with the other's state, as the last write wins.
  The hold checks only when the request arrives, so a change committed on the other cluster while the request is in flight still races with it.
- WHILE the mode is draining, WHEN a request carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL read `sub` and `sid` from its payload without verifying it, as it does for logging (`R-LOG-6`), and hold the request as for a cookie.
  Why: the account API, user info and custom REST endpoints are then held without the cookie, for example for a single-page application on another origin.
- The ID read from the path or the token is unverified, as the cookie's, which only delays a request, within the hold's timeout and its limit (`R-PRX-21`).

### Hold by requests in flight to the other cluster

- WHILE the mode is draining, WHEN a request names a user or a session, by a cookie, a token, a bearer token or the admin API's path, and a request that names the same user or session is in flight to the other cluster, THE proxy SHALL hold the request until that request has finished, and then as long as a batch queued for the request's target names them (`R-PRX-19`), within the hold's timeout and its limit (`R-PRX-21`), and count it with the other holds.
  Why: Keycloak answers a request only after the extension has sent its batches (`D-176`), so once the first request has finished, its batch is queued and the existing hold takes over; together they cover the whole window from the first request's arrival to its batch's apply, so the second request reads the first one's state and both clusters end with the same, as the last write wins.
  Without it, an administrator's change on one cluster and a user's change on the other at the same moment can leave each cluster with the other's state (`L-37`).
- Only a request whose counterpart the proxy has already forwarded waits, so the first request always goes on and two requests cannot wait for each other; requests to the same cluster do not wait, as Keycloak and the race guard order them.
- A login flow carries only its `AUTH_SESSION_ID` marker until it ends, so the proxy cannot tell its user, and a change in it, such as a required action that updates the email, still races with an administrator's change on the other cluster.

### Replicate login failures

- WHILE Switchyard records on a node of Keycloak 26.8 or later with persistent login failures (`LOGIN_FAILURES_V2`, the default), WHEN a transaction adds, changes, clears or removes a user's login failure, or removes all of a realm's, THE extension SHALL send it in the transaction's batch, and THE other cluster SHALL merge it into its own record, as below.
  Why: an administrator who unlocks a user on one cluster unlocks the user on both, and a temporary lockout holds after a switch, so a switch no longer gives an attacker a new count (`L-38`).
  The extension SHALL wrap the login failure provider only when its delegate is `jpa`, as it does for the event store (`D-92`); Keycloak 26.8 reaches that provider only through its interface, so this needs no change in Keycloak, unlike the in-memory provider (`KF-16`).
  A Hibernate listener, as for the session rows (`D-184`), would see neither which clear ran nor all changes: `JpaUserLoginFailureProvider` creates a record with the named query `insertLoginFailure` and removes all of a realm's with `deleteLoginFailureByRealm`, and Hibernate fires no entity events for such statements (Keycloak 26.8.2).
- THE item SHALL carry the record's state after the commit, and whether the transaction cleared the failures, the primary ones (`clearFailures`) or also the secondary ones (`clearPrimaryAndSecondaryAuthFailures`), so the target can merge instead of overwrite, in the style of a CRDT (user input):
  - a removal of the record, or of all of a realm's records, removes them on the target;
  - a clear clears the target's record first, and the state after it is then merged, as `DefaultBruteForceProtector.failure` can clear and count again in one transaction;
  - the counters (`numFailures`, `numTemporaryLockouts`, `numSecondaryAuthFailures`) merge as the larger value, by incrementing the target's up to the item's, as the model has no setter for them;
  - `lastFailure` and `failedLoginNotBefore` merge as the larger value, and `lastIPFailure` goes with the larger `lastFailure`.

  Why: failures that both clusters count while draining then add up to at least the larger count, and a temporary lockout set on either cluster holds on both, in any order of delivery, so the merge needs no race guard.
  Replicating the state instead would cost about as much in the apply, as the counters have no setter there either, but loses the counts of one cluster while draining unless a race guard with a version per record rejects stale writes, so the merge is simpler overall (user input).
  The merge does not try harder (user input): a clear also removes the failures that the target counted and the source did not see, which only lets a user start a new count a little early, and the merge does not run the brute force protector's decisions again, so a merged count that reaches a lockout locks the user only at the next failure; a permanent lockout disables the user, which is replicated already.
- THE extension SHALL send every change of a login failure as a regular batch, without coalescing a user's failures (user input).
  Guessing passwords for a user fills the queue only until the user is locked: while a user is locked, the username and password form, the OTP and recovery code forms and the direct grant's `ValidateUsername` answer with `forceChallenge`, and the browser's X.509 authenticator with `attempted`, so they record no failure, and the CIBA, device and token exchange grants refuse without calling the brute force protector (Keycloak 26.8.2).
  Only the direct grant's X.509 authenticator answers a locked user with `failure` (`ValidateX509CertificateUsername`), which records a failure for each request, but it needs a client certificate that Keycloak trusts and maps to the user.
  A guess for a user that does not exist records nothing (`AuthenticationManager.lookupUserForBruteForceLog`), and failures that the `bruteforce` executor still processes when the lockout starts add at most a few more batches.
  So the batches per user are bounded by the realm's settings: the failures up to the failure factor, then one burst per lockout, and a quick login failure locks the user for the minimum quick login wait.
- This idea widens the scope of the [002 spec](../002-single-upgrade/spec.md#scope), which keeps failure counters and temporary lockouts per cluster to keep the start simple; as Switchyard matures, it replicates them where Keycloak persists them (user input).
  The spec that takes this idea up SHALL record that change as a decision, and narrow `L-38` to Keycloak 26.6 and 26.7 and to the in-memory login failures.
- WHEN the preflight check runs and a node of Keycloak 26.8 or later runs the deprecated in-memory login failures (`LOGIN_FAILURES_V1`), THE preflight check SHALL warn, naming the cluster and the node, that Switchyard does not replicate its login failures (`L-38`), and the next step SHALL suggest enabling `login-failures:v2`, the default; THE extension SHALL then capture none on that node, as on 26.6 and 26.7.
- On Keycloak 26.6 and 26.7, which keep login failures only in memory, the extension SHALL capture none and log this once at startup, and SHALL still apply the login failures that a cluster of 26.8 or later sends, through Keycloak's provider API, so a rollback from 26.8 keeps them; `L-38` stays for changes made on these versions, unless a patch release of them backports the fix of `KF-16` for the in-memory login failures, which Switchyard may then require (`D-208`).

## Open questions

None.
