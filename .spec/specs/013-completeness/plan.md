# 013 Fitting into existing setups: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [015 plan](../015-security-gaps/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-210` and are in [decisions.md](../../decisions.md).
Facts marked "to verify" are checked in the investigations of the first tasks, in the Keycloak source of 26.6.4, 26.7.5 and 26.8.2 and in the Quarkus of each.

## Spec changes

- Proposed in T-200, approved: `L-19` moves to Removed instead of being narrowed, and `R-DOC-44` states how the polls are held.
  Why: a hold that times out and the CIBA poll's wait by realm (`D-210`) are the behaviour of every hold, as for `L-2`, not a limitation of their own.
- Proposed in T-190, approved: `R-PRX-63` lets `X-Forwarded-Ssl: on` override `X-Forwarded-Proto`, as Quarkus does.
- Added after acceptance, approved: `R-PRX-66` covers the admin extensions, such as `ui-ext` and attack detection, the admin API v2 and the SCIM API's users, besides the admin API, with `A-73`.
  Why: an administrator reaches a user through all of them, and the admin console reads a user's roles through `ui-ext`.

## Versions

Unchanged: `BLUE` 26.6.4, `GREEN` 26.8.2, the extension compiled against 26.6.4, Quarkus 3.40.
The extension and the wire format do not change: the holds use the user IDs, session IDs, single-use key hashes and the realm that each batch's header carries already.

## Investigations first

Each ends with a short note in this plan and, where a result differs from the spec, a proposed spec change:

1. The forwarded headers that Keycloak reads (`A-71`): `ProxyPropertyMappers` in 26.6.4, 26.7.5 and 26.8.2, and `ForwardedParser` in the Quarkus of each, 3.33.2.1 for 26.6.4 included, which the spec did not compare.
   The note lists, for `X-Forwarded-For`, how Quarkus parses an IPv6 address, with or without brackets and with a port, so the proxy sends the form it reads, and whether Quarkus takes the first or the last value of a repeated header.
2. The device authorization's single-use record (`A-72`): that the extension captures the put of `dc.<device_code>` at the device authorization endpoint into the batch of the request's realm, with the hash of that key in the header, in all three versions, and which removal or put the approval and the token request add.
3. A CIBA flow in the end-to-end tests: Keycloak's HTTP authentication channel, `spi-ciba-auth-channel-ciba-http-auth-channel-http-authentication-channel-uri`, pointed at a stub in the test that approves through the callback endpoint, and whether the shared environment can set it at start without changing other tests.

## Investigation notes

### T-190 Forwarded headers in Keycloak and Quarkus

- Keycloak 26.6.4 (Quarkus 3.33.2.1), 26.7.5 (3.33.4) and 26.8.2 (3.40.1.1) map `--proxy-headers` alike: either type sets `proxy-address-forwarding` and `enable-forwarded-host`, `forwarded` sets `allow-forwarded`, and `xforwarded` sets `allow-x-forwarded` and `enable-forwarded-prefix`; 26.6.4 and later also set `enable-trusted-proxy-header`, which makes Quarkus set `X-Forwarded-Trusted-Proxy` itself, so the proxy never sends it.
  `A-71` holds.
- `ForwardedParser` is the same in 3.33.2.1 and 3.33.4; 3.40.1.1 adds the validation of the protocol, which rejects a value that is not a URI scheme, and no longer answers `400` itself when both types disagree, which Keycloak never meets, as it enables one type.
  The proxy sends only `http` or `https`, which every version accepts.
- From `X-Forwarded-*`, Quarkus reads, in this order, each from the first header line and its first comma-separated value: `-Proto`, which resets the port; `-Ssl: on`, in any case, which sets `https` and resets the port, **even when `-Proto` names another protocol**; `-Host` with the port within it; `-Prefix`, the whole first line, with leading and trailing slashes stripped; `-Port`, which replaces the port; `-For`, with the port within it.
  A port of 80 for `http` or 443 for `https` is dropped from the host.
- From `Forwarded`, Quarkus finds the first `proto=`, `host=` and `for=` anywhere in the first header line, quoted or not, so the proxy's single element is read as sent.
- An IPv6 address in `X-Forwarded-For` or `for`, with or without brackets, becomes the same address for Keycloak: Vert.x parses both through Netty into an `InetAddress`, and Keycloak's `QuarkusClientConnection.getRemoteAddr` returns its `getHostAddress()`.
  The proxy sends the address without brackets and without a port in `X-Forwarded-For`, as load balancers such as nginx do, and keeps the brackets that RFC 7239 requires in `for`.
