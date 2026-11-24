# Agent instructions

Switchyard enables zero-downtime blue-green minor and major upgrades of Keycloak with bidirectional rollback.
Two independent clusters, `BLUE` and `GREEN`, stay synchronized for users and sessions through a Keycloak extension (`switchyard-spi`) and a Quarkus proxy.
The proxy also switches public traffic between them.

This repository is developed spec-driven, following the GitHub Spec Kit flow: constitution → specification → technical plan → tasks → implementation.
The specifications are the source of truth, and the code follows them.

## Read first

- `docs/prfaq.md`: press release and FAQ that state the goal and what success looks like.
  Keep it current when a decision changes the goal, the scope or what users experience.
- `docs/architecture.md`: the mental model and how Switchyard works inside Keycloak and the proxy; `docs/operations.md` covers deployment, configuration, behavior and what operators observe.
  Keep Keycloak internals in the architecture guide, not in the operations guide.
- `.spec/constitution.md`: non-negotiable rules (`C-*`).
- `.spec/specs/NNN-<feature>/spec.md`: EARS requirements (`R-*`), scope, assumptions (`A-*`) and open questions for one feature.
- `.spec/specs/NNN-<feature>/plan.md`: technical plan, design decisions (`D-*`) and the requirement → test mapping.
  Created after the spec is approved.
- `.spec/specs/NNN-<feature>/tasks.md`: ordered, atomic tasks (`T-*`) with their checkboxes.
  Created after the plan is approved.
- `.spec/decisions.md`: cross-feature decision log (`D-*`), deviations (`DV-*`) and constitution amendments.
  Created with the first plan.
  Every decision and deviation records why it was made, the alternatives it rejects, and when to revisit it, so it can be reconsidered later.
- `.spec/known-limitations.md`: the current known limitations (`L-*`) across all milestones, each with its source spec and status.
  A spec introduces new entries here and lists their IDs; a milestone or Keycloak version that removes one updates its status.
- `.spec/keycloak-follow-ups.md`: improvements to Keycloak (`KF-*`) that would remove workarounds or limitations, each with its upstream status.
- `.spec/personas.md`: the people who meet Switchyard, what each needs and which spec covers it.
  A spec names the personas it serves; a review or walkthrough checks a change against them.

Current feature: `.spec/specs/007-release/` (release, tasks approved; in implementation), `.spec/specs/010-public/` (ideas for when the repository is public, spec draft), `.spec/specs/011-metrics/` (Milestone 2g, spec draft), `.spec/specs/012-canary/` (canary routing, future milestone, spec draft), `.spec/specs/013-completeness/` (Milestone 2i, spec draft) and `.spec/specs/014-developer-guide/` (developer guide for contributors and agents, spec draft); previous: `.spec/specs/009-hardening/` (hardening for operators and security review, accepted), `.spec/specs/008-adoption/` (adoption docs, accepted), `.spec/specs/006-federated-users/` (Milestone 2e, accepted), `.spec/specs/005-completeness/` (Milestone 2d, accepted), `.spec/specs/004-operating/` (Milestone 2c, accepted), `.spec/specs/003-multi-node/` (Milestone 2b, accepted), `.spec/specs/002-single-upgrade/` (Milestone 2a, accepted) and `.spec/specs/001-walking-skeleton/` (Milestone 1, accepted).

## Milestones

- Milestone 1, walking skeleton: in-memory queue, cutover routing, minimal user and session sync, an end-to-end Testcontainers test, and a developer sandbox built on the same Testcontainers environment.
- Milestone 2, hardening, in nine parts:
  - 2a, correct for one real upgrade: trusted `Forwarded`, `USER_DELETE` and event-based user changes, full user fidelity, offline sessions, manual resync of batches Keycloak could not send, and a spike measuring the multi-node race.
  - 2b, high risk: multi-node race guards, dirty tracking, stickiness for other flows, a per-request hold.
  - 2c, operating: a recording and sleeping mode per cluster, so an administrator can add Switchyard to the infrastructure asleep and the proxy can stay in place between upgrades, the proxy's mode persisted in a local file, so a restarted proxy routes to the right cluster, the source Keycloak version in every batch, OpenTelemetry tracing that shows the added latency, a queue purge, and a read-only status page (`D-53`, `D-64`, `D-65`, `D-69`, `D-83`, `D-84`).
  - 2d, completeness: capture of credential writes through a wrapped `UserProvider`, service-account sessions with refresh tokens, and stored event mirroring (`D-54`, `D-58`, `D-68`, `D-69`).
  - 2e, federated users and closing gaps: users of a user federation without import, whose credentials, required actions, role and group mappings and other local data Keycloak keeps in `UserFederatedStorageProvider` (`L-24`, `D-96`); verifiable credentials of users with and without a stored row (`D-103`); capture of all writes through the wrapped user provider and its user models (`L-21`, `D-98`); user capture only through these proxies, without the login, refresh, event and cache invalidation paths (`D-100`); the race guard's lock for users without a stored row, through their row in `FEDERATED_USER` (`L-18`, `D-99`); end-to-end encryption of each item's body with a key that only the Keycloak nodes hold, last (`TM-2`, `D-97`, order in `D-102`).
  - 2f, security gaps: the proxy refuses changes to UMA permissions while a cluster records, the resources that users own, the permissions they share, the requests they receive and the user-managed policies, which Keycloak keeps in the authorization store and Switchyard does not replicate (`L-26`, `D-185`); the proxy enforces the freeze on structural edits, refusing writes to the admin REST API outside user data and dynamic client registration while a cluster records (`L-27`, `D-126`).
  - 2g, metrics: a counter of the items each node sends, per type and capture state, also while asleep, and the size of each batch sent, on Keycloak's metrics endpoint, so operators can size the queue before they wake Switchyard, and the proxy's queue, delivery and replication lag on its management interface (`D-122`, `D-125`, [011](.spec/specs/011-metrics/spec.md)).
  - 2h, can wait: transient sessions; the diff-based apply is dropped (`D-101`).
  - 2i, completeness: Switchyard fits into existing setups, starting with the proxy sending `Forwarded` or `X-Forwarded-*` headers to the clusters, symmetric to what it accepts, so an administrator can take the proxy out again without reconfiguring Keycloak ([013](.spec/specs/013-completeness/spec.md)).
