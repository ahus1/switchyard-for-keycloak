# 008 Adoption

Status: accepted; frozen.

The requirements now live in the [apply and resync](../../capabilities/apply-and-resync.md), [CI and release](../../capabilities/ci-and-release.md), [user docs](../../capabilities/docs.md), [ingestion and nodes](../../capabilities/ingestion-and-nodes.md), [sandbox and tests](../../capabilities/sandbox-and-tests.md) and [state and status](../../capabilities/state-and-status.md) capabilities; this spec is history, with the review's decisions.
`A-61` holds for the example on the default upgrade path, though the Keycloak Operator supports one Keycloak version per Operator, so the Kubernetes guide advises an Operator per version in production.
`R-DOC-17` is met except that a sleeping cluster still keeps its capture record, which [009](../009-hardening/spec.md) removes.

## Goal

Each person who meets Switchyard finds, in the user-facing docs, what they need to judge and use it, without reading the code, the tests or the specs.
Many operators use Switchyard once, for one upgrade, so every reader is a first-time reader, and the upgrade has to work the first time (`C-16`, `D-128`).
The findings come from walkthroughs of the docs and the sandbox after Milestone 2e, one per stakeholder: a new administrator, an on-call SRE, a security reviewer, an application owner, a team with custom Keycloak extensions, a Keycloak maintainer, a community evangelist and a migration consultant.

## Scope

In scope: the user-facing docs (`README.md`, `SECURITY.md`, `docs/`), small helper script and sandbox changes, and a Docker Compose example with TLS.
As changes to behaviour: the proxy's readiness check through the extension's endpoint, because each port fewer to configure and draw makes the first installation easier, above all on Kubernetes; and the status page's self-refresh, so a walkthrough shows draining as it happens.

Out of scope:

- Release artifacts, CI, the test matrix of supported versions and the contributing guide ([007](../007-release/spec.md)).
- Other changes to the extension's or the proxy's behaviour ([009](../009-hardening/spec.md)).
- Bypassing the proxy in an emergency, which [009](../009-hardening/spec.md) weighs against a forced rollback.
- How to clone the database: it depends on the operator's database, and in production it is usually a read replica promoted to a writer rather than `pg_dump` and `pg_restore`; the guide already sizes the queue for the time a clone takes.
- Testing `GREEN` before the switch, which waits for canary routing ([012](../012-canary/spec.md)); until then, the application owners' page says that applications reach Keycloak only through the proxy (`C-14`).
- What serves a public launch or needs measurements from real migrations first: a demo kit for a stage, a comparison with other upgrade approaches, a public roadmap, a public PRFAQ, exported diagrams, latency numbers, an estimate of the migration window, moves other than upgrades, checklists per platform, and the follow-ups rewritten for upstream readers ([010](../010-public/spec.md)).
- A tool that compares the two clusters, which is a feature, not documentation.
- Loading a team's own provider JARs into the sandbox; the team uses the Compose example or its own test setup.
- Filing the follow-ups (`KF-*`) upstream, which the maintainers do themselves.

## Findings

### First-time users

Major friction:

- **One path through an upgrade:** the operations guide explains each part well, but a first-time operator needs one checklist from installing the extension to removing Switchyard, in the order they act, each step with how to check that it worked and a link to the details.
- **A rehearsal with the operator's own versions:** the sandbox runs fixed Keycloak versions; a rehearsal with the versions, realm export and extensions the operator will upgrade catches problems before production.

### Migration consultant

Minor friction:

- `SANDBOX_ENV_FILE` lets the helper scripts work against any environment, but it is not documented.
- The helper scripts cannot take a private certificate authority, such as curl's `--cacert`.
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
- The proxy's trust store is JVM-wide, with its password in `JAVA_TOOL_OPTIONS`, as the image does not read `JAVA_OPTS`.

### Application owner

Major friction:

- **No page for them:** the PRFAQ and the operations guide address operators; an application owner finds no list of what their application and its users may see, what to test and what is frozen.
- **Logout:** whether an application receives its back-channel logout once, twice or never across a switch is documented only in a plan (`D-23`); SAML and front-channel logout are not mentioned.
- **The freeze in application terms:** no rotation of client secrets, no new redirect URIs or clients, no dynamic client registration, and how long a window typically lasts.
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