- Spec change, approved: `R-PRX-63` says that `X-Forwarded-Ssl: on` sets `https` only when `X-Forwarded-Proto` is missing, while Quarkus lets it override `-Proto`; the proxy follows Quarkus, so Keycloak sees the same client through the proxy as without it.

### T-191 The device authorization's record

- In 26.6.4, 26.7.5 and 26.8.2, `DeviceEndpoint` puts `dc.<device_code>` (`OAuth2DeviceCodeModel.serializeKey`) and the user code's record in one request of the client's realm; the approval and the denial `replace` `dc.<device_code>` (`DeviceGrantType.approveUserCode`, `denyUserCode`), each poll puts `dc.<device_code>.polling` if absent, and the redeeming token request removes `dc.<device_code>`.
- The extension's `SwitchyardSingleUseObjectProvider` captures each put, replace, put-if-absent and remove into the batch of the request's realm (`D-43`), with the key unchanged on the wire, as `ParKeys.toWire` rewrites only PAR's keys, and the header lists `SingleUseKeys.hash` of each key (`CA-9`).
- So the hold by `k:` and the hash of `dc.<device_code>` holds a poll while the record's creation, its approval or its denial is still queued for the poll's target; the approval's batch is held too, which saves the poll an `authorization_pending`, beyond what `R-PRX-64` needs.
  `A-72` holds.
- The check by source replaces the capture of `FlowsIT`'s device flow named in the task: T-199's device case shows the same end to end, through the hold it makes possible.

### T-192 CIBA in the environment

- CIBA is a default feature in 26.6.4, 26.7.5 and 26.8.2.
  Its HTTP authentication channel (`HttpAuthenticationChannelProvider`) posts the request to `http-authentication-channel-uri` during the backchannel authentication request, with a bearer token that Keycloak signs and that names the request's `auth_result_id`, and fails the request unless the answer is `201`; an approver then posts `{"status":"SUCCEED"}` to `/realms/{realm}/protocol/openid-connect/ext/ciba/auth/callback` with that token.
  So the test needs a stub that answers `201` and hands it the token.
- The stub is a class of `switchyard-e2e`, `CibaChannelStub`, run with `java -cp` in a container of the Keycloak image that the environment builds already, so no image is pulled; it joins the shared network as `ciba-stub` and keeps the last token per `login_hint`, which the test reads through a mapped port.
  Testcontainers' `exposeHostPorts` was rejected, as it pulls `testcontainers/sshd` from Docker Hub (`D-137`), and the Docker host gateway, as a host firewall can block it.
- The nodes get `KC_SPI_CIBA_AUTH_CHANNEL__CIBA_HTTP_AUTH_CHANNEL__HTTP_AUTHENTICATION_CHANNEL_URI=http://ciba-stub:8080/`, a runtime option, so the images are not rebuilt; no other test uses the channel, so they do not change.
- The CIBA hold's end-to-end case stays in T-199; no spec change.

## switchyard-proxy

### Option

- `SwitchyardConfig.trustedProxyHeaders()` becomes `proxyHeaders()`, `switchyard.proxy-headers`, with the enum `ProxyHeaders { FORWARDED, XFORWARDED }` and the default `forwarded` (`R-CFG-15`).
- `UnknownOptions.REMOVED` names `switchyard.trusted-proxy-headers` with its replacement, so the proxy refuses to start with the old option, as a property and as the variable `SWITCHYARD_TRUSTED_PROXY_HEADERS` (`R-CFG-9`).

### Forwarded headers

- `ForwardedParser.xForwarded` also takes `X-Forwarded-Port`, which replaces the port within the host, and `X-Forwarded-Ssl: on`, which gives `https` even over `X-Forwarded-Proto`, with the order of Quarkus in T-190's notes (`R-PRX-63`).
  The client record gains the prefix, read only for `xforwarded`.
