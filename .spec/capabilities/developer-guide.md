# Developer guide

Status: living; migrated from 014 (`D-278`).

This is the current contract of how a contributor learns to change Switchyard from the repository alone: the developer guide under `docs/development/`, the links to it from `CONTRIBUTING.md` and `AGENTS.md`, the scripts that run CI's jobs locally, the checks of `CheckIds.java`, and the handover between sessions.
It started as the [014 spec](../specs/014-developer-guide/spec.md), which is now frozen history; a change to these requirements edits this file, and its feature adds only a delta, as the [recipe](../../docs/development/recipes/new-requirement.md) says.
A requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-DEV-n`)", and none of these means it is live.
A **Why** under a requirement holds the decision that shaped it, with its ID, so the ID in the code still resolves.

## Goal

A contributor who starts without the history of earlier work, a human who joins or an AI agent in a new session, can make a correct change in the repository's way from the repository alone.
Before 014, one long conversation held much of this knowledge: where the code for a concept lives, the steps of recurring changes, how to research Keycloak's internals, the test conventions, and the pitfalls already found.

Personas: the [contributor without the history](../personas.md#contributor-without-the-history), and the [new contributor](../personas.md#new-contributor), who reads the same guide.

## Scope

The code lives in `docs/development/` (the developer guide), `CONTRIBUTING.md` and `AGENTS.md`, with the tooling in `dev/ci.sh`, `.github/scripts/`, `.github/tools.env` and `.github/workflows/`, and the check of the proxy's packages in its `ArchitectureTest`.

In scope:

- A developer guide of one page per topic under `docs/development/`, and links to it from `CONTRIBUTING.md` and `AGENTS.md`.
- Keeping what an agent needs only for some changes out of `AGENTS.md`.
- A script per CI job, which `ci.yml` and a local script both call.
- The next free ID of each kind from `CheckIds.java`.
- A rule for handing over work between sessions and contributors.
- The proxy's packages, one per capability, and the test that keeps the imports between them ([025](../specs/025-proxy-packages/spec.md)).

Out of scope:

- The contributing guide's build, test and pull request instructions, which [007](../specs/007-release/spec.md) specified and which stay in `CONTRIBUTING.md`.
- The concepts of the architecture guide, which the developer guide links to and does not repeat.
- Behaviour of the extension or the proxy.
- Publishing the docs as a website ([010](../specs/010-public/spec.md)).

## Terms

- **Recipe**: the ordered list of places that one kind of change touches, each with the test or check that covers it.
- **Handover**: the state of a feature that the next session or contributor needs to continue: the next step and the open questions.

## Requirements

### Developer guide (docs)

- **R-DEV-12** THE developer guide SHALL consist of these pages under `docs/development/`, each on one topic, so a reader opens only the page that a change needs:
  - `README.md`, the index: one line per page that says when to read it;
  - `code-map.md` (`R-DEV-1`);
  - `recipes/`, one page per recipe (`R-DEV-2`), named after the change, such as `new-item-type.md`, `new-proxy-endpoint.md`, `new-option.md`, `new-keycloak-minor.md` and `new-requirement.md`;
  - `keycloak-research.md` (`R-DEV-3`);
  - `testing.md` (`R-DEV-4`);
  - `pitfalls.md` (`R-DEV-5`);
  - `keeping-docs-current.md`, which documents a change updates in the same change and what a feature's last task reviews (added with `D-278`; it holds the rules that `AGENTS.md` carried).

  Why: an agent reads only the page its change needs, so moving text out of `AGENTS.md` saves context instead of moving the cost to one long page (user decision); for the same reason each recipe has a page of its own (`D-186`).
  Rejected: one page for the whole guide; one page for all recipes.
  Revisit: if a recipe stays under ten lines.
- **R-DEV-13** EACH page of the developer guide SHALL start with one sentence that says which changes need it, SHALL link to the other pages and guides instead of repeating them (`R-DEV-6`), and SHALL name packages, not classes, so a renamed class does not leave a page stale.
  Why: packages change seldom, so the code map, the recipes and the other pages stay light and need no check that named classes exist; a reader finds the class within the package (user decision).
- **R-DEV-1** THE developer guide SHALL contain a code map: per module, the main packages and what each holds, and the path of one captured change from the extension's capture through the proxy's queue and delivery to the other cluster's apply, each step naming its package.
- **R-DEV-2** THE developer guide SHALL contain a recipe for each of these changes: a new item type, from the wire contract to the capture, the apply, the proxy, the tests, the reference and the threat model; a new endpoint, status code or refusal of the proxy; a new option of the extension or of the proxy; a new supported Keycloak minor release; and a new requirement or decision, including restating or withdrawing one of an earlier spec; each recipe that users or operators notice SHALL end with its line in the coming release notes.
  The recipe for a new supported Keycloak minor release SHALL include a review of the `KF-*` follow-ups, since an upstream fix can remove a workaround, of the `L-*` limitations that name a Keycloak version, of the architecture guide's table of internals and of the pitfalls (`R-DEV-5`).
- **R-DEV-3** THE developer guide SHALL describe how to research Keycloak's internals: checking out the sources of each supported version outside the repository, finding the casts, transactions and caches that matter to a change, and recording a difference between versions in the architecture guide's table of internals and a needed change in `.spec/keycloak-follow-ups.md`.
- **R-DEV-4** THE developer guide SHALL describe the test conventions: the shared environment of the end-to-end tests and the state a test leaves behind, the helpers for users, logins and waiting for delivery, when a test belongs to the extended profile, the runtime budget, and when a test is removed because another covers it.
- **R-DEV-5** THE developer guide SHALL list the pitfalls that cost much effort or changed the design, each with its symptom, why it happens and a link to the decision that resolved it, such as Keycloak casting a provider or a model to its own class, which led to the model proxies (`D-98`), the race between the nodes of one cluster, which led to the row lock (`docs/spike-multi-node-race.md`), and the user cache that the `stateless` feature disables, so Keycloak sends no invalidations (`L-21`); a contributor who hits such a pitfall SHALL add it in the same change.
  A pitfall that a script, a check or a test helper now prevents, such as a stale extension JAR in `target/`, a time-based one-time password used twice, or an image pulled from Docker Hub, does not belong in the list: the code is its remedy.
- **R-DEV-6** THE developer guide SHALL link to the architecture guide for concepts and to `.spec/` for requirements and decisions instead of repeating them, so that each fact has one home.
- **R-DEV-7** `CONTRIBUTING.md` and `AGENTS.md` SHALL link to the developer guide; `AGENTS.md` SHALL keep only the rules that an agent follows in every session, such as the phase gates, commits, style and the commands it must not run, and a pointer to each guide, and the developer guide SHALL take over what an agent needs only for some changes: the module layout goes to `code-map.md`, the milestones to `.spec/roadmap.md`, beside the known limitations and the decisions, and the build and test commands, which `CONTRIBUTING.md` already holds, leave `AGENTS.md` except the rules an agent follows when it runs them, such as the JDK, the runtime budget and where working files go.
  Why the roadmap: the milestones are planning state that changes with specs and decisions, like the known limitations, while the developer guide describes how to change the code (user decision, `D-186`).
  Rejected: the milestones in the developer guide.
- **R-DEV-14** `AGENTS.md` SHALL hold a table from the kind of change to the page of the developer guide that an agent reads before it starts, so it opens the page without reading the index.
- **R-DEV-18** `AGENTS.md` SHALL tell agents to look up an ID, such as `D-*`, `L-*`, `R-*`, `TM-*` or `KF-*`, by searching for it, and to read `.spec/decisions.md`, `docs/reference.md` and the accepted specs only in the parts that a search finds, not whole.
  Why: these files hold one entry per line or row, so a search returns the whole entry, and reading them whole costs more context than the rest of a session's reading; it is a rule for every session, so it belongs in `AGENTS.md`, not in the developer guide.
  Why: an agent reads `AGENTS.md` whole at the start of every session, so each line there costs context in every session, while it reads a page of the developer guide only when its change needs it; a rule that must hold whatever the change stays in `AGENTS.md`, since an agent may not follow a link before it acts.

### Tooling

- **R-DEV-8** THE repository SHALL provide a script under `dev/` that runs the jobs of CI locally, the verify, the upgrade paths of `.github/supported-versions.json`, the Compose and Kubernetes examples, and the lint, documentation and sign-off checks, each selectable on its own, and that prints one line per job with its result and duration.
  Why: `dev/ci.sh` fails a job whose tool is missing instead of skipping it, so a green run means every selected job ran (`D-188`).
  Rejected: skipping the job, since a green line would hide a job that did not run.
- **R-DEV-15** EACH job of `.github/workflows/ci.yml` SHALL keep only its setup, such as the checkout, the JDK, the cache and the uploads, and call one script under `.github/scripts/` for its work, which the local script of `R-DEV-8` calls too, so the two cannot drift; the local script SHALL check that the tools a job needs are installed instead of setting them up.
  Why: nothing can drift and nothing is parsed, and each job runs and debugs locally, as `examples/kubernetes/ci.sh` already did (user decision).
  Rejected: the local script reading `ci.yml`, which breaks on GitHub's actions and variables; repeating its commands with a check that compares shell text.
  lychee and actionlint are downloaded pinned with a checksum instead of run through their actions, so CI and `dev/ci.sh` call the same binaries (`D-187`).
  Rejected: keeping the actions, since their work would stay outside the scripts.
  Revisit: if a pinned download needs more upkeep than the action.
- **R-DEV-22** THE version, and where the tool publishes one the checksum, of each tool that CI and the local script download instead of taking from an action or a manifest SHALL be kept in one file under `.github/`, which both read, and WHEN a newer release of such a tool has been out for 7 days, A weekly workflow SHALL open an issue that names the tool, the pinned and the new version, unless one is open already, since Dependabot updates only the pinned actions.
  Why: the tools pinned outside actions and manifests go stale without notice (user decision, `D-192`); the file is `.github/tools.env`.
  Rejected: manual upkeep; Renovate, which would add a second bot with its own configuration and permissions next to Dependabot.
  Revisit: if Dependabot learns to update versions in arbitrary files, or if the issues pile up unhandled.
- **R-DEV-9** WHEN `CheckIds.java` passes, THE check SHALL print the next free number of each kind of ID, such as `D-`, `L-`, `A-` and `KF-`, and of each requirement prefix.
  Why: the next free number counts every occurrence of an ID, not only its definition, so retired and withdrawn IDs are never handed out again (`D-191`).

### Proxy packages

- **R-DEV-23** THE proxy's main classes SHALL sit in these packages below `org.keycloak.switchyard.proxy`:
  - `common`, for the classes that several capabilities use and that import no other package of the proxy;
  - one package per capability file: `routing` (routing and cutover), `freeze` (write freeze), `queue` (queue and delivery), `state` (state and status) and `ingestion` (ingestion and nodes);
  - the root package `org.keycloak.switchyard.proxy` itself, for the classes that read or wire every capability, such as the management routes, the preflight check, the status response, the advice, the bean producers and the build info meter; a readiness check of one capability sits in that capability's package.

  Why the readiness splits into one check per capability (`D-295`): SmallRye Health is ready only when every check is, so the status of `/q/health/ready` does not change, and no class of the root package needs to read three capabilities for it (user input).
- **R-DEV-24** THE imports between the proxy's packages SHALL follow these rules:
  - `common` imports no other package of the proxy;
  - a capability package imports `common` and the capability packages that the code map lists for it, and never the root package;
  - the root package imports any package.

  Why one direction, `state`, then `queue` and `freeze`, then `routing`, then `ingestion` (`D-292`): it is the order the code already had once the restructurings removed the imports into the root package and the two cycles through `CaptureMonitor`; a fixed order gives a cycle check that holds, and `ArchitectureTest` checks it as one layered rule of ArchUnit, whose order rules out a cycle (user input).
  Rejected: allowing each import that existed, which keeps cycles; one package for `state` and `ingestion`, which the order makes unnecessary; one rule per kind of import and a separate cycle check, which the layered rule says in one.
  Revisit: when a change needs an import against the order (`R-DEV-26`).
  Each package registers its meters in a metrics class of its own, and its classes count through it; the root package keeps only the build info (`D-293`), so a contributor finds a capability's meters beside its code, and the gauges read only their own package (user input).
  Rejected: an interface of the counting methods in `common` that `ProxyMetrics` implemented, which kept every meter in the root package; `ProxyMetrics` in `common`, which would import every capability for its gauges; a common abstract base class, whose shared part is the registry and one tag.
  The cycles through `CaptureMonitor` and the imports of the root package's nested records end by moving each record to the package that builds it or to `common`, and by `CaptureMonitor` telling the state store when the first round of capture reports is done (`D-294`), since each import hung on one record or one method, and the round is a fact about the proxy's state that the freeze reads with the capture state in one snapshot, so the freeze cannot see a round without the adoption that ended it (user input).
  Rejected: an interface in `common` that `CaptureMonitor` implemented, which read the round apart from the capture state; an interface for `CutoverRun.entering()`, which the record's move makes unnecessary; writing the round to the state file, which a restart must not trust.
- **R-DEV-25** WHEN the proxy's tests run, an ArchUnit test SHALL fail on an import that `R-DEV-24` does not allow and on a cycle between the capability packages, naming the importing and the imported class and pointing to the code map's rules for the proxy's packages.
  Why ArchUnit's core library with ordinary JUnit tests (`D-291`): one test-scoped dependency, and the rules run in surefire like every other test, without depending on the engine's support of JUnit 6.
  Rejected: a rule in `CheckIds.java` over the import lines, which misses references through fully qualified names and has no cycle check; `archunit-junit5`, for its engine.
  Revisit: if the rules grow beyond one class.
- **R-DEV-26** WHEN a change needs an import that `R-DEV-24` does not allow, THE contributor SHALL ask the maintainer, with the classes and the reason, whether the code moves or the rule changes, and SHALL neither weaken the test nor move the code to pass it without that answer (user input).
- **R-DEV-27** Each test class of the proxy SHALL sit in the package of the class it tests; the test support that tests of several packages use SHALL sit in the root test package.
  Why `@QuarkusTest` classes too (`D-296`): a contributor finds a capability's tests beside its code, and most tests reach package-private members of their capability.
  Rejected: keeping every `@QuarkusTest` in the root package, which leaves most tests away from their code.
- **R-DEV-28** THE move SHALL keep the proxy's behaviour, options, endpoints, metric names and span names, and the status of each health endpoint; the unit and integration tests SHALL pass with no change but their packages, their imports and the moved types they name.
  Why the restructurings came first, in the one package, and the move in a commit of its own (`D-297`): each step is green on its own, and git's rename detection follows each file's history through the move.
- **R-DEV-29** `docs/development/code-map.md` SHALL show the proxy's packages, the classes of each, the imports allowed between the capability packages, and the rule of `R-DEV-26`; the rule goes there and not into `AGENTS.md`, as the failing test of `R-DEV-25` leads an agent to it when it needs it (user input).
  The section names classes, unlike `R-DEV-13`, because the rules of `R-DEV-24` apply to classes.
- **R-DEV-30** WHEN the move renames a log category, THE operations guide and the reference SHALL name the new category, and the release notes SHALL say in one line under Upgrading that the proxy's log categories now include the capability's package (user input: Switchyard is in Milestone 2 and not yet used in production).

### Upkeep

- **R-DEV-11** WHEN a feature's tasks are done, THE feature's last task SHALL review the living documents against the feature's commits before the feature is accepted: the release notes, the PRFAQ, the architecture and operations guides, the reference, the threat model, the known limitations, the roadmap, the personas, the developer guide and `AGENTS.md`, and update what the feature changed.
- **R-DEV-19** WHEN a feature's tasks are written, ITS `tasks.md` SHALL end with the task that reviews the living documents (`R-DEV-11`), so the review does not depend on someone remembering it.
- **R-DEV-20** WHEN `CheckIds.java` runs, THE check SHALL fail if every task box of a `tasks.md` is ticked while its `Status:` line is neither `accepted` nor `done, awaiting acceptance`, or if its status is `accepted` while a box is open.
  Why: acceptance is the maintainer's decision, so a feature whose tasks are done waits for it with the status `done, awaiting acceptance`, and CI stays green in between (`D-190`).
  Rejected: requiring `accepted` with the last box, which fails CI between the last task and the acceptance.
- **R-DEV-21** WHEN CI checks the docs, THE check SHALL fail if `AGENTS.md` exceeds 10 KB, so a new rule that does not apply to every session goes to the developer guide (`R-DEV-7`).

### Handover

- **R-DEV-10** WHILE a feature is in implementation, ITS `tasks.md` SHALL name the next step and the open questions at its top, and the change that completes a task SHALL update them, so a new session or contributor continues where the last one stopped.
  The section is `## Handover`, right after the `Status:` line, with a line that starts with `Next:` and one that starts with `Open questions:`; the last task sets the status to `done, awaiting acceptance`, and the acceptance removes the section.