### Keycloak maintainer

Major friction:

- **No list of the Keycloak internals that Switchyard uses:** JPA entities and row locks, Infinispan cache classes, `ClearCacheEvent`, reflection on `ParEndpoint` and on JPA entities, `UserStoragePrivateUtil`, `UserSessionManager`, a subclass of `JpaEventStoreProvider`, each with the guard that protects it across versions; it belongs in the architecture guide.

Minor friction:

- The Maven group and packages are `org.keycloak.switchyard` for a project that is not part of Keycloak yet; they stay, as Switchyard is meant to become a Keycloak sub-project (`D-157`), and the README says so.

### Community evangelist

Major friction:

- **No short list of limitations:** the operations guide lists them all; a reader needs the five that matter most, in one place.
- **Passwords nobody remembers:** the sandbox generates the admin, test user and LDAP user passwords on each start, so a presenter has to look them up in `dev/.generated/sandbox.env` before each login, in front of the audience.
- **The version is invisible in the sandbox:** the account console shows which cluster serves, but not its Keycloak version.

Minor friction:

- The logo has no note on its use, or on how it relates to Keycloak's mark.

## Requirements

The user docs are `README.md`, `SECURITY.md` and `docs/`, apart from the spike reports.

### All user docs

- **R-DOC-13** THE user docs SHALL be organized around the tasks of each persona in [personas](../../personas.md): each page or section SHALL name whom it serves and the task, state its point first, and keep to what that reader needs for the task.
  Each SHALL explain the few concepts that build the right mental model for the task, such as the two clusters with their own databases, recording and sleeping, draining and why it cannot be skipped, the queue and what a failed batch means, and the reasons behind each step, so a reader can handle a case the guide does not list; option tables, internals and edge cases move to the reference page or the architecture guide.
  Why: many readers use Switchyard once and under time pressure, so a guide that gives every detail the same weight hides the steps and the few ideas that make them safe.
  A review of each page against its persona checks this, as the walkthroughs of this spec did.
- **R-DOC-14** THE docs SHALL hold one reference page, `docs/reference.md`, with every option of the extension and the proxy and its default, the endpoints with their status codes and the reasons for each `409` with its fix, the fields of the status JSON with their healthy range, and the log messages that ask for action with the action; the task guides SHALL link to its entries instead of repeating them, and the architecture guide keeps the internals.
  Why: the task guides keep only what a step needs, so a reader who looks up one fact needs a single place that has all of them.
- **R-DOC-15** THE user docs SHALL carry no specification IDs such as `C-*`, `D-*`, `L-*` or `R-*` in the rendered text, and name the rule, decision or limitation in words instead; an ID MAY stay as a hidden HTML comment, such as `<!-- C-14 -->`, next to the statement it traces; the threat model keeps its `TM-*` IDs, which it defines itself.
  Why: a reader of the user docs does not read `.spec/`, so an ID tells them nothing, while a hidden ID keeps the trace from a statement to its spec, and the ID check, which reads the raw Markdown, still reports an ID that no longer exists.

### Operations guide

- **R-DOC-16** THE operations guide SHALL hold one checklist through an upgrade, in the order an operator acts, from installing the extension asleep to removing Switchyard, each step with how to check that it worked and a link to its details.
  It SHALL say that every node of a cluster needs the extension before Switchyard wakes, because a node without it does not capture its writes.