- Milestone 3, queue on disk: a spill of each target's queue to local files as cheap storage, not persistence, and a graceful stop that delivers or saves the queue (`D-131`).
- Future milestone, not scheduled: canary routing, where the proxy sends chosen traffic to the cluster that does not serve the rest, by client IP address, a cookie, a user ID or chosen session IDs, so a new version can be tried before the switch (`D-129`, [012](.spec/specs/012-canary/spec.md)).
- Future milestone, not scheduled: capture of structural edits, starting with clients, through wrapped providers and model proxies as in 2e, to shorten the freeze on structural realm, client, role and group edits (`C-14`, `D-105`).
- Not planned: rolling updates of the proxy and several proxy instances while Switchyard records; the proxy runs as a single instance then, and is replaced, or runs as several instances, only while Switchyard sleeps (`D-60`, `D-130`).
- Phase 2, future: differential token and HTTP analysis.
  Leave room for it, but do not implement it.
- Future enhancement, not scheduled: markers signed with an HMAC under a key the proxy keeps in memory, so a client cannot forge a route to the drained-from cluster (`D-132`, `TM-5`).
- Future idea, not scheduled: replication of authentication sessions and authorization codes, so a switch needs no draining; a spike decides first (`D-133`).
- Future idea, not scheduled: routing fields encrypted deterministically under the item key, so single-use records can be resynced and the proxy's log holds no clear IDs (`D-179`).
- Future idea, not scheduled: an endpoint that marks a proxy instance not ready, so an operator narrows several instances to one at the load balancer before waking Switchyard (`D-180`).
- Future idea, not scheduled: separate secrets for the extension and the proxy and for operators on the proxy's management interface, as they grant different capabilities (`D-181`).
- Future enhancement, not scheduled: user capture at a finer grain, per changed field or relation, to send less data, once the proxies of 2e prove reliable (`D-101`).
- Future enhancement, not scheduled: `switchyard.*` options for every Quarkus property an operator needs, such as ports, TLS and tracing, so Switchyard can set opinionated defaults and validate them (`D-79`).

Don't implement anything from a later milestone while working on an earlier one.

## Module layout

- `switchyard-common`: pure Java wire contracts, no Keycloak, Quarkus or Vert.x dependencies.
- `switchyard-spi`: Keycloak provider JAR; Keycloak dependencies are `provided`, and only `switchyard-common` is shaded.
- `switchyard-proxy`: Quarkus 3.40 LTS reverse proxy, event queue and management interface.

## Ignore

- `attic/` is history only: do not read, search, update or rely on anything in it, and exclude it from greps and reviews, unless the user explicitly asks for a file in it.
  Everything relevant from it has been carried into `.spec/`.

## Rules of engagement

- Follow the phase gates: don't write the plan before the spec is approved, the tasks before the plan is approved, or code before the tasks are approved.
  Stop for review at each gate.
- Work on one task at a time, in task order.
  Don't start a task whose prerequisites are open.
- If code and spec disagree, stop and report it.
  Do not silently change behaviour, and do not edit `.spec/` or tick task boxes unless the task says so.
- Commit regularly and automatically, without waiting to be asked, at each meaningful step: a spec, plan or task list draft or revision, each completed task once the full verify is green, and each fix.
  Keep each commit focused on one logical change with a message that explains why.
  When sub-agents do the work, they prepare the change and report; the coordinator commits.
- Commit locally, but push only after the maintainer agrees to that push; this includes force-pushes, which also rewrite `main` for everyone else.
  A task that needs CI runs on `main`, as the release automation of 007 did, asks for that agreement once for the task.
- Spec work (constitution, spec, plan, tasks, PRFAQ, and reviews of them) may run in the main loop; a sub-agent for spec work uses Opus, currently `claude-opus-5.5`.
  Coding and testing sub-agents always use Sonnet, currently `claude-sonnet-5.5`.
