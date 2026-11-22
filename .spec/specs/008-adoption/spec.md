# 008 Adoption

Status: draft, a conversation starter; not reviewed.

## Goal

Each person who meets Switchyard finds, in the user-facing docs, what they need to judge and use it, without reading the code, the tests or the specs.
Many operators use Switchyard once, for one upgrade, so every reader is a first-time reader, and the upgrade has to work the first time (`C-16`, `D-128`).
The findings come from walkthroughs of the docs and the sandbox after Milestone 2e, one per stakeholder: a new administrator, an on-call SRE, a security reviewer, an application owner, a team with custom Keycloak extensions, a Keycloak maintainer, a community evangelist and a migration consultant.

## Scope

In scope: the user-facing docs (`README.md`, `SECURITY.md`, `docs/`), small helper script changes, a Docker Compose example with TLS and a demo kit for the sandbox; the demo kit may later become a spec of its own.
As changes to behaviour: the proxy's readiness check through the extension's endpoint, because each port fewer to configure and draw makes the first installation easier, above all on Kubernetes; and the status page's self-refresh, so a walkthrough shows draining as it happens.

Out of scope:

- Release artifacts, CI, the test matrix of supported versions and the contributing guide ([007](../007-release/spec.md)).
- Other changes to the extension's or the proxy's behaviour ([009](../009-hardening/spec.md)).
- Bypassing the proxy in an emergency, which [009](../009-hardening/spec.md) weighs against a forced rollback.
- How to clone the database: it depends on the operator's database, and in production it is usually a read replica promoted to a writer rather than `pg_dump` and `pg_restore`; the guide already sizes the queue for the time a clone takes.
- A recording of the demo to fall back on; a presenter's fallback may eventually be slides.
- Loading a team's own provider JARs into the sandbox; the team uses the Compose example or its own test setup.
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

- **Keycloak options:** the operations guide lists the extension's options but has no complete example of a node's start options; `--health-enabled=true`, which the proxy's readiness check needs until it moves to the extension's endpoint (below), is never named, and `--proxy-headers forwarded` reads as a description rather than an instruction.
- **Kubernetes and the Keycloak Operator:** the guide does not say how to add the extension and its options to a Keycloak custom resource, how to run `GREEN` as a second resource on the cloned database, or how to keep `GREEN` out of `BLUE`'s cluster with DNS-based discovery.
- **A second port per cluster:** the proxy reaches each cluster on its URL and, for `/health/ready`, on its management port, which a deployment may keep to a management network or inside its Kubernetes cluster; it is one more URL to configure, one more network path to open and one more line on each diagram.
- **TLS on the proxy's public port:** the deployment diagram shows HTTPS reaching the proxy, but the guide names no option for it.
- **A setup to read and copy:** the sandbox starts everything through Testcontainers and scripts, which is quick but hides the containers, their options and the certificates; a new administrator has no small, complete setup that shows each piece they will configure themselves.
- **TLS that has to match:** the guide does not say which TLS settings have to agree with each other: the certificate of the proxy's public port and the hostname that both clusters use (`--hostname`, so the issuer is the same), the certificates of the clusters and the trust store the proxy checks them with, and the proxy's ingest endpoint that the extension calls.
- **What the scripts do:** `dev/cutover.sh`, `dev/status.sh` and the other helper scripts each send one `curl` request, but they do not show it, so the operator does not learn the request they will send in production.

Minor friction:

- The sandbox guide lists neither all the images it pulls (it also pulls Jaeger and an LDAP image, and builds two Keycloak images) nor a rough first-run time.
- The LDAP walkthrough needs `ldapsearch` and an authenticator app, which the prerequisites do not list.
- Specification IDs, such as `C-14` and `L-*`, appear in the user docs without an explanation.
- `dev/status.sh` prints one long line of JSON.
- `dev/capture.sh` is not documented.
- Logging in to `GREEN`'s admin console logs out of `BLUE`'s: both consoles log in through the proxy's URL, `--hostname`, so they share the master realm's login cookies, and the second login overwrites the first; only a private window helps, and the guide does not say so.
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
- **The sandbox** cannot load the team's own provider JARs; it stays so, to keep it simple, and the Compose example's guide shows where a team adds its providers to the Keycloak image, next to the extension.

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

- **No demo for a stage:** the sandbox walkthrough is ten manual steps across three terminals, with no timings; a demo kit needs a script that runs the upgrade and the rollback step by step, a probe that keeps a user signed in, refreshes a token every second and counts the errors during each switch, a step that pulls and builds all images ahead of time for poor conference networks.
  The demo shows the supported path, from 26.6 to 26.8 and back, which production users plan today; an optional preview step upgrades to Keycloak's nightly build, the next major version, labelled as not supported, once the nightly run of 007 passes.