- **R-DOC-17** THE operations guide SHALL say how to remove Switchyard for good: let both clusters sleep, then take the extension and its options out of each Keycloak node; a sleeping cluster keeps no capture record in its database ([009](../009-hardening/spec.md)).
- **R-DOC-18** THE operations guide SHALL show a complete set of start options for a Keycloak node with the extension, with `--proxy-headers forwarded` as an instruction, and the start options of the proxy, with the shared secret as an environment variable rather than a command-line option, which process listings show, and a command that generates it, as for the encryption key.
- **R-DOC-19** THE operations guide SHALL say which TLS settings have to agree, and why: the certificate of the proxy's public port with the option that sets it, and the `--hostname` of both clusters, so the issuer is the same; the clusters' certificates and the trust store the proxy checks them with, which is JVM-wide with its password in `JAVA_TOOL_OPTIONS`; and the proxy's ingest endpoint that the extension calls.
- **R-DOC-20** THE operations guide SHALL name as a prerequisite that each cluster's URL, which the proxy calls, is a load balancer that routes only to nodes whose `/health/ready` answers `200`, as Keycloak's own guides set it up; it and its diagrams SHALL show one URL per cluster for the proxy, and name Keycloak's management port only for Keycloak's own probes (`R-DLV-11`).
- **R-DOC-21** THE install section of the operations guide SHALL hold the rule that blocks the extension's apply endpoint on the load balancer in front of Keycloak's public port, and say where it introduces the status page that it needs no credentials and shows the clusters' internal URLs.
- **R-DOC-22** THE operations guide SHALL name the log categories to raise when something goes wrong, such as `org.keycloak.switchyard`, for the extension and the proxy.
- **R-DOC-23** THE operations guide SHALL say that the proxy stays in the traffic path after the upgrade until Switchyard is removed, and that the team that operates Keycloak owns it from the handover: its monitoring, its restarts and its removal.
  Why: a migration consultant hands the upgrade over, and an unowned proxy in the traffic path is a risk nobody watches.
- **R-DOC-24** THE operations guide and the Kubernetes notes SHALL add the extension to a Keycloak image with `ADD --checksum=sha256:<sum> <release URL> /opt/keycloak/providers/`, one pinned line that the build caches.
  Alternatives: an extension image built `FROM scratch` for `COPY --from=` (one more image to publish for the same one line; it helps only while the repository is private, and with Kubernetes image volumes, which few deployments use yet); the JAR inside the proxy's image (`COPY --from=` pulls the Java runtime for a small JAR, an image volume mounts the proxy's whole file system into the Keycloak pod, and a reviewer has to explain an unused JAR in the proxy).
  Revisit when operators ask for image volumes, or the Keycloak Operator supports them.

### On-call runbook

- **R-DOC-25** THE operations guide SHALL hold a runbook: a table from each symptom an on-call SRE sees, in the status JSON, on the status page or in the logs, to its action, such as wait, roll back, purge or resync, with a link to the steps.
- **R-DOC-26** THE runbook SHALL sort the counters of the status JSON into lost unless resynced (`rejected`, `failed`, a batch discarded on shutdown, a guard timeout), delayed (`pending`) and superseded on purpose (`droppedItems`), and say that the proxy's counters and its list of failed batches reset when it restarts, with its queue.
- **R-DOC-27** THE runbook SHALL say that with a full state volume routing keeps working, while cutover and capture changes are refused, and that a Keycloak node that dies between its commit and its dispatch loses that batch without a log line (`L-31`), so the users it changed need a resync.

### Kubernetes

- **R-DOC-28** THE operations guide SHALL hold Kubernetes notes, not a complete example, on what is specific to Switchyard, each with a small snippet: adding the extension to the Keycloak image and its options to the Keycloak custom resource, `GREEN` as a second custom resource on the cloned database and outside `BLUE`'s cache cluster, the Service pointing at the proxy, and the proxy as a single replica while Switchyard records (`D-60`) with its state file on a persistent volume.
  The notes SHALL say that a Service balances per connection, and that the proxy's connection lifetime of [009](../009-hardening/spec.md) spreads the load again after a node restarts; an operator who wants balancing per request points each cluster's URL at the Ingress or Gateway in front of Keycloak, at the cost of another hop.
  Why: each Kubernetes deployment differs in its Operator or Helm chart, ingress and certificates, so operators adapt a complete example anyway, and the Compose example already shows every piece; the notes cover only what operators cannot know from Keycloak's own docs.
  The notes carry no "untested" label, which would make them worthless to a reader.
- **R-K8S-1** THE Kubernetes notes SHALL link to their manifests in `examples/kubernetes/` instead of copying them.
  No Ingress, port-forward or `localhost` hostname: they make Keycloak's hostname depend on the host, and an Ingress is specific to each environment, so the notes say in one sentence that it points at the proxy Service, as for any backend.
