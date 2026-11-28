# 014 Developer guide: technical plan

Status: accepted; frozen.

This plan implements [spec.md](spec.md) within the rules of the [constitution](../../constitution.md).
Decisions continue at `D-186` and are in [decisions.md](../../decisions.md).
Nothing here changes the extension or the proxy, so no release notes line follows from it.

## Spec changes

- `R-DEV-20` restated while writing this plan: a `tasks.md` whose boxes are all ticked may also have the status `done, awaiting acceptance`, so CI stays green between the last task and the maintainer's acceptance (`D-190`).
- `R-DEV-22` added on the maintainer's decision: the pinned tools in one file and a weekly check for newer releases (`D-192`).

## Pages of the developer guide

Each page starts with the sentence of `R-DEV-13`, names packages and not classes, and links instead of repeating.

| Page | Content | Source of the content |
|---|---|---|
| `docs/development/README.md` | The index: one line per page and when to read it. | New. |
| `code-map.md` | Per module, the main packages and what each holds; the path of one captured change through the packages (`R-DEV-1`). | The module layout of `AGENTS.md`, the packages of each module, the architecture guide's flow, linked. |
| `recipes/new-item-type.md` | Wire contract, capture, apply, proxy, tests, reference, threat model, release notes. | The commits that added `STORED_EVENT` and `STORED_ADMIN_EVENT` in 005. |
| `recipes/new-proxy-endpoint.md` | An endpoint, a status code or a refusal of the proxy, with its enum, reference entry, threat model and test. | The commits of the preflight endpoint and the cutover codes in 009. |
| `recipes/new-option.md` | An option of the extension or the proxy, its validation, the reference and the unit test of `D-159`. | The commits of `switchyard.hold.*` and of the options of 009. |
| `recipes/new-keycloak-minor.md` | `.github/supported-versions.json`, the baseline, the upgrade paths, the internals table, and the review of `KF-*`, `L-*` and the pitfalls (`R-DEV-2`). | The commits that added 26.7 and 26.8. |
| `recipes/new-requirement.md` | A requirement or decision, restating or withdrawing an earlier one, the ID check and the living documents. | The section "Restated and withdrawn from earlier specs" of 009. |
| `keycloak-research.md` | Checking out each supported version's sources outside the repository, what to look for, and where to record a finding (`R-DEV-3`). | This conversation's practice. |
| `testing.md` | The shared environment and the state a test leaves, the helpers, the extended profile, the runtime budget, removing a test (`R-DEV-4`). | The test rules of `AGENTS.md`, `SharedEnvironment`, `Await`, `Browser`. |
| `pitfalls.md` | Pitfalls that cost much effort or changed the design, each with its symptom, its cause and a link to its decision (`R-DEV-5`). | A search of `decisions.md` and the spikes; candidates in the first task. |

`.spec/roadmap.md`, outside the developer guide, takes the parts of Milestone 2 still to come, Milestone 3 and the later ideas, with their decisions, from the milestones of `AGENTS.md`; the line of the done milestones links to their accepted specs.

## AGENTS.md after the move

Stays, since it applies in every session: the introduction, "Read first" shortened to one line per document, the pointer to `CheckIds.java` for the features and their states (`R-DEV-17`), the rule against later milestones with a link to `.spec/roadmap.md`, "Ignore", the rules of engagement, the agent's build rules (JDK, runtime budget and its report, working files outside `/tmp`, `dev/ci.sh`), the lookup by search (`R-DEV-18`), the table of `R-DEV-14` and "Style".

Moves: the "Current feature" paragraph (dropped for `R-DEV-16`), the milestones (`.spec/roadmap.md`), the module layout (`code-map.md`), the build and check commands (already in `CONTRIBUTING.md`, replaced by `dev/ci.sh`), the test conventions (`testing.md`).

The estimate is about 8 KB, under the budget of `R-DEV-21`.

## Scripts per CI job

