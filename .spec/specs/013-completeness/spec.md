# 013 Completeness

Status: accepted; frozen.

The requirements now live in the [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [routing and cutover](../../capabilities/routing-and-cutover.md) and [sandbox and tests](../../capabilities/sandbox-and-tests.md) capabilities; this spec is history, with the review's decisions.

## Goal

Switchyard fits into the setups that operators already run, so that adding it, and removing it again, changes as little as possible around it, and closes the gaps that remain in the flows it supports.
This is Milestone 2g (`D-209`).

Personas: the [administrator](../../personas.md#administrator-new-to-switchyard), who adds the proxy in front of running clusters, the [on-call SRE](../../personas.md#on-call-sre), who may have to take the proxy out of the traffic path again, and the [application owner](../../personas.md#application-owner), whose users should not notice the switch.

## Scope

In scope: options of the proxy and the extension that let Switchyard adapt to an existing setup, the operations guide's sections on them, the hold of device and CIBA polls (`L-19`), and of requests that name a user or a session only in the admin API's path or a bearer token.

Out of scope:

- Hardening of existing behaviour ([009](../009-hardening/spec.md)).
- Metrics ([011](../011-metrics/spec.md)).
- Canary routing ([012](../012-canary/spec.md)).
- Replicating login failures ([016](../016-login-failures/spec.md)).
- The hold of requests while another one for the same user or session is in flight to the other cluster ([017](../017-in-flight-hold/spec.md)).

## Requirements

### Forwarded headers (proxy)

- **R-PRX-61** THE proxy SHALL send the client's address, protocol and host to the clusters in the headers of the type that `switchyard.proxy-headers` sets (`R-CFG-15`), in the form that Keycloak's Quarkus reads:
  - for `forwarded`, one RFC 7239 `Forwarded` element with `for`, `proto` and `host`, with the port within `host`, as today;
  - for `xforwarded`, one value each of `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, with the port within `X-Forwarded-Host`, and no `X-Forwarded-Port`.

  It SHALL keep removing every `Forwarded` and `X-Forwarded-*` header it receives, whatever the type, and send the client alone, not the chain of proxies, because Keycloak takes these values only from a peer it trusts.
- **R-PRX-62** WHERE the type is `xforwarded`, WHEN the peer is a trusted proxy that sent `X-Forwarded-Prefix`, THE proxy SHALL send its first value on, so a load balancer that strips a path prefix keeps working through the proxy.
- **R-PRX-63** WHEN the proxy takes the client from the `X-Forwarded-*` headers of a trusted proxy (`R-PRX-17`), it SHALL also read `X-Forwarded-Port`, which replaces the port within the host, and `X-Forwarded-Ssl: on`, which sets the protocol to `https` even over `X-Forwarded-Proto`, as Quarkus does, so Keycloak sees the same client through the proxy as without it.

### Holds (proxy)

- **R-PRX-64** WHILE the mode is draining, WHEN a token request polls with a `device_code`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target puts or removes the single-use record whose key is `dc.<device_code>`, found by that key's hash in the batch's envelope (`D-97`).
- **R-PRX-65** WHILE the mode is draining, WHEN a token request has the `grant_type` `urn:openid:params:grant-type:ciba`, THE proxy SHALL hold it as `R-PRX-19` does while a batch still queued for the request's target names the poll's realm, the realm of its path `/realms/{realm}/…`, and puts or removes any single-use record.
- **R-PRX-66** WHILE the mode is draining, WHEN a request to one of Keycloak's administrative APIs names a user or a session in its path, in any form that Keycloak resolves (`R-PRX-58`), THE proxy SHALL hold it as `R-PRX-19` does for that user or session:
  - the admin API and the realm's admin extensions, such as the admin console's `ui-ext` and attack detection: every pair of segments `users/{id}` below `/admin/realms/{realm}/`, and `/admin/realms/{realm}/sessions/{id}`;
  - the admin API v2, `/admin/api/{realm}/…`, once a supported version gives it a resource for users or sessions, which 26.6.4, 26.7.5 and 26.8.2 do not (`A-73`);
  - the SCIM API's `/realms/{realm}/scim/v2/Users/{id}`.
- **R-PRX-67** WHILE the mode is draining, WHEN a request carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL take `sub` and `sid` from its payload without verifying it, as it does for logging (`R-LOG-6`), and hold the request as `R-PRX-19` does.

The hold's timeout, its maximum (`R-PRX-21`) and its span (`R-TRC-5`) apply to these holds as to the others; an ID read from a path or a token is unverified, like the cookie's, so a forged one only delays the request.

### Configuration (proxy)

- **R-CFG-15** THE proxy SHALL take the type of the forwarded headers, for those it reads from a trusted proxy (`R-PRX-17`) and those it sends (`R-PRX-61`), from the option `switchyard.proxy-headers`, `forwarded` (default) or `xforwarded`, named after Keycloak's `--proxy-headers`, whose value it must match; it replaces `switchyard.trusted-proxy-headers` without an alias, and the proxy SHALL refuse to start with the old option, naming the new one (`R-CFG-9`).

### Tests

- **R-TST-4** THE end-to-end tests SHALL show, for each type, that a cluster whose `--proxy-headers` matches `switchyard.proxy-headers` sees through the proxy the client's address in its events and the client's host and protocol in its URLs, as it would without the proxy; and, while draining with a backlog for the target, that a device poll and a CIBA poll are held until the record's batch is delivered and then succeed, and that a request to the admin API for a user and a request with a bearer token for a user are held until that user's batch is delivered.

### Documentation

- **R-DOC-43** THE operations guide SHALL show both types and say that the type the proxy sends must match Keycloak's `--proxy-headers`; its installation order SHALL restart the nodes for `--proxy-headers` only when the proxy's type differs from the nodes' setting, when the proxy joins the traffic path and when it leaves it again; THE reference SHALL list `switchyard.proxy-headers` in place of `switchyard.trusted-proxy-headers`, and THE release notes SHALL list the rename under Upgrading.
- **R-DOC-44** THE architecture guide SHALL list the new holds with what each request names, THE operations guide and the guide for applications SHALL state how device and CIBA polls are held, which removes `L-19`, and THE threat model SHALL describe that the headers the proxy sends are trusted by Keycloak from whoever reaches it, and that the IDs of the new holds are unverified and only delay a request.

## Assumptions

- **A-71** Keycloak 26.6.4, 26.7.5 and 26.8.2 map `--proxy-headers=xforwarded` to Quarkus's `allow-x-forwarded`, `enable-forwarded-host` and `enable-forwarded-prefix`, and `forwarded` to `allow-forwarded` and `enable-forwarded-host` (`ProxyPropertyMappers`); Quarkus 3.33 and 3.40 (`ForwardedParser`) read from `Forwarded` the first `for`, `proto` and `host`, with the port within the host, and no prefix, and from `X-Forwarded-*` the first value of `-For`, `-Proto`, `-Host` with the port within it, `-Port`, which overrides that port, `-Ssl: on` as `https`, and `-Prefix`; the plan confirms it for the Quarkus of 26.6.4, 3.33.2.1, which was not compared directly.
- **A-72** Keycloak 26.6.4, 26.7.5 and 26.8.2 store a device authorization under `dc.<device_code>`, without the realm (`OAuth2DeviceCodeModel.createKey`), and the code is random; a CIBA request under `dc.<id>`, where the ID is the `jti` of the request, while the poll's `auth_req_id` is that request encrypted under the realm's AES key (`CIBAAuthenticationRequest.serialize`), so the proxy cannot derive the record's key from a CIBA poll.

- **A-73** In Keycloak 26.6.4, 26.7.5 and 26.8.2, the admin API names a user as `users/{id}` under `/admin/realms/{realm}/`, and so do the admin extensions that name one, such as `ui-ext/effective-roles/users/{id}`, `ui-ext/role-mapping-delete/users/{id}` and `attack-detection/brute-force/users/{id}`, while the admin API v2 has only clients (`AdminApi` in 26.8.2) or is missing (26.6.4).

## Open questions

None.

## Decisions from the review

- The proxy sends the type of forwarded headers that it reads (`R-PRX-61`), so it is symmetric for incoming and outgoing traffic: a Keycloak that runs with `--proxy-headers=xforwarded` behind a load balancer keeps its setting when the proxy joins the traffic path, so its nodes need no restart for it, and an administrator can take the proxy out again and route the load balancer to the serving cluster without reconfiguring Keycloak.
- One option sets the type for both directions (`R-CFG-15`), for simplicity and consistency; whether the proxy reads these headers at all is set by `switchyard.trusted-proxies`, so a proxy that faces the internet lists none, names the peer as the client and still sends the configured type to Keycloak (user input).
- The option is renamed without an alias, as Switchyard may still break compatibility in this early phase (user input).
- The proxy sends the headers that Keycloak's Quarkus reads, and in its form, following Keycloak and Quarkus (`R-PRX-61` … `R-PRX-63`, `A-71`, user input).
- A device poll is held by the hash of its record's key (`R-PRX-64`): the hold is worth its state in the proxy, even though a backlog at the moment of a switch is rare, as the user would otherwise start the flow again on a second device (user input).
  A poll that comes before the approval or the user session already heals, since Keycloak answers `authorization_pending`, so the hold covers only the record that creates the request.
- A CIBA poll is held by its realm (`R-PRX-65`), as its record's key cannot be derived from the poll (`A-72`) and the extension sees no `auth_req_id` when it captures the record, which Keycloak stores only in the ping mode; the batch header names the realm already, as a single-use record joins the batch of the request's realm (`D-43`), so the envelope needs nothing new.
  The hold is coarse, but CIBA polls and single-use records in the queue at a switch are both rare, so a poll seldom waits without need (user input).
- A request that names a user or a session in the path of the admin API, an admin extension, the admin API v2 or the SCIM API (`R-PRX-66`) is held, by the segments `users/{id}` wherever they appear below a realm's admin path, so the admin console's extensions and an extension's own endpoints are held as the admin API is, without a list per endpoint, so an administrator who opens or changes a user on the drained-to cluster sees the batches already queued for it, instead of the state before them, and an administrator's write after them carries the final state to both clusters, which narrows `L-37`; the hold checks only when the request arrives, so a change committed on the other cluster while the request is in flight still races with it ([017](../017-in-flight-hold/spec.md)).
- A request with a bearer token is held by the token's `sub` and `sid` (`R-PRX-67`), so the account API, user info and custom REST endpoints are held without the cookie, for example for a single-page application on another origin.

## Known limitations

This spec removes `L-19`: what remains, a device or CIBA poll whose hold times out, and a CIBA poll that waits for a single-use record of another request in the same realm within the hold's timeout, is the behaviour of every hold; and it narrows `L-37` to changes through login flows and requests in flight.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-4` | `R-PRX-64` … `R-PRX-67` |
| `C-11` | `R-PRX-61` … `R-PRX-63`, `R-CFG-15`, `R-DOC-44` |
| `C-15` | `R-TST-4` |
| `C-16` | `R-CFG-15` |

## Sources

- The roadmap's Milestone 2g (`D-209`), `L-19` and `L-37`.
- Keycloak's sources at 26.6.4, 26.7.5 and 26.8.2: `ProxyPropertyMappers`, `OAuth2DeviceCodeModel`, `DeviceGrantType`, `BackchannelAuthenticationEndpoint`, `CIBAAuthenticationRequest` and `CibaGrantType`; Quarkus 3.33.4 and 3.40.1: `ForwardedParser`.
- RFC 7239 for `Forwarded`; RFC 8628, section 3.5, and OpenID CIBA Core 1.0 for the polls.