- **R-K8S-2** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the manifests, the Compose example's setup, the smoke test or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL apply the manifests of `R-K8S-1` on kind with the images of the current build, and run the smoke test of `R-CMP-4` against them as a Job inside the cluster, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate.
  Why: only a real run shows whether one Keycloak Operator manages `BLUE` and `GREEN` on two Keycloak versions, whether the clusters stay apart and whether the Service reaches the proxy; manifests that the test applies cannot drift from the notes.
  It runs in parallel with the end-to-end tests, and only for relevant changes, as CI's other jobs do.

### Docker Compose example

- **R-CMP-1** THE repository SHALL hold a Docker Compose example of a minimal deployment with TLS: one PostgreSQL server with a database for each cluster, `BLUE` and `GREEN` Keycloak with one node each and the extension, the proxy with TLS on its public port, a realm with one client and one test user, and the minimal theme that shows which cluster serves a page; a script SHALL create the certificates with `openssl` and the generated secrets and key in a git-ignored file.
  It leaves out LDAP, Jaeger and tracing, debug ports, more than one node per cluster, the end-to-end tests' realms and the sandbox's console.
  The images come as in `R-CI-8`; the example takes the proxy image by tag, the released version by default, the extension JAR from a local directory, so it also runs the current build and works while the repository is private, and the Keycloak versions of `BLUE` and `GREEN` and the realm to import from settings, so an operator rehearses with their own versions and realm export.
  `GREEN` gets its database from a one-shot service that dumps `BLUE`'s database and restores it into `GREEN`'s, which is enough for a demo; the guide says that production promotes a read replica instead.
  Why: a new administrator sees in a few files each piece they configure, which the sandbox hides, and can copy it into their own deployment.
- **R-CMP-2** THE Compose example's guide SHALL walk through every option of the extension and the proxy that the example sets and say which ones have to match and why, as in `R-DOC-19`, then the shared secret, the encryption key that only the Keycloak nodes hold and that both clusters need, and each URL: the public URL, each cluster's URL for the proxy, and the proxy's URL for the extension.
  For each part, it SHALL say how to verify it before the upgrade, for example with `openssl s_client`, the status JSON, the capture report of each cluster, and a login whose session the other cluster receives.
  It SHALL show where a team adds its own provider JARs to the Keycloak image, next to the extension, and list the errors of a first run with their fix: a wrong shared secret, which answers `401`, an untrusted certificate, which fails the TLS handshake, and a different encryption key, which rejects a batch.
- **R-CMP-3** THE Compose example's guide SHALL walk through an upgrade and a rollback with `curl`, in the order of the checklist of `R-DOC-16`: install asleep, wake, clone, start `GREEN`, drain, switch, roll back, sleep; and show how to rebuild `GREEN` on a fresh clone with `docker compose`, as `R-SBX-15` does in the sandbox.
  Why: an administrator or an on-call SRE trains the commands and their order before the real window.
- **R-CMP-4** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the Compose example, the smoke test, the helper scripts, the distribution ZIP's module or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL run a smoke test of the Compose example with the images of the current build: start it, log in through the proxy over TLS, switch to `GREEN` through `DRAINING_TO_GREEN`, refresh the token on `GREEN`, and switch back.
  It is the test of TLS on the proxy's public port; the rest of 008 is documentation and needs no test of its own.
  Why: an example that nobody runs breaks unnoticed, and a first-time administrator who copies a broken example loses trust in Switchyard.

### Reference page check

- **R-CI-19** WHEN an option of the extension or the proxy is missing from the reference page, or the page names an option that no longer exists, THE build SHALL fail, naming the option.
  Why: the page is only useful while it is complete, and options change with code that does not touch the docs.

### Readiness and status page (proxy)

