# 017 Hold by requests in flight

Status: draft, a collection of ideas; not reviewed.

## Goal

While a switch drains, a request does not race with a request for the same user or session still in flight to the other cluster, so both clusters end with the same state (`L-37`).
This is part of Milestone 2, after [019](../019-queue-complexity/spec.md) (`D-209`, `D-235`), split from [013](../013-completeness/spec.md), as it adds state per request in flight to the proxy and needs tests of concurrent requests.

Personas: the application owner, whose users should not notice the switch, and the on-call SRE, who changes users while a switch drains.

## Scope

In scope: the hold of a request while a request that names the same user or session is in flight to the other cluster, by the names the holds of [013](../013-completeness/spec.md) read.

Out of scope:

- The hold of login flows, whose user the proxy cannot tell (roadmap).

## Ideas

- WHILE the mode is draining, WHEN a request names a user or a session, by a cookie, a token, a bearer token or the admin API's path, and a request that names the same user or session is in flight to the other cluster, THE proxy SHALL hold the request until that request has finished, and then as long as a batch queued for the request's target names them (`R-PRX-19`), within the hold's timeout and its limit (`R-PRX-21`), and count it with the other holds.
  Why: Keycloak answers a request only after the extension has sent its batches (`D-176`), so once the first request has finished, its batch is queued and the existing hold takes over; together they cover the whole window from the first request's arrival to its batch's apply, so the second request reads the first one's state and both clusters end with the same, as the last write wins.
  Without it, an administrator's change on one cluster and a user's change on the other at the same moment can leave each cluster with the other's state (`L-37`).
- Only a request whose counterpart the proxy has already forwarded waits, so the first request always goes on and two requests cannot wait for each other; requests to the same cluster do not wait, as Keycloak and the race guard order them.
- A login flow carries only its `AUTH_SESSION_ID` marker until it ends, so the proxy cannot tell its user, and a change in it, such as a required action that updates the email, still races with an administrator's change on the other cluster.

## Open questions

None.
