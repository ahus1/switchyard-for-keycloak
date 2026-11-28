# 014 Developer guide

Status: accepted; frozen.

The requirements now live in the [developer guide capability](../../capabilities/developer-guide.md); this spec is history, with the review's decisions.

## Goal

A contributor who starts without the history of earlier work, a human who joins or an AI agent in a new session, can make a correct change in the repository's way from the repository alone.
So far one long conversation held much of this knowledge: where the code for a concept lives, the steps of recurring changes, how to research Keycloak's internals, the test conventions, and the pitfalls already found.

Personas: the [contributor without the history](../../personas.md#contributor-without-the-history), and the [new contributor](../../personas.md#new-contributor), who reads the same guide.

## Scope

In scope:

- A developer guide of one page per topic under `docs/development/`, and links to it from `CONTRIBUTING.md` and `AGENTS.md`.
- Moving what an agent needs only for some changes out of `AGENTS.md`.
- A script per CI job, which `ci.yml` and a local script both call.
- The next free ID of each kind from `CheckIds.java`.
- A rule for handing over work between sessions and contributors.

Out of scope:

- The contributing guide's build, test and pull request instructions, which [007](../007-release/spec.md) specified and which stay in `CONTRIBUTING.md`.
- The concepts of the architecture guide, which the developer guide links to and does not repeat.
- Behaviour of the extension or the proxy.
- Publishing the docs as a website ([010](../010-public/spec.md)).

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
  - `pitfalls.md` (`R-DEV-5`).
- **R-DEV-13** EACH page of the developer guide SHALL start with one sentence that says which changes need it, SHALL link to the other pages and guides instead of repeating them (`R-DEV-6`), and SHALL name packages, not classes, so a renamed class does not leave a page stale.
- **R-DEV-1** THE developer guide SHALL contain a code map: per module, the main packages and what each holds, and the path of one captured change from the extension's capture through the proxy's queue and delivery to the other cluster's apply, each step naming its package.
- **R-DEV-2** THE developer guide SHALL contain a recipe for each of these changes: a new item type, from the wire contract to the capture, the apply, the proxy, the tests, the reference and the threat model; a new endpoint, status code or refusal of the proxy; a new option of the extension or of the proxy; a new supported Keycloak minor release; and a new requirement or decision, including restating or withdrawing one of an earlier spec; each recipe that users or operators notice SHALL end with its line in the coming release notes.
  The recipe for a new supported Keycloak minor release SHALL include a review of the `KF-*` follow-ups, since an upstream fix can remove a workaround, of the `L-*` limitations that name a Keycloak version, of the architecture guide's table of internals and of the pitfalls (`R-DEV-5`).
- **R-DEV-3** THE developer guide SHALL describe how to research Keycloak's internals: checking out the sources of each supported version outside the repository, finding the casts, transactions and caches that matter to a change, and recording a difference between versions in the architecture guide's table of internals and a needed change in `.spec/keycloak-follow-ups.md`.
- **R-DEV-4** THE developer guide SHALL describe the test conventions: the shared environment of the end-to-end tests and the state a test leaves behind, the helpers for users, logins and waiting for delivery, when a test belongs to the extended profile, the runtime budget, and when a test is removed because another covers it.
- **R-DEV-5** THE developer guide SHALL list the pitfalls that cost much effort or changed the design, each with its symptom, why it happens and a link to the decision that resolved it, such as Keycloak casting a provider or a model to its own class, which led to the model proxies (`D-98`), the race between the nodes of one cluster, which led to the row lock (`docs/spike-multi-node-race.md`), and the user cache that the `stateless` feature disables, so Keycloak sends no invalidations (`L-21`); a contributor who hits such a pitfall SHALL add it in the same change.
  A pitfall that a script, a check or a test helper now prevents, such as a stale extension JAR in `target/`, a time-based one-time password used twice, or an image pulled from Docker Hub, does not belong in the list: the code is its remedy.
- **R-DEV-6** THE developer guide SHALL link to the architecture guide for concepts and to `.spec/` for requirements and decisions instead of repeating them, so that each fact has one home.
- **R-DEV-7** `CONTRIBUTING.md` and `AGENTS.md` SHALL link to the developer guide; `AGENTS.md` SHALL keep only the rules that an agent follows in every session, such as the phase gates, commits, style and the commands it must not run, and a pointer to each guide, and the developer guide SHALL take over what an agent needs only for some changes: the module layout goes to `code-map.md`, the milestones to `.spec/roadmap.md`, beside the known limitations and the decisions, and the build and test commands, which `CONTRIBUTING.md` already holds, leave `AGENTS.md` except the rules an agent follows when it runs them, such as the JDK, the runtime budget and where working files go.
- **R-DEV-14** `AGENTS.md` SHALL hold a table from the kind of change to the page of the developer guide that an agent reads before it starts, so it opens the page without reading the index.
- **R-DEV-18** `AGENTS.md` SHALL tell agents to look up an ID, such as `D-*`, `L-*`, `R-*`, `TM-*` or `KF-*`, by searching for it, and to read `.spec/decisions.md`, `docs/reference.md` and the accepted specs only in the parts that a search finds, not whole.
  Why: these files hold one entry per line or row, so a search returns the whole entry, and reading them whole costs more context than the rest of a session's reading; it is a rule for every session, so it belongs in `AGENTS.md`, not in the developer guide.
  Why: an agent reads `AGENTS.md` whole at the start of every session, so each line there costs context in every session, while it reads a page of the developer guide only when its change needs it; a rule that must hold whatever the change stays in `AGENTS.md`, since an agent may not follow a link before it acts.

### Tooling

- **R-DEV-8** THE repository SHALL provide a script under `dev/` that runs the jobs of CI locally, the verify, the upgrade paths of `.github/supported-versions.json`, the Compose and Kubernetes examples, and the lint, documentation and sign-off checks, each selectable on its own, and that prints one line per job with its result and duration.
- **R-DEV-15** EACH job of `.github/workflows/ci.yml` SHALL keep only its setup, such as the checkout, the JDK, the cache and the uploads, and call one script under `.github/scripts/` for its work, which the local script of `R-DEV-8` calls too, so the two cannot drift; the local script SHALL check that the tools a job needs are installed instead of setting them up.
- **R-DEV-22** THE version, and where the tool publishes one the checksum, of each tool that CI and the local script download instead of taking from an action or a manifest SHALL be kept in one file under `.github/`, which both read, and WHEN a newer release of such a tool has been out for 7 days, A weekly workflow SHALL open an issue that names the tool, the pinned and the new version, unless one is open already, since Dependabot updates only the pinned actions.
- **R-DEV-9** WHEN `CheckIds.java` passes, THE check SHALL print the next free number of each kind of ID, such as `D-`, `L-`, `A-` and `KF-`, and of each requirement prefix.

### Upkeep

- **R-DEV-11** WHEN a feature's tasks are done, THE feature's last task SHALL review the living documents against the feature's commits before the feature is accepted: the release notes, the PRFAQ, the architecture and operations guides, the reference, the threat model, the known limitations, the roadmap, the personas, the developer guide and `AGENTS.md`, and update what the feature changed.
- **R-DEV-19** WHEN a feature's tasks are written, ITS `tasks.md` SHALL end with the task that reviews the living documents (`R-DEV-11`), so the review does not depend on someone remembering it.
- **R-DEV-20** WHEN `CheckIds.java` runs, THE check SHALL fail if every task box of a `tasks.md` is ticked while its `Status:` line is neither `accepted` nor `done, awaiting acceptance`, or if its status is `accepted` while a box is open.
- **R-DEV-21** WHEN CI checks the docs, THE check SHALL fail if `AGENTS.md` exceeds 10 KB, so a new rule that does not apply to every session goes to the developer guide (`R-DEV-7`).

### Handover

- **R-DEV-10** WHILE a feature is in implementation, ITS `tasks.md` SHALL name the next step and the open questions at its top, and the change that completes a task SHALL update them, so a new session or contributor continues where the last one stopped.
- **R-DEV-16** WHEN `CheckIds.java` passes, THE check SHALL print each feature under `.spec/specs/` with the `Status:` line of its spec, plan and tasks, so an agent finds the active features with one command.
- **R-DEV-17** `AGENTS.md` SHALL NOT list the features and their states; it SHALL say that the `Status:` line of each spec, plan and tasks is the feature's state, that the top of `tasks.md` is its handover (`R-DEV-10`), and which command lists them (`R-DEV-16`).

## Assumptions

- **A-67** AI agents read `AGENTS.md` at the start of a session and follow its links; a human contributor starts from `CONTRIBUTING.md`.

## Open questions

None.

## Decisions from the review

- The tools pinned outside actions and manifests are kept in one file and checked weekly against their latest release (`R-DEV-22`), not left to manual upkeep, since they go stale without notice, and not handed to Renovate, which would add a second bot with its own configuration and permissions next to Dependabot (user decision).

- The milestones go to `.spec/roadmap.md`, not to the developer guide (`R-DEV-7`): they are planning state that changes with specs and decisions, like the known limitations, while the developer guide describes how to change the code (user decision).

- The developer guide is one page per topic (`R-DEV-12`), not one page: an agent reads only the page its change needs, so moving text out of `AGENTS.md` saves context instead of moving the cost to one long page (user decision).

- The code map and the recipes name packages, not classes (`R-DEV-1`, `R-DEV-13`): packages change seldom, so the guide stays light and needs no check that named classes exist; a reader finds the class within the package (user decision).

- CI and the local script call the same script per job (`R-DEV-15`), rather than the local script reading `ci.yml`, which breaks on GitHub's actions and variables, or repeating its commands with a check that compares shell text: nothing can drift and nothing is parsed, and each job runs and debugs locally, as `examples/kubernetes/ci.sh` already does (user decision).

- The handover and a generated list of features replace the "Current feature" paragraph of `AGENTS.md` (`R-DEV-16`, `R-DEV-17`): the paragraph repeated each spec's `Status:` line by hand and drifted, as when 007 stayed "in implementation" after its last task, and it said which features were active but not where each stopped; most contributors are AI agents that start each session without memory, so the repository, not a session's summary, holds where the work stopped (user decision).

## Sources

The question after T-155 of the 009 tasks: what a developer who starts a new conversation misses, since the earlier one held the project's history from its start.
The 010 spec first collected it as an idea.