- **R-DLV-11** THE proxy SHALL consider a cluster ready while the last authenticated `GET` of the extension's capture report on the cluster's URL answered `200` within the readiness timeout, the request it already sends on each readiness tick, and SHALL need no management URL of the cluster; the capture report keeps answering from memory (`D-78`).
  Why: a deployment may keep Keycloak's management port to a management network or inside its Kubernetes cluster, where the proxy cannot reach `/health/ready`, while the proxy has to reach the cluster's URL anyway; each port fewer is one URL fewer to configure, one network path fewer to open, above all on Kubernetes, and fewer boxes on the diagrams.
  The checks of `/health/ready`, such as the database connection, already belong to the load balancer in front of each cluster's nodes (`R-DOC-20`), which sends no traffic to a node that is not ready, so the proxy's request reaches only ready nodes; a batch that a node cannot apply fails, and the proxy delivers it again.
  The plan verifies that Keycloak answers on a realm endpoint only after its startup and database migration, on every supported version (`A-60`).
  It replaces `/health/ready` in `R-DLV-1` and `R-PRX-38`, and 009's preflight check and status page then speak of the capture endpoint instead of the health endpoint.
  Alternatives: `/health/ready` unless no management URL is set (two ways to check, to document and test); a separate readiness endpoint in the extension (a second request per tick for the same answer); a database read for each capture report (a read per tick and cluster for what the load balancer already checks).
- **R-STA-4** THE proxy's status page SHALL refresh itself with an HTML `meta` refresh, without JavaScript, every 2 seconds while the mode is draining and every 10 seconds otherwise, show when it last read the state, in UTC, and offer a link that turns the refresh off and, once off, one that turns it on again.
  Why: the Compose walkthrough and the sandbox show draining and catching up as it happens, and an operator can tell a current page from a stale one; two intervals are simple to explain, and the page is cheap to render; moved from [009](../009-hardening/spec.md), whose advice on the page builds on it.
- **R-STA-5** THE proxy's status page SHALL show the Switchyard logo, floated to the right with the text flowing around it, and link it and a line at the end of the page to the project's repository on GitHub, until the project has a homepage; THE PROXY SHALL serve the page with `Cache-Control: no-store` and the logo from its own JAR at `/switchyard.svg` with a cache time of a day.
  Why: the page is the first thing a newcomer to the Compose example or the sandbox opens, and the logo and link tell them what it belongs to and where to read more; the page is never cached, so a browser shows the current state, and the logo is cached, so the refresh of `R-STA-4` does not fetch it each time; the logo comes from the JAR, so the page needs nothing outside the management interface.
- **R-STA-6** WHEN a cluster answers the proxy's read of its capture report, THE SPI SHALL send its Keycloak version in the header `Switchyard-Keycloak-Version`, and THE PROXY SHALL record it for the status.
  Why: the proxy learned the version only from batches, so the status named none for a recording cluster before its first login, which a newcomer to the sandbox meets first; the proxy reads the capture report on every readiness tick (`R-DLV-11`), so the header costs no request.
- **R-STA-7** THE proxy's status JSON SHALL name the proxy's own version, as its build sets it, in a field `proxyVersion`; the status page SHALL not show it.
  Why: an operator who reports a problem, or follows the release notes, needs the release of the proxy as well as the Keycloak versions; the page shows no versions, so it tells an attacker nothing about the software (`TM-17`).
- **R-STA-8** THE proxy's status page SHALL show a verdict for each cluster and the worst of them for the whole page: `Problem` when a cluster is not ready while the desired capture state is `RECORDING`, the mode drains or routes to it, or when it has batches it could not apply; `Attention` when its reported capture state differs from the desired one or batches are pending; `OK` otherwise, with a reason for each but no cause, ID or version.
  Why: a newcomer to the sandbox or the Compose example sees at a glance whether things are fine, without reading the counters; the verdict points to the status JSON and the proxy's log for the details (`TM-17`); [009](../009-hardening/spec.md) adds the next steps and their commands.
- **R-STA-9** THE SPI SHALL send its own Switchyard version in the header `Switchyard-Version` wherever it sends its Keycloak version (`R-WIRE-6`), and on its capture answers; THE proxy's status JSON SHALL name the version each cluster last reported in `switchyardVersion`, and its status page SHALL give a cluster whose version differs from the proxy's the verdict `Problem`, without naming either version.
  Why: the extension and the proxy come from the same build (`D-70`), and a mismatch otherwise shows only as batches that cannot be parsed or applied; [009](../009-hardening/spec.md) refuses waking, cutovers and batches on a mismatch (`D-168`).
