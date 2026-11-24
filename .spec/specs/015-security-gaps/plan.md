# 015 Security gaps: technical plan

Status: done, awaiting acceptance.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md) and builds on the [009 plan](../009-hardening/plan.md), whose decisions stay in force unless this plan names a change.
Decisions continue at `D-193` and go into [decisions.md](../../decisions.md) once accepted, with `CA-23`.
Facts marked "to verify" are checked in the investigations of the first tasks, in the Keycloak source of 26.6.4, 26.7.5 and 26.8.2 and in Quarkus 3.40.

## Spec changes

- Added after acceptance, approved: `R-PRE-13` … `R-PRE-15`, SSF streams that deliver by poll and custom resource providers in the preflight check, and the SCIM API's groups in `R-PRX-55`, with a `PATCH` that changes only members open.
- Added after acceptance, approved: `R-SBX-22` puts the sandbox's rules file at `dev/.generated/rules/switchyard-rules.yaml` and mounts the directory `dev/.generated/rules/`, not the file.
  Why: editors that save atomically, such as IntelliJ IDEA and vim, replace the file, and a bind mount of a single file keeps showing the replaced one to the container, so a reload would read the old rules.
  Mounting all of `dev/.generated/` was rejected, since it holds the sandbox's secrets.
- Added after acceptance, approved: `R-PRX-59` rewritten, `R-CFG-14` and `R-LOG-8`, a refusal that says only that the change is blocked for now, with a configurable message and the reference of the rule, which the log names (`D-205`).
  Why: the body named Switchyard, its state, the rule, the method and the path, and advised editing both clusters directly, which tells a caller with no more than a token about the infrastructure, the upgrade and a way around the freeze.
- Added after acceptance, approved: `R-LOG-6`, the `azp` and `sid` of a bearer token in the lines about refused and unknown writes, and `R-LOG-7`, the other log lines that hold a value a caller sends, escaped.
- Added in T-170, approved: `R-PRX-54` opens the admin API of SSF that 26.7 adds for the outbox, the subject check and the verification, and keeps its subject marks frozen.

## Versions

Unchanged: `BLUE` 26.6.4, `GREEN` 26.8.2, the extension compiled against 26.6.4, Quarkus 3.40.
The built-in rules cover every supported minor release, 26.6, 26.7 and 26.8, in one set (`D-197`).
The proxy gains `jackson-dataformat-yaml` from the Quarkus BOM, to verify.

## Investigations first

Each is a task of its own that ends with a short note in this plan and, where a result differs from the spec, a proposed spec change:

1. The write endpoints of 26.6.4, 26.7.5 and 26.8.2: every JAX-RS resource method with a method other than `GET`, `HEAD` or `OPTIONS`, under the admin root, admin API v2, the realm root and each realm and admin realm resource provider that Keycloak ships, following the sub-resource locators to full path templates.
   The result is one list per minor release in the proxy's test resources (`R-TST-3`), each line a method, a path template and the expected category, and the exact open list of `R-PRX-54`.
   The generator is a single-file Java program, `.github/scripts/ListWriteEndpoints.java`, run against a checkout of Keycloak's tag; its output is reviewed by hand, since it reads annotations, not compiled classes (`D-201`).
2. `A-70` and the forms of a path: whether Keycloak's Quarkus REST matches paths case-sensitively, honours `X-HTTP-Method-Override` or a similar header, and matches a path with a trailing slash, repeated slashes, matrix parameters and encoded slashes, on each version; the classification then uses the same forms as `ExtensionPaths` (`R-PRX-40`), or more.
3. vertx-http-proxy in Quarkus 3.40: whether an interceptor can answer without sending the request upstream while the client still sends the body, and what happens to the connection over HTTP/1.1 and HTTP/2; and how the interceptor reads a bounded body and still forwards it, as the token forms do (`R-PRX-6`).
4. SSF and SCIM in the end-to-end environment: the client attributes of an SSF stream in 26.7.5 and 26.8.2, to verify `ssf.enabled`, `ssf.stream.delivery.method` and the legacy blob `ssf.stream.config`; and the feature names and flags that enable SCIM on 26.6 and 26.7, where it is experimental and preview, and SSF on 26.7 and 26.8.

## Investigation notes

Investigation 1, the write endpoints (T-170):