`ci.yml` keeps the `changes` and `summary` jobs, the checkouts, `setup-java`, `setup-node`, the caches, the matrix, the download of pinned tools with their checksums, and the uploads of artifacts.
Each job's work moves to one script under `.github/scripts/` (`R-DEV-15`):

| Job | Script | Work that moves |
|---|---|---|
| `verify` | `ci-verify.sh` | `./mvnw -B verify`. |
| `upgrade-paths` | `ci-upgrade-path.sh BLUE GREEN` | The end-to-end verify with the two versions; `dev/ci.sh` loops over the paths of `supported-versions.json`. |
| `compose` | `ci-compose.sh` | Package, build the image, unpack the ZIP, check the links of the unpacked docs, setup, start, wake, clone, start `GREEN`, smoke test; `collect DIR` writes the logs. |
| `kubernetes` | `examples/kubernetes/ci.sh` | Unchanged; the start of minikube moves into it behind a check whether the profile runs. |
| `docs` | `ci-docs.sh` | `npm ci`, markdownlint, lychee, `CheckIds.java`. |
| `lint` | `ci-lint.sh` | actionlint, zizmor, ShellCheck with the list of scripts in one place. |
| `dco` | `dco.sh` | Unchanged. |

lychee and actionlint move from their actions to a pinned download with a checksum in `ci.yml`, as minikube already does, so the scripts call the same binaries in CI and locally.

## Pinned tools

`.github/tools.env` holds one line per variable for lychee, actionlint and minikube, a version and a SHA-256 of the Linux binary each, and for zizmor a version, which pipx installs from PyPI (`R-DEV-22`).
The setup steps of `ci.yml` source it before their downloads, and `dev/ci.sh` sources it to warn when a local tool's version differs from the pinned one.
Dependabot keeps updating the actions, and `package.json` keeps markdownlint.

`.github/scripts/tool-updates.sh` reads the file, asks the GitHub API for each tool's latest release, skips one published less than 7 days ago, as Dependabot's cooldown does, and prints the tools behind.
`.github/workflows/tool-updates.yml` runs it weekly and on demand, with the permissions `contents: read` and `issues: write`, and opens one issue per tool and new version, titled `Update <tool> to <version>`, unless an open issue has that title.
The workflow only reads release metadata and downloads nothing, so it adds no trust path to the build or to Switchyard, and the threat model does not change.
Run locally, the script only prints.

`dev/ci.sh [JOB...]` runs the named jobs, or all of them, in the order above.
Before each job it checks the tools that the job needs, such as Docker, minikube, Node, lychee, actionlint, zizmor and ShellCheck, and fails the job with the missing tool's name rather than skipping it, so a green run means every job ran.
It writes each job's output to `dev/.generated/ci/<job>.log`, prints one line per job with its result and duration, and exits non-zero if a job failed.
`dco` compares the commits since `origin/main`.

## CheckIds.java

- **Next free IDs (`R-DEV-9`).** The highest number of each prefix, over every occurrence in `.spec/`, `docs/` and `AGENTS.md`, comments included, so a retired `TM-*` counts; `T-*` is added to the pattern for this only; the output is one line that starts with `Next free IDs:`, since an example with real numbers would raise them.
- **Features (`R-DEV-16`).** One line per folder under `.spec/specs/` with the `Status:` line of its spec, plan and tasks, or `-` for a missing file.
- **Status and boxes (`R-DEV-20`).** A `tasks.md` with every box ticked has the status `accepted` or `done, awaiting acceptance`; a `tasks.md` with the status `accepted` has no open box.
- **Handover (`R-DEV-10`).** A `tasks.md` whose status is neither `accepted` nor a draft has a section `## Handover` with a line that starts with `Next:`.
- **Budget (`R-DEV-21`).** `AGENTS.md` has at most 10,240 bytes.

The name stays `CheckIds.java`, since the workflows, `CONTRIBUTING.md` and the docs call it; its output line names the new checks.

## Handover format