- **R-APL-28** WHEN the SPI rejects a user item because its username or email belongs to another user, THE SPI SHALL name both user IDs in the reason, and not the username or email.
  Why: the reason reaches the proxy's status JSON and logs, which name user IDs for a resync but no personal data (`TM-13`).

### Applications

- **R-DOC-29** THE repository SHALL hold a page for application owners, `docs/applications.md`, linked from the README and the operations guide, that says in the application's terms:
  what an application and its users may notice during an upgrade, including the added latency per request, up to about twice the dispatch timeout plus the hold;
  which flows keep working and what to test;
  whether an application receives its back-channel logout once, twice or never across a switch (`D-23`), and what happens to SAML and front-channel logout;
  how offline tokens and SAML sessions behave across a switch, with their timers;
  that event listeners and webhooks see each event once, on the cluster where it happens;
  what the freeze forbids: rotating client secrets, new redirect URIs or clients, dynamic client registration, and admin REST writes other than to users, and how long a window typically lasts;
  and that applications reach Keycloak only through the proxy until canary routing ([012](../012-canary/spec.md)).
  Why: an application owner hears of the upgrade from the operator and needs one page to forward, without the operators' details.

### Custom extensions

- **R-DOC-30** THE operations guide SHALL hold a compatibility section for teams with their own Keycloak extensions: which kinds of extension work, which need testing and which do not; that custom JPA entities and tables are not replicated and belong to the freeze or to the team's own migration; that a cast to a concrete class, such as `(UserAdapter) user` or `(JpaUserProvider) session.users()`, fails, because Switchyard wraps the user provider and its user models in proxies that implement only interfaces; that a custom provider of a type that Switchyard wraps needs an order below 100 and different from the others' order; whether replaced session or single-use object providers work; that event listeners do not see changes Switchyard applies from the other cluster, so audit and provisioning listeners run on the active cluster; and that writes from scheduled tasks and background jobs are captured.
  The plan finds out from the code whether replaced session or single-use object providers work.

### Keycloak maintainers

- **R-DOC-31** THE architecture guide SHALL list the Keycloak internals that Switchyard uses, such as JPA entities and row locks, Infinispan cache classes, `ClearCacheEvent`, reflection on `ParEndpoint` and on JPA entities, `UserStoragePrivateUtil`, `UserSessionManager` and a subclass of `JpaEventStoreProvider`, each with the guard that protects it across Keycloak versions.
- **R-DOC-32** THE README SHALL say that the Maven group and packages are `org.keycloak.switchyard` because Switchyard is meant to become a Keycloak sub-project (`D-157`), how Switchyard's logo may be used, and how it relates to Keycloak's mark.

### Evaluation and security

- **R-DOC-33** THE README SHALL list the five limitations that matter most when judging Switchyard, with a link to the full list in the operations guide.
- **R-DOC-34** `SECURITY.md` SHALL say which Switchyard releases get security fixes, at first only the latest release, next to the pointer to Keycloak's policy for reporting a vulnerability.

### Sandbox and helper scripts

- **R-SBX-15** WHILE the mode is `BLUE`, THE sandbox's command `rebuild-green` SHALL rebuild `GREEN`'s image from the current build of the extension and start `GREEN` again on a fresh clone of `BLUE`'s database, while `BLUE` and the proxy keep running; the first time, it starts `GREEN`.
  Why: an administrator or an on-call SRE trains the upgrade and the rollback several times in a row, and a developer tries a changed extension, without restarting `BLUE`, its sessions and the proxy; today `green` clones again, but with the image it built at startup.
  Only `GREEN` is rebuilt: Keycloak migrates a database only forward, so `BLUE`'s older version cannot start on a clone of `GREEN`'s database.
- **R-SBX-16** THE sandbox's console SHALL stop the sandbox on `stop`, `exit` and `quit`, and list its commands on `help`, an empty line and an unknown command; an empty line SHALL no longer stop it.
  Why: "type `green`" names a colour, not an action, which reads oddly in a demo; `exit` and `quit` are what people type first; and an Enter pressed by accident, for example while presenting, tears down the whole sandbox today.