- The lists are `switchyard-proxy/src/test/resources/write-endpoints/26.6.txt`, `26.7.txt` and `26.8.txt`, from 26.6.4, 26.7.5 and 26.8.2, each line `open` or `frozen`, a method and a path template: 330, 368 and 372 writes, of which 121, 143 and 146 are open.
- The generator reads the tag's main sources through `git cat-file`, without a checkout, and parses them with javac's tree API, without compiling them.
  It starts at the classes with `@Path` and the realm and admin realm resource providers, and follows locators by their return type, the resource classes they create or that their helper methods return, and four hints for locators that look up a provider: the login protocols, the client registration providers, the OIDC extensions and the identity providers' `callback`.
  It substitutes the IDs of SCIM's resource types for `{resourceType}`, so `Groups` and `Users` are told apart.
  It prints a comment for a locator it cannot follow and for a class with writes that the walk does not reach; the three lists have none.
- Thirty lines, ten per version, were checked by hand against the annotations of the method that `--sources` names, and the provider IDs against the service files that register them.
- The open list of `R-PRX-54`, as it is in the lists, under `/admin/realms/{realm}/`:
  - `POST users` and every write under `users/{user-id}` but `PUT users/profile`;
  - every write under `organizations/{org-id}/members` but `invite-user` and `invite-existing-user`, including `PUT members/{member-id}/membership-type` of 26.8, and `PUT` and `DELETE organizations/{org-id}/groups/{group-id}/members/{userId}`;
  - `DELETE sessions/{session}`, `POST ui-ext/role-mapping-delete/users/{id}`, `DELETE attack-detection/brute-force/users[/{userId}]`, the four cache clears, `POST user-storage/{id}/sync`;
  - `partial-export`, `client-description-converter`, `testSMTPConnection`, `testLDAPConnection`, `ldap-server-capabilities`, `identity-provider/import-config`, and `evaluate` under `clients/{client-uuid}/authz/resource-server/policy` and `permission`, with or without `{type}`;
  - from 26.7, SSF's `ssf/events`, `ssf/events/queued`, `ssf/clients/{clientId}/events`, `events/queued`, `events/emit`, `subjects/check` and `stream/verify`.
- Under `/realms/{realm}/`, the frozen writes are those of `R-PRX-55` and nothing more; account's `resources` appear both as `account/resources/…` and `account/{version}/resources/…`, where `{version}` matches `v` and a digit, which the rules match too.
- The realm and admin realm resource providers that Keycloak ships, for `R-PRE-13`: `device` and `scim` on every version, `authzen` and `ssf` from 26.7; admin `clear-crl-cache`, `clear-keys-cache`, `clear-realm-cache`, `clear-user-cache`, `ldap-server-capabilities`, `testLDAPConnection`, `ui-ext` and `user-storage` on every version, `ssf` from 26.7.
  Each list names them in its header.
- Facts that the later tasks use:
  - SCIM ships on all three versions, with the resource types `Users`, `Groups`, `Schemas`, `ResourceTypes` and `ServiceProviderConfig`; the writes to the last three stay open, as Keycloak refuses them.
  - Admin API v2 is `/admin/api/{realmName}/clients/{version}` in 26.6 and `/admin/api/{realmName}/clients/v2` from 26.7; all of `/admin/api/` is frozen.
  - `POST /` is the welcome page, outside the classified prefixes; `quarkus/` adds only `GET` endpoints.
  - Locators make some odd but real routes, such as `policy/{type}/{type}` and `protocol/openid-connect/registrations/device`; the lists keep them.
- The spec change: the admin API of SSF in 26.7 was not in `R-PRX-54`; it opens as above, and `subjects/add`, `subjects/remove` and `subjects/ignore` stay frozen, since they also mark organizations (user decision).

Investigation 2, the forms of a path (T-171):