- `PublicRoutes.forwardHeaders` keeps removing every `Forwarded` and `X-Forwarded-*` header, and then writes the configured type (`R-PRX-61`):
  - `forwarded`: the `Forwarded` element of today;
  - `xforwarded`: `X-Forwarded-For` with the address in the form of investigation 1, `X-Forwarded-Proto`, `X-Forwarded-Host` with the port within it, and `X-Forwarded-Prefix` when a trusted proxy sent one (`R-PRX-62`).

  The protocol and host fall back to the connection's, as today, for both types.

### Holds

- `RequestHold.formKeys(form, realm)` replaces `parameterKeys` for the token endpoint's form, and adds to the keys of `TOKEN_PARAMETERS`:
  - for a `device_code`, `k:` and `SingleUseKeys.hash("dc." + device_code)`, which matches the keys of the store (`R-PRX-64`);
  - for the `grant_type` `urn:openid:params:grant-type:ciba`, `r:` and the realm's name, decoded from the path (`R-PRX-65`).
- `InMemoryEventStore.Entry` gains hold keys: its keys, plus `r:` and the batch's realm when the batch has a single-use key.
  `hasOpen` compares the hold keys; the delivery order compares the keys alone, so batches with single-use records of one realm do not wait for each other (`D-210`).
- `RequestHold.adminKeys(path)` reads each form of `KeycloakPath.forms` (`R-PRX-58`) and gives (`R-PRX-66`, `D-212`):
  - `u:` and the segment after each `users` below `admin/realms/{realm}/`, which covers the admin API, `ui-ext` and attack detection;
  - `s:` and the ID of `admin/realms/{realm}/sessions/{id}`;
  - `u:` and the ID of `realms/{realm}/scim/v2/Users/{id}`.

  A malformed path gives none, as the write gate already refuses it.
  The admin API v2 gets no rule until a supported version gives it users or sessions; the [recipe for a new Keycloak minor](../../../docs/development/recipes/new-keycloak-minor.md) gains a step to check it.
- `RequestHold.bearerKeys(authorization)` takes the token after the `Bearer` scheme, within `BearerCaller.MAX_HEADER_CHARS`, and gives `tokenKeys` for a JWT of three parts; a JWE, an opaque token or a malformed one gives none (`R-PRX-67`).
- `PublicRoutes.prepare` adds the admin keys and the bearer keys to the hold's keys while draining, for every method; the hold's timeout, limit and span stay as they are (`R-PRX-21`, `R-TRC-5`).

## switchyard-e2e

- The shared environment keeps `--proxy-headers=forwarded` and the proxy's default; a test checks that a login through the proxy records the client's address in the event, and that the issuer and the redirect URIs that the cluster builds carry the public host and protocol (`R-TST-4`).
- `XForwardedIT`, in the extended profile, starts a proxy with `switchyard.proxy-headers=xforwarded` and a trusted proxy, in front of one Keycloak node with `--proxy-headers=xforwarded` and no extension, and checks the same through a request that names a client, a host, a protocol and a prefix (`D-211`).
- `FlowsIT` or `DrainingIT`, whichever holds the drain's delivery already, gains the holds with a backlog for `GREEN`, held by a pause of `GREEN`'s container of half a second, well within the hold's timeout.
  The plan named the database lock of `holdInDatabase`, but the records of an approved device or CIBA request live in Infinispan and take no row lock, so the pause holds every case alike.
  The cases:
  - a device authorization started and approved on `BLUE`, polled on `GREEN`, held until the record arrives and then answered with tokens;
  - a CIBA request approved on `BLUE`, polled on `GREEN`, held and then answered, if investigation 3 shows a stub channel that fits the shared environment;
  - a `GET` of the user through the admin API, a `GET` of its effective roles through `ui-ext`, and a request with the user's access token as a bearer token, each held until the user's batch arrives, and then showing the user's change from `BLUE`.

## Documentation

- The operations guide (`R-DOC-43`): both types, with `switchyard.proxy-headers` matching `--proxy-headers`; the install order and the removal of the proxy restart nodes for `--proxy-headers` only when the types differ; the narrowed device and CIBA polls (`R-DOC-44`).
- The reference: `switchyard.proxy-headers` in place of `switchyard.trusted-proxy-headers`, and the headers the proxy reads and sends.
- The architecture guide: the holds, with what each request names (`R-DOC-44`).
- The guide for applications: device and CIBA polls during a switch.
- The threat model: `TM-4` for the `X-Forwarded-*` headers that Keycloak trusts from whoever reaches it, as it does `Forwarded` already; `TM-10` with the new holds and the narrowed residual; `TM-15` with the IDs of a path and a bearer token, and the CIBA hold by realm, which a client can trigger for its realm without naming anything.
- The compose example: `KC_PROXY_HEADERS` must match `switchyard.proxy-headers`.
- The release notes of 0.3.0: the `X-Forwarded-*` type under Highlights, the holds under Highlights, the rename under Upgrading.
- The known limitations: `L-19` moves to Removed and `L-37` narrows, as the spec says.

