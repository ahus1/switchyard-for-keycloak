# 013 Completeness

Status: draft, a collection of ideas; not reviewed.

## Goal

Switchyard fits into the setups that operators already run, so that adding it, and removing it again, changes as little as possible around it, and closes the gaps that remain in the flows it supports.
This is Milestone 2i, after the parts of Milestone 2 that close correctness and security gaps.

Personas: the administrator new to Switchyard, who adds the proxy in front of running clusters, the on-call SRE, who may have to take the proxy out of the traffic path again, and the application owner, whose users should not notice the switch.

## Scope

In scope: options of the proxy and the extension that let Switchyard adapt to an existing setup, the operations guide's sections on them, and the hold of requests that name neither a user nor a session (`L-19`).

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

## Open questions

- The envelope of each item already carries the single-use key's hash in the clear (`D-97`), so the proxy can hash the key that a poll names, for example `dc.<deviceCode>`, and compare; which keys does Keycloak use for a CIBA request, and does the hash need the realm?
- Is a held poll worth the extra state in the proxy, when a backlog at the moment of a switch is rare and the user only starts the flow again?

- Is the option independent of `switchyard.trusted-proxy-headers`, or does it default to the type the trusted proxy sends, so one setting covers the common case?
- Does the proxy also send `X-Forwarded-Port` and `X-Forwarded-Prefix`, or a port within `X-Forwarded-Host`, and which of them does Keycloak's Quarkus read on each supported version?
- Does the installation order of the operations guide change, since the step that restarts the nodes with `--proxy-headers=forwarded` is no longer needed with `xforwarded`?