- Probed with `curl` against `start-dev` containers of 26.6.4, 26.7.5 and 26.8.2, once with the defaults and once with `http-accept-non-normalized-paths=true`, on `POST /admin/realms/master/clear-realm-cache` and `POST /realms/master/clients-registrations/default`; the three versions answered alike in every case.
- Paths are case-sensitive: `CLEAR-REALM-CACHE`, `/Admin`, `/Realms` and `DEFAULT` answer `404`; `/admin/Realms/…` answers `405` from the admin root's catch-all, which is no write.
- `X-HTTP-Method-Override`, `X-HTTP-Method`, `X-Method-Override`, `?_method=` and `?x-http-method-override=` on a `GET` are ignored, and `HEAD` is no `POST`: all answer `405`; `A-70` holds.
- A trailing slash matches the same endpoint.
- With the defaults, Keycloak's `RejectNonNormalizedPathFilter` answers `400` to repeated slashes, matrix parameters in any segment, percent-encoded unreserved characters such as `%2D`, dot segments, encoded or not, and a backslash.
  This is a security feature, on by default, so that path filters in front of Keycloak do not miss odd forms of a path that no client needs.
- With `http-accept-non-normalized-paths=true`, an option that every supported version has, deprecated, all of these but the backslash match the normalized endpoint: repeated slashes, matrix parameters in any segment, percent-encoded characters, and `.` and `..`, also as `%2e`; a literal backslash still answers `400`.
- An encoded slash, `%2F` or `%2f`, and an encoded backslash, `%5C`, do not split a segment: the path matches nothing and answers `404`.
- So `KeycloakPath` yields the two forms of `ExtensionPaths`, split then decode and decode then split, each with matrix parameters stripped per segment, empty and `.` segments dropped, which covers the trailing slash and repeated slashes, and `..` resolved; it compares case-sensitively.
  The decode-then-split form also splits on `%2F`, which Keycloak does not, so by `R-PRX-58` it can only make a write frozen or unknown, never open; a malformed percent-encoding stays an error, as in `ExtensionPaths`.
  The proxy classifies every form, whether or not the operator sets the option (`R-PRX-58`); no spec change.

Investigation 3, the refusal from the interceptor (T-172):

- A spike in the proxy's tests ran vertx-http-proxy 4.5.35, the version of Quarkus 3.40, in front of a stub upstream, with HTTP/1.1 keep-alive and HTTP/2 over cleartext with prior knowledge, and a pool of one connection, so the next request shows whether the connection survived.
- An interceptor answers without sending upstream when `handleProxyRequest` returns `context.request().release().response()` with the status, headers and body set, without calling `sendRequest`; `release()` resumes the paused request body, which Vert.x then reads and discards.
  The interceptors' `handleProxyResponse` still runs for that response, so the response step sees refusals too.
- A refused `POST` of 8 MiB, with `Content-Length` or chunked, and one whose client sent only its first 64 KiB before the answer and the rest after it, all got the refusal, the stub saw no request, the client saw no error, and the next request used the same connection, on both protocols.
- A body read in the interceptor up to a limit of 1 MiB and set back with `setBody` reaches the upstream whole, with `Content-Length` or chunked, on both protocols; a body over the limit is refused once the limit is passed, without waiting for the rest, with the same result as above.
- So `WriteGate` answers as `D-204` says, and `ScimMembersPatch` reads its body this way; the risk that a refusal closes a connection does not hold; no spec change.
  The spike is removed; `WriteGateTest` covers the reused connection after a refused body on both protocols.

Investigation 4, SSF and SCIM in the environment (T-173):

- From the sources of 26.6.4, 26.7.5 and 26.8.2, and against `start-dev` containers of each with the flags below.
- The flags: SCIM is the feature `scim-api`, experimental in 26.6, preview in 26.7 and on by default in 26.8, so the images of 26.6 and 26.7 build with `--features=scim-api`; SSF is the feature `ssf`, experimental in 26.7 and 26.8, absent in 26.6.
- SCIM answers only in a realm with `scimApiEnabled: true`, a field of the realm's representation on all three versions, and `404` elsewhere; it adds no client scope, listener or task to other realms, so enabling the feature on the shared environment is harmless.
  From 26.7, SCIM also requires the token's audience to be the realm's SCIM base, `<frontend URL>/realms/{realm}/scim/v2`, so the client that `FreezeIT` uses carries an audience mapper for the proxy's public URL; a `PATCH` of `members` on a group then works on all three versions.
- SSF in 26.7.5 and 26.8.2 is on for a realm whose attribute `ssf.transmitterEnabled` is `true`; a receiver is a client with the attribute `ssf.enabled` set to `true`.
  A stream that a receiver created by poll through SSF's API stored `ssf.stream.id` and `ssf.stream.delivery.method` with `urn:ietf:rfc:8936` on the receiver client, among other `ssf.stream.*` attributes; Keycloak also accepts `https://schemas.openid.net/secevent/risc/delivery-method/poll` as a poll method.