- Tasks that depend on Keycloak internals (SPI, sessions, credentials, transactions) run in the main loop, because most of their time goes to builds and source research, and mistakes show up late.
  Well-specified tasks with fast tests, such as the Quarkus and Vert.x proxy tasks, go to Sonnet sub-agents, in parallel when they do not depend on each other; the coordinator reviews and commits.
- Keep the release notes current: a change that users or operators notice, such as an option, an endpoint, a code, a behaviour, a fix or an upgrade step, adds its line to `docs/release-notes/<next version>.md` in the same commit, under Highlights, Fixes, Upgrading or Known issues.
  A feature's last task reviews the release notes against the feature's commits before the feature is accepted.
- Keep `docs/threat-model.md` current: update it in the same change when a task adds or changes a trust path, an endpoint, replicated data, a limitation or a mitigation, and remove threats that no longer apply.
  Threat IDs (`TM-*`) are never reused; a removed ID stays retired.
- Commits are signed off (`git commit -s`).
- Commits from the last 60 minutes that are not pushed to `main` may be amended, squashed or reworded without asking.
  Squash a commit into an earlier one when it only fixes, rewords or completes that change, so each commit stays one logical change with one reason; keep it separate when it records its own decision or reason.
- Never commit `attic/` additions or IDE files (`.idea/`).
- No secrets, keys or certificates in the repository; the dev environment and tests generate them at runtime (git-ignored `dev/.generated/` or in memory).
- Pull Docker Hub images through Google's mirror (`mirror.gcr.io/library/postgres`, `mirror.gcr.io/jaegertracing/jaeger`), never from Docker Hub directly; images with a registry of their own, such as `quay.io/keycloak` and the Red Hat Hardened Images on `registry.access.redhat.com/hi`, come from that registry, because Docker Hub limits pulls (`D-137`).
- Never use bash `/dev/tcp` sockets (for example `exec 3<>/dev/tcp/host/port`), not in scripts and not in ad hoc probes: endpoint security flags them as a reverse shell and quarantines the machine.
  Use `curl`, or small Java programs run inside containers that have no `curl`.

## Build and verify

- JDK 25 runs the build locally and JDK 21 in CI; all modules compile with `--release 21`: `export JAVA_HOME=$HOME/.jdks/corretto-25.0.4.1`.
- The POM's version stays `999.0.0-SNAPSHOT` on `main`; only the release workflow sets a release version, on a release branch.
- `-Dkeycloak.blue.version=…` and `-Dkeycloak.green.version=…` choose the Keycloak versions of the end-to-end tests; the supported versions and upgrade paths are in `.github/supported-versions.json`.
- Full verify, once the build exists: `./mvnw -B verify` from the repository root.
  It includes the Testcontainers end-to-end tests, which need a running Docker or Podman socket.
- `-Dswitchyard.debug=true` opens a debug port in the proxy and each Keycloak container of the end-to-end tests; the test log names the mapped port.
  `dev/sandbox.sh --debug` does the same on fixed ports: `BLUE` 8086, `GREEN` 8087, the proxy 8088.
- Extended tests (`C-15`): `./mvnw -B verify -Pextended`, run only where the feature's plan says and at the end of a feature's implementation.
- Markdown checks, as in CI: `npm ci`, `npx markdownlint-cli2`, `lychee --no-progress '**/*.md'` and `java .github/scripts/CheckIds.java`.
- Workflow and script checks, as in CI: `actionlint`, `zizmor .github/` and `shellcheck .github/scripts/*.sh dev/*.sh examples/smoke-test.sh examples/compose/setup/setup.sh examples/compose/clone/clone.sh examples/kubernetes/ci.sh switchyard-e2e/src/main/resources/ldap/start.sh`.
- The Maven wrapper (script only, no JAR) pins the Maven version in `.mvn/wrapper/maven-wrapper.properties`, so no local Maven installation is needed.
- Tests either verify behaviour or explore, for example a spike or a first proof of an environment.
  Remove a test, or fold it into another one, when it no longer serves a purpose, such as when a later test covers the same behaviour, so developer iterations stay fast.
- Watch the test runtime and report it after each full verify.
  Raise it with the user when the full verify exceeds 5 minutes, or a single test class runs longer than a minute beyond its environment startup.
  Most of the runtime is starting the container environment, which all container test classes share (`D-12`, about 40 seconds once per run).
  New container tests use their own users and sessions on it and leave the proxy in mode `BLUE` with both clusters running.
- Don't keep working files in `/tmp`.

## Style

- Markdown: one sentence per line.
- Write Switchyard with a capital S in prose; identifiers, paths, options and span names keep their case.
- The user-facing docs call the provider JAR from `switchyard-spi` the Switchyard extension, or the extension; the specs keep "SPI" for it.
- The operations guide describes what operators set and observe, not internal wiring; Keycloak internals belong in the architecture guide.
- Comment only code that needs it.