- **R-DEV-16** WHEN `CheckIds.java` passes, THE check SHALL print each feature under `.spec/specs/` with the `Status:` line of its spec, plan and tasks, so an agent finds the active features with one command.
- **R-DEV-17** `AGENTS.md` SHALL NOT list the features and their states; it SHALL say that the `Status:` line of each spec, plan and tasks is the feature's state, that the top of `tasks.md` is its handover (`R-DEV-10`), and which command lists them (`R-DEV-16`).
  Why: the "Current feature" paragraph that `AGENTS.md` held repeated each spec's `Status:` line by hand and drifted, as when 007 stayed "in implementation" after its last task, and it said which features were active but not where each stopped; most contributors are AI agents that start each session without memory, so the repository, not a session's summary, holds where the work stopped (user decision).

## Decisions

Decisions that shape no single requirement.
Those that do are under their requirement.

- `D-189` `CheckIds.java` takes the checks of `R-DEV-9`, `R-DEV-16`, `R-DEV-20` and `R-DEV-21` and keeps its name.
  Rejected: a second script, since both would walk the same files; a rename, which touches the workflows and the docs for no gain.

## Assumptions

- **A-67** AI agents read `AGENTS.md` at the start of a session and follow its links; a human contributor starts from `CONTRIBUTING.md`.

