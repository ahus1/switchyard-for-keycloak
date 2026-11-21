# 008 Adoption

Status: draft, a conversation starter; not reviewed.

## Goal

Each person who meets Switchyard finds, in the user-facing docs, what they need to judge and use it, without reading the code, the tests or the specs.
Many operators use Switchyard once, for one upgrade, so every reader is a first-time reader, and the upgrade has to work the first time (`C-16`, `D-128`).
The findings come from walkthroughs of the docs and the sandbox after Milestone 2e, one per stakeholder: a new administrator, an on-call SRE, a security reviewer, an application owner, a team with custom Keycloak extensions, a Keycloak maintainer, a community evangelist and a migration consultant.

## Scope

In scope: the user-facing docs (`README.md`, `SECURITY.md`, `docs/`), small helper script changes and a demo kit for the sandbox; the demo kit may later become a spec of its own.

Out of scope:

- Release artifacts, CI, the test matrix of supported versions and the contributing guide ([007](../007-release/spec.md)).
- Changes to the extension's or the proxy's behaviour ([009](../009-hardening/spec.md)).
- Filing the follow-ups (`KF-*`) upstream, which the maintainers do themselves.

## Findings

### First-time users

Major friction:

- **One path through an upgrade:** the operations guide explains each part well, but a first-time operator needs one checklist from installing the extension to removing Switchyard, in the order they act, each step with how to check that it worked and a link to the details.
- **A rehearsal with the operator's own versions:** the sandbox runs fixed Keycloak versions; a rehearsal with the versions, realm export and extensions the operator will upgrade catches problems before production.

### Migration consultant

Major friction:

- **No estimate of the window:** only the queue's size is quantified; the clone, `GREEN`'s schema migration, the drain and the time until the rollback can be given up are not, so a consultant cannot quote the effort.
- **Only upgrades are described:** the same switch serves other moves to a new cluster with its own database, such as a database upgrade, new infrastructure or a switchover between regions; the docs need to say so, with the latency between regions as the cost of the last.
- **No reference checklist per platform:** besides the ordered path for a first upgrade, a repeat user needs a short checklist for virtual machines and for the Keycloak Operator.

Minor friction:

- `SANDBOX_ENV_FILE` lets the helper scripts work against any environment, but it is not documented.
- The helper scripts cannot take a private certificate authority, such as curl's `--cacert`.
- No helper waits for a condition, such as `GREEN` being ready with no pending batches.
- The guide does not say who owns the proxy after the handover, while it stays in the traffic path.

### New administrator

Major friction:

- **Keycloak options:** the operations guide lists the extension's options but has no complete example of a node's start options; `--health-enabled=true`, which the proxy's readiness check needs, is never named, and `--proxy-headers forwarded` reads as a description rather than an instruction.
- **Kubernetes and the Keycloak Operator:** the guide does not say how to add the extension and its options to a Keycloak custom resource, how to run `GREEN` as a second resource on the cloned database, or how to keep `GREEN` out of `BLUE`'s cluster with DNS-based discovery.
- **TLS on the proxy's public port:** the deployment diagram shows HTTPS reaching the proxy, but the guide names no option for it.
- **Backing out:** the PRFAQ promises that the load balancer can bypass the proxy in an emergency, but the guide has no section on bypassing the proxy during a migration window or on removing Switchyard afterwards.
- **Cloning the database:** the cutover says to clone `BLUE`'s database, but not how, for example with `pg_dump` and `pg_restore` or a storage snapshot, and how the clone's duration affects the queue size.

Minor friction:

- The sandbox guide lists neither all the images it pulls (it also pulls Jaeger and an LDAP image, and builds two Keycloak images) nor a rough first-run time.
- The LDAP walkthrough needs `ldapsearch` and an authenticator app, which the prerequisites do not list.
- Specification IDs, such as `C-14` and `L-*`, appear in the user docs without an explanation.
- `dev/status.sh` prints one long line of JSON.
- `dev/capture.sh` is not documented.
- A killed sandbox process leaves `dev/.generated/sandbox.env` behind, which the sandbox guide does not mention.

### On-call SRE

Major friction:

- **No runbook:** the guide has procedures, but no table from symptom to action: wait, roll back, bypass, purge or resync.
- **Status fields:** `lastError`, `oldestPendingSeqId` and `failedBatches` are not documented, nor the healthy range of `pending`, `inFlight`, `failed`, `rejected` and `holdTimeouts`.
- **Lost or delayed:** which counters mean lost unless resynced (`rejected`, `failed`, a discard on shutdown, a guard timeout), delayed (`pending`) or superseded on purpose (`droppedItems`) is spread across the guide.
- **After a restart:** the guide does not say that the proxy's counters and its list of failed batches reset with the queue.
- **A Keycloak node that dies** between its commit and its dispatch loses the batch without a log line; neither the guide nor the known limitations say so.
- **Delivery options:** `switchyard.delivery.request-timeout`, `initial-backoff`, `max-backoff`, `poll-interval` and the readiness probe's interval and timeout are missing from the options table.

Minor friction:

- The reasons for a `409` on cutover, sleep, capture and purge, and how to fix each, are not listed.
- With a full state volume, routing keeps working while cutover and capture refuse; the guide says only the second half.
- The proxy's log lines are not listed in one table with the action for each.

### Security reviewer

Major friction:

- **The shared secret:** the guide shows how to generate the encryption key, but not the secret, and shows the secret as a command-line option, which process listings reveal; it should show the environment variable.
- **The apply endpoint** sits on Keycloak's public port, guarded only by the secret; the blocking rule for it belongs in the install section, not only in the threat model.
- **Vulnerability reports:** `SECURITY.md` only points to Keycloak's policy, without saying which Switchyard versions get fixes.

Minor friction:

- The status page needs no credentials and reveals internal URLs; the guide should say so where it introduces the page.
- The proxy's trust store is JVM-wide, with its password in `JAVA_OPTS`.

### Application owner

Major friction:

- **No page for them:** the PRFAQ and the operations guide address operators; an application owner finds no list of what their application and its users may see, what to test and what is frozen.
- **Logout:** whether an application receives its back-channel logout once, twice or never across a switch is documented only in a plan (`D-23`); SAML and front-channel logout are not mentioned.
- **The freeze in application terms:** no rotation of client secrets, no new redirect URIs or clients, no dynamic client registration, and how long a window typically lasts.
- **Testing `GREEN` before the switch:** the guide does not say how an application team can try the new version before the cutover, for example by pointing a test instance of their application at `GREEN`'s own address and calling its endpoints directly; canary routing through the proxy is a later milestone (`D-129`).
- **Offline tokens and SAML sessions** get one phrase each: their timers and whether they survive a switch.
- **Event listeners and webhooks** see each event once, on the cluster where it happens; the guide does not frame it that way.
- **Added latency per request:** up to about twice the dispatch timeout plus the hold, which applications with tight timeouts need to know.

Minor friction:

- Writes through the admin REST API: user writes replicate, client and role writes are frozen.
- Errors to expect when the proxy is bypassed, such as `invalid_grant` for logins in progress.

### Team with custom extensions

Major friction:

- **No compatibility statement:** which kinds of extension work, which need testing and which don't.
- **Custom JPA entities and tables** are not replicated; they belong to the freeze or to the team's own migration, and the guide does not say so.
- **Casts to concrete classes:** Switchyard wraps the user provider and its user models in proxies that implement only interfaces, so `(UserAdapter) user` or `(JpaUserProvider) session.users()` throws.
- **Provider order:** a custom provider of a type that Switchyard wraps needs an order below 100 and different from the others' order, or Switchyard does not capture it.
- **Replaced session or single-use providers:** the guide does not say whether they work.
- **The sandbox** cannot load the team's own provider JARs.

Minor friction:

- Event listeners don't see changes that Switchyard applies from the other cluster; audit or provisioning listeners need to run on the active cluster.
- Writes from scheduled tasks and background jobs are captured, but the guide does not say so.
- No tool compares the two clusters, so a team cannot check that its extension writes nothing outside what Switchyard captures.

### Keycloak maintainer

Major friction:

- **No list of the Keycloak internals that Switchyard uses:** JPA entities and row locks, Infinispan cache classes, `ClearCacheEvent`, reflection on `ParEndpoint` and on JPA entities, `UserStoragePrivateUtil`, `UserSessionManager`, a subclass of `JpaEventStoreProvider`, each with the guard that protects it across versions; it belongs in the architecture guide.
- **Follow-ups for upstream readers:** the entries in `.spec/keycloak-follow-ups.md` cite internal IDs and lack impact and reproduction steps; the riskiest internals from the list above have no follow-up yet.

Minor friction:

- The Maven group and packages are `org.keycloak.switchyard` for a project that is not part of Keycloak.

### Community evangelist

Major friction:

- **No demo for a stage:** the sandbox walkthrough is ten manual steps across three terminals, with no timings; a demo kit needs a script that runs the upgrade and the rollback step by step, a probe that keeps a user signed in, refreshes a token every second and counts the errors during each switch, a step that pulls and builds all images ahead of time for poor conference networks, and a recording to fall back on.
  The demo shows the supported path, from 26.6 to 26.8 and back, which production users plan today; an optional preview step upgrades to Keycloak's nightly build, the next major version, labelled as not supported, once the nightly run of 007 passes.
- **No comparison:** a short table against Keycloak's own rolling update, a blue-green upgrade with a read-only or downtime window, and a multi-site setup, saying when each fits.
- **No public roadmap:** the PRFAQ's internal FAQ names milestones, the README says only "planned"; one roadmap section that both link to.
- **The PRFAQ reads as an internal draft:** it calls itself a target state and links into `.spec/`; the public part needs to stand alone.
- **No short list of limitations:** the operations guide lists them all; a reader needs the five that matter most, in one place.
- **The version is invisible in the sandbox:** the account console shows which cluster serves, but not its Keycloak version.

Minor friction:

- The diagrams exist only as Mermaid source; exported SVG files would serve slides.
- The logo has no note on its use, or on how it relates to Keycloak's mark.
- The docs claim little added latency, but publish no sample numbers from the sandbox's traces.

## Open questions

- Which of the major items need a test, for example TLS on the public port, and which are documentation only?
- Does the Operator guidance become a tested recipe, or a documented but untested one?
- Do the specification IDs stay in the user docs, with a link that explains them, or go?
- Is the application owners' page part of the operations guide, or a page of its own?
- Does the sandbox take extra provider JARs (a code change, small enough to stay here), or is that left to the team's own test setup?
- Does the Maven group and package name stay `org.keycloak.switchyard`?
- May an application call `GREEN` directly to verify it before the switch, while `C-14` (`CA-2`) requires all traffic to pass the proxy: is it safe when `GREEN` records, so its changes reach `BLUE`, and what happens when the same user is active on both clusters at once?
- Is the fallback recording of the demo kept in the repository, or published elsewhere and linked?