Right after the `Status:` line of a `tasks.md` in implementation:

```markdown
## Handover

Next: T-161, the scripts per CI job; the compose script is written, the kubernetes one not yet.
Open questions: none.
```

The commit that ticks a task updates both lines; the last task sets the status to `done, awaiting acceptance`, and the acceptance removes the section.

## Decisions

- `D-186` The developer guide's pages are those of the table above, with one page per recipe; one page for all recipes was rejected, since an agent reads only the recipe its change needs.
  Revisit if a recipe stays under ten lines.
- `D-187` lychee and actionlint are downloaded pinned with a checksum instead of run through their actions, so CI and `dev/ci.sh` call the same binaries; keeping the actions was rejected, since their work would stay outside the scripts.
  Revisit if a pinned download needs more upkeep than the action.
- `D-188` `dev/ci.sh` fails a job whose tool is missing instead of skipping it, so a green run means every selected job ran; skipping was rejected, since a green line would hide a job that did not run.
- `D-189` `CheckIds.java` takes the checks of `R-DEV-9`, `R-DEV-16`, `R-DEV-20` and `R-DEV-21` and keeps its name; a second script was rejected, since both would walk the same files, and a rename touches the workflows and the docs for no gain.
- `D-190` A feature whose tasks are done waits for acceptance with the status `done, awaiting acceptance`, which the check of `R-DEV-20` allows; requiring `accepted` with the last box was rejected, since acceptance is the maintainer's decision and CI would fail in between.
- `D-191` The next free number counts every occurrence of an ID, not only its definition, so retired and withdrawn IDs are never handed out again.
- `D-192` The pinned tools live in `.github/tools.env`, and a weekly workflow opens an issue when one is behind its latest release for 7 days; leaving them to manual upkeep was rejected, since they go stale without notice, and Renovate was rejected, since it adds a second bot with its own configuration and permissions next to Dependabot.
  Revisit if Dependabot learns to update versions in arbitrary files, or if the issues pile up unhandled.

## Requirement → verification mapping

| Requirements | Verification |
|---|---|
| `R-DEV-1` … `R-DEV-6`, `R-DEV-12`, `R-DEV-13` | Review of each page and of `.spec/roadmap.md` against the spec; markdownlint, lychee and `CheckIds.java` in the `docs` job. |
| `R-DEV-7`, `R-DEV-14`, `R-DEV-17`, `R-DEV-18` | Review of `AGENTS.md`; the budget check of `R-DEV-21`. |
| `R-DEV-8`, `R-DEV-15` | `dev/ci.sh` run locally for each job and for all; CI green on the branch with the thin `ci.yml`; `zizmor` and actionlint on the new workflow. |
| `R-DEV-22` | `tool-updates.sh` run locally with one version in `tools.env` lowered on a temporary edit lists that tool, and with the file as committed lists none or the ones really behind; the workflow run on demand on the branch opens the issue once and not again on a second run; zizmor on the new workflow. |
| `R-DEV-9`, `R-DEV-16`, `R-DEV-20`, `R-DEV-21`, `R-DEV-10` | `CheckIds.java` on the repository; each check shown to fail once on a temporary edit: an open box under `accepted`, all boxes ticked under `approved`, a missing handover, `AGENTS.md` over the budget. |
| `R-DEV-11`, `R-DEV-19` | The last task of this feature reviews the living documents; the tasks of the next feature end with that task. |

## Risks

- The thin `ci.yml` can only be proven on GitHub; its task needs the maintainer's agreement to push a branch and run CI on it.
- The scripts run with the local JDK, which can differ from CI's 21; `dev/ci.sh` prints the Java version first.
- The Kubernetes job locally needs minikube with the Docker driver and about 8 GB of memory (`A-61`); a contributor without it selects the other jobs.
- Moving text out of `AGENTS.md` can drop a rule that agents need in every session; the review of `AGENTS.md` checks each moved line against "applies whatever the change".
