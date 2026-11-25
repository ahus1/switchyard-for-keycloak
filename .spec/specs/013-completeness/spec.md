# 013 Completeness

Status: draft, a collection of ideas; not reviewed.

## Goal

Switchyard fits into the setups that operators already run, so that adding it, and removing it again, changes as little as possible around it, and closes the gaps that remain in the flows it supports.
This is Milestone 2i, after the parts of Milestone 2 that close correctness and security gaps.

Personas: the administrator new to Switchyard, who adds the proxy in front of running clusters, the on-call SRE, who may have to take the proxy out of the traffic path again, and the application owner, whose users should not notice the switch.

## Scope

In scope: options of the proxy and the extension that let Switchyard adapt to an existing setup, the operations guide's sections on them, the hold of requests that name neither a user nor a session (`L-19`), of requests that name them only in the admin API's path or a bearer token, and of requests while another one for the same user or session is in flight to the other cluster.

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
- THE operations guide SHALL show both types, and say that the type sent to Keycloak must match its `--proxy-headers` setting.

### Hold of device and CIBA polls

- WHILE the mode is draining, WHEN a token request polls with a `device_code` or an `auth_req_id` whose record a batch still queued for the request's target creates, THE proxy SHALL hold the request as it holds one that names a user or a session (`R-PRX-19`), until no such batch is queued or the hold timeout expires.
  Why: a poll that comes before the record gets `invalid_grant`, which ends the flow, and the user starts it again (`L-19`).
  A poll that comes before the approval or the user session already heals, since Keycloak answers `authorization_pending`, so the hold covers only the record that creates the request.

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

- WHILE Switchyard records on a node of Keycloak 26.8 or later with persistent login failures (`LOGIN_FAILURES_V2`, the default), WHEN a transaction adds, changes or removes a user's login failure, THE extension SHALL send the record's state after the commit, or its removal, in the transaction's batch, and THE other cluster SHALL store that state or remove the record.
  Why: an administrator who unlocks a user on one cluster unlocks the user on both, and a temporary lockout holds after a switch, so a switch no longer gives an attacker a new count (`L-38`).
  The extension SHALL wrap the login failure provider only when its delegate is `jpa`, as it does for the event store (`D-92`); Keycloak 26.8 reaches that provider only through its interface, so this needs no change in Keycloak, unlike the in-memory provider (`KF-16`).
- WHEN the preflight check runs and a node of Keycloak 26.8 or later runs the deprecated in-memory login failures (`LOGIN_FAILURES_V1`), THE preflight check SHALL warn, naming the cluster and the node, that Switchyard does not replicate its login failures (`L-38`), and the next step SHALL suggest enabling `login-failures:v2`, the default; THE extension SHALL then capture none on that node, as on 26.6 and 26.7.
- On Keycloak 26.6 and 26.7, which keep login failures only in memory, the extension SHALL capture none and log this once at startup, and SHALL still apply the login failures that a cluster of 26.8 or later sends, through Keycloak's provider API, so a rollback from 26.8 keeps them; `L-38` stays for changes made on these versions, unless a patch release of them backports the fix of `KF-16` for the in-memory login failures, which Switchyard may then require (`D-208`).

## Open questions

- The envelope of each item already carries the single-use key's hash in the clear (`D-97`), so the proxy can hash the key that a poll names, for example `dc.<deviceCode>`, and compare; which keys does Keycloak use for a CIBA request, and does the hash need the realm?
- Is a held poll worth the extra state in the proxy, when a backlog at the moment of a switch is rare and the user only starts the flow again?

- Is the option independent of `switchyard.trusted-proxy-headers`, or does it default to the type the trusted proxy sends, so one setting covers the common case?
- Does the proxy also send `X-Forwarded-Port` and `X-Forwarded-Prefix`, or a port within `X-Forwarded-Host`, and which of them does Keycloak's Quarkus read on each supported version?
- Does the installation order of the operations guide change, since the step that restarts the nodes with `--proxy-headers=forwarded` is no longer needed with `xforwarded`?

- Each failed login then makes a batch, so guessing passwords also fills the proxy's queue: does the extension send only clears and lockouts, or does it coalesce a user's failures, and how does that bound the queue?
- Does it change the 002 spec's scope, which keeps the counters and temporary lockouts per cluster, and need a decision?