- **R-SBX-17** WHILE the sandbox binds to the loopback interface, its default, THE sandbox SHALL use fixed passwords for every login a person types in the browser, the admin's and those of all users in the realms and in LDAP, and list them in the sandbox guide; it SHALL keep generating the shared secret, the client secret, the database and LDAP bind passwords and the encryption key, which only scripts and containers read, and generate every password when it binds to another address.
  Why: a presenter and a first-time user can log in without looking up a password, while nothing reachable from the network has a known password; the end-to-end tests keep generating all secrets.
  It amends `R-SBX-1` and `R-SBX-3`, which share the secret generation with the end-to-end tests and write all credentials to `sandbox.env`, which keeps listing them.
  Alternatives: fixed passwords everywhere (a sandbox on a shared network with known admin passwords); an option to set them (one more thing to know before the first login).
- **R-SBX-18** THE sandbox's theme SHALL show the serving cluster's Keycloak version next to its colour.
  The Compose example's theme shows only the colour: it would need a build step to put the version into the logo, and the example stays as plain as possible.
- **R-SBX-19** THE helper scripts SHALL print the `curl` request they send before sending it, with the secret shown as `$SWITCHYARD_SECRET`, so an operator learns the request and can copy it into a runbook; they SHALL take a certificate authority file for a private one, as curl's `--cacert` does; and `dev/status.sh` SHALL print the status JSON indented when `jq` is installed, which no script requires (`D-164`).
- **R-SBX-20** (withdrawn): no helper script waits for the drain, since the proxy refuses a switch to a cluster with pending batches, and [009](../009-hardening/spec.md) ends the drain on its own after a drain time.
- **R-SBX-21** THE sandbox guide SHALL list all the images the sandbox pulls or builds, with a rough first-run time; the tools the LDAP walkthrough needs, `ldapsearch` and an authenticator app; `SANDBOX_ENV_FILE`, which points the helper scripts at another environment; `dev/capture.sh`; that a killed sandbox leaves `dev/.generated/sandbox.env` behind; and that a browser keeps a login to only one admin console at a time, so the second console opens in a private window.
  Why the private window: both consoles log in through the master realm's frontend URL, which is `--hostname`, the proxy's URL, and cookies ignore the port, so a login to one console ends the other's; a test with Keycloak 26.8.2 confirmed that a console on its own host name still logs in on the proxy's.
  Rejected: a host name per console with the master realm's frontend URL set per cluster, which separates the logins, but gives the clusters different issuers for the master realm, which no Switchyard deployment may do.

## Assumptions

- **A-60** Keycloak answers on a realm endpoint, such as the extension's capture report, only after its startup and database migration have finished, on every supported version, as `/health/ready` does; the plan verifies it.
- **A-61** One Keycloak Operator on kind can manage `BLUE` and `GREEN` on two Keycloak versions within CI's resources; the plan verifies it, and falls back to one Operator per namespace.
- **A-62** A review of each page against its persona (`R-DOC-13`) is enough to check the docs; apart from `R-CI-19`, `R-CMP-4` and `R-K8S-2`, the docs have no automated test (`C-15`).

## Open questions

None.

## Constitution amendments

`R-DLV-11` amends `C-8`, which gates delivery on `/health/ready`, and the precondition of `C-14` that both clusters expose it: readiness then comes from the extension's capture report on the cluster's URL; recorded as `CA-21`.

## Known limitations

New: `L-31`, a Keycloak node that dies between its commit and its dispatch loses that batch without a log line.

## Traceability

| Constitution | Requirements |
|---|---|
| `C-8` | `R-DLV-11`, `A-60` |
| `C-14` | `R-DOC-20`, `R-DOC-29`, `R-DLV-11` |
| `C-15` | `R-CI-19`, `R-CMP-4`, `R-K8S-2`, `A-62` |
| `C-16` | `R-DOC-13`, `R-DOC-16`, `R-CMP-1` … `R-CMP-3`, `R-SBX-15` |