## Verification

| Requirements | Verified by |
|---|---|
| `R-DEV-1` … `R-DEV-6`, `R-DEV-12`, `R-DEV-13` | Review of each page and of `.spec/roadmap.md` against this file; markdownlint, lychee and `CheckIds.java` in the `docs` job |
| `R-DEV-7`, `R-DEV-14`, `R-DEV-17`, `R-DEV-18` | Review of `AGENTS.md`; the budget check of `R-DEV-21` |
| `R-DEV-8`, `R-DEV-15` | `dev/ci.sh` run locally for each job and for all; CI green with the thin `ci.yml`; zizmor and actionlint on the workflows |
| `R-DEV-22` | `tool-updates.sh` run locally with one version in `tools.env` lowered on a temporary edit lists that tool, and with the file as committed lists none or the ones really behind; the workflow run on demand opens the issue once and not again on a second run; zizmor on the workflow |
| `R-DEV-9`, `R-DEV-16`, `R-DEV-20`, `R-DEV-21`, `R-DEV-10` | `CheckIds.java` on the repository; each check shown to fail once on a temporary edit: an open box under `accepted`, all boxes ticked under `approved`, a missing handover, `AGENTS.md` over the budget |
| `R-DEV-11`, `R-DEV-19` | The last task of each feature reviews the living documents; review of each feature's `tasks.md` |
| `R-DEV-23`, `R-DEV-24`, `R-DEV-25`, `R-DEV-27` | `ArchitectureTest` in the proxy; each rule shown to fail once on a temporary class, such as an import of `ManagementRoutes` from `state`, with a message that names both classes and the code map |
| `R-DEV-26`, `R-DEV-29` | Review of the code map's section on the proxy's packages |
| `R-DEV-28` | The full verify with the proxy's tests unchanged but for their packages and imports; `git show --stat -M` of the move lists each file as a rename |
| `R-DEV-30` | Review of the operations guide, the reference and the release notes |

## History

- The [014 spec](../specs/014-developer-guide/spec.md) holds the review's decisions, the [plan](../specs/014-developer-guide/plan.md) the pages, the scripts per CI job, the pinned tools and the checks of `CheckIds.java` as they were built, and the [tasks](../specs/014-developer-guide/tasks.md) the order of the work; the 014 spec is frozen.
- The decisions are `D-186` to `D-192` in the [decision log](../decisions.md).
- [015](../specs/015-security-gaps/spec.md) refers to the recipe of `R-DEV-2` for a new Keycloak minor release in `R-TST-3`, without changing it.
- [025](../specs/025-proxy-packages/spec.md) added the proxy's packages and their check (`R-DEV-23` to `R-DEV-30`); its decisions are `D-291` to `D-297`, folded in above; its third revision, on the tests' runtime, is in [Sandbox and tests](sandbox-and-tests.md).
- A change to the developer guide's requirements adds them to its own spec as a delta against this file, and the feature's last task folds them in here.