- The legacy blob is `ssf.streamConfig`, not `ssf.stream.config`; every 26.7 and 26.8 release writes the split attributes, so no supported version writes the blob, and the reader ignores it.
- `searchClientsByAttributes` throws for an attribute that is not searchable: Keycloak makes `ssf.enabled` and `ssf.stream.id` searchable only while SSF is on, and `ssf.stream.delivery.method` never.
  So `DatabaseFactsReader` reads the poll receivers with a JPA query on the realm and client attribute tables by the names as strings, without the feature, which also compiles against 26.6.
- With SSF on, Keycloak adds the client scopes `ssf.read` and `ssf.manage` as optional default scopes to every realm it creates, before its transmitter is enabled; on `GREEN` alone this would make the realms that the tests create differ between the clusters, so the shared environment does not enable SSF.
  `PreflightIT` needs no SSF: it sets the realm attribute and a receiver client's attributes through the admin API in a realm of its own, and removes it at its end.
- Plan changes: `DatabaseFactsReader`'s query, the shared environment's flags and `PreflightIT`'s SSF case, below; no spec change.

## switchyard-common

- `NodeReport.Facts` keeps its shape; the extension adds the SPIs `realm-restapi-extension` and `admin-realm-restapi-extension` to `providers`, which are reported but not wrapped (`R-PRE-13`).
- `DatabaseFacts.Reason` gains `position` and `stepType` for a delayed step (`R-PRE-10`); `DatabaseFacts.Realm` gains `ssfPollClients`, the client IDs of the receivers whose stream delivers by poll (`R-PRE-14`).
  The proxy and the extension always run the same release (`R-PRE-2`), so the fields are required.
