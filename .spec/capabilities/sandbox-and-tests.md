# Sandbox and tests

Status: living; moved from the specs 001, 004, 006, 008, 009, 013, 015, 018, 019, 022, 023, 030 and 031 (`D-278`), with the changes of 040 and 041.

This is the current contract of the places where people try Switchyard and where its tests run: the developer sandbox and its helper scripts, the container environment that the sandbox and the end-to-end tests share, the rules every test follows, the tests that later features asked for, the Docker Compose example with its smoke test, and the Kubernetes example.
Its code home is `dev/` (the sandbox's scripts and the helper scripts), the module `switchyard-e2e` (the shared environment and `SandboxMain` in `src/main`, the end-to-end tests, the `*IT` classes, in `src/test`), the modules `switchyard-e2e-providers` and `switchyard-e2e-nightly-providers`, `examples/compose/` with `examples/smoke-test.sh`, `examples/kubernetes/`, `docs/sandbox.md`, and the developer guide's page [Testing](../../docs/development/testing.md).
It collects the requirements `R-SBX-*`, `R-TST-*`, `R-CMP-*` and `R-K8S-*` of [001](../specs/001-walking-skeleton/spec.md), [004](../specs/004-operating/spec.md), [006](../specs/006-federated-users/spec.md), [008](../specs/008-adoption/spec.md), [009](../specs/009-hardening/spec.md), [013](../specs/013-completeness/spec.md), [015](../specs/015-security-gaps/spec.md), [018](../specs/018-queue-spill/spec.md), [019](../specs/019-queue-complexity/spec.md), [022](../specs/022-cutover-body/spec.md), [023](../specs/023-review-findings/spec.md), [026](../specs/026-durable-replication/spec.md), [027](../specs/027-proxy-high-availability/spec.md), [030](../specs/030-event-type-compatibility/spec.md), [031](../specs/031-recoverable-recording-and-replication/spec.md), [038](../specs/038-coordinated-shutdown/spec.md) and [040](../specs/040-final-endings/spec.md), as they hold now, with the latest restatement of each.
Where an older requirement below says the proxy for the state, the queue or the management interface, the controller role now holds it (`R-PRX-115` in [Routing and cutover](routing-and-cutover.md#the-proxy-and-the-controller)).
These specs keep requirements of other capabilities and stay as they are.
A change to these requirements edits this file; a requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-SBX-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

A developer, a presenter or a first-time administrator starts both clusters, the proxy and their tools with one command, logs in with a browser, switches, rolls back and watches the queue, on the same environment that the end-to-end tests verify, so what a person explores is what the tests check.
An administrator who wants to see each piece they configure runs the Compose example with TLS, follows its guide through an upgrade and a rollback, and copies it into their own deployment.
Every requirement has an automated test, against real Keycloak containers, without fixed sleeps, and fast enough to run on every commit; the tests that need more run in the extended profile (`C-15`, `CA-10`).

Personas: the [new contributor](../personas.md#new-contributor) and the [contributor without the history](../personas.md#contributor-without-the-history), who run the sandbox and the tests; the [administrator](../personas.md#administrator-new-to-switchyard) and the [on-call SRE](../personas.md#on-call-sre), who rehearse an upgrade in the sandbox or the Compose example; and the [community evangelist](../personas.md#community-evangelist), who presents from the sandbox.

## Scope

In scope:

- The sandbox: its start, its console, its generated file, its theme, its LDAP directory, its rules file and its settings, and its guide `docs/sandbox.md`.
- The helper scripts in `dev/`, which the Compose example ships too.
- The environment that the sandbox and the end-to-end tests share, and the rules of the tests: the kinds of tests, the shared environment, waiting without fixed sleeps, the extended profile.
- The tests that a feature's spec asked for as requirements of their own (`R-TST-*`).
- The Docker Compose example, its guide and its smoke test.
- The Kubernetes example, its manifests and the smoke test that CI runs against it.

Out of scope:

- The sandbox's debug ports and progress lines, which [CI and release](ci-and-release.md#around-the-release-contributing-and-the-sandbox) holds (`R-SBX-13`, `R-SBX-14`).
- Prometheus and Grafana in the sandbox and the checks of the metrics' names, which [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation) holds (`R-SBX-24`, `R-SBX-25`, `R-TST-5`, `R-TST-6`).
- The CI workflows, the jobs that run the tests and the matrix of upgrade paths, which [CI and release](ci-and-release.md) holds; this file holds only what the smoke tests of the examples check and when CI runs them (`R-CMP-4`, `R-K8S-2`).
- The operations guide's Kubernetes notes, which [User docs](docs.md#operations-guide-kubernetes-notes) holds (`R-DOC-28`).
- The local runner `dev/ci.sh`, which the [developer guide](developer-guide.md) holds.
- The end-to-end scenarios of the walking skeleton (`R-E2E-1`, `R-E2E-2`), which stay in [001](../specs/001-walking-skeleton/spec.md#end-to-end-scenario).
- The scenario script for the slides' screenshots and video, which [Slides](slides.md) holds.

## Requirements

### The shared environment

- **R-SBX-1** THE SYSTEM SHALL start the sandbox from the same environment definition (containers, realm, configuration, secret generation, database clone) as the end-to-end tests, shared as code and not copied.
  `R-SBX-17` amends it: on the loopback interface, the logins a person types in the browser have fixed passwords.
  Why: a fourth module, `switchyard-e2e`, holds the shared test environment in `src/main` and the end-to-end and SPI container tests in `src/test`, with the sandbox launcher in its `src/main` too; it is never deployed, so `C-1`'s three production modules stay unchanged (`D-3`).
- **R-SBX-11** THE sandbox and the end-to-end tests SHALL generate the encryption key at runtime, the sandbox in `dev/.generated/` like the shared secret, and give the same key to both clusters (`C-15`).

### The sandbox

- **R-SBX-2** (restated, 027) WHEN a developer runs the sandbox start script, THE SYSTEM SHALL build what is needed, start PostgreSQL for `BLUE`, `BLUE`, a public proxy and a controller in mode `BLUE`, and keep them running in one foreground process until the developer stops it.
- **R-SBX-3** WHEN the sandbox is ready, THE SYSTEM SHALL write the public URL, the management URL, the `BLUE` and `GREEN` admin console URLs, the admin and test user credentials and the shared secret to a git-ignored file under `dev/.generated/`, and print the URLs and the file's path, but no secrets, to the console (`C-11`).
  The admin consoles are reached directly, not through the proxy, so each shows its own cluster; this is the observation exception of `C-14` and may change once the proxy blocks admin APIs (`CA-2`).
  `R-SBX-17` amends it: the file keeps listing all credentials, also the fixed passwords.
- **R-SBX-4** WHEN the developer requests it from the running sandbox, THE SYSTEM SHALL clone the `BLUE` database and start `GREEN` on the clone, so the buffered catch-up of the end-to-end scenario can be observed.
  The console's command for it is `rebuild-green` (`R-SBX-15`).
- **R-SBX-6** WHEN the sandbox process stops, THE SYSTEM SHALL remove every container and network it started.
  Final sandbox teardown SHALL remove its disposable containers concurrently without waiting for graceful Keycloak departure, and wait for those removals before removing its network.
  A failed removal SHALL NOT prevent attempts to remove the other containers.
  Stopping or rebuilding an individual cluster, and the end-to-end environment outside the sandbox, SHALL retain graceful Keycloak shutdown.
  Why: the whole sandbox and its databases are being discarded, so graceful departures and sequential teardown add delay without preserving useful state.
- **R-SBX-7** THE SYSTEM SHALL serve the sandbox's public URL at a configurable address, `http://localhost:8080` by default, which is also the `--hostname` of both clusters (`A-4`), so a browser on the developer's machine can use it.
- **R-SBX-12** THE sandbox SHALL run the LDAP directory of the end-to-end tests, with the realm `switchyard-ldap` and its user federation without import, and one directory user whose generated password it writes to `dev/.generated/sandbox.env` (`C-15`).
  Why: a developer can try users without import only with an external federation; `sandbox.env` gains `LDAP_URL`, `LDAP_BIND_DN`, `LDAP_BIND_PASSWORD`, `LDAP_USERNAME` and `LDAP_PASSWORD` (`D-121`).
  The directory is the one of `LdapIT` (`D-120`).
  Rejected: the test provider, which has fixed passwords and no password change; no LDAP in the sandbox.
  Revisit: if the sandbox's startup time grows noticeably.
- **R-SBX-15** WHILE the mode is `BLUE`, THE sandbox's command `rebuild-green` SHALL rebuild `GREEN`'s image from the current build of the extension and start `GREEN` again on a fresh clone of `BLUE`'s database, while `BLUE` and the proxy keep running; the first time, it starts `GREEN`.
  Why: an administrator or an on-call SRE trains the upgrade and the rollback several times in a row, and a developer tries a changed extension, without restarting `BLUE`, its sessions and the proxy; before, `green` cloned again, but with the image it built at startup.
  Only `GREEN` is rebuilt: Keycloak migrates a database only forward, so `BLUE`'s older version cannot start on a clone of `GREEN`'s database.
- **R-SBX-16** THE sandbox's console SHALL stop the sandbox on `stop`, `exit` and `quit`, and list its commands on `help`, an empty line and an unknown command; an empty line SHALL no longer stop it.
  Why: "type `green`" names a colour, not an action, which reads oddly in a demo; `exit` and `quit` are what people type first; and an Enter pressed by accident, for example while presenting, tore down the whole sandbox.
- **R-SBX-17** WHILE the sandbox binds to the loopback interface, its default, THE sandbox SHALL use fixed passwords for every login a person types in the browser, the admin's and those of all users in the realms and in LDAP, and list them in the sandbox guide; it SHALL keep generating the shared secret, the client secret, the database and LDAP bind passwords and the encryption key, which only scripts and containers read, and generate every password when it binds to another address.
  Why: a presenter and a first-time user can log in without looking up a password, while nothing reachable from the network has a known password; the end-to-end tests keep generating all secrets.
  The fixed passwords are `admin` and `password`, which presenters type without looking them up (`D-163`).
  It amends `R-SBX-1` and `R-SBX-3`, which share the secret generation with the end-to-end tests and write all credentials to `sandbox.env`, which keeps listing them.
  Rejected: fixed passwords everywhere (a sandbox on a shared network with known admin passwords); an option to set them (one more thing to know before the first login); a generated password per run (`D-163`).
  Revisit: if such a sandbox becomes reachable from elsewhere (`D-163`).
- **R-SBX-18** THE sandbox's theme SHALL show the serving cluster's Keycloak version next to its colour.
  The Compose example's theme shows only the colour: it would need a build step to put the version into the logo, and the example stays as plain as possible.
- **R-SBX-22** (restated, 027) THE sandbox SHALL give the controller a rules file at `dev/.generated/rules/switchyard-rules.yaml`, its directory mounted into the controller's container, and SHALL write it from a commented example with no active rules when it is missing, so a contributor edits it in place and the edits survive a restart of the sandbox.
- **R-SBX-26** (restated, 027) THE sandbox SHALL start the controller with a small `switchyard.queue.memory-size`, such as `256K`, which a few dozen logins fill, so a demo shows the spill and its catch-up on the dashboard within minutes while the unserved cluster is stopped, and SHALL print the limit with the other components' settings (user input).
- **R-SBX-33** (041) THE sandbox SHALL publish the PostgreSQL databases of `BLUE` and `GREEN` on the eleventh and twelfth port after the public port, `8091` and `8092` by default, bound as its other ports are, to `127.0.0.1` on the loopback interface and to every interface otherwise, keep these ports for the clone of `GREEN`, and write their JDBC URLs to `dev/.generated/sandbox.env`; WHILE it binds to the loopback interface, it SHALL use a fixed database password, listed in the sandbox guide.
  Why: a developer who inspects the outboxes, receipts and dead letters in a database tool keeps one connection across restarts and clones, while the containers' random ports changed with each (user input); off loopback, the ports are published as the sandbox's other ports are, and the password stays generated (`R-SBX-17`, user decision).
  The end-to-end tests keep random ports and generated passwords.
- `R-SBX-13`, `R-SBX-14`: the debug ports and the progress lines live in [CI and release](ci-and-release.md#around-the-release-contributing-and-the-sandbox).
- `R-SBX-24`, `R-SBX-25`: Prometheus, Grafana and their smoke test live in [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation).

### Helper scripts

- **R-SBX-5** THE SYSTEM SHALL provide scripts under `dev/` that start the sandbox and, using `curl` and the generated file, show the proxy status and request a cutover mode.
- **R-SBX-10** (restated, 009) THE SYSTEM SHALL provide scripts under `dev/` that, like those of `R-SBX-5`, put Switchyard to sleep, wake it, purge the queue of a named cluster and run the preflight check (`R-PRE-1`) through the proxy, and print the proxy's answer.
- **R-SBX-19** THE helper scripts SHALL print the `curl` request they send before sending it, with the secret shown as `$SWITCHYARD_SECRET`, so an operator learns the request and can copy it into a runbook; they SHALL take a certificate authority file for a private one, as curl's `--cacert` does; and `dev/status.sh` SHALL print the status JSON indented when `jq` is installed, which no script requires (`D-164`).
  Why: the quick start should need nothing beyond Docker Compose, `curl` and Bash, so `jq` is optional and only formats the status (`D-164`).
  Rejected: requiring `jq`; raw JSON only.
  Revisit: if a script needs to read the status.
- **R-SBX-20** (withdrawn): no helper script waits for the drain, since the proxy refuses a switch to a cluster with pending batches, and [009](../specs/009-hardening/spec.md) ends the drain on its own after a drain time (`D-164`).
- **R-SBX-23** THE SYSTEM SHALL provide `dev/reload-rules.sh`, which calls the proxy's reload of the rules file (`R-CFG-13`) like the scripts of `R-SBX-10` and prints the rule and the error when the proxy refuses the file; THE sandbox guide SHALL name the file and the script.
- **R-SBX-27** `dev/cutover.sh` SHALL send the body, and print it with the request as it does today.
- **R-SBX-28** THE SYSTEM SHALL provide `dev/route.sh <direct|proxy>`, which chooses the route through the proxy (`R-PRX-110`), and `dev/outbox.sh <cluster> list|requeue|remove [id]`, which calls the administrator's calls of `R-APL-33` on `BLUE` or `GREEN` with the sandbox's admin login, both printing their requests as `R-SBX-19` says; THE sandbox guide SHALL name both scripts and walk through when to use them: a dead letter that the administrator requeues or removes before a cutover that `OUTBOX_NOT_EMPTY` refuses, and a choice of the direct route and its handover in a drain (user input).

### The sandbox guide

- **R-SBX-8** THE SYSTEM SHALL provide `docs/sandbox.md` with prerequisites (a JDK and a Docker or Podman socket; the Maven wrapper provides Maven), how to start and stop the sandbox, and a walkthrough that follows the end-to-end scenario by hand.
- **R-SBX-21** THE sandbox guide SHALL list all the images the sandbox pulls or builds, with a rough first-run time; the tools the LDAP walkthrough needs, `ldapsearch` and an authenticator app; `SANDBOX_ENV_FILE`, which points the helper scripts at another environment; `dev/capture.sh`; that a killed sandbox leaves `dev/.generated/sandbox.env` behind; and that a browser keeps a login to only one admin console at a time, so the second console opens in a private window.
  Why the private window: both consoles log in through the master realm's frontend URL, which is `--hostname`, the proxy's URL, and cookies ignore the port, so a login to one console ends the other's; a test with Keycloak 26.8.2 confirmed that a console on its own host name still logs in on the proxy's.
  Rejected: a host name per console with the master realm's frontend URL set per cluster, which separates the logins, but gives the clusters different issuers for the master realm, which no Switchyard deployment may do.

### The sandbox's own test

- **R-SBX-9** THE SYSTEM SHALL let the build run the sandbox without interaction (start, wait until ready, check the generated file and the status endpoint, stop), so a test covers it (`C-15`).

### Tests

The constitution's rules apply to every test (`C-15`): each requirement has an automated test, the extension is verified against real Keycloak containers, the end-to-end suite runs on a private network with secrets generated at runtime, tests wait for observable conditions with bounded timeouts and never on fixed sleeps, and tests that need an environment of their own or many repeated runs belong to the Maven profile `extended` (`CA-10`).

- **R-TST-1** THE end-to-end tests SHALL await replication explicitly outside draining, since the proxy's answer no longer implies it (`R-DLV-8`).
- **R-TST-2** THE end-to-end tests SHALL show that, while Switchyard records, a frozen admin write, a dynamic client registration, a UMA resource write, a SCIM group's rename and an unknown write are refused and reach neither cluster, that an open user write, a SCIM `PATCH` of a group's members and `POST …/authz/protection/permission` pass and the user write and the membership replicate, that a refusal's body holds only the message and the reference of the rule that the log names, and that an operator's rule refuses a custom path with its status and opens another; and the proxy's tests SHALL show that, while Switchyard sleeps, all of them pass and the unknown write is counted, in its metric and the proxy's report, and warned about.
  Why: a sleep ends the recording epoch, and the next end-to-end test that records needs a new clone of `GREEN` and a restart (`R-CAP-27`), about 30 seconds each; the proxy decides the sleeping half alone (`R-PRX-53`), so its tests show it without a clone.
  Rejected: a sleep in each end-to-end test that needs one, which added four clones to `verify`; one combined sleep test, which would mix unrelated checks.
- **R-TST-3** A test SHALL classify the write endpoints of each supported Keycloak version, from a list the plan builds from Keycloak's sources, so an endpoint that a new version adds shows up as unknown in the review of `R-DEV-2`'s recipe for a new Keycloak minor release.
  Why: the lists of write endpoints per Keycloak version come from a generator over Keycloak's sources, reviewed by hand, and are checked in as test resources that a test classifies (`D-201`).
  Rejected: listing the routes of a running Keycloak, since Quarkus REST does not list the paths of sub-resource locators.
  Revisit: if Keycloak publishes a complete OpenAPI description of its admin and realm endpoints.
- **R-TST-4** THE end-to-end tests SHALL show, for each type, that a cluster whose `--proxy-headers` matches `switchyard.proxy-headers` sees through the proxy the client's address in its events and the client's host and protocol in its URLs, as it would without the proxy; and, while draining with a backlog for the target, that a device poll and a CIBA poll are held until the record's batch is delivered and then succeed, and that a request to the admin API for a user and a request with a bearer token for a user are held until that user's batch is delivered.
  Why: the `xforwarded` type runs end to end in an environment of its own in the extended profile, with one node without the extension, while the shared environment keeps `forwarded`, and unit tests cover the headers of both types on every build; the test shows how Keycloak reads the proxy's headers, which needs no second cluster, and a second shared environment would double the run time (`D-211`).
  Rejected: switching the shared environment's nodes between the types; unit tests only.
- `R-TST-5`, `R-TST-6`: the checks of the metrics' names live in [Observability](observability.md#around-the-metrics-sandbox-tests-and-documentation).
- **R-TST-7** THE tests SHALL cover the segment files, their encryption and the rules of the queue, of `R-PRX-68` to `R-PRX-86`, without a running proxy, with a `switchyard.queue.memory-size` of a few batches.
- **R-TST-8** ONE end-to-end test in the extended profile SHALL cut the proxy off from the running unserved cluster until its queue spills, write on that cluster past the proxy, check that a cutover into draining is refused with `BACKLOG_SPILLED` while it spills, and check that both clusters converge once it is back.
  `R-TST-15` adds to it.
  Why: `SpillIT` cuts the proxy off from a running `GREEN` with a Toxiproxy relay (`ghcr.io/shopify/toxiproxy`) on `SWITCHYARD_CLUSTERS_GREEN_URL`, instead of pausing `GREEN`'s container, so `GREEN` stays behind its spill and still accepts writes past the proxy and sends its batches; a paused container cannot take the writes, and unpausing it lets the proxy read the spill back within seconds, racing the writes (`D-231`).
  Rejected: reconnecting `GREEN` to the network under another alias, as its database connections and the proxy's cached address would make the test depend on reconnects; a gap between unpausing and catching up, which is racy.
  Revisit: if the proxy gains a way to stop deliveries to one target.
- **R-TST-9** (restated, 040) THE tests SHALL include an equivalence test that applies the same random sequence of ingests, claims, completions, failed attempts, expiries, purges and holds to the store before this change, kept as a reference in the tests only, and to the new one, and requires the same claims in the same order, the same ends and the same holds released, so the rules of `D-25` stay as they are.
  (The 019 text added logouts and the same drops, for the rules of `R-PRX-24` and `R-PRX-25`, which 040 withdrew: the controller drops no item, so the reference drops none either.)
  It has no timing and runs in the regular build, with a fixed seed and a larger number of random sequences in the extended profile.
  `R-TST-16` adds to it.
  Why: the store before the change stays in the test sources as the reference (`D-261`); its rules are those proven by the earlier milestones, and comparing against it checks the indexes against the scans without a second description of the rules.
  Revisit: once the new store has run for a release.
- **R-TST-10** THE tests SHALL include a scaling test, an ordinary unit test and no benchmark harness: it fills a queue with 3,000 and then with 30,000 batches, runs a fixed number of ingests, claims, completions and checks of a hold on each, and fails when an operation's cost per call on the larger queue exceeds a generous multiple of its cost on the smaller one, such as 5, so a scan that grows with n fails and the noise of a machine does not.
  It asserts a ratio and no absolute time, and runs in the regular build if it takes no more than a few seconds, otherwise in the extended profile.
  Why: a scan that grows with n fails and a slow machine does not (`D-262`).
  Rejected: a benchmark harness such as JMH; an absolute time.
- **R-TST-11** The closing step's end-to-end test SHALL hold the late batch's apply and show that the switch waits for it, not only that the session arrives afterwards.
- **R-TST-12** The multi-node race test SHALL fail when a write it races fails, and check that the racing writes set distinct values and the target ends with the value the source committed last.
  Why: the test takes `BLUE`'s database as the oracle for the order of the racing writes: `BLUE` ends with the write that committed last, and `GREEN` must end with the same value (`D-277`); the test cannot see the `seqId`s, as the extension logs none and the extended profile runs without tracing, and a batch that reaches the proxy out of commit order makes `GREEN` differ from `BLUE`, which the check catches as well (user input).
  Rejected: logging the `seqId` of the proxy's answer in the extension's debug line and reading it in the test, as it changes the extension for a test and adds nothing the comparison misses.
- **R-TST-13** An end-to-end test SHALL switch and roll back with refresh token rotation on and no reuse, and check on each cluster that the latest token works and a used token is refused.
- **R-TST-14** The logout race test SHALL check that the competing refresh produced a batch, and accept only the expected refusal of the token.
- **R-TST-15** The spill test SHALL check that each batch applies once and in order per key through the read-back, not only that the clusters converge.
- **R-TST-16** The queue equivalence test SHALL compare holds and their release, with the keys as the proxy builds them, and the hold timeout test SHALL fail when a timed-out waiter is not cancelled.
- **R-TST-17** The stored-event apply test SHALL check the known event right after the mixed batch, before it applies the batch again, and check that the target captures nothing from the apply.
- **R-TST-18** The proxy's `@QuarkusTest` classes whose configuration overrides are the same SHALL share one test profile, so Quarkus starts one application for them; a class keeps a profile of its own only for a setting that no other class shares, or for a state of the application that it cannot reset after its tests.
  Why only profiles whose overrides are the same merge, with the ports of their fake clusters aligned and at most a reset (`D-298`): each profile costs a restart of Quarkus, and profiles with the same settings start the same application; a merge that needs more than ports and a reset changes what a test sets up, which risks its assertions.
  `PreflightTest` also waits until the readiness poll has read its fake clusters' version, which the class before it left otherwise; `MarkerTest` keeps its own profile, as no endpoint resets the desired capture state to unknown.
  Rejected: one profile with the union of the settings, which changes the application that each test runs against; turning profiles into `@QuarkusTestResource`s, which restart Quarkus as well.
  Revisit: when a class's setting becomes the default, or when a merge would need a new reset endpoint.
- **R-TST-19** A check that the proxy or the extension can verify on its own SHALL be tested in that module and not end to end: the refusal of a node of another Switchyard release (`R-STA-10`) is verified by the proxy's `PreflightTest` and by an extension test that the node report carries the version of the extension's build (`R-STA-9`), and `PreflightIT` no longer starts a node with another version.
  Why (`D-299`): the end-to-end case started a node and waited for its report to go, about 21 seconds, to check a chain whose links each module verifies faster; `OperatingIT` still checks that real nodes report the proxy's version (user input).
  Rejected: keeping the case in the extended profile, which leaves the check out of the regular build; keeping it with a shorter refresh interval, which still starts a node.
- **R-TST-20** (restated, 041) A test SHALL cause the condition it verifies without work that the assertions do not need: a failed spill write is caused by small batches whose writes fail, and not by batches larger than the room of a write; a test profile that turns on OpenTelemetry turns off its metric export, which the tests do not read, while Quarkus waits 5 seconds for it on each stop (quarkusio/quarkus#56352).
  (The earlier text filled the bounded list of failed spill writes, `R-STA-25`, which 041 removed; the fold of T-487 restated it.)
  Why the store's write hook (`D-300`): it fails a write without building a batch of 16 MB, and the test of a batch too large to write keeps the size.
  Revisit: remove the metric export's override with Quarkus 3.40.2, which has the fix.

- **R-TST-21** (027) THE tests SHALL exercise multiple proxies and a controller, their desired-state acknowledgements and in-flight counts, joining and departure including delayed messages, pending and cancelled recording, freeze and rules propagation, hold bypass and recovery, a switch and rollback with an isolated proxy, drain countdown expiry during controller loss, controller recovery, and the configuration and authentication changes.
  The end-to-end test with two public proxies, `ProxyHaIT`, runs in the extended profile, as it owns its environment; the unit and Quarkus tests of the proxy module cover each step on its own.
- **R-TST-28** (038) WHEN a proxy and controller are replaced with overlapping graceful shutdowns and the controller becomes reachable in time for the proxy to confirm its departure within the shared shutdown timeout, THE automated tests SHALL verify that the old proxy's departure is recorded, the replacement proxy applies the controller's state, and public requests continue without a failed response.
  The tests SHALL also cover a controller that remains unavailable beyond the wait, a request drain that exhausts the shared timeout, and a poll cancellation that does not settle within the departure budget, without marking the unconfirmed proxy safely gone.
  They SHALL verify that the departure wait does not exceed 20 seconds even when the shutdown timeout is longer.
  They SHALL verify that the controller processes incoming requests normally while its listener accepts them during shutdown, including the contents of polls, wakes outstanding polls as shutdown starts without waiting for the delay or another poll, and answers new polls without the normal long wait.
  They SHALL verify that the proxy attempts departure after Quarkus' graceful request wait, without assuming that readiness or departure prevents a later request from reaching it.
- **R-TST-29** THE Kubernetes rollout test SHALL send a distinct W3C trace ID on each public request, record its timing and connection details, and enable tracing and narrowly scoped access logs through a CI-only overlay.
  THE test SHALL check that a successful request's trace ID appears as a single `traceparent` in both proxy and Keycloak access logs, and retain connection and rollout evidence on failure without weakening the zero-failure check.
  The administrator example SHALL remain free of these CI-only diagnostic settings.
  Why: a missing application log cannot by itself distinguish a failed connection from incomplete logging; client evidence complements request correlation without requiring a trace collector.
  They SHALL cover controller requests over HTTP/1.1 and HTTP/2 during shutdown, the roles' distinct default shutdown timings and operator overrides.

### Recoverable recording and replication

031 asked for the tests that show recording, replication and the switch recover from an interruption without an operator's repair.
Prefer a simple, deterministic unit test whenever it can verify the behaviour.
Use real Keycloak for SPI behaviour and end-to-end tests only for guarantees that depend on the components working together.
No acceptance case depends on random faults, chaos runs or killing processes at just the right moment.

- **R-TST-49** (031) THE tests SHALL hold direct delivery open and verify that the originating request completes with a committed obligation before releasing the peer.
  With a controlled scheduler verify prompt first dispatch without waiting for grace, coalesced notifications under continuous writes, saturated workers and recovery after a missed notification.
  Race two nodes changing the same key with handover in both directions of migration.
  Verify no direct attempt starts after proxy-route acknowledgement, no unresolved direct attempt is overtaken and drain-time dispatch remains synchronous.
- **R-TST-30** (031) THE tests SHALL cover wake retries, missing members, a premature clone, a previous epoch, copied outbox rows, delayed sends, a standby offline at sleep, repeated switches in one cycle and a new wake requiring a fresh clone.
  Verify that standby startup turns copied pending entries and dead letters into receipts before accepting batches, without dispatch, that the original source's later delivery is acknowledged without a second apply and that the originals stay intact on the source.
  Verify that missing known members or conflicting views block readiness even after a refresh interval.
  With a controlled clock and no transport view, check just before and exactly one refresh interval after wake, including a known node still sleeping.
  Verify that a node confirms only after bootstrap and once its transactions that decided not to record have completed, including one that fails, with a late first confirmation and repeated reports.
  On PostgreSQL verify that a transaction older than the barrier's sample blocks the marker until it ends; elsewhere verify the unverified flag; verify that new requests continue during the wait.
  Verify that neither status JSON nor the page indicates readiness before marker persistence and that both distinguish fallback readiness from verified membership.
  Verify that a standby restart and a fresh rebuild before first serving both retain the epoch and still require catch-up before cutover.
- **R-TST-31** (031) THE tests SHALL verify recovery after interruption between source commit and dispatch, loss of queued work after controller acceptance, and loss of confirmation after peer commit, including a lost reply.
  Verify in real Keycloak that a protected change and its obligation commit or roll back together, and that the relay recovers committed work even if the initial dispatch never runs.
  Inject a local outbox write failure and verify that the request fails, no business change or partial outbox entry commits and no rolled-back change is dispatched.
  Verify cutover and rollback end to end after loss of the controller queue.
  Cover both routes, both directions, changes during the outage, an initially absent standby and rollback of the source transaction on every supported minor.
  Verify that a 26.6 source retains a change rejected while the controller's epoch is unknown and delivers it automatically once the same epoch is recovered.
- **R-TST-40** (031) THE tests SHALL lose confirmation after apply, switch traffic, change the same key on the target and replay the original obligation after restart with a different batch ID.
  Verify that the newer value survives, the retry succeeds and a distinct obligation for the same key still applies.
  Cover both routes, concurrent duplicates, transaction rollback and receipt cleanup at sleep, including a 26.6 target.
- **R-TST-32** (restated, 040) THE tests SHALL exercise overlapping live dispatch and relay, repeated changes to a key, terminal items, spill, the refusals of crossing changes (`R-APL-40`, `R-APL-41`, `R-APL-43`) with parking, settling and releases, stale confirmations, queue saturation, dead letters and the switch checks under continuous traffic.
  During a drain, delay the confirmation of a change accepted by the current queue and verify that a second change to the same key still dispatches synchronously and applies in order before the callback.
  Verify that an uncertain earlier dispatch or acceptance by a replaced queue instead holds the dependent batch without delaying unrelated keys.
  Verify that replay of a receipted obligation cannot undo a later password change or logout and a queue acknowledgement alone never retires protected work.
  (The 031 text named the refusal behind a spill, the echo and the suppression, which 040 withdrew with `R-PRX-27`, `R-PRX-83` and `R-PRX-164`.)
- **R-TST-33** (031) THE tests SHALL verify that a valid current batch applies on each route, but a missing epoch, a batch delayed across sleep and wake, or an old batch relabelled with the current epoch changes nothing at the target and receives no success acknowledgement.
  Include a direct send and a replay from the outbox.
  (The 031 text included an echo too, which 040 withdrew with `R-PRX-27`.)
- **R-TST-34** (031) THE tests SHALL cover restart detection by an idle source, delayed replies from the old controller, a callback racing the `queued` response, a lost callback reply, duplicate confirmation on another source node and refusal of unauthenticated calls.
  Replace the queue by restart or purge between the source's ordering check and admission of a later change to the same key.
  Verify that missing and stale IDs return the current ID without consuming a sequence number or changing either queue, and that the earlier stored value is replayed before the later change.
- **R-TST-48** (031) THE tests SHALL leave an obligation marked `queued` after its controller queue becomes idle without changing incarnation and verify automatic retry with the original ID and no repeated target effects.
  Cover a busy opposite direction, an unready target, spill faults, in-flight delivery and delayed positive and negative callbacks.
  (The 031 text covered a refusal behind a spill too, which 040 withdrew with `R-PRX-164`.)
  Race reports from two nodes with a new acceptance, confirmation and dead-letter transition; verify that only the unchanged earlier attempt can be claimed once and that the idle signal alone never retires it.
- **R-TST-35** (031) THE tests SHALL verify that an accepted purge triggers redelivery only for the affected queue's outstanding protected work, a refused purge changes neither ID, and sleep clears the cycle's obligations instead of triggering redelivery.
  Commit an old obligation after sleep cleanup and bring back a cluster that missed sleep after the next wake.
  Verify that obsolete work is neither replayed, counted nor treated as a switch blocker and that obsolete obligations, dead letters and receipts are removed automatically.
  Verify that a delayed sleep instruction cannot disturb a newer cycle, its obligations, receipts or persisted route.
- **R-TST-47** (031) THE tests SHALL simulate an unreadable spill and verify that only the affected queue stops delivery, neither incarnation changes automatically, status and logs identify the remedy and a switch is blocked.
  Verify that a controlled restart replaces both incarnations and recovers outstanding work from the source outboxes without a new clone.
- **R-TST-36** (restated, 040) THE tests SHALL verify whole-batch confirmation of a batch's items and independent pause and resumption of delivery when a slow source fills its confirmation buffer.
  (The 031 text named mixed applied and superseded items; since 040 the controller supersedes no item, `R-PRX-84`.)
  Fail a later item in one apply request and verify that no new change or receipt from that request commits.
- **R-TST-42** (031) THE tests SHALL verify automatic retry after spill failure, dead letters after permanent rejection or retry exhaustion, and refusal of a switch while the negative outcome is pending or unresolved at the source.
  Cover a lost reply, a negative outcome before `queued`, and a duplicate after operator requeue without creating new obligations.
  Verify that failure logs and failed-batch status omit resync bodies while an administrative resync still works.
  For forced cutover and early handover acknowledgement, verify that diagnostic IDs select the original source entries and that removing one prevents its retry without removing a newer obligation for the same key.
- **R-TST-37** (031) THE tests SHALL cover both routes with a controlled clock at the grace boundary, including a missing first attempt, a failed attempt within the grace period, a retry, a dead letter, an obsolete queue incarnation and a delayed confirmation after delivery.
  Check just before and exactly at a non-default grace boundary, independently of the live dispatch timeout.
  Cover late admission, delivery after timely admission and a lost response where the retry fence outlasts the grace period.
- **R-TST-43** (031) THE tests SHALL suppress initial dispatch of a committed change and request a switch within the grace period, starting from each route.
  Verify that the destination receives no public traffic before the change passes the entry checks, including when the queue accepts it after entry starts.
  Cover successful recovery under continuous later writes, a delayed confirmation and a `409` with unchanged routing when the entry deadline expires.
- **R-TST-46** (restated, 031, 041) THE tests SHALL verify closing in both directions with a committed but undispatched change from an in-flight request and with loss of an accepted drain-time batch on controller restart.
  Verify that an empty replacement queue cannot complete the switch, the destination continues serving, and closing completes after recovery and queue drain despite continuous destination writes and delayed confirmations.
  041 restated it, with the replay test of `SwitchRecoveryIT` (`R-TST-40`), without clearing the controller's list of failed batches, which it removed (`R-STA-50`): the replay's later change that became a dead letter is repaired by a further change on `GREEN` instead of a requeue and a clearing (`R-TST-53`).
- **R-TST-38** (031) THE tests SHALL verify that refreshing status does not require a full outbox count and that a stale zero cannot authorize a switch when a blocker exists.
- **R-TST-45** (031) THE tests SHALL verify explicit readiness for each destination before and after a switch, including catch-up, dead letters, stale evidence and a new blocker between displaying readiness and requesting rollback.
  For clone preparation, healthy catch-up and blocked rollback, verify that the overview gives the next action and any blocker without opening diagnostics, that diagnostics explain the verdict and that neither HTML view exposes replication identifiers or raw errors.
  Verify that refresh retains the selected view and that following the diagnostics link preserves a disabled refresh.
  With a controlled clock, verify shrinking, steady and growing backlogs, no confirmations and insufficient samples without counting retries or manual removals as progress.
- **R-TST-39** (031) THE tests SHALL cover missing controller state before cloning, during entry, after drain commit but before publication, during an expired drain, after rollback and while both clusters sleep.
  Verify cancellation back to BLUE while GREEN is down, a failed or delayed copy and a lost destination commit reply.
  For both outcomes of an uncertain deadline change or drain completion on GREEN, verify that cancellation commits a higher generation on BLUE before publication, even after a controller restart with its state file.
  Verify that an unconfirmed cancellation is not published and that a late reply or GREEN's return cannot reverse a committed cancellation.
  With GREEN still down, verify that an intact settled state file restores BLUE, but a missing file and BLUE's recording report alone cannot establish the latest route after cloning.
  After sleep on GREEN and retirement of BLUE, verify that GREEN alone restores sleeping mode and routing to GREEN even when the configured initial mode is BLUE.
  Reject a lone stale report, a default sleeping state and a sleeping decision naming the absent peer.
  Verify that established proxies keep their mode until recovery and that uncommitted changes and conflicting decisions at the same generation cannot authorize a new route.
  Sleep on GREEN while BLUE is offline, lose the controller state file and verify that GREEN's newer sleeping decision wins over BLUE's stale recording report even if the configured initial mode is BLUE.
  Verify that the next wake advances the generation without authorizing the old standby.
- **R-TST-44** (031) THE tests SHALL verify that reconstructible snapshots leave no stored payload, receipts contain only identifiers and a captured value that cannot be read again survives restart and replay without appearing in plaintext in the outbox or its clone.
  Check failure and dead-letter paths for disclosure through the outputs of `R-SPI-114`, and verify rollback on a required sealing failure.
- **R-TST-41** (031) THE tests SHALL verify automatic schema creation on fresh and existing Keycloak databases and automatic schema upgrade when only Switchyard is upgraded while sleeping, using real Keycloak with its default migration strategy and no operator SQL.
  Include Keycloak 26.6 without Keycloak's own `OUTBOX_ENTRY` table.
  Verify that a Switchyard upgrade preserves the sleeping destination and generation even when the outbox is recreated.
  With no committed generation and BLUE configured as the initial mode, verify that the first publication persists BLUE on a fresh installation and GREEN when the controller restores GREEN from an existing state file.
  Repeating either publication must not create another generation.
  Verify that a restart and a Keycloak upgrade preserve locally owned obligations of the active cycle, changesets do not run twice and Keycloak's own outbox entries remain untouched.

### Final endings

040 asked for the tests that show a sign-out, a deleted user and a used single-use record stay final on both clusters, and that crossing changes end with the same state on both.

- **R-TST-50** (040) THE end-to-end tests SHALL show on both routes that a sign-out on one cluster crossing a refresh of the same session on the other stays final on both clusters, also when the controller restarts between them; that a deleted user crossing an update of the user stays deleted; that a user deleted and created again under the same ID on either cluster, also as a federated user without import, replicates, also after the deletion was a dead letter that an administrator sent again; that both clusters deleting the same user, each with an earlier unconfirmed update of it, finish, also behind the spill; and that a single-use record removed on one cluster while the other puts it stays removed on both.
- **R-TST-51** (040) THE tests SHALL show that a sign-out of all of a user's sessions crossing a new login on the other cluster leaves both clusters with the same sessions; that a refused batch with an end and an update applies the end at once; that a change of the cluster that is not serving crossing a change of the same user on the serving cluster, also behind its spill, ends with the serving cluster's state on both; that a cluster sends nothing back for a change it applied; that a stale attempt is refused after the confirmation that listed it was lost; that a parked group is sent again at most once per capture refresh interval while the change it waits for does not arrive; and that a switch's entry waits for an update of the cluster that is not serving that a queue accepted but did not deliver, so a crossing change of the serving cluster wins on both clusters across the drain; and that a change of the drained cluster crossing a change of the same user on the drain target during the drain ends with the drain target's state on both.
- **R-TST-52** (040) THE tests SHALL show that a sign-out that became a dead letter holds the changes of the session on both clusters until an administrator sends it again or removes it, and that the target deletes receipts once their source released them; and that on the direct route a node sends nothing to the other cluster while its check of it fails, and sends again once a check succeeds (`R-SPI-126`).

### Follow-ups of final endings

041 asked for the tests that show the dead letters at the source, the retry of missing references, the second deadline check and the refusal of a full queue.
"The tests SHALL show" covers unit tests as well as end-to-end tests: each behaviour is shown where it is deterministic, and the end-to-end tests show only what needs two running clusters (user input, `D-406`).

- **R-TST-53** (041) THE tests SHALL show that a later update on the cluster that recorded a dead letter of an update of the same user or session settles that dead letter; that a change naming a role, client or group that the target lacks applies once the operator created it there, and becomes a dead letter when it never comes, on both routes; that a session of a user whose creation waits for a missing role retries and applies after the user, also when the controller had queued it behind the creation, and that the answer forwarded during a cutover starts the same retry; that a late copy of a batch with only a single-use key is refused after its stripe's lock; and, in `SwitchRecoveryIT`'s replay after a lost confirmation, that a further change on `GREEN` repairs the later change's dead letter without a requeue.
  The answer forwarded during a cutover is verified through the call of outcomes that follows it (`R-SPI-127`).
- **R-TST-54** (041) THE tests SHALL show that the status shows a queue as `REFUSING` with `QUEUE_FULL` from its first refusal until it falls below three quarters of its limit, and the rates of batches accepted and delivered; that a source whose controller answers `QUEUE_FULL` for longer than `outbox-max-retry-time` keeps the group in its outbox without a dead letter, sends at most one check per node per backoff, uploads no batch and reads no due groups while the queue stays full, that the controller refuses until its queue falls below three quarters of its limit, that a purge ends the refusal at once, that the controller logs one `INFO` line at the start and one at the end of a period of refusals and none for the changes within it, that a node checks at once on a call of outcomes that says that the queue accepts again, and not on a call that says it still refuses, and opens its gate only on a check that finds the queue accepting, that a node whose first due group another node holds, or that has only releases due, still checks and sends once the queue has room, that releases wait while the other cluster is not ready and go while the queue refuses, and that the controller delivers the group once the queue has room, that a switch requested without `force` while the queue toward its target refuses gets `QUEUE_FULL` at once and a forced one goes, that a batch larger than the limit in force gets `BATCH_TOO_LARGE`, leaves its node's gate open and becomes a dead letter after `outbox-max-retry-time`, and that the controller does not spill unless its directory is set; the tests that force the spill set the directory themselves.

### Keycloak nightly compatibility

030 made the existing behaviour pass against a pinned Keycloak 27 nightly without declaring Keycloak 27 supported (`A-93`); 039 replaced the pin with the moving tag.
`R-TST-22`, `R-TST-24` and `R-TST-27` were the gates of 030's acceptance, which the [030 plan](../specs/030-event-type-compatibility/plan.md#versions-and-evidence) records as met; `R-CI-11` in [CI and release](ci-and-release.md#scheduled-runs) tests each later nightly daily.

- **R-TST-22** (030) BEFORE 030 is accepted, THE existing applicable default and extended tests SHALL pass with the latest supported Keycloak 26 version and a Keycloak 27 nightly in the test configurations that exercise both versions and both replication directions.
- **R-TST-23** (030) WHEN a test cannot apply to that version pair, THE verification SHALL identify the test and its version-specific reason, and SHALL retain coverage of its existing behaviour on an applicable supported version pair.
  THE tests SHALL NOT be skipped, removed or weakened merely to make the nightly run pass.
- **R-TST-24** (030) BEFORE 030 is accepted, THE existing tests SHALL pass on the supported Keycloak 26 versions and upgrade paths under their existing CI and extended-test rules.
- **R-TST-25** (restated, 039) WHEN a suite of the Keycloak nightly workflow ends, THE workflow SHALL record in the run's summary the image digest that the suite tested, so a result identifies the build even after the tag has moved.
  Why: quay.io keeps a nightly image only until the next one replaces it, so the digest names the build but cannot rerun it; the run's results stay in the run (`D-385`).
  Rejected: the pin and evidence files of 030 (`D-335`), whose image stopped resolving within a day.
  (030 recorded the pinned inputs in an evidence file that a second run compared against.)
- **R-TST-26** (030) THE compatibility checks SHALL exercise the extension built against the oldest supported Keycloak version with both the enum and interface forms of `EventType`, including event dispatch, stored-event capture and type lookup.
- **R-TST-27** (030) BEFORE 030 is accepted, THE tests SHALL verify the same extension JAR on real Keycloak 26 and 27 containers, with user event storage enabled, in both directions.
  They SHALL cover login, token refresh, logout, a known stored event and an unknown event type, and SHALL check that an unrelated item in a batch with an unknown stored event still applies.
  A simulated API or source inspection is not a substitute for this check.
  Why a test-only provider: the extension's compile baseline cannot implement the nightly's interface and a simulation cannot prove registry, storage or transaction behaviour, so `switchyard-e2e-nightly-providers`, built only by the profile `keycloak-nightly` and installed only on the nightly node, registers and emits a custom event beside the same production extension JAR on both versions (`D-333`).
  Rejected: shipping a 27-specific production JAR, or treating a fixture alone as proof.
  Revisit: when the oldest supported Keycloak version supplies the interface.

### Docker Compose example

- **R-CMP-1** (restated, 027) THE repository SHALL hold a Docker Compose example of a minimal deployment with TLS: one PostgreSQL server with a database for each cluster, `BLUE` and `GREEN` Keycloak with one node each and the extension, a public proxy and a controller from the same image, TLS on the public proxy and controller connections, a realm with one client and one test user, and the minimal theme that shows which cluster serves a page.
  A helper container using `openssl` SHALL create the certificates and generated secrets and key in a git-ignored file.
  It leaves out LDAP, Jaeger and tracing, debug ports, more than one node per cluster, the end-to-end tests' realms and the sandbox's console.
  The images come as in `R-CI-8`; the example takes the Switchyard image by tag, the released version by default, the extension JAR from a local directory, so it also runs the current build and works while the repository is private, and the Keycloak versions of `BLUE` and `GREEN` and the realm to import from settings, so an operator rehearses with their own versions and realm export.
  `GREEN` gets its database from a one-shot service that dumps `BLUE`'s database and restores it into `GREEN`'s, which is enough for a demo; the guide says that production promotes a read replica instead.
  Why: a new administrator sees in a few files each piece they configure, which the sandbox hides, and can copy it into their own deployment.
  The example lives in `examples/compose/` with its guide next to it, because an administrator copies the directory as a whole (`D-160`); rejected: a guide in `docs/`; revisit if the docs move to Antora.
  It is the first thing to try, from the distribution ZIP of the latest release with the published Switchyard image, so an evaluator needs neither Git, a JDK nor a build, and runs the extension, the proxy and the controller of one release (`D-165`); rejected: the sandbox first, building from a checkout for everyone, a Maven stage in the Compose build; revisit if the ZIP grows too large to download for the example.
  The ZIP's `compose.yaml` names the published Switchyard image in place of its build, and the guide's commands name the profile of each service that `docker compose up` does not start, so `podman-compose` runs the example as Docker Compose does; rejected: a second file that the ZIP's `.env` adds through `COMPOSE_FILE` and that removes the build with `!reset`, as `podman-compose` reads neither, and `--profile '*'`, which `podman-compose` ignores; revisit if `podman-compose` supports them.
  A one-shot Compose service in a helper container built from UBI minimal with `openssl` creates the certificates and secrets, and a developer mode builds the JARs on the host with Java, so the quick start needs only Docker or Podman Compose and the helper's purpose is explicit (`D-166`); rejected: `openssl` on the host, the PostgreSQL image's `openssl`, a published tools image, a Maven build in a container; revisit if UBI minimal no longer offers `openssl`.
- **R-CMP-2** (restated, 027) THE Compose example's guide SHALL walk through every option of the extension, proxy and controller that the example sets and say which ones have to match and why, as in `R-DOC-19`, then the shared secret, the encryption key that only the Keycloak nodes hold and that both clusters need, and each URL: the public URL, each cluster's URL for the proxy and controller, and the controller's URL for the extension and proxy.
  For each part, it SHALL say how to verify it before the upgrade, for example with `openssl s_client`, the status JSON, the capture report of each cluster, and a login whose session the other cluster receives.
  It SHALL show where a team adds its own provider JARs to the Keycloak image, next to the extension, and list the errors of a first run with their fix: a wrong shared secret, which answers `401`, an untrusted certificate, which fails the TLS handshake, and a different encryption key, which rejects a batch.
- **R-CMP-3** THE Compose example's guide SHALL walk through an upgrade and a rollback with `curl`, in the order of the checklist of `R-DOC-16`: install asleep, wake, clone, start `GREEN`, drain, switch, roll back, sleep; and show how to rebuild `GREEN` on a fresh clone with `docker compose`, as `R-SBX-15` does in the sandbox.
  Why: an administrator or an on-call SRE trains the commands and their order before the real window.
- **R-CMP-4** WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the Compose example, the smoke test, the helper scripts, the distribution ZIP's module or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL run a smoke test of the Compose example with the images of the current build: start it, log in through the proxy over TLS, switch to `GREEN` through `DRAINING_TO_GREEN`, refresh the token on `GREEN`, and switch back.
  It is the test of TLS on the proxy's public port; the rest of 008 is documentation and needs no test of its own.
  Why: an example that nobody runs breaks unnoticed, and a first-time administrator who copies a broken example loses trust in Switchyard.
  One smoke test in Bash with `curl` and `sed` serves Compose and Kubernetes, because a Job runs it in a minimal image without a JDK (`D-161`); when the CI runs it follows `D-169` in [CI and release](ci-and-release.md#decisions).
  Rejected: reusing the Java login code of the end-to-end tests.
  Revisit: if the script grows past a page.

### Kubernetes example

- **R-K8S-1** THE Kubernetes notes SHALL link to their manifests in `examples/kubernetes/` instead of copying them.
  The example holds the Keycloak Operator, one for both clusters, at the version of `GREEN` (`A-61`), PostgreSQL, `BLUE` and `GREEN` as `Keycloak` custom resources with the extension, the Job that clones `BLUE`'s database for `GREEN`, the public proxies, the controller and its internal Ingress, with the guide `examples/kubernetes/README.md` next to them; the notes themselves are `R-DOC-28` in [User docs](docs.md#operations-guide-kubernetes-notes).
  Why: the manifests are plain YAML with Kustomize, so `kubectl` applies them without another tool (`D-162`).
  Rejected: a Helm chart; revisit when operators ask for one.
- **R-K8S-2** (restated) WHEN the nightly workflow runs (`R-CI-9`), a push or pull request changes the manifests, the Compose example's setup, the smoke test or the CI workflow, a pull request has the label `full-ci`, or a maintainer starts the CI by hand, THE CI SHALL apply the manifests of `R-K8S-1` on a single-node minikube with the images of the current build, and run the smoke test of `R-CMP-4` against them as a Job inside the cluster, with the proxy Service's in-cluster DNS name as the public hostname, Keycloak's `--hostname` and the name in the proxy's certificate.
  Restated from 008, which named kind: since 009 the job runs on minikube with the Docker driver, from its release binary pinned by checksum, and loads the images with `minikube image load`, because minikube's hostpath provisioner accepted the `ReadWriteMany` claim that `R-K8S-3` had before 027 on a single node and kind's did not (`D-170`); a developer runs `examples/kubernetes/ci.sh` on a minikube profile.
  Why the Docker driver (`D-170`): it keeps the job in the runner's Docker without a VM, as kind did.
  Rejected: kind with the claim patched to `ReadWriteOnce` in CI; kind with its local-path provisioner's `sharedFileSystemPath` set in its ConfigMap, a small patch that depends on the provisioner version kind ships; kind with an NFS or CSI provisioner for `ReadWriteMany`; minikube with several nodes and the CSI Hostpath Driver add-on.
  Revisit: when the job needs several nodes, or when minikube's start time or memory exceeds the runner's budget.
  Amended in the capability: since 027 the controller's claim is `ReadWriteOnce` and the proxies have none (`R-K8S-3`), so the reason for minikube no longer holds, and the job stays on minikube until someone revisits `D-170`.
  When the CI runs it follows `D-169` in [CI and release](ci-and-release.md#decisions); a change to the pinned tools runs it too.
- **R-K8S-3** (restated, 027) THE Kubernetes example SHALL replace the public proxies with a rolling update without a state volume and replace the single controller with `Recreate` and a `ReadWriteOnce` state volume.
  The proxy is a `Deployment` with `maxSurge: 1` and `maxUnavailable: 0`; each role's startup, readiness and liveness probes use `/q/health/started`, `/q/health/ready` and `/q/health/live` on its management port over HTTPS.
  The controller settings do not fence a partitioned instance; an operator must fence it before forcing a replacement (`R-SBX-30`).
- **R-SBX-30** (027) THE Kubernetes example SHALL roll public proxies without a state volume and replace the single controller with `Recreate`, using a `ReadWriteOnce` state volume.
  Why: only the controller writes the state file, so overlapping controller instances would risk losing timeline entries (`L-33`).
  THE operator guidance SHALL require fencing the old controller before forcing a replacement when its termination cannot be established; these settings alone do not prevent overlap after a node partition or force deletion.
- **R-SBX-31** (027) THE Kubernetes example SHALL provide an internal Service for proxy and extension calls and an internal ingress for operator access to the controller's whole regular HTTP port, protected by network access controls or ingress authentication (user decision).
  Operators can also use port-forwarding.
- **R-SBX-32** (038) THE Kubernetes example SHALL work with the default 30-second Pod termination grace period without extending it for proxy departures.
  With the proxy defaults, the five-second shutdown delay and shared 20-second shutdown timeout leave five seconds for process and orchestration overhead.
  The shutdown work this feature adds SHALL fit inside those existing periods rather than adding another wait after the timeout.
  The example SHALL NOT rely on a Deployment rollout's success alone as proof that an old Pod has terminated or reported its departure.

### The examples' peers

- **R-SBX-29** THE Compose and Kubernetes examples SHALL configure each cluster's peer URL to reach the other cluster over TLS, while keeping the proxy route as the default until the operator chooses direct routing.
  THE examples' smoke tests SHALL wait for both clusters to report successful peer checks, then choose the direct route and return to the proxy route, verifying that both clusters report each chosen route.
  THE examples' guides SHALL explain the peer URLs and how to choose the direct route, including that the peer is unreachable until the other cluster starts.

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.
The test environments and the sandbox wake Switchyard through the proxy right after `BLUE` starts (`D-80`, in [Capture](capture.md#decisions)); the images come through `mirror.gcr.io` (`D-137`, in the [decision log](../decisions.md)).

- `D-10` Tests and sandbox run the proxy as a container on the private network, built with `ImageFromDockerfile` from `switchyard-proxy/target/quarkus-app`; the proxy starts first, so the Keycloak `--hostname` can use its mapped port, while the sandbox binds port 8080 instead (`R-SBX-7`).
  Why: on the private network, Keycloak reaches the proxy and the proxy reaches Keycloak by container name, as in a real deployment; a proxy in the test JVM would need host ports exposed in both directions and would not test the packaged application.
  Revisit: if container image builds make the test cycle too slow.
- `D-11` Tests shift the Keycloak clock with the test framework's time offset provider instead of waiting, which keeps runs fast and makes time gaps explicit; the rest of the framework is not used, because it runs one server or one cluster on one database per test.
  The test containers, never the extension's JAR and never the sandbox, get `org.keycloak.testframework:keycloak-test-framework-remote-providers` of the container's version, as its resources have no authentication and one of them runs code sent by the test.
  Why: a wait makes every run slower and the gap only as large as the wait; expiry tests would wait for minutes; an offset on one cluster also simulates clock skew between the clusters, which `C-6` says must not matter.
  The offset shifts only Keycloak's `Time`, not the database or other processes, it is JVM-wide, and a test must reset it.
  Revisit: if the framework can run two independent servers with their own databases in one test, or if a test needs only one server.
- `D-12` Container tests share one environment per test JVM with one realm and per-test users; only the end-to-end scenario gets a fresh `GREEN`; Keycloak runs from prebuilt images.
  A test that stops or replaces `GREEN` or changes the mode leaves the proxy in mode `BLUE` with both clusters running; tests that shift the clock (`D-11`) reset it afterwards and don't run in parallel with others.
  Why: about 50 seconds of each container test class went to starting the environment and only 3–5 seconds to the tests, so every new class added almost a minute; the shared environment starts once in about 40 seconds.
  Rejected: Testcontainers reuse across runs (doesn't help CI, and custom networks can't be reused); a realm per class (needs the realm on both clusters and buys little over unique users).
  Revisit: if tests start interfering through shared state, or if a test needs a configuration the shared environment can't provide.
- `D-50` The e2e module's profile `extended` runs `MultiNodeIT` and `StatelessIT`, once after the guard's task and once at the end of the milestone (`CA-10`); the default build excludes them, and later tests that need an environment of their own join them.
  Why: each adds several minutes, and few tasks change what they check.
- `D-48` `StatelessIT` runs `GREEN` 26.8.2 with `stateless` and captures there after the switch, with `BLUE` 26.6.4 applying.
  Why: no third Keycloak version, and the fallback apply of `D-40` gets covered; applying into a stateless cluster stays untested.
- `D-49` `FlowsIT` changes a user without an event through a login with a recovery code on `BLUE`, and stalls `GREEN`'s apply with a row lock held from the test.
  Why: login-time credential changes are the security-relevant changes without events, and the tests need neither test-only providers nor an LDAP server; `A-27` is verified in the Keycloak source (withdrawn since, in [Capture](capture.md#assumptions)).
- `D-81` `OperatingIT` runs the 2c scenario in the shared environment and restarts the proxy by copying its state file into a new container on the same host ports.
  Why: the scenario needs a clone and a cutover, which the shared environment has, and the clusters' `--hostname` names the proxy's host port.
  Rejected: an environment of its own; a Docker restart, which may assign new host ports.
  Revisit: if the host-port binding flakes.
- `D-95` `CompletenessIT` runs the 005 scenario in the shared environment with its own users and clients, enables events only on `BLUE`'s test realm, and leaves the proxy in mode `BLUE`.
  Why: the scenario needs a cutover and two clusters, which the shared environment offers.
  Rejected: one class per item.
- `D-118` A module `switchyard-e2e-providers`, compiled against the baseline, adds a test federation provider without import (`switchyard-test-federation`, users from its component config) and a realm resource `switchyard-test` for writes without events and verifiable credentials.
  Why: federated storage does not depend on the provider, so these steps stay independent of LDAP's mappers and edit modes (`D-49`, `D-120`).
  Rejected: the LDAP directory for these steps too; OID4VCI issuance in the test.
  Revisit: if the scenario needs mappers the test provider lacks.
- `D-119` `FederatedUsersIT` runs scenario steps 1–6, 8–11 and the second half of 7 in the shared environment; `VerifiableCredentialsIT` (extended profile, its own environment, both clusters on 26.8.2 with `--features=oid4vc-vci`) runs the first half.
  Why: `BLUE` stays on the baseline for every other test, and an own environment costs about 40 seconds.
  Rejected: restarting `BLUE` on 26.8.2, which migrates its database one way; a test-built batch, which skips capture.
  Revisit: when the baseline reaches 26.7.
- `D-120` `LdapIT` (default build) runs against one OpenLDAP directory that both clusters share, built from a pinned Alpine image with runtime-generated passwords and LDIF, in a realm of its own, `switchyard-ldap` (`realm-ldap.json`, imported by `BLUE`, cloned to `GREEN`), with one component without import (writable) and one with import, verifying `A-48` and `A-51` on both versions; the sandbox runs the same directory (`R-SBX-12`).
  Why: only a real directory shows Keycloak's LDAP provider and import behave with the wrappers; in the realm `switchyard` every unknown-user lookup and admin search would hit the directory.
  Rejected: `osixia/openldap` (unmaintained), Bitnami (no longer free), 389 Directory Server (slower setup), embedded ApacheDS (not shared by containers); components in the realm `switchyard` created by the test.
  Revisit: if the directory's startup shows in the full verify, or a milestone needs Active Directory specifics.
- `D-236` The proxy's tests wait for a condition with Awaitility (`org.awaitility:awaitility`, test scope, the version Quarkus manages, set once in the parent POM) and its default timeout of 10 seconds, not with loops of their own; the end-to-end tests keep their `Await` helper, which the environment's main code uses too.
  Why: many test classes had their own helper with a deadline and a sleep, and more had inline loops, each slightly different, and most of them reported only a timeout; Awaitility names the condition and its last value on a timeout (user decision after the CI failure of `StatusTest`).
  Rejected: a shared helper of our own in each module's tests; keeping the loops.

## Assumptions

- **A-1** The test uses Keycloak 26.6.x as `BLUE` and 26.8.x as `GREEN`, so the versions differ in their minor version and cover the supported range (`C-2`).
  The exact patch versions are pinned in the plan.
- **A-10** Developers who prefer not to use a Java launcher only need Docker or Podman and a JDK, which the build needs anyway; the scripts hide the Maven wrapper invocation.
- **A-62** A review of each page against its persona (`R-DOC-13`) is enough to check the docs; apart from `R-CI-19`, `R-CMP-4` and `R-K8S-2`, the docs have no automated test (`C-15`).
- **A-61** One Keycloak Operator on the CI's single-node cluster can manage `BLUE` and `GREEN` on two Keycloak versions within CI's resources; the plan verifies it, and falls back to one Operator per namespace.
  It holds for the example on the default upgrade path without the fallback (008's task); the single-node cluster is minikube since 009 (`D-170`), not kind as 008 wrote, and needs about 8 GB of memory locally.
  The Keycloak Operator supports one Keycloak version per Operator, so the example's guide advises an Operator per version in production.

- **A-93** (restated, 039) A Keycloak nightly image is available under the tag `nightly`, and its snapshot artifacts are published from the same build, but its version and contents can change before the release, and quay.io keeps only the latest image.
  Verified by: the pin of 030 stopped resolving within a day (user input).
  Passing tests against one nightly does not establish support for the next Keycloak version.
- **A-97** (038) The orchestrator allows the configured grace period to elapse during an orderly shutdown.
  A force deletion, node loss or a shorter operator-configured grace period may still end the process before its departure is confirmed.
  Kubernetes also counts a `preStop` hook against the grace period, and a terminating Pod may stop receiving new Service connections before its process stops.
  The five-second margin is not a guarantee against delayed scheduling, a blocking hook or a stalled process.

## Verification

| Requirements | Verified by |
|---|---|
| `R-SBX-1` … `R-SBX-7`, `R-SBX-9` | `SandboxIT` (start, the generated file, `dev/status.sh`, the issuer on the public URL, the admin console, no secret printed, stop, and the containers, the network and the file gone); `R-SBX-4` through `OperatingIT` (clone and late start) and the walkthrough |
| `R-SBX-6` final teardown | `SandboxShutdownTest` (concurrent removal, waiting for completion and continuing after a failure), `SandboxIT` (containers and network removed) |
| `R-SBX-8` | review of `docs/sandbox.md` |
| `R-SBX-10` | `SandboxIT` (`dev/wake.sh` answers with the clusters' reports, `dev/purge.sh GREEN` empties `GREEN`'s queue, `dev/preflight.sh` answers with the checks) |
| `R-SBX-11`, `R-SBX-12` | `SandboxIT` (the LDAP entries in `sandbox.env`, a login of the directory user on `BLUE`) |
| `R-SBX-15` … `R-SBX-17` | `SandboxIT`; `rebuild-green` by hand after a change to the extension |
| `R-SBX-18` | the sandbox by hand |
| `R-SBX-19` | ShellCheck; the scripts by hand against the sandbox, once with `SANDBOX_CACERT` against the Compose example |
| `R-SBX-21`, `A-62` | the review of each page against its persona |
| `R-SBX-22`, `R-SBX-23` | `SandboxIT` (the file written once and kept, the reload script answers through the controller) |
| `R-SBX-26` | `SandboxIT` |
| `R-SBX-33` | `SandboxIT` (the published ports, the JDBC URLs in the env file, a database tool's connection with its credentials, the clone of `GREEN` on the same port) |
| `R-SBX-27` | `dev/ci.sh compose`, whose smoke test switches through the scripts, and `dev/ci.sh slides-media`, which switches through `dev/cutover.sh` |
| `R-TST-1` | the full suite green with `SharedEnvironment.awaitDelivered()` before and after `R-DLV-8` changed the answer |
| `R-TST-2` | `FreezeIT` (while recording), `WriteGateTest` (`writesAreForwardedWhileAsleep`, the forwarded unknown write's metric in a scrape), `PreflightTest` (`unknownWritesWarnNamingTheirKeys`) |
| `R-TST-3` | `BuiltInRulesTest` (each line of the lists per version classified as expected, none unknown), `ScimMembersPatchTest` |
| `R-TST-4` | the shared environment's check of a login's address, issuer and redirect URIs; `XForwardedIT` (extended profile); the holds in `FlowsIT` or `DrainingIT` |
| `R-TST-7` | `SegmentFilesTest`, `SpillTest` |
| `R-TST-8` | `SpillIT` (extended profile) |
| `R-TST-9` | `EventStoreEquivalenceTest` |
| `R-TST-10` | `EventStoreScalingTest` |
| `R-TST-11` … `R-TST-17` | the tests themselves: `DrainingIT`, `MultiNodeIT`, `FlowsIT`, `SpillIT` or `SpillTest`, `EventStoreEquivalenceTest` and `RequestHoldTest`, `ApplyIT`; each task showed the test failing against a change that the test is meant to catch, such as removing the fix or the waiter's `cancel` |
| `R-TST-18` | the proxy's 16 test profiles, and its 581 tests passing with the merged profiles in either order of their classes |
| `R-TST-19` | `PreflightTest`, `NodeReporterTest` and `SwitchyardTest`, each shown failing against a temporary version |
| `R-TST-20` | `SpillTest` and `HoldTest` with their assertions unchanged, and their runtime before and after |
| `R-CMP-1` … `R-CMP-4` | the `compose` job, nightly and on a pull request that changes the example, and the guide's steps by hand; for 027's restatements `dev/ci.sh compose docs lint` and a review of the guide against the spec and the personas |
| `R-TST-22` … `R-TST-24` | The default and extended suites with 26.8.2 and the pinned nightly on the same recorded inputs, the inventory of version-specific skips with the supported paths that retain them, the full verify, the extended profile and `dev/ci.sh upgrade-paths`; the [030 plan](../specs/030-event-type-compatibility/plan.md#versions-and-evidence) records the commands, results and exclusions |
| `R-TST-25`, `A-93` | `test-keycloak-nightly.sh` (the digest step after each suite, also on failure, and its line with and without a pulled image); the summary of a dispatched run of `keycloak-nightly.yml` |
| `R-TST-26` | `EventTypesTest` |
| `R-TST-27` | `NightlyEventsIT` with the nightly; the hosted runs of `keycloak-nightly.yml` that the 030 plan records |
| `R-TST-21` | `ProxyHaIT` (extended profile: two public proxies and a controller with real Keycloak), `ProxyMembershipTest`, `ControllerClientTest`, `CaptureBarrierTest`, `ControllerHoldTest`, `ProxyRulesTest`, `RoleRoutesTest`, `RoleConfigTest` and `SwitchyardConfigTest` (extension) |
| `R-TST-28`, `R-SBX-32`, `A-97` | `ControllerShutdownLifecycleTest`, `ControllerClientTest`, `ShutdownBudgetTest`, `RoleStartupTest`, `RoleShutdownDefaultsTest`, `dev/ShutdownDefaultsCheck.java` (packaged lifecycle), `.github/scripts/test-kubernetes-diagnostics.sh`, and `dev/ci.sh kubernetes` (observed overlapping replacement, confirmed departures, applied state and traffic) |
| `R-TST-29` | `.github/scripts/test-kubernetes-diagnostics.sh` (probe and failure diagnostics), `dev/ci.sh kubernetes` (request correlation and rollout) |
| `R-TST-49` | `DirectDeliveryTest` (on a virtual clock: a first attempt without grace, coalesced signals, bounded saturation, a lost signal found by the periodic scan); `DirectDeliveryIT` (extended profile: a held peer blocks neither the request nor its committed obligation, a freed slot refills, shutdown with every slot busy); `GuardedDispatchIT` (extended profile: two nodes racing the same key); `DirectRouteIT` (drain and rollback through the proxy); `CutoverTest` |
| `R-TST-30` | `CloneBarrierTest` (extension and controller), `CloneEvidenceTest`, `NodeReportsTest`, `CloneMarkerIT` (a delayed commit holds the marker, later transactions do not), `CloneBoundaryIT` (extended profile), `OutboxIT` (`cloneOfTheOtherClusterTurnsItsEntriesIntoReceipts`), `SwitchRecoveryIT` (extended profile: a sleep with the standby offline, repeated switches in one epoch) |
| `R-TST-31` | `RecoveryIT` (the default scenario, in `verify`: work committed but not sent and work accepted before a controller restart reach the clone, and the session continues through the switch and the rollback); `WriterCaptureTest`; `WriterBoundaryIT` (extended profile, on 26.6, 26.7 and 26.8: writes commit and roll back with their obligations, a failed write commits neither row nor obligation); `OutboxIT` (`pausedProxyLeavesEntriesThatTheRelaySends`); `FederatedUsersIT`; the lost reply in `SwitchRecoveryIT` (extended profile); a change refused while the controller's epoch is unknown stays in the outbox and is sent again, in `GroupDispatchTest` (`anUnansweredSendWaitsForItsFenceWhileARejectionRetriesAfterTheBackoff`), and the same epoch recovered after a restart in `RecoveryIT`; no end-to-end step changes data on a 26.6 source while the epoch is unknown (a gap the T-440 fold found) |
| `R-TST-40` | `ReceiptGateTest`; `WriterBoundaryIT` (extended profile: `aBatchRetriedOnBothNodesAppliesOnceWithOneReceiptPerObligation`, `aReplayWithANewBatchIdAfterRestartKeepsTheTargetsNewerChange`); `SwitchRecoveryIT` (extended profile: `aReplayAfterALostConfirmationDoesNotUndoALaterChange`) |
| `R-TST-32` | `GroupDispatchTest`, `DispatchStoreTest`, `InMemoryEventStoreTest`, `OutcomeLedgerTest`, `GuardedDispatchIT` (extended profile), `DirectRouteIT`; since 040 `CrossingRefusalTest`, `SettleTest`, `ReleaseTest`, `CrossingRefusalIT`, `FinalEndingsIT` (extended profile) |
| `R-TST-50`, `R-TST-51`, `R-TST-52` | `FinalEndingsIT` (extended profile, both routes, with a controller restart, the spill, a drain and dead letters); `GroupDispatchTest` (the pace of a parked group, an end applied at once), `CrossingRefusalTest`, `SettleTest`, `SwitchEntryTest` and `SourceCutIT` (the entry waits for an accepted update of the cluster that is not serving), `PeerReadinessTest` (the direct route's check), `ReleaseTest`, `ReleaseIT` (receipts deleted once released) |
| `R-TST-53` | `SettleTest`, `WriterCaptureTest` (a later update settles a dead letter), `GroupDispatchTest` (the retry of a missing reference, its dead letter after the limit, a session behind its user, the same retry from a call of outcomes), `ReceiptGateTest` (the late copy after the stripe's lock), `ApplyIT`, `FinalEndingsIT` (a role made on `BLUE` only applies once created on `GREEN`), `SwitchRecoveryIT` (extended profile: the replay repaired by a further change) |
| `R-TST-54` | `InMemoryEventStoreTest`, `IngestionTest`, `RatesTest`, `StatusTest`, `StatusPageTest`, `StatusPageViewTest`, `ManagementRoutesTest`, `CutoverTest`, `ControllerReadinessTest`, `DispatcherTest`, `ReplicationTest`, `GroupDispatchTest`, `SpillStartTest`, `QueueFullIT` (extended profile: the refusal, no upload and no dead letter, the delivery once the cluster is back) |
| `R-TST-33` | `WireContractTest`, `ItemCipherTest`, `IngestionTest`, `ApplyResourceTest`, `ReceiptGateTest`, `DirectRouteIT`; `WriterBoundaryIT` (extended profile: `staleRelabelledUnprotectedOrPrematureWorkChangesNothing`); `SwitchRecoveryIT` (extended profile: `aBatchDelayedAcrossSleepAndWakeOrRelabelledChangesNothingOnTheFreshClone`) |
| `R-TST-34` | `OutcomeResourceTest`, `DispatchStoreTest`, `DispatcherTest`, `NodeRepliesTest`, `IngestionTest`, `InMemoryEventStoreTest`, `OutboxIT` (`outcomesNeedTheSecretAndAStaleOneIsAcknowledged`), `PublicBlockIT`, `RecoveryIT` |
| `R-TST-48` | `NodeRepliesTest`, `NodeReportsTest`, `OutcomeLedgerTest` (each busy state keeps only its own direction from idle), `GroupDispatchTest` (stranded groups retried only on a fresh idle report) |
| `R-TST-35` | `CycleStoreTest`, `InMemoryEventStoreTest`, `PurgeTest` (a refused purge changes neither ID), `DispatchClaimIT` (extended profile); `SwitchRecoveryIT` (extended profile: `aSleepEndsTheEpochsWorkAndAControllerWithoutItsStateFollowsTheSleepAndTheWake`, `anAcceptedPurgeRedeliversTheOutstandingChangeAndARefusedOneChangesNothing`) |
| `R-TST-47` | `SpillTest`, `CutoverCheckTest` (`SPILL_FAULT` refuses even a forced switch); `SpillIT` (extended profile: `anUnreadableSpillStopsOnlyItsQueueUntilARestartAfterWhichTheSourcesSendTheirChangesAgain`) |
| `R-TST-36` | `OutcomeLedgerTest` (only the full direction pauses until its source acknowledges), `DispatchStoreTest`; `WriterBoundaryIT` (extended profile: `aRejectedLaterItemCommitsNothingOfItsBatch`, `aFailedChangeCommitsNeitherTheReceiptNorAnyOtherChangeOfItsBatch`) |
| `R-TST-42` | `OutcomeResourceTest`, `DispatchStoreTest`, `OutcomeLedgerTest`, `DeliveryTest` and `StatusTest` (entry, user and session IDs, no resync body), `OutboxIT` (`deadLettersAreRequeuedAndRemovedWhileLaterChangesGoThrough`), `DrainingIT` (requeue by the named entries, removal of the entries a forced cutover names) |
| `R-TST-37` | `GroupDispatchTest` and `DispatchStoreTest` (a controlled clock at a non-default grace boundary, a missing against a failed outcome, the fence and the retry budget), `IngestionTest` |
| `R-TST-43` | `SwitchEntryTest`, `CutClientTest`, `SourceCutTest`, `CutResourceTest`, `SourceCutCheckTest`, `SourceCutIT`, `CutoverTest`, `RecoveryIT` |
| `R-TST-46` | `ClosingCheckTest`, `SourceCutTest`, `SourceCutIT`, `CutoverTest`; `SwitchRecoveryIT` (extended profile: `closingWaitsForAnUndispatchedChangeAcrossAControllerRestartInBothDirections`) |
| `R-TST-38` | `SourceCutCheckTest`, `SourceCutIT` (`timesTheRefreshSummaryAgainstTheExactCount`), `GroupDispatchTest`, `NodeReportsTest`, `StatusTest` |
| `R-TST-45` | `NodeReportsTest` (shrinking, steady and growing backlogs, no confirmations, too few samples), `CutoverTest` (a request checks fresh evidence), `AdviceTest`, `StatusTest`, `StatusPageTest`, `StatusPageViewTest` |
| `R-TST-39` | `RouteRecoveryTest` (each crash point), `DecisionWriterTest`, `StateStoreTest`; `SwitchRecoveryIT` (extended profile: `aControllerWithoutItsStateResumesAnExpiredDrainAndAdoptsARollback`, `aSleepEndsTheEpochsWorkAndAControllerWithoutItsStateFollowsTheSleepAndTheWake`) |
| `R-TST-44` | `ItemCipherTest`, `OutboxIT`; `WriterBoundaryIT` (extended profile: `aSealingFailureRollsBackItsWriter`, `anImmediateEventAndASingleUseWriteSurviveTheRollbackInGroupsOfTheirOwn`) |
| `R-TST-41` | `SchemaIT` (extended profile: a fresh and an existing database, 26.6 included, restarts and upgrades, `validate` and `manual`), `DecisionWriterTest` and `FileStateStoreTest` (the first publication) |
| `R-K8S-1` … `R-K8S-3`, `A-61` | the `kubernetes` job, nightly and on a pull request that changes the example; review of the notes' links |
| `R-K8S-3`, `R-SBX-30`, `R-SBX-31` | `dev/ci.sh kubernetes` (the roles, the Service, the Ingress, the volume, `Recreate` and the proxies' rolling update under load), `RoleRoutesTest` (the protected controller port and the management endpoints); review of the fencing and the port-forward in the guides |
| `R-SBX-28` | `dev/ci.sh lint`; the scripts ran against the sandbox once, by hand |
| `R-SBX-29` | `dev/ci.sh compose kubernetes` (including the Kubernetes import job before choosing the direct route) |

## History

- [001](../specs/001-walking-skeleton/spec.md) added the sandbox on the tests' environment (`R-SBX-1` to `R-SBX-9`), with `D-3`, `D-10`, `D-11` and `D-12`.
- [003](../specs/003-multi-node/spec.md) added the extended profile (`D-50`, `CA-10`) and the test environments of `D-48` and `D-49`.
- [004](../specs/004-operating/spec.md) added the scripts to sleep, wake and purge (`R-SBX-10`), with `D-81`; [005](../specs/005-completeness/spec.md) added `D-95`.
- [006](../specs/006-federated-users/spec.md) added the generated encryption key and the LDAP directory (`R-SBX-11`, `R-SBX-12`), with `D-118` to `D-121`.
- [007](../specs/007-release/spec.md) added the debug ports and the progress lines (`R-SBX-13`, `R-SBX-14`), which [CI and release](ci-and-release.md) holds.
- [008](../specs/008-adoption/spec.md) added the Compose example (`R-CMP-1` to `R-CMP-4`), the Kubernetes example (`R-K8S-1`, `R-K8S-2`, `A-61`) and the sandbox's `rebuild-green`, console, passwords, theme, helper scripts and guide (`R-SBX-15` to `R-SBX-21`, withdrawing `R-SBX-20`), with `D-160` to `D-166`.
- [009](../specs/009-hardening/spec.md) added `R-TST-1` and the proxy's rolling update in the Kubernetes example (`R-K8S-3`), moved the example's CI job from kind to minikube (`D-170`), and restated `R-SBX-10` with the preflight check.
- [011](../specs/011-metrics/spec.md) added Prometheus and Grafana and the checks of the metrics' names (`R-SBX-24`, `R-SBX-25`, `R-TST-5`, `R-TST-6`), which [Observability](observability.md) holds.
- [013](../specs/013-completeness/spec.md) added `R-TST-4`, with `D-211`.
- [015](../specs/015-security-gaps/spec.md) added the sandbox's rules file and its reload script (`R-SBX-22`, `R-SBX-23`) and `R-TST-2` and `R-TST-3`, with `D-201`.
- [018](../specs/018-queue-spill/spec.md) added the sandbox's small queue (`R-SBX-26`) and the spill's tests (`R-TST-7`, `R-TST-8`), with `D-231`.
- [019](../specs/019-queue-complexity/spec.md) added the equivalence and the scaling test (`R-TST-9`, `R-TST-10`), with `D-261` and `D-262`.
- [022](../specs/022-cutover-body/spec.md) added the cutover's body in `dev/cutover.sh` (`R-SBX-27`).
- [023](../specs/023-review-findings/spec.md) closed the gaps of seven tests (`R-TST-11` to `R-TST-17`), with `D-277`.
- [025](../specs/025-proxy-packages/spec.md) shortened the tests' runtime (`R-TST-18` to `R-TST-20`), with `D-298` to `D-300`.
- The proxy's tests moved to Awaitility (`D-236`) after a CI failure of `StatusTest`, on the user's decision.
- [026](../specs/026-durable-replication/spec.md) added `dev/route.sh` and `dev/outbox.sh` with their walkthroughs, and the examples' peers with the route in their smoke test (`R-SBX-28`, `R-SBX-29`).
- [029](../specs/029-node-departure/spec.md) verified the Kubernetes import job and direct-route smoke test with orderly departures (`R-SBX-29`).
- [027](../specs/027-proxy-high-availability/spec.md) split the process into public proxies and a controller: restated the sandbox (`R-SBX-2`, `R-SBX-22`, `R-SBX-26`), the Compose example (`R-CMP-1`, `R-CMP-2`) and the Kubernetes example (`R-K8S-3`), added the controller's deployment and access in the Kubernetes example (`R-SBX-30`, `R-SBX-31`) and the tests of several proxies (`R-TST-21`), and amended the reason of `R-K8S-2`; during 027 the sandbox's final teardown also became concurrent (`R-SBX-6`).
  In the capability, `R-K8S-1` was amended to list the public proxies, the controller and its internal Ingress.
- [030](../specs/030-event-type-compatibility/spec.md) added the tests against a pinned Keycloak 27 nightly (`R-TST-22` to `R-TST-27`, `A-93`) and folded `D-333` into `R-TST-27`; `D-335` stays in the decision log, as it shapes the CI too.
- [031](../specs/031-recoverable-recording-and-replication/spec.md) added the tests of recoverable recording and replication with their rules (`R-TST-30` to `R-TST-49`); it restated and withdrew nothing here and folded no decision into this file.
- [038](../specs/038-coordinated-shutdown/spec.md) added the coordinated-shutdown checks and Kubernetes grace-period requirement (`R-TST-28`, `R-SBX-32`, `A-97`).
- [039](../specs/039-unpinned-keycloak-nightly/spec.md) restated `R-TST-25` and `A-93` for the moving nightly; `D-385` supersedes `D-335` and remains in the decision log.
- [040](../specs/040-final-endings/spec.md) added the tests of the final endings (`R-TST-50` to `R-TST-52`) and restated `R-TST-32` with its refusals; at the fold, `R-TST-9`, `R-TST-33`, `R-TST-36` and `R-TST-48` were restated without the drops, the echo, the superseded items and the refusal behind a spill that 040 withdrew; it folded no decision into this file.
- [041](../specs/041-final-endings-follow-ups/spec.md) added the sandbox's fixed database ports (`R-SBX-33`) and the tests of the follow-ups of final endings (`R-TST-53`, `R-TST-54`), and restated `R-TST-46` without clearing the controller's list; the fold also restated `R-TST-20` without the list, and records the plan's reading of "the tests SHALL show" (`D-406`).