- **No comparison:** a short table against Keycloak's own rolling update, a blue-green upgrade with a read-only or downtime window, and a multi-site setup, saying when each fits.
- **No public roadmap:** the PRFAQ's internal FAQ names milestones, the README says only "planned"; one roadmap section that both link to.
- **The PRFAQ reads as an internal draft:** it calls itself a target state and links into `.spec/`; the public part needs to stand alone.
- **No short list of limitations:** the operations guide lists them all; a reader needs the five that matter most, in one place.
- **Passwords nobody remembers:** the sandbox generates the admin, test user and LDAP user passwords on each start, so a presenter has to look them up in `dev/.generated/sandbox.env` before each login, in front of the audience.
- **The version is invisible in the sandbox:** the account console shows which cluster serves, but not its Keycloak version.

Minor friction:

- The diagrams exist only as Mermaid source; exported SVG files would serve slides.
- The logo has no note on its use, or on how it relates to Keycloak's mark.
- The docs claim little added latency, but publish no sample numbers from the sandbox's traces.

## Draft requirements

To be turned into EARS requirements once the open questions are settled.

- THE user-facing docs SHALL be organized around the tasks of each persona in [personas](../../personas.md): each page or section names whom it serves and the task, states its point first, and keeps to what that reader needs to do the task.
  Each SHALL explain the few concepts that build the right mental model for the task, such as the two clusters with their own databases, recording and sleeping, draining and why it cannot be skipped, the queue and what a failed batch means, and the reasons behind each step, so a reader can handle a case the guide does not list; option tables, internals and edge cases move to reference sections or the architecture guide.
  Why: many readers use Switchyard once and under time pressure, so a guide that tells every detail with the same weight hides the steps and the few ideas that make them safe.
  A review of each page against its persona checks this, as the walkthroughs of this spec did.
- THE docs SHALL hold one reference page, `docs/reference.md`, with every option of the extension and the proxy and its default, the endpoints with their status codes, the fields of the status JSON and the log messages that ask for action; the task guides link to its entries instead of repeating them, and the architecture guide keeps the internals.
  Why: the task guides keep only what a step needs, so a reader who looks up one fact needs a single place that has all of them.
- WHEN an option of the extension or the proxy is missing from the reference page, or the page names an option that no longer exists, THE build or CI SHALL fail, naming the option.
  Why: the page is only useful while it is complete, and options change with code that does not touch the docs.
- THE proxy SHALL consider a cluster ready while the last authenticated `GET` of the extension's capture report on the cluster's URL answered `200` within the readiness timeout, the request it already sends on each readiness tick, and need no management URL of the cluster; the capture report keeps answering from memory (`D-78`).
  Why: a deployment may keep Keycloak's management port to a management network or inside its Kubernetes cluster, where the proxy cannot reach `/health/ready`, while the proxy has to reach the cluster's URL anyway; and each port fewer is one URL fewer to configure, one network path fewer to open, above all on Kubernetes, and fewer boxes on the diagrams.
  The checks of `/health/ready`, such as the database connection, already belong to the load balancer in front of each cluster's nodes, which sends no traffic to a node that is not ready, so the proxy's request reaches only ready nodes; a batch that a node cannot apply fails, and the proxy delivers it again.
  The plan verifies that Keycloak answers on a realm endpoint only after its startup and database migration, on every supported version.
  It amends `C-8`, which gates delivery on `/health/ready`, and the precondition of `C-14` that both clusters expose it, and replaces `/health/ready` in `R-DLV-1` and `R-PRX-38`; 009's preflight check and status page then speak of the capture endpoint instead of the health endpoint.
  Alternatives: `/health/ready` unless no management URL is set (two ways to check, to document and test); a separate readiness endpoint in the extension (a second request per tick for the same answer); a database read for each capture report (a read per tick and cluster for what the load balancer already checks).