- `LogValues.quote(value, maxLength)` cuts a value and writes it as a JSON string, escaping `"`, `\` and every character outside printable ASCII as `\uXXXX`, without a library, so the proxy and the extension escape alike (`R-LOG-6`, `R-LOG-7`, `D-203`).

## switchyard-spi

- `NodeReporter` reports the provider IDs of the two resource SPIs and leaves them out of the bypassed wrappers.
- `DatabaseFactsReader` reports a delayed step's position in `getSteps()`, which Keycloak orders by priority, and its `getProviderId()` as the type, unchanged in 26.6.4 and 26.8.2.
- `ApplyResource` names the endpoint instead of the path in its line about a failed authentication, and quotes the address with `LogValues` (`R-LOG-7`).
- `DatabaseFactsReader` reads the SSF poll receivers per realm with a JPA query: the enabled clients with `ssf.enabled` set to `true` and `ssf.stream.delivery.method` set to either poll URI, in realms whose `ssf.transmitterEnabled` is `true`, by the attribute names as strings, since the extension compiles against 26.6, which has no SSF, and `searchClientsByAttributes` refuses attributes that are not searchable (investigation 4).

## switchyard-proxy

### Options

- `switchyard.rules-file`, optional, the path of the operator's rules file (`R-CFG-12`).
- `switchyard.freeze.message`, the message of a refusal, with the default of `R-CFG-14`; blank is invalid and fails the start.

### Paths

- `ExtensionPaths` becomes `KeycloakPath`: it yields the normalized segments of each form of a raw path, and `ExtensionPaths.matches` uses it; the forms follow investigation 2 (`R-PRX-58`).

### Rules

- `WriteRules` parses the rules file and the built-in rules, which are a resource of the proxy, `builtin-rules.yaml`, in the same format, so one parser and one validation serve both, and the release ZIP ships the same file as the reference for the built-in rules (`D-193`).
- The format:

  ```yaml
  responses:
    scim-refusal:
      status: 409
      mediaType: application/scim+json
      body: '{"schemas":["urn:ietf:params:scim:api:messages:2.0:Error"],"status":"409","detail":"This change is paused; try again later (reference {reference})"}'
  rules:
    - path: /realms/{realm}/my-extension/**
      methods: [POST, PUT]
      category: open
    - path: /admin/realms/{realm}/my-admin-extension/**
      category: frozen
      response: scim-refusal
  ```

  A rule's name in logs, refusals and the reload's diff is its path and methods, such as `POST,PUT /realms/{realm}/my-extension/**`; two rules with the same name are an error.
  A frozen rule sets `response`, or any of `status`, `message`, `mediaType` and `body`, not both; `mediaType` and `body` come together.
- The parser rejects anchors and aliases, a file over 1 MiB, unknown fields, an unknown category or method, a status outside `400` … `599`, and a pattern with `**` anywhere but at its end (`D-194`).
- A compiled rule matches the segments of a form one by one, `{name}` any one segment, a trailing `**` any rest, including none; the first matching rule in order decides, the operator's before the built-in ones (`D-195`).
- The built-in rules carry two more fields that the operator's file does not accept: `code`, `UMA_FREEZE` for the writes of `D-185`, otherwise `STRUCTURAL_FREEZE`, and `errorStyle: oauth` for dynamic client registration, the protection API and SSF (`R-PRX-59`); SSF's stream management sets `status: 403` (`R-PRX-56`).
- `ScimMembersPatch` decides the SCIM exception of `R-PRX-55`: a `PATCH` of `/realms/{realm}/scim/v2/Groups/{id}` is open when its JSON body parses and every operation's `path` is `members`, optionally after `urn:ietf:params:scim:schemas:core:2.0:Group:` and followed by `[` or `.`, ignoring case, or an operation has no `path` and a value object whose only key is `members` in any case; the body is read up to 1 MiB, and a larger, compressed or unparsable body is frozen (`D-198`).

### Classification and refusal

- `WriteGate` classifies in the public proxy's interceptor, before the cutover's admission and the hold, so a refused write takes no admission and waits for no batch (`D-193`); it runs only for writes under `/admin/` and `/realms/{realm}/`.
- A write is frozen when any form is frozen, unknown when any form is unknown and none is frozen, and open otherwise (`R-PRX-58`); the unknown key is the method and the path up to and including the provider segment, `POST /admin/realms/{realm}/my-extension/…`, or the first segment after `/admin/` outside a realm.
- While the desired capture state is `RECORDING`, `WriteGate` answers a frozen or unknown write from the interceptor without sending it upstream (investigation 3, `D-204`), with the rule's response or the JSON body of `R-PRX-59`:

  ```json
  {"errorMessage":"This change is paused while Keycloak is being upgraded; try again later or contact your administrator (reference 3f9a2c1d7e04)"}
  ```

  With `errorStyle: oauth`, the body is `{"error":"temporarily_unavailable","error_description":"…"}` with the same message.
  The code, the rule and the reason stay in the proxy: in the log line (`R-LOG-5`, `R-LOG-8`), in the line at `DEBUG` of each refusal (`R-LOG-8`), and in the counts of `WriteStats` (`R-STA-18`).
  The reference is the first 32 bits of an HMAC-SHA256 over the rule's name or the unknown key, keyed with 32 bytes from a `SecureRandom` at each start, so a caller cannot test which rule a reference stands for, and a reference changes when the proxy restarts; a rule with its own body gets the reference where the body names `{reference}`, as plain text, and its log lines carry it as well.
- Every refusal carries `Cache-Control: no-store` (`R-PRX-59`); HTTP's caching rules already keep a `409` to a write from being stored, and the header also covers a cache that ignores them and a rule's own status.
- A refusal with an `Origin` header carries `Access-Control-Allow-Origin` with that origin and `Vary: Origin`, and no credentials header (`R-PRX-60`).
- The capture state is read once per request, from `StateStore.current()`; a write admitted just before Switchyard wakes is forwarded, as a change made a moment before the capture change.

### Counts and logs

- `WriteStats` counts the refused writes per code since Switchyard last woke, reset by the capture change to `RECORDING`, and the unknown writes per key since the proxy started, in memory (`D-200`).
  It keeps at most 1,000 keys; a new key beyond them is counted under `other` and logged once (`R-LOG-4`, `D-196`).
- The throttled line about a refused write names the reference of its rule or key; each refusal also logs at `DEBUG` with its reference, method, path quoted with `LogValues` and the caller of `BearerCaller` (`R-LOG-8`).
- An unknown write while Switchyard sleeps is counted and warned about when the response's status is known and is not `404` or `405`, in the interceptor's response step (`R-LOG-4`).
- `RateLimitedLog` gains a count of the suppressed lines per key, so a line says how many writes it stands for (`R-LOG-4`, `R-LOG-5`), and `reset()`, which a valid reload calls (`R-CFG-13`).
  The line about a refused batch quotes the `Switchyard-Version` header with `LogValues` (`R-LOG-7`).
  A refused write logs at `INFO` and an unknown write at `WARN`, since only the unknown write asks the operator to act (`D-197`).
- `BearerCaller` reads `azp` and `sid` from the payload of a bearer JWT with the token decoding of `RequestHold`, reads at most 16 KiB of the header, cuts each value to 64 characters, and yields nothing for a token that is not a JWT of three parts or does not decode; `WriteGate` adds them to its log line as `caller={"azp":"…","sid":"…","verified":false}`, each value written with `LogValues.quote`, so newlines, terminal escape sequences and bidirectional controls such as U+202E appear as `\uXXXX` (`R-LOG-6`, `D-203`).

### Reload

- `POST /q/switchyard/rules/reload` on the management interface, authenticated as every Switchyard path is, runs blocking: it reads and validates the file, swaps the rules atomically, logs at `INFO` the rules added, removed and changed by name, resets the throttling, records a timeline entry when the hash changed, and answers `200` with the hash and the diff.
- An invalid file answers `400` with the code `RULES_INVALID`, the rule and the error, and the old rules stay; without the option the call answers `409` with `RULES_FILE_NOT_SET` (`D-202`).

### Timeline and state file

- `Timeline.Kind` gains `RULES`, `START` and `STOP`; `Entry` gains `rulesHash`, `version` and `lastStopGraceful`, and a `CAPTURE` entry to `RECORDING` holds `rulesHash` (`R-STA-21`, `R-STA-22`).
- The state file gains `running`, written `true` at start and `false` at a graceful stop, so the next start knows whether the last stop was graceful; it stays format version 2, since the reader ignores unknown fields (`D-199`).
- `START` and `STOP` are recorded only while the desired capture state is `RECORDING` or a drain is open; `STOP` holds each cluster's counters and is written in the shutdown observer before `ShutdownReport` discards the queue.
- At start, the proxy logs the rules file's path and hash at `INFO`.

### Status and preflight

- The status JSON gains `writes`: the refused counts per code with the time since which they count, the unknown keys with their counts, and `rules` with the path, the SHA-256 hash, the load time and the operator's rules (`R-STA-18`).
- The status page shows the numbers of refused and unknown writes, and for the workflow warning the numbers of workflows and realms per cluster, and points to the status JSON (`R-STA-19`, `R-STA-20`).
- New preflight codes, all `WARN`: `UNKNOWN_WRITES` from `WriteStats` (`R-PRE-12`); `CUSTOM_ENDPOINT` for a reported resource provider ID that is not in the list that Keycloak ships and that no operator's rule names as its provider segment (`R-PRE-13`); `SSF_POLL_STREAM` per realm and receiver (`R-PRE-14`).
  The list that Keycloak ships comes from investigation 1 and includes Switchyard's own `switchyard`; the existing check of `KNOWN_PROVIDERS` leaves the two resource SPIs out.
- `WORKFLOW_ACROSS_SWITCH` names the step's position, type and `after`, or `schedule.after`, and its next step follows `R-PRE-11`; `USER_MANAGED_ACCESS` gets the next step of `R-PRE-15`.

## switchyard-e2e

- The shared environment starts the proxy with an empty rules file, `rules: []`, copied into its container; `FreezeIT` copies another file in and calls the reload, and copies the empty one back and reloads at its end.
- The shared environment builds the images of 26.6 and 26.7 with `--features=scim-api`, and enables SSF on none, since SSF adds client scopes to every new realm (investigation 4); `PreflightIT` covers the SSF warning with the attributes of a poll stream set through the admin API in a realm of its own.
- `SandboxMain` writes `dev/.generated/rules/switchyard-rules.yaml` from a commented example when it is missing, mounts the directory read-only and sets the option (`R-SBX-22`).

## Scripts

- `dev/reload-rules.sh` calls `POST $MANAGEMENT_URL/q/switchyard/rules/reload` through `dev/lib.sh`'s `request`, which prints the request and the answer (`R-SBX-19`, `R-SBX-23`).

## Documentation

- The operations guide: the freeze as the proxy enforces it, the unknown writes and the rules file, the reload, the urgent edit on both clusters, the SCIM membership exception, the adapters' registration and SSF's outbox (`R-DOC-39`).
- The reference: the codes, `switchyard.rules-file`, the YAML format, the reload, a link to `builtin-rules.yaml`, which the release ZIP ships at its root (`zip.xml`), and the timeline's new entries (`R-DOC-40`).
- The architecture guide and the threat model (`R-DOC-41`), whose new `TM-22` covers what a refusal tells a caller, that changes are paused, and whose `TM-13` names the unverified `azp` and `sid` in the proxy's log (`R-LOG-6`); the known limitations get `L-35` and `L-36`, and `L-26` and `L-27` narrow as the spec says.
- The sandbox guide: the rules file and the script (`R-SBX-23`).

## Decisions

- `D-193` The proxy classifies writes in its public interceptor before the admission, with the built-in rules as a YAML resource in the format of the operator's file, so the validation, the tests and the operator read one format, and the release ZIP ships the file as the reference; rules in Java code were rejected, since the operator would then need a second rendering of them.
- `D-194` The rules file is parsed with `jackson-dataformat-yaml`, with anchors and aliases rejected and a size limit of 1 MiB, because named responses replace them (`R-CFG-12`) and aliases allow a file that expands without bound; SmallRye Config's YAML was rejected, since the rules are a list of objects, not configuration properties.
- `D-195` Rules match by segments in order, first match wins, with no regular expressions; a regular expression per rule was rejected, since an operator's pattern could then match more than it looks like, or take long to match.
  Revisit if the rules grow past a few hundred and the linear scan shows in the proxy's latency.
- `D-196` The unknown keys are capped at 1,000, and a new key beyond them is counted under `other`; evicting old keys was rejected, since the preflight check would forget a key the operator has not covered yet.
- `D-197` One built-in rule set serves every supported minor release, and a refused write logs at `INFO`, an unknown one at `WARN`; rules per Keycloak version were rejected, since the proxy serves two versions at once and an endpoint frozen on one is frozen on both.
- `D-198` The SCIM membership exception reads at most 1 MiB, a fixed limit with no option (`D-79`), since membership patches of identity providers stay far below it; a larger body is frozen, which fails safe.
- `D-199` Whether the last stop was graceful is a field of the state file, set at start and cleared at a graceful stop, within format version 2.
- `D-200` The refusal and unknown counts live in memory and start again with the proxy; persisting them was rejected, since a restart while Switchyard records already records a `START` entry, and the counts only guide the operator.
- `D-201` The lists of write endpoints per version come from a generator over Keycloak's sources, reviewed by hand, and are checked in as test resources; listing the routes of a running Keycloak was rejected, since Quarkus REST does not list sub-resource locators' paths.
- `D-202` The reload answers `RULES_INVALID` and `RULES_FILE_NOT_SET` as codes of their own, so a script can tell a bad file from a missing option (`D-175`).
- `D-203` The caller's unverified claims are logged as a JSON object with every character outside printable ASCII escaped, not filtered by an allow-list of characters: escaping keeps the value an administrator searches for, such as a client ID that is a URL, while no byte of it can break the line, and tools can parse it; replacing or dropping characters was rejected, since the logged value would then match no client.
- `D-204` `WriteGate` refuses from `handleProxyRequest` by returning `request.release().response()` with the refusal set, without `sendRequest` and without `Connection: close`, so Vert.x discards the rest of the body and the connection stays open on HTTP/1.1 and HTTP/2 (investigation 3); a body that a rule reads is read up to its limit and set back with `setBody`, and refused once over it.
  Why: the refusal stays in the interceptor where the classification is (`D-193`), and a client such as the admin console keeps its connection.
  Rejected: a Vert.x Web handler before the proxy, which would need its own body handling and duplicate the interceptor's state; closing the connection after a refusal, which costs the client a new connection and TLS handshake for no gain; a reset of the HTTP/2 stream, which a client reports as a network error instead of the refusal.
  Revisit: when Quarkus moves to Vert.x 5 and vertx-http-proxy 5, whose interceptor API changes.
- `D-205` A refusal's body holds only a configurable message and the reference of the rule or the unknown key, in Keycloak's `errorMessage` or OAuth 2.0's `temporarily_unavailable` (`R-PRX-59`, `R-CFG-14`, `R-LOG-8`), and the operator finds the rule through the reference in the log, and the exact request in the line at `DEBUG`.
  Why: the caller learns only that a change is blocked for now, while the administrator still finds the rule and, with `DEBUG`, the caller; a reference per rule needs no store of refusals, since the throttled line of the rule names it in each interval.
  Rejected: the code, the rule and the next step in the body, which showed the infrastructure and a way around the freeze; a line per refusal at `INFO`, which a caller could use to flood the log; a random reference per refusal with a store of the recent refusals and an authenticated lookup, which is more than the first operators need; the reference as the trace ID, which exists only while tracing is on; a response header with the reference, which a console does not show.
  Revisit: when operators need to find a single refusal without turning on `DEBUG`; when the status `409` is refined.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-PRX-53`, `R-PRX-58`, `A-68`, `A-70` | `KeycloakPathTest` (forms; the former `ExtensionPathsTest`), `WriteGateTest` (proxy, unit: classification order, any form frozen, reads never classified), `PublicBlockIT` |
| `R-PRX-54`, `R-PRX-55`, `R-TST-3` | `BuiltInRulesTest` (each line of the lists per version classified as expected, none unknown), `ScimMembersPatchTest` |
| `R-PRX-56`, `R-PRX-57`, `R-PRX-59`, `R-PRX-60`, `R-CFG-14`, `R-LOG-8`, `A-69` | `WriteGateTest` (status, codes, both body styles with the configured or the rule's message and the reference, nothing else in the body, `Cache-Control: no-store`, the same reference for the same rule and another for another rule, the reference in the log line, the line at `DEBUG` per refusal, CORS, no upstream contacted, the connection reused after a refused body on HTTP/1.1 and HTTP/2, forwarded while asleep) |
| `R-CFG-12`, `R-CFG-13` | `WriteRulesTest` (format, validation errors, named responses, anchors refused), `RulesReloadTest` (proxy, Quarkus test: `200`, `400`, `409`, `401`, the `INFO` diff, the throttling reset, a failed start), `ReferencePageTest` |
| `R-LOG-4` … `R-LOG-7` | `RateLimitedLogTest`, `WriteGateTest` (no warning after `404` or `405`, the key cap, the caller in the line), `BearerCallerTest` (JWT, JWE, opaque, malformed, an oversized header), `LogValuesTest` (common: long values, newlines, escape sequences, U+202E, quotes and backslashes), `ApplyIT` (the failed authentication names the endpoint, not a path with an encoded line break), `ManagementLogTest` (the version header quoted) |
| `R-STA-18`, `R-STA-19`, `R-STA-20` | `StatusTest`, `StatusPageTest` |
| `R-STA-21`, `R-STA-22` | `StateFileTest`, `FileStateStoreTest` (new kinds, `running`), `RulesReloadTest` (hash entry), `LifecycleTest` (start and stop entries only while recording or draining) |
| `R-PRE-10` … `R-PRE-15` | `PreflightTest` (each warning and next step), `PreflightIT` (the workflow fields, the providers and an SSF poll receiver from real nodes) |
| `R-SBX-22`, `R-SBX-23` | `SandboxIT` (the file written once and kept, the reload script answers) |
| `R-TST-2` | `FreezeIT` (shared environment: refused writes reach neither cluster, the body holds the message and the reference of the rule that the log names, open writes and the SCIM members `PATCH` pass and replicate, an operator's rule, all forwarded while asleep) |
| `R-DOC-39` … `R-DOC-41`, `CA-23` | review, markdownlint, lychee, CheckIds |

The extended tests run at the end.

## Risks

- A built-in rule that freezes an endpoint that clients use during normal operation breaks them for the whole window; the lists of investigation 1 and the review of each open and frozen entry are the guard, and an operator's rule opens one in an emergency.
- The generator reads annotations, so it can miss an endpoint whose path is built at runtime; such an endpoint shows up as unknown, which fails closed while recording and warns while asleep.
- Accepted, with no special handling: a proxy of an earlier release that reads a state file with the new timeline kinds fails to start, since Milestone 2 guarantees no compatibility between releases.
- `FreezeIT` changes the proxy's rules on the shared environment; it restores the empty file in a `finally` block, and the other tests rely on the built-in rules only.
