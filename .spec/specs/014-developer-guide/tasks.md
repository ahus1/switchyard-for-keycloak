# 014 Developer guide: tasks

Status: approved; in implementation.

## Handover

Next: T-159 and T-160, the pinned tools and the scripts per CI job, with sub-agents; T-163 and on in the main loop meanwhile.
Open questions: none.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the checks first, so the later tasks use them, then the tooling, then the pages, and `AGENTS.md` last, once the pages it points to exist.
A task is done when its "Done when" items hold and markdownlint, lychee and `CheckIds.java` pass; a task that changes a script also passes actionlint, zizmor and ShellCheck.
No task changes the extension or the proxy, so the full verify runs only where a task says so, through `dev/ci.sh verify` once it exists.
The coordinator then ticks the box, updates the handover above (`R-DEV-10`) and commits.

Every task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
The scripts and the workflow (T-159 … T-161) go to Sonnet sub-agents, T-159 and T-160 in parallel, and the coordinator reviews and commits; the pages and `AGENTS.md` run in the main loop, since they draw on the decisions and the history of the earlier features.

## Phase A: checks

- [x] **T-157 Next free IDs and features in CheckIds.java.**
  The next free number per prefix over every occurrence in `.spec/`, `docs/` and `AGENTS.md`, comments included, with `T-` added for this only (`R-DEV-9`, `D-191`), and one line per feature with the `Status:` lines of its spec, plan and tasks (`R-DEV-16`).
  Done when: the output shows both, and the next free IDs match a manual search for `D-`, `TM-` and `T-`.

- [x] **T-158 Status, boxes and handover in CheckIds.java.**
  The check of `R-DEV-20` with the status `done, awaiting acceptance` (`D-190`), and the handover check of `R-DEV-10`; existing specs that fail are fixed in the same change, each named in the commit.
  Done when: `CheckIds.java` passes on the repository, and fails once on each temporary edit: an open box under `accepted`, every box ticked under `approved`, and a missing handover under `approved`.

## Phase B: tooling

- [ ] **T-159 Pinned tools and their weekly check.**
  `.github/tools.env` with lychee, actionlint, minikube and zizmor; the setup steps of `ci.yml` source it; `.github/scripts/tool-updates.sh` and `.github/workflows/tool-updates.yml`, weekly and on demand (`R-DEV-22`, `D-187`, `D-192`).
  Done when: the script run locally with one version lowered on a temporary edit lists that tool and, as committed, lists only tools really behind; actionlint, zizmor and ShellCheck pass.

- [ ] **T-160 One script per CI job.**
  `ci-verify.sh`, `ci-upgrade-path.sh`, `ci-compose.sh`, `ci-docs.sh` and `ci-lint.sh` under `.github/scripts/`, the start of minikube moved into `examples/kubernetes/ci.sh`, and each job of `ci.yml` reduced to its setup and its script (`R-DEV-15`, `D-187`).
  Done when: each script runs locally on its own and passes; actionlint, zizmor and ShellCheck pass on the new `ci.yml` and scripts.

- [ ] **T-161 dev/ci.sh.**
  `dev/ci.sh [JOB...]` per the plan: the Java version first, the tool check per job that fails a job with the missing tool's name (`D-188`), a warning on a tool whose version differs from `tools.env`, the logs in `dev/.generated/ci/`, one line per job with its result and duration, and a non-zero exit when a job failed (`R-DEV-8`).
  Done when: `dev/ci.sh` runs every job green locally, with the runtime reported, and a job with a tool removed from the `PATH` fails with its name.

- [ ] **T-162 CI on a branch.**
  With the maintainer's agreement, a push of a branch and a run of CI and of `tool-updates.yml` on demand.
  Done when: every job of CI is green with the thin `ci.yml`; the on-demand run with one version lowered on the branch opens one issue, and a second run opens none; the issue is closed and the lowered version reverted.

## Phase C: pages

- [ ] **T-163 Roadmap.**
  `.spec/roadmap.md` with the parts of Milestone 2 still to come, Milestone 3 and the later ideas, with their decisions, and the done milestones as one line with links to their accepted specs (`R-DEV-7`).
  Done when: each milestone and idea of `AGENTS.md` is in the roadmap, with the same decisions.

- [ ] **T-164 Code map, testing and Keycloak research.**
  `docs/development/code-map.md`, `testing.md` and `keycloak-research.md`, each with the sentence of `R-DEV-13`, naming packages and not classes, and linking instead of repeating (`R-DEV-1`, `R-DEV-3`, `R-DEV-4`, `R-DEV-6`).
  Done when: each package that `code-map.md` names exists; the test rules of `AGENTS.md` are all in `testing.md`.

- [ ] **T-165 Recipes.**
  The five pages under `docs/development/recipes/`, each drawn from the commits the plan names, ending with its line in the release notes where users or operators notice the change; the recipe for a new Keycloak minor release includes the reviews of `R-DEV-2`; the recipe for a new requirement includes the next free IDs of T-157 and the closing task of `R-DEV-19`.
  Done when: each recipe's steps match the files that its source commits changed, without a step those commits did not need.

- [ ] **T-166 Pitfalls.**
  `docs/development/pitfalls.md` with the pitfalls that cost much effort or changed the design, each with its symptom, its cause and its decision; pitfalls that scripts or helpers now prevent stay out (`R-DEV-5`).
  Done when: each pitfall links a decision or limitation, and the casts that led to the model proxies (`D-98`), the multi-node race and its row lock, and `stateless` sending no invalidations (`L-21`) are covered.

- [ ] **T-167 Index and links.**
  `docs/development/README.md` with one line per page, and links to it from `CONTRIBUTING.md` and the docs index where there is one (`R-DEV-7`, `R-DEV-12`).
  Done when: every page is reachable from the index, and lychee passes.

## Phase D: AGENTS.md and closing

- [ ] **T-168 AGENTS.md.**
  The slimming of the plan: the feature list replaced by the statuses, the handover and the command of T-157 (`R-DEV-17`); the milestones, the module layout, the build commands and the test conventions replaced by links; the table from the kind of change to the page (`R-DEV-14`); the lookup of IDs by search (`R-DEV-18`); and the budget check of `R-DEV-21` in `CheckIds.java`.
  Done when: `AGENTS.md` has at most 10,240 bytes and `CheckIds.java` checks it, failing once on a temporary edit over the budget; each line removed from `AGENTS.md` is in a page, `CONTRIBUTING.md` or the roadmap, or named in the commit as dropped.

- [ ] **T-169 Living documents and closing.**
  The review of `R-DEV-11` against this feature's commits: `CONTRIBUTING.md`, the developer guide, the roadmap, `AGENTS.md`, the known limitations, the PRFAQ and `.spec/decisions.md` where they name the moved content; the status `done, awaiting acceptance` on the spec, plan and tasks.
  Done when: markdownlint, lychee and `CheckIds.java` pass, and `dev/ci.sh` runs every job green, with the runtime reported.
