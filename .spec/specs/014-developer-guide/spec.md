# 014 Developer guide

Status: draft; not reviewed.

## Goal

A contributor who starts without the history of earlier work, a human who joins or an AI agent in a new session, can make a correct change in the repository's way from the repository alone.
So far one long conversation held much of this knowledge: where the code for a concept lives, the steps of recurring changes, how to research Keycloak's internals, the test conventions, and the pitfalls already found.

Personas: the [contributor without the history](../../personas.md#contributor-without-the-history), and the [new contributor](../../personas.md#new-contributor), who reads the same guide.

## Scope

In scope:

- A developer guide, `docs/development.md`, and links to it from `CONTRIBUTING.md` and `AGENTS.md`.
- A script that runs CI's jobs locally.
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

- **R-DEV-1** THE developer guide SHALL contain a code map: per module, the main packages and classes, and the path of one captured change from the extension's capture through the proxy's queue and delivery to the other cluster's apply, each step naming its class.
- **R-DEV-2** THE developer guide SHALL contain a recipe for each of these changes: a new item type, from the wire contract to the capture, the apply, the proxy, the tests, the reference and the threat model; a new endpoint, status code or refusal of the proxy; a new option of the extension or of the proxy; a new supported Keycloak minor release; and a new requirement or decision, including restating or withdrawing one of an earlier spec; each recipe that users or operators notice SHALL end with its line in the coming release notes.
- **R-DEV-3** THE developer guide SHALL describe how to research Keycloak's internals: checking out the sources of each supported version outside the repository, finding the casts, transactions and caches that matter to a change, and recording a difference between versions in the architecture guide's table of internals and a needed change in `.spec/keycloak-follow-ups.md`.
- **R-DEV-4** THE developer guide SHALL describe the test conventions: the shared environment of the end-to-end tests and the state a test leaves behind, the helpers for users, logins and waiting for delivery, when a test belongs to the extended profile, the runtime budget, and when a test is removed because another covers it.
- **R-DEV-5** THE developer guide SHALL list the pitfalls found so far, each with its symptom and its remedy, such as a stale extension JAR in `target/`, Keycloak casting a provider or a model to its own class, time-based one-time passwords in tests, and the image mirror; a contributor who hits a new pitfall SHALL add it in the same change.
- **R-DEV-6** THE developer guide SHALL link to the architecture guide for concepts and to `.spec/` for requirements and decisions instead of repeating them, so that each fact has one home.
- **R-DEV-7** `CONTRIBUTING.md` and `AGENTS.md` SHALL link to the developer guide; `AGENTS.md` SHALL keep only the rules that an agent follows and the pointers to the guides.

### Tooling

- **R-DEV-8** THE repository SHALL provide a script under `dev/` that runs the jobs of CI locally, the verify, the upgrade paths of `.github/supported-versions.json`, the Compose and Kubernetes examples, and the lint, documentation and sign-off checks, each selectable on its own, and that prints one line per job with its result and duration.
- **R-DEV-9** WHEN `CheckIds.java` passes, THE check SHALL print the next free number of each kind of ID, such as `D-`, `L-`, `A-` and `KF-`, and of each requirement prefix.

### Handover

- **R-DEV-10** WHILE a feature is in implementation, ITS `tasks.md` SHALL name the next step and the open questions at its top, and the change that completes a task SHALL update them, so a new session or contributor continues where the last one stopped.

## Assumptions

- **A-67** AI agents read `AGENTS.md` at the start of a session and follow its links; a human contributor starts from `CONTRIBUTING.md`.

## Open questions

- Is the developer guide one page, or one page per topic under `docs/development/`, which an agent reads only in part?
- Does the code map name classes, which change, or only packages, with a check that the named classes exist?
- Does the local CI script call the steps of `.github/workflows/ci.yml` itself, so the two cannot drift, or repeat them with a check?
- Does the handover replace the "Current feature" paragraph of `AGENTS.md`, which names the features and their states by hand?

## Sources

The question after T-155 of the 009 tasks: what a developer who starts a new conversation misses, since the earlier one held the project's history from its start.
The 010 spec first collected it as an idea.