- THE operations guide SHALL name as a prerequisite that each cluster's URL, which the proxy calls, is a load balancer that routes only to nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up.
- THE operations guide and its diagrams SHALL then show one URL per cluster for the proxy, and name Keycloak's management port only for Keycloak's own probes.
- THE repository SHALL hold a Docker Compose example of a minimal deployment with TLS, and leave out everything else the sandbox runs.
  It holds one PostgreSQL server with a database for each cluster, `BLUE` and `GREEN` Keycloak with one node each and the extension, the proxy with TLS on its public port, a realm with one client and one test user, and the minimal theme that shows which cluster serves a page; a script creates the certificates with `openssl` and the generated secrets and key in a git-ignored file.
  It leaves out LDAP, Jaeger and tracing, debug ports, more than one node per cluster, the end-to-end tests' realms and the sandbox's console.
  Its guide walks through every option of the extension and the proxy that the example sets, and says which ones have to match and why, above all for TLS: the proxy's public certificate and the `--hostname` of both clusters, the clusters' certificates and the trust store the proxy checks them with, and the proxy's ingest endpoint that the extension calls; then the shared secret, the encryption key that only the Keycloak nodes hold and that both clusters need, and each URL: the public URL, each cluster's URL for the proxy, and the proxy's URL for the extension.
  For each part, it says how to verify it before the upgrade, for example with `openssl s_client`, the status JSON, the capture report of each cluster, and a login whose session the other cluster receives.
  It then walks through an upgrade and a rollback with `curl`, in the order of the operations guide's checklist: install asleep, wake, clone, start `GREEN`, drain, switch, roll back, sleep; so an administrator or an on-call SRE can train the commands and their order before the real window.
  `GREEN` gets its database from a one-shot service that dumps `BLUE`'s database and restores it into `GREEN`'s, which is enough for a demo; the guide says that production promotes a read replica instead.
  Why: a new administrator sees in a few files each piece they configure, which the sandbox hides, and can copy it into their own deployment.
  The images come as in `R-CI-8`; the example takes the proxy image by tag, the released version by default, and the extension JAR from a local directory.
- WHEN a push or pull request changes the Java code, the build or the Compose example, THE CI SHALL run a smoke test of the Compose example with the images of the current build: start it, log in through the proxy over TLS, switch to `GREEN` through `DRAINING_TO_GREEN`, refresh the token on `GREEN`, and switch back; it is the test of TLS on the proxy's public port, and the rest of 008 is documentation and needs no test of its own.
  Why: an example that nobody runs breaks unnoticed, and a first-time administrator who copies a broken example loses trust in Switchyard.
- WHILE a cluster does not serve, THE sandbox SHALL rebuild that cluster's image from the current build of the extension and start it again on a fresh clone of the serving cluster's database, while the serving cluster keeps running, if its Keycloak version is the same as the serving cluster's or newer, and otherwise refuse and say why; the Compose example's guide SHALL show the same with `docker compose`.
  Today the sandbox's `green` clones again, but with the image it built at startup, and only for `GREEN`.
  Why: a developer or a team with custom extensions changes the extension or a provider and tries it again without restarting the serving cluster, its sessions and the proxy.
  Keycloak migrates a database only forward, so a clone of the newer cluster's database cannot start the older version; with both clusters on the same version, either can be rebuilt.
- WHILE the mode is `BLUE`, THE sandbox's `rebuild-green` SHALL rebuild `GREEN`'s image from the current build of the extension and start `GREEN` again on a fresh clone of `BLUE`'s database, while `BLUE` and the proxy keep running, and the Compose example's guide SHALL show the same with `docker compose`.
- THE sandbox's console SHALL name its commands after what they do: `rebuild-green` instead of `green`, which starts `GREEN` the first time and replaces it after that, and `stop`, `exit` and `quit` to stop the sandbox; `help`, an empty line and an unknown command SHALL list the commands, and an empty line SHALL no longer stop the sandbox.
  Why: "type `green`" names a colour, not an action, which reads oddly in a demo and in the guides; `exit` and `quit` are what people type first; and an Enter pressed by accident, for example while presenting, tears down the whole sandbox today.
- THE operations guide SHALL hold Kubernetes notes, not a complete example, on what is specific to Switchyard: adding the extension to the Keycloak image and its options to the Keycloak custom resource, `GREEN` as a second custom resource on the cloned database and outside `BLUE`'s cache cluster, the Service pointing at the proxy, and the proxy as a single replica while Switchyard records (`D-60`) with its state file on a persistent volume; each with a small snippet.
  Why: each Kubernetes deployment differs in its Operator or Helm chart, ingress and certificates, so operators adapt a complete example anyway, and the Compose example already shows every piece; the notes cover only what operators cannot know from Keycloak's own docs.
  The notes carry no "untested" label, which would make them worthless to a reader.
- THE Kubernetes notes SHALL link to their manifests in `examples/kubernetes/` instead of copying them, and a job of the regular CI SHALL apply these manifests on kind, WHEN a push or pull request changes the Java code, the build or the manifests, with the images of the current build, and run the Compose example's smoke test against them as a Job inside the cluster, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate.
  Why: only a real run shows whether one Keycloak Operator manages `BLUE` and `GREEN` on two Keycloak versions, whether the clusters stay apart and whether the Service reaches the proxy; untested notes lose their value, and manifests that the test applies cannot drift from the notes.
  It runs only for relevant changes, as CI's other jobs do, so a change gets immediate feedback while a documentation change does not wait for kind; it runs in parallel with the end-to-end tests.
  No Ingress, port-forward or `localhost` hostname: they make Keycloak's hostname depend on the host, and an Ingress is specific to each environment, so the notes say in one sentence that it points at the proxy Service, as for any backend.
