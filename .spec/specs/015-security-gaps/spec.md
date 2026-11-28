# 015 Security gaps

Status: accepted; frozen.

The requirements now live in the [configuration](../../capabilities/configuration.md), [user docs](../../capabilities/docs.md), [preflight and hardening](../../capabilities/preflight-and-hardening.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md), [state and status](../../capabilities/state-and-status.md) and [write freeze](../../capabilities/write-freeze.md) capabilities; this spec is history, with the review's decisions.

## Goal

While Switchyard records, an edit that it does not replicate can no longer reach one cluster only through the proxy.
Today the freeze on structural edits (`C-14`) is an instruction to administrators: a client disabled, a secret rotated or a role removed on one cluster holds there only, so after a switch a revoked client or permission works again (`L-27`).
User-managed access (UMA) is worse, because resource servers change it through the protection API as part of normal use, so no administrator can keep a freeze on it by hand (`L-26`).
This milestone, 2f, makes the proxy enforce both freezes, fails closed on endpoints it does not know while recording and tells the operator about them while asleep, and makes the preflight warning about workflows (`L-28`) specific enough to act on.

Personas: the [administrator](../../personas.md#administrator-new-to-switchyard), who sees a refused edit in the admin console; the [on-call SRE](../../personas.md#on-call-sre), who reads the refusals and warnings, adds rules and makes an urgent edit; the [security reviewer](../../personas.md#security-reviewer), who checks what the proxy refuses and what an operator opened; the [application owner](../../personas.md#application-owner), whose resource server gets refusals for UMA writes; and the [team with custom extensions](../../personas.md#team-with-custom-extensions), whose endpoints the proxy does not know.

## Scope

In scope:

- The proxy classifies each write to the admin REST API and to the realms' endpoints as open, frozen or unknown, and refuses frozen and unknown writes while Switchyard records.
- Dynamic client registration and the UMA writes of `D-185` as frozen writes.
- A rules file in which an operator adds or overrides rules, reloadable without a restart.
- In the sandbox, an editable rules file mounted into the proxy and a script that reloads it.
- A throttled warning for unknown writes while Switchyard sleeps, and a preflight warning about them before it wakes.
- Timeline entries for a changed rules file, and for each start and graceful stop of the proxy while Switchyard records or a drain is open.
- The preflight warning about workflows: which step or setting, and advice that does not suggest disabling as a remedy.
- SSF's transmitter endpoints and the adapters' node registration, sorted into open and frozen writes.
- The SCIM API, enabled by default since Keycloak 26.8, sorted into open writes for users and frozen writes for groups.
- Preflight warnings about custom resource providers that no rule covers, about SSF streams that deliver by poll, and a next step for user-managed access that fits the enforced freeze.
- Organization invitations, which Keycloak stores in a table of their own since 26.5 and Switchyard does not replicate, as frozen writes.
- The operations guide, the reference, the architecture guide, the threat model, the known limitations and the roadmap.

Out of scope:

- Replicating structural edits (`D-105`), UMA (`D-124`), organization invitations or the state of workflows; the roadmap keeps them as ideas.
- Admin traffic that bypasses the proxy, against `C-14`, and realm imports at startup (`L-27`).
- Refusing requests that read, including `POST` requests that change nothing; they stay open.

## Terms

- **Write**: a request with a method other than `GET`, `HEAD` or `OPTIONS`.
- **Open write**: a write the proxy always forwards, such as a change to user data, which Switchyard replicates, or a `POST` that changes nothing, such as a partial export.
- **Frozen write**: a write the proxy refuses while Switchyard records, because it changes data that Switchyard does not replicate.
- **Unknown write**: a write to an endpoint that neither the built-in rules nor the operator's rules classify, such as a custom extension's endpoint, or one that a Keycloak version adds or that the built-in rules miss.
- **Provider segment**: the path segment after the realm under which Keycloak mounts an endpoint, built-in or from a custom provider, as `users` in `/admin/realms/{realm}/users/…` or `my-extension` in `/realms/{realm}/my-extension/…`.
- **Recording**: the proxy's desired capture state is `RECORDING` (`R-PRX-28`, `R-CAP-7`); **sleeping** is any other.

## Requirements

### Classifying writes (proxy)

- **R-PRX-53** THE proxy SHALL classify each write on its public listener whose path is under `/admin/` or under `/realms/{realm}/` as open, frozen or unknown, from the operator's rules (`R-CFG-12`) first and the built-in rules second, the first matching rule deciding; THE proxy SHALL forward every request that is not a write, also to an unknown endpoint, without a warning, as HTTP defines these methods as safe.
- **R-PRX-54** THE built-in rules SHALL make these writes open, under `/admin/realms/{realm}/`:
  - user data, which Switchyard replicates: `users` to create a user, and every write under `users/{user}`, except `users/profile`, which is the realm's user profile configuration; `organizations/{org}/members` and every write under it, except `invite-user` and `invite-existing-user`; `organizations/{org}/groups/{group}/members/{user}`; `sessions/{session}`; and `ui-ext/role-mapping-delete/users/{user}`;
  - state that each cluster keeps for itself: `attack-detection/brute-force/users` and every write under it, the cache clears `clear-realm-cache`, `clear-user-cache`, `clear-keys-cache` and `clear-crl-cache`, and in the outbox of SSF the deletion of events, `ssf/events`, `ssf/events/queued`, `ssf/clients/{client}/events` and `ssf/clients/{client}/events/queued`, and the events that a trusted emitter sends, `ssf/clients/{client}/events/emit`;
  - the user sync of a user federation, `user-storage/{id}/sync`, which `C-14` allows on the cluster that serves; the sync of a mapper, which can import groups, stays frozen;
  - writes that change nothing, such as `partial-export`, `client-description-converter`, `testSMTPConnection`, `testLDAPConnection`, `ldap-server-capabilities`, `identity-provider/import-config`, the evaluation of authorization policies, and SSF's `ssf/clients/{client}/subjects/check` and `ssf/clients/{client}/stream/verify`, which sends a verification SET as the receiver's `verify` does;

  and under `/realms/{realm}/` the writes to Keycloak's own endpoints, such as those under `protocol`, `login-actions`, `broker` and `account`, except those that `R-PRX-55` freezes;
  among them `clients-managements/register-node` and `unregister-node`, with which adapters register their nodes for the push of revocations, and under `ssf/transmitter/` the poll of a stream, `receivers/{client}/streams/{stream}/poll`, which acknowledges the security event tokens (SETs) it delivered, `subjects/add` and `subjects/remove`, which store the subject on the user, and `verify`.
  The plan settles the exact list against each supported Keycloak version; the admin API of SSF's subjects, `subjects/add`, `subjects/remove` and `subjects/ignore`, stays frozen, since it also marks organizations.
- **R-PRX-55** THE built-in rules SHALL make these writes frozen:
  - every other write under `/admin/` to an endpoint that Keycloak itself provides, including admin API v2 under `/admin/api/`, realm creation and deletion, the realm-wide sign-out of all sessions, which changes the realm's not-before time (`C-14`), and the organization invitations, which Switchyard does not replicate (`L-35`);
  - dynamic client registration, every write under `/realms/{realm}/clients-registrations/`, while reads stay open, since a read only signs the registration access token again;
  - the UMA writes of `D-185`: under `/realms/{realm}/authz/protection/` the paths `resource_set`, `permission/ticket` and `uma-policy` with every path under them, and every write under `/realms/{realm}/account/resources/`; `POST /realms/{realm}/authz/protection/permission` stays open, because it stores nothing;
  - the stream management of the Shared Signals Framework (SSF), every write under `/realms/{realm}/ssf/transmitter/streams`, including its status, because Keycloak keeps a stream in the receiver's client attributes;
  - the SCIM API's groups, every write under `/realms/{realm}/scim/v2/Groups`, because a group is structural, except a `PATCH` of `Groups/{id}` whose operations all change only the group's members, which Switchyard replicates with the users; the proxy reads the body of such a `PATCH` up to a bounded size and forwards it when each operation's path names `members`, also with the group schema's URN before it and a filter or sub-attribute after it, in any case, or when an operation without a path has a value with no key but `members`, and freezes it otherwise, also when the body is larger, compressed or not JSON; its users and its searches, `POST …/.search`, stay open.
- **R-PRX-56** WHILE Switchyard is recording, WHEN a write is frozen, THE proxy SHALL refuse it without contacting any upstream, with `409`, `403` for SSF's stream management, or the status that a matching operator's rule sets, and the code `STRUCTURAL_FREEZE`, or `UMA_FREEZE` for the writes of `D-185`; WHILE Switchyard sleeps, THE proxy SHALL forward frozen writes.
- **R-PRX-57** WHILE Switchyard is recording, WHEN a write is unknown, THE proxy SHALL refuse it as `R-PRX-56` does, with `409` and the code `UNKNOWN_WRITE`; WHILE Switchyard sleeps, THE proxy SHALL forward it, count it and warn about it (`R-LOG-4`), so the operator can add a rule before waking Switchyard.
- **R-PRX-58** THE proxy SHALL classify the path in every form that Keycloak resolves, as `R-PRX-40` does for the extension's paths, and SHALL treat a write as frozen when any of its forms is frozen, and as unknown when any is unknown and none is frozen, so an encoding cannot turn a write into an open one.
- **R-PRX-59** THE body of a refusal, unless a rule sets its own body (`R-CFG-12`), SHALL say only that the change is blocked for now: `{"errorMessage":"…"}`, as Keycloak's admin API answers an error, and `{"error":"temporarily_unavailable","error_description":"…"}` for the OAuth-style endpoints, dynamic client registration, the protection API and SSF; the message SHALL be the rule's message or else the configured one (`R-CFG-14`), followed by the reference of the rule or the unknown key (`R-LOG-8`); the body SHALL not name Switchyard, the capture state, the code, the rule, the method or the path, which an operator finds in the log through the reference (`R-LOG-8`); every refusal, also one with a rule's own body, SHALL carry `Cache-Control: no-store`, so no cache along the way keeps a refusal or its reference.
- **R-PRX-60** WHEN a refused request carries an `Origin` header, THE proxy SHALL answer with `Access-Control-Allow-Origin` set to that origin and `Vary: Origin`, so a browser client on another origin can read the refusal instead of seeing a network error; the refusal holds nothing secret, and preflight requests reach Keycloak, since `OPTIONS` is not a write.

### Operator's rules (proxy)

- **R-CFG-12** WHERE the operator sets the option of the rules file, THE proxy SHALL read from that YAML file a list of rules, each with a path pattern, optional methods, defaulting to all writes, a category, open or frozen, and for a frozen rule an optional status between `400` and `599`, an optional message, which then replaces the configured message of a refusal (`R-CFG-14`), and an optional media type and body, which the proxy then sends instead of the body of `R-PRX-59`, so a client gets a refusal in its own format, with each `{reference}` in the body replaced by the reference of `R-LOG-8`.
  The file SHALL also hold named responses, each with these fields, which a frozen rule names instead of setting them itself, so several rules share one response; a rule SHALL set either a response's name or its own fields, not both.
  A path pattern matches the normalized path, with `{name}` for one segment and `**` at its end for any rest.
- **R-CFG-13** WHEN the proxy starts with a rules file that does not parse or holds an invalid rule, such as a rule that names an unknown response or sets both a name and its own fields, THE proxy SHALL not start and SHALL name the rule and the error; WHEN the operator calls the authenticated reload of the management interface, THE proxy SHALL read the file again and use it only if it is valid, otherwise keep the rules it has and answer `400` with the rule and the error.
  WHEN the proxy uses a reloaded rules file, THE proxy SHALL log an `INFO` line that names the rules added, removed or changed.
  WHEN the proxy uses a reloaded rules file, THE proxy SHALL reset the throttling of the warnings about unknown writes (`R-LOG-4`), so the next unknown write of each key is logged at once and the operator sees whether the new rules cover it; the counts of `R-STA-18` are not reset.
- **R-CFG-14** THE proxy SHALL take the message of a refusal from the option `switchyard.freeze.message`, defaulting to "This change is paused while Keycloak is being upgraded; try again later or contact your administrator.", so an operator can name a contact or a time.

### Logging and status (proxy)

- **R-LOG-4** THE proxy SHALL count and log unknown writes under the key of their method and provider segment, such as `POST /admin/realms/{realm}/my-extension/…`, not under the full path, so path parameters do not multiply the warnings; it SHALL log a key at most once per interval (`D-178`), with the number of writes since the last line, SHALL warn about a forwarded write only when the cluster did not answer `404` or `405`, so a path that matches no endpoint does not warn, and SHALL keep at most a bounded number of keys, logging one line when it drops one.
- **R-LOG-5** THE proxy SHALL log each refused write at most once per rule or key and interval, with the number of refusals since the last line.
- **R-LOG-8** THE proxy SHALL derive a reference of 8 lowercase hexadecimal digits from the rule's name or the unknown write's key, keyed with a secret that it draws at each start, append it to the refusal's message in parentheses, such as `(reference 3f9a2c1d)`, and name it in each line of `R-LOG-5`, so a caller can quote it to an administrator, who finds the rule in the log, without the caller learning which rule refused the write; THE proxy SHALL also log each refusal at `DEBUG` with its reference, method, path and the caller of `R-LOG-6`, so an operator who needs the exact request turns that level on while investigating.
- **R-LOG-6** WHEN a refused write (`R-LOG-5`) or a forwarded unknown write (`R-LOG-4`) that the proxy logs carries an `Authorization: Bearer` header with a JWT of three parts, THE proxy SHALL add the `azp` and `sid` claims of its payload to the line, marked as unverified, without verifying the signature, as the hold reads tokens (`R-PRX-20`), each value cut to a bounded length, as one JSON object whose strings escape quotes, backslashes, control characters and every character outside ASCII, so a crafted value can neither forge a log line nor reorder the text a terminal shows, and SHALL log neither the token nor any other claim; the line names the caller of the write that it logs, and the writes it counts since the last line may come from other callers.
- **R-LOG-7** THE extension's line about a request that failed authentication (`R-LOG-2`) SHALL name the endpoint, `apply`, `capture` or `preflight`, not the request's path, which a caller can fill with any decoded character, and SHALL log the caller's address escaped as in `R-LOG-6`, since Keycloak can take it from a `Forwarded` header; THE proxy SHALL log the extension's version in the line about a refused batch, its `Switchyard-Version` header (`R-STA-9`), escaped the same way.
- **R-STA-18** THE status JSON SHALL show the number of refused writes per code since Switchyard last woke, the keys of the unknown writes with their counts since the proxy started, and the operator's rules in effect, with the file's path, its SHA-256 hash and the time it was loaded.
- **R-STA-21** WHEN the proxy starts with a rules file or uses a reloaded one, and the file's SHA-256 hash differs from the last one in the timeline (`R-STA-16`), THE proxy SHALL record an entry in the timeline with the hash, so the timeline shows which rules applied during an upgrade; WHEN Switchyard starts to record, THE timeline's entry for the change of capture state SHALL hold the file's hash, so the report of an upgrade starts with the rules in effect; WHEN the proxy starts, THE proxy SHALL log an `INFO` line with the file's path and its hash.
- **R-STA-22** WHEN the proxy starts or stops gracefully while Switchyard records or a drain is open, THE proxy SHALL record an entry in the timeline: at a start with the proxy's version, the rules file's hash and whether its last stop was graceful, and at a stop with the counters of each cluster's queue, so the report of an upgrade shows each restart and the batches it may have lost (`L-4`).
  Why only then: a proxy that sleeps between upgrades may restart often, and its entries would push the last upgrade's out of the 100 that the timeline keeps.
- **R-STA-19** THE status page SHALL show the number of refused and unknown writes, and no paths, realms or keys (`R-STA-13`), and SHALL point to the status JSON for the detail.
- **R-PRE-12** WHEN the preflight check runs and the proxy counted unknown writes since it started, THE preflight check SHALL warn, naming their keys, that Switchyard will refuse them while it records, and that a rule opens or freezes them.
- **R-PRE-13** WHEN the preflight check runs and a node reports a realm resource provider or an admin realm resource provider that Keycloak does not ship, whose provider segment no rule classifies, THE preflight check SHALL warn, naming the provider's ID and the cluster, that Switchyard will refuse its writes while it records, and that a rule opens or freezes them; THE extension SHALL report the IDs of these providers, so the operator learns of a custom endpoint before any request reaches it.
- **R-PRE-14** WHEN the preflight check runs and a realm has an SSF stream that delivers by poll, THE preflight check SHALL warn, naming the realm and the receiver's client, that the security event tokens pending on the drained-from cluster at a switch never reach the receiver (`L-36`), and the next step SHALL ask the operator to tell the receiver's owner, who decides whether the receiver needs to sync again after the switch.
- **R-PRE-15** THE next step of the warning about user-managed access (`R-PRE-6`) SHALL say that the proxy refuses the writes of `D-185` while Switchyard records and that permission requests made at the token endpoint during the window are lost (`L-26`), instead of asking to keep the window short.

### Preflight check: workflows (extension, proxy)

- **R-PRE-10** THE preflight warning about a workflow (`R-PRE-5`) SHALL name, for a delayed step, its position in the workflow, its type, such as `notify-user` or `disable-user`, and its `after`, and for a schedule, the setting `schedule.after` and its value, so the operator can judge what running the step twice or not at all would do; THE extension SHALL report these fields through its preflight endpoint.
- **R-PRE-11** THE next step of the warning SHALL ask the operator to decide whether a step of that type may run twice, or not at all after a switch, and SHALL not suggest disabling the workflow as a remedy, because a disabled workflow still lacks its state on the other cluster after a switch (`L-28`).
- **R-STA-20** THE status page SHALL show, for the workflow warning, the number of workflows and realms per cluster, and no names (`R-STA-13`), and SHALL point to the status JSON for the detail.

### Sandbox

- **R-SBX-22** THE sandbox SHALL give the proxy a rules file at `dev/.generated/rules/switchyard-rules.yaml`, its directory mounted into the proxy's container, and SHALL write it from a commented example with no active rules when it is missing, so a contributor edits it in place and the edits survive a restart of the sandbox.
- **R-SBX-23** THE SYSTEM SHALL provide `dev/reload-rules.sh`, which calls the proxy's reload of the rules file (`R-CFG-13`) like the scripts of `R-SBX-10` and prints the rule and the error when the proxy refuses the file; THE sandbox guide SHALL name the file and the script.

### Tests

- **R-TST-2** THE end-to-end tests SHALL show that, while Switchyard records, a frozen admin write, a dynamic client registration, a UMA resource write, a SCIM group's rename and an unknown write are refused and reach neither cluster, that an open user write, a SCIM `PATCH` of a group's members and `POST …/authz/protection/permission` pass and the user write and the membership replicate, that a refusal's body holds only the message and the reference of the rule that the log names, and that an operator's rule refuses a custom path with its status and opens another; and that, while Switchyard sleeps, all of them pass and the unknown write is counted and warned about.
- **R-TST-3** A test SHALL classify the write endpoints of each supported Keycloak version, from a list the plan builds from Keycloak's sources, so an endpoint that a new version adds shows up as unknown in the review of `R-DEV-2`'s recipe for a new Keycloak minor release.

### Documentation

- **R-DOC-39** THE operations guide SHALL describe the freeze as the proxy enforces it: what it refuses and forwards, what an administrator and a resource server see, the unknown writes and how to find them while Switchyard sleeps, the rules file and its reload, and how to make an urgent edit while Switchyard records: the same edit on both clusters directly from the internal network, with explicit values where Keycloak would generate one, such as a client secret.
  It SHALL also say that an adapter registers its node again after a switch only if it registers periodically, and that an operator using SSF lets the outbox of a cluster empty before stopping it (`L-36`).
- **R-DOC-40** THE reference SHALL list the codes `STRUCTURAL_FREEZE`, `UMA_FREEZE` and `UNKNOWN_WRITE`, the options of the rules file and the refusal's message, the file's YAML format, the reload's endpoint, the built-in rules by a link to the file `builtin-rules.yaml`, and the timeline's entries for the rules file and for the proxy's starts and stops; the release ZIP SHALL ship `builtin-rules.yaml` at its root, unchanged from the proxy's resource, as the reference for the built-in rules and an example for the operator's own rules, instead of a listing in the reference (user decision).
- **R-DOC-41** THE architecture guide SHALL describe where the proxy classifies writes and why it does not wrap Keycloak's providers instead (`D-126`), and THE threat model SHALL describe the freeze's mitigation and the operator's rules as a way to open a frozen or unknown write, and what a refusal tells a caller (`R-PRX-59`).
- **R-DOC-1** (restated) as in the 009 spec, except that the operations guide SHALL state each open known limitation in full, what happens, when, whom it affects and what to do, without its status, the plans to remove it or the Keycloak improvements that would, which stay in `.spec/` (user decision).

## Assumptions

- **A-68** Keycloak runs without a relative path, as the proxy already assumes for the extension's paths (`R-PRX-39`).
- **A-69** The admin and account consoles show the `error` or else the `errorMessage` of a response they cannot complete, and its `error_description` below it, as Keycloak's shared UI code does in 26.6 to 26.8.
- **A-70** Keycloak's paths are case-sensitive and it ignores headers that override the method, so the method and the normalized path decide which endpoint answers; the plan confirms it on each supported version.

## Open questions

None.

## Decisions from the review

- Unknown writes fail closed while Switchyard records and are forwarded with a warning while it sleeps (`R-PRX-57`): failing closed keeps an endpoint that the built-in rules miss from changing one cluster only, and the warnings while asleep let the operator find custom endpoints and add rules before waking; this keeps `D-126`'s failing closed and adds the warning (user decision).

- A frozen rule may set its own status, message, media type and body (`R-CFG-12`), so an operator can answer a client in its own format; without them the refusal keeps the JSON body that the consoles and scripts parse (user decision).

- A refusal answers `409` by default (`R-PRX-56`): the freeze is the current state, and the same request succeeds once Switchyard sleeps, which is what `409 Conflict` means, and the proxy's other refusals that depend on state answer it too (`R-STA-14`); `423 Locked` is WebDAV's, `503` invites clients and load balancers to retry and monitoring to page, `403` points administrators to their roles, and `405` says the method never works there; a rule can set another status (user decision).
  SSF's stream management answers `403` instead, because SSF 1.0 defines `409` on creating a stream as "the receiver's stream exists", after which a receiver updates that stream and fails again, and its other tables list only `400`, `401`, `403` and `404`, besides `202`, which would claim the request was accepted (user decision).

- A refusal tells the caller only that the change is blocked for now, in the format the endpoint uses for its own errors (`R-PRX-59`): the caller may hold no more than a token, sometimes none, and naming Switchyard, its state, the rule or the path would show an attacker the infrastructure, its upgrade schedule and the custom endpoints, and the advice to edit both clusters directly would point at a way around the freeze; the administrator finds the rule through the reference in the log (`R-LOG-8`).
  The reference names the rule, not the request, so it needs no store of refusals: the throttled line of the rule names it in each interval, with one refusal's caller and the count, and the `DEBUG` line of each refusal shows the exact request when an operator turns it on; the status JSON keeps only the counts (`R-STA-18`), and a store of the recent refusals with a lookup waits for feedback that the log is not enough (user decision).
  The admin and account APIs get Keycloak's `errorMessage`, and the OAuth-style endpoints OAuth 2.0's `temporarily_unavailable`, the code its endpoints use for a request that may succeed later, because a client knows these better than fields of Switchyard's own; the message is configurable (`R-CFG-14`) and names an upgrade by default; the status stays `409` and may be refined later (user decision).
  Anyone, even without a valid token, still learns that changes are paused, since the proxy refuses before Keycloak authenticates the request; the threat model records it (`R-DOC-41`).

- A refusal echoes the request's `Origin` (`R-PRX-60`), so a browser client on another origin, such as a custom admin UI or an application using the account API, shows the reason instead of a network error (user decision).

- The rules file is YAML (`R-CFG-12`), not the proxy's properties, whose indexed keys suit a list of rules poorly (user decision).

- Rules share a response by naming one of the file's named responses (`R-CFG-12`), not through YAML anchors and aliases: the proxy validates a name when it loads the file, while YAML parsers support anchors on objects and merge keys unevenly, and aliases allow a file that expands without bound (user decision).

- A UMA grant at the token endpoint with `submit_request` stays open, and `L-26` narrows to it: a permission request missing on the other cluster grants no access, it only drops the request until the requesting party asks again, and refusing it would mean reading each token request's body; this settles what `D-185` left to this spec (user decision).

- The rules file is reloaded through an explicit, authenticated call (`R-CFG-13`), not by watching the file, so a half-saved file never takes effect.
  An operator usually changes the rules while Switchyard sleeps, after the warnings about unknown writes, and changes them during a window only in an emergency (user input); the reload serves that case, because restarting the proxy while Switchyard records loses its queue (`L-4`).
  A reload logs the changed rules at `INFO`, not as a warning, because it asks nothing of an administrator; a rule that opens a write during a window lets the clusters drift, and the log then shows when and why (`R-CFG-13`, user input).
  The timeline records the file's SHA-256 hash when it changes, and the status JSON shows the hash in effect, and the entry for the start of recording holds it, so the report of an upgrade tells which rules applied (`R-STA-21`, user input).

- The timeline records each start and graceful stop of the proxy while Switchyard records or a drain is open (`R-STA-22`), the start with the rules file's hash, so the report shows each restart and its loss of the queue (`L-4`); it records none while Switchyard sleeps, so frequent restarts between upgrades do not push the last report out (user input).

- The sandbox's rules file lives in `dev/.generated/` (`R-SBX-22`), git-ignored like the sandbox's other files, so editing it leaves the worktree clean, and the sandbox writes it only when it is missing, so the edits survive a restart; it is mounted rather than copied, so a reload reads the edited file (user input).

- A logged refused or unknown write names the bearer token's `azp` and `sid` (`R-LOG-6`), so an administrator can hunt down who called the API, the client and the administrator's session, reason about the edit and tell the caller why it was refused or which rule it needs; the proxy holds no realm keys, so the values are marked as unverified, and an encrypted or opaque token adds nothing; anyone can send such a token, so the values are bounded and logged as a JSON object, which escapes them and lets tools parse the line (user decision).

- The other log lines that hold a value a caller sends are escaped too (`R-LOG-7`): the extension's line about a failed authentication logs its request's decoded path today, which a caller on the internal network can fill with a line break, and the proxy's line about a refused batch logs a header; the rest of the log lines hold socket addresses, values parsed into enums, or values from authenticated components (user decision).

- The preflight check warns about custom resource providers that no rule covers (`R-PRE-13`), so the operator learns of a custom endpoint before Switchyard wakes, not only from requests while it sleeps (`R-PRE-12`), and about SSF streams that deliver by poll (`R-PRE-14`), whose receiver misses the pending events; it does not warn about pending organization invitations, because a leftover invitation fails on the other cluster without harm and an administrator cannot act on it, nor about registered adapter nodes, whose loss is rare and acceptable (user decision).

- The SCIM API, enabled by default in Keycloak 26.8, writes groups as well as users, so its group writes are frozen (`R-PRX-55`); AuthZen's evaluations and the device endpoint change nothing structural and stay open with Keycloak's other endpoints under `/realms/{realm}/`.
  A `PATCH` that changes only a group's members is open, because Keycloak changes membership on the user, which Switchyard replicates, and identity providers that provision through SCIM, such as Microsoft Entra ID and Okta, change membership this way; the proxy reads that body to tell it from a rename, while a `PUT` replaces the whole group and stays frozen (user decision).

## Constitution amendments

- **CA-23** `C-14`: the proxy enforces the freeze on structural edits and on UMA for the traffic through it while Switchyard records; the documentation still requires it for traffic that bypasses the proxy and for the operator's rules that open a frozen or unknown write.
- **CA-24** `C-11`: each value in a log line that a caller or a client can influence is a bounded JSON string that escapes every character outside printable ASCII; this spec applies it in `R-LOG-6` and `R-LOG-7`, and it holds for every later log line (user decision).

## Known limitations

- `L-35`, removed within this feature: organization invitations are not replicated, so an invitation sent on one cluster would be invalid on the other after a switch, and one deleted on one cluster would still hold on the other; the proxy refuses invitation writes while Switchyard records (`R-PRX-55`), and an invitation sent before the window and accepted during it stays pending on the other cluster, which is harmless, since the membership is replicated and the token's single-use record too (user decision).
- `L-36`: SSF's security event tokens are not replicated: Keycloak keeps a SET in the outbox of the cluster where the change happened, which pushes it or answers a poll with it; after a switch, a poll receiver misses the SETs still pending on the other cluster, and a cluster stopped before its outbox is empty loses them.

This spec narrows `L-27` to traffic that bypasses the proxy, the operator's open rules and custom endpoints that change data on a `GET`, and `L-26` to permission requests at the token endpoint.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-11` | `R-PRX-58`, `R-PRX-59`, `R-CFG-13`, `R-LOG-6` … `R-LOG-8`, `R-STA-19`, `R-STA-20` |
| `C-14` | `R-PRX-53` … `R-PRX-60`, `R-CFG-12` … `R-CFG-14`, `R-LOG-4` … `R-LOG-6`, `R-STA-18`, `R-STA-21`, `R-STA-22`, `R-PRE-10` … `R-PRE-15` |
| `C-15` | `R-TST-2`, `R-TST-3`, `R-SBX-22`, `R-SBX-23` |

## Sources

- The roadmap's Milestone 2f, `D-126` and `D-185`.
- The review of production readiness after 014, which asked for a more specific workflow warning (`L-28`).
- Keycloak's sources at 26.6.4 and 26.8.2: the admin resources, the organization invitations (`InviteOrgActionTokenHandler`), dynamic client registration, the protection API, SSF's transmitter and poll delivery, the adapters' node registration, the SCIM API, AuthZen and the other realm resource providers that Keycloak ships, the error handling of the admin console and of the OAuth-style endpoints, and an inventory of the tables of Keycloak 26.8.2 against what Switchyard replicates, freezes or leaves per cluster.
- OpenID Shared Signals Framework 1.0, section 8.1.1, for the status codes of stream management; RFC 6749, section 5.2, and RFC 7591, section 3.2.2, for the `error` code of OAuth-style errors.
