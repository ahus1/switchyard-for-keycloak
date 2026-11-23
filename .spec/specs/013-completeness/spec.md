# 013 Completeness

Status: draft, a collection of ideas; not reviewed.

## Goal

Switchyard fits into the setups that operators already run, so that adding it, and removing it again, changes as little as possible around it.
This is Milestone 2i, after the parts of Milestone 2 that close correctness and security gaps.

Personas: the administrator new to Switchyard, who adds the proxy in front of running clusters, and the on-call SRE, who may have to take the proxy out of the traffic path again.

## Scope

In scope: options of the proxy and the extension that let Switchyard adapt to an existing setup, and the operations guide's sections on them.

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

## Open questions

- Is the option independent of `switchyard.trusted-proxy-headers`, or does it default to the type the trusted proxy sends, so one setting covers the common case?
- Does the proxy also send `X-Forwarded-Port` and `X-Forwarded-Prefix`, or a port within `X-Forwarded-Host`, and which of them does Keycloak's Quarkus read on each supported version?
- Does the installation order of the operations guide change, since the step that restarts the nodes with `--proxy-headers=forwarded` is no longer needed with `xforwarded`?