- THE Kubernetes notes and the operations guide SHALL add the extension to a Keycloak image with `ADD --checksum=sha256:<sum> <release URL> /opt/keycloak/providers/`, one pinned line that the build caches, and the Compose example SHALL copy it from a local directory, so it also runs the current build and works while the repository is private.
  Alternatives: an extension image built `FROM scratch` for `COPY --from=` (one more image to publish for the same one line; it helps only while the repository is private, and with Kubernetes image volumes, which few deployments use yet); the JAR inside the proxy's image (`COPY --from=` pulls the Java runtime for a small JAR, an image volume mounts the proxy's whole file system into the Keycloak pod, and a reviewer has to explain an unused JAR in the proxy).
  Revisit when operators ask for image volumes, or the Keycloak Operator supports them.
- WHILE the sandbox binds to the loopback interface, its default, THE sandbox SHALL use fixed passwords for the logins a person types, the admin, the test user and the LDAP user, and list them in the sandbox guide; it SHALL keep generating the shared secret, the client secret, the database and LDAP bind passwords and the encryption key, which only scripts and containers read, and generate every password when it binds to another address.
  Why: a presenter and a first-time user can log in without looking up a password, while nothing reachable from the network has a known password; the end-to-end tests keep generating all secrets.
  It amends `R-SBX-1` and `R-SBX-3`, which share the secret generation with the end-to-end tests and write all credentials to `sandbox.env`, which keeps listing them.
  Alternatives: fixed passwords everywhere (a sandbox on a shared network with known admin passwords); an option to set them (one more thing to know before the first login).
- THE sandbox guide SHALL say that a browser keeps a login to only one admin console at a time, and that the second console opens in a private window.
  Why: both consoles log in through the master realm's frontend URL, which is `--hostname`, the proxy's URL, and cookies ignore the port, so a login to one console ends the other's.
  A test with Keycloak 26.8.2 confirmed it: a console on its own host name still logs in on the proxy's.
  Rejected: a host name per console with the master realm's frontend URL set per cluster, which separates the logins, but gives the clusters different issuers for the master realm, which no Switchyard deployment may do, and would teach a setup that production cannot use.
- THE user docs (`README.md`, `SECURITY.md` and `docs/`, apart from the spike reports) SHALL carry no specification IDs such as `C-*`, `D-*`, `L-*` or `R-*`, in the rendered text, and name the rule, decision or limitation in words instead; an ID MAY stay as a hidden HTML comment, such as `<!-- C-14 -->`, next to the statement it traces; the threat model keeps its `TM-*` IDs, which it defines itself.
  Why: a reader of the user docs does not read `.spec/`, so an ID tells them nothing, while a hidden ID keeps the trace from a statement to its spec, and the ID check, which reads the raw Markdown, still reports an ID that no longer exists.
- THE proxy's status page SHALL refresh itself and show when it last read the state, in UTC, so an operator can tell a current page from a stale one: every 2 seconds while draining and every 10 seconds otherwise; a link SHALL turn the refresh off.
  Why only two intervals: they are simple to explain, and a demo that wakes Switchyard sees the change within 10 seconds; a longer interval while asleep saves little, since the page is cheap to render.
  The page needs no JavaScript: the proxy renders it, and an HTML `meta` refresh reloads it.
  Why: the Compose walkthrough and the sandbox show draining and catching up on the page as it happens, without reloading; moved from [009](../009-hardening/spec.md), whose advice on the page builds on it.
- THE repository SHALL hold a page for application owners, `docs/applications.md`, of its own and linked from the README and the operations guide, that says what an application and its users may notice during an upgrade, what to test, which flows keep working, and what the freeze forbids, in the application's terms.
  Why: an application owner hears of the upgrade from the operator and needs one page to forward, without the operators' details.
- THE helper scripts SHALL print the `curl` request they send before sending it, with the secret shown as `$SWITCHYARD_SECRET`, so an operator learns the request and can copy it into a runbook.

## Open questions

- Does the Maven group and package name stay `org.keycloak.switchyard`?
- May an application call `GREEN` directly to verify it before the switch, while `C-14` (`CA-2`) requires all traffic to pass the proxy: is it safe when `GREEN` records, so its changes reach `BLUE`, and what happens when the same user is active on both clusters at once?
None; the draft requirements are ready to become EARS requirements with IDs.