## Decisions

- `D-210` The CIBA hold uses a key per realm, `r:` and the realm's name, which the store adds to a batch's hold keys only, and only when the batch has a single-use key; the delivery order keeps the keys of `C-8`.
  Why: `SwitchyardEventStore.hasOpen` keeps its signature, so the seam of `C-12` and a later persistent store need nothing new, and batches of one realm still deliver in parallel.
  Rejected: a query by realm in the store, which every store would have to implement; the realm key among the ordering keys, which would serialize every batch with a single-use record in a realm, such as each login's codes.
  Revisit: when a persistent store (018) needs the hold keys in its index.
- `D-211` The `xforwarded` type runs end to end in an environment of its own in the extended profile, with one node without the extension, while the shared environment keeps `forwarded`; the unit tests cover the headers in both types on every build.
  Why: what the test shows is how Keycloak reads the proxy's headers, which needs no second cluster, and a second shared environment would double the run time.
  Rejected: switching the shared environment's nodes between the types, which restarts them; leaving `xforwarded` to unit tests, which would not show that Keycloak reads them.

- `D-212` The admin hold matches every pair of segments `users/{id}` below a realm's admin path, not a list of endpoints.
  Why: the admin API, the admin console's `ui-ext`, attack detection and an extension's own endpoints all name a user this way, so the hold covers them without a list to keep current per version; a segment such as `count` or `profile` after `users` names no user of a batch, so it holds nothing.
  Rejected: a list of user paths per version, like the write rules' (`D-201`), which an extension's endpoints would miss.
  Revisit: when the admin API v2 adds users, whose paths may name the version between `users` and the ID.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-PRX-61`, `R-PRX-62` | `ForwardedHeadersTest` (proxy, Quarkus test against a stub upstream: each type, IPv4 and IPv6, with and without a trusted proxy, the prefix only for `xforwarded`, every received header removed), `XForwardedIT` |
| `R-PRX-63`, `A-71` | `ForwardedParserTest` (`-Port`, `-Ssl`, precedence), `XForwardedRoutingTest`, investigation 1 |
| `R-PRX-64`, `R-PRX-65`, `A-72`, `D-210` | `RequestHoldTest` (device and CIBA keys, other grants none), `InMemoryEventStoreTest` (hold keys, delivery order unchanged), `FlowsIT` or `DrainingIT`, investigations 2 and 3 |
| `R-PRX-66`, `R-PRX-67` | `RequestHoldTest` (each path form, the admin API, `ui-ext`, attack detection and SCIM, other admin paths none, JWT, JWE, opaque, oversized), `FlowsIT` or `DrainingIT` |
| `R-CFG-15` | `ConfigTest` (the new option, the old one refused as a property and a variable), `ReferencePageTest` |
| `R-TST-4` | the end-to-end tests above |
| `R-DOC-43`, `R-DOC-44` | review, markdownlint, lychee, CheckIds |

The extended tests run at the end.

## Risks

- An operator who upgrades with `switchyard.trusted-proxy-headers` set finds the proxy refusing to start; the message names the new option, and the release notes list it under Upgrading.
- A CIBA poll waits for any single-use record in its realm, so in a realm with many logins during a backlog it may wait up to the hold's timeout; it then goes on as today, and the hold's span records the timeout.
- Bearer tokens make more requests subject to the hold while draining, such as an application's API calls through the proxy, so the limit of held requests (`R-PRX-21`) fills sooner during a backlog; requests over the limit go on unheld, as today.
  Accepted in the review: only requests that a queued batch names count towards the limit, `1000` per target by default, so the bearer hold adds to it only during a backlog.
- If investigation 3 finds no CIBA stub that fits the shared environment, the CIBA hold is verified by unit tests only, and the plan names it as a spec change for review.
