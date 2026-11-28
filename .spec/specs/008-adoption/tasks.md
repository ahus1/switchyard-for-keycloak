# 008 Adoption: tasks

Status: accepted; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold, the docs checks pass and `./mvnw -B verify` is green from the repository root (JDK 25, Docker or Podman socket available); the coordinator then ticks the box and commits.
The commits stay local until the last task; a task that needs a CI run, such as the new jobs, stops and asks the maintainer before it pushes.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
The proxy tasks and the scripts go to Sonnet sub-agents where they do not depend on each other; the sandbox, the examples and the docs run in the main loop, and the coordinator reviews and commits.

## Phase A: proxy and checks

- [x] **T-109 Readiness through the capture report.**
  `CaptureMonitor` reports each result to `ReadinessMonitor`, which drops its own probe; the deprecated `management-url` with its `WARN` line; the cluster's URL on the status page; the end-to-end environment without a management URL; the notes of the next release under Upgrading (`R-DLV-11`, `A-60`, `CA-21`, `D-158`).
  Done when: the unit tests of the plan pass for `200`, `401`, `503`, a timeout and the `WARN` line; a full verify is green, with `GREEN` starting late as before.

- [x] **T-110 Status page refresh.**
  The `meta` refresh by mode, the time of the last read and the link that turns the refresh off and on (`R-STA-4`); the logo, the link to the repository and the cache headers (`R-STA-5`); the Keycloak version from each capture answer (`R-STA-6`) and the proxy's version in the status JSON (`R-STA-7`), the verdict per cluster on the status page (`R-STA-8`), the extension's Switchyard version in the status JSON and the verdict on a mismatch (`R-STA-9`), and user IDs instead of the username or email in the reason for a user that belongs to another one (`R-APL-28`).
  Done when: the status page test checks the interval in both modes, the time line, both links, the logo and the cache headers.

- [x] **T-111 Reference page and its check.**
  `docs/reference.md` with the options, endpoints, status fields and log messages, moved from the operations guide; `ReferencePageTest` in the proxy and in the extension, the extension's `OPTIONS`, and `docs/reference.md` as code in `changes.sh` (`R-DOC-14`, `R-CI-19`, `D-159`).
  Done when: both tests pass, and fail naming the option once an option is removed from the page and once the page names one that does not exist.

- [x] **T-112 IDs out of the user docs.**
  `CheckIds.java` fails on an ID in the rendered text of the user docs; the existing IDs become hidden comments or words (`R-DOC-15`).
  Done when: `CheckIds.java` passes, and fails once with an ID put into the operations guide.

## Phase B: sandbox and helper scripts

- [x] **T-113 Sandbox console, rebuild and passwords.**
  `rebuild-green`, the console commands and the banner, the fixed passwords on the loopback interface with a generated secret for the bootstrap admin client, the Keycloak version in the logo, and the sandbox guide (`R-SBX-15` … `R-SBX-18`, `R-SBX-21`, `D-163`).
  Done when: `SandboxIT` covers the commands; by hand, `rebuild-green` after a change to the extension starts `GREEN` with the new JAR while `BLUE` and the proxy keep running, and the logo shows the version.

- [x] **T-114 Helper scripts.**
  `dev/lib.sh` with `request`, which prints the request with `$SWITCHYARD_SECRET`, `SANDBOX_CACERT`, the default environment file relative to the script, and `status.sh` formatting with `jq` when it is installed (`R-SBX-19`, `D-164`).
  Done when: ShellCheck passes; each script prints its request and runs against the sandbox, with and without `jq`.

## Phase C: examples and distribution

- [x] **T-115 Compose example.**
  `examples/compose/` with the `setup` helper container and `setup.sh`, `compose.yaml`, the Keycloak `Dockerfile`, the realm, the clone, the theme, `providers/`, and its guide with the quick start, the developer mode, the options and the walkthrough; `CheckIds.java` compares the defaults of the Keycloak versions with the default upgrade path (`R-CMP-1` … `R-CMP-3`, `D-160`, `D-165`, `D-166`).
  Done when: in developer mode, `docker compose run --rm setup` and `docker compose up -d` start the example with Docker and with Podman; the walkthrough by hand logs in, wakes, clones, starts `GREEN`, drains, switches, rolls back and sleeps; the rebuild of `GREEN` works; `CheckIds.java` fails once with a wrong default.

- [x] **T-116 Smoke test and distribution ZIP.**
  `examples/smoke-test.sh`; the ZIP with `examples/`, `compose.dist.yaml` and `.env`, the helper scripts in `examples/compose/bin/`, `docs/` with the links to files outside the ZIP rewritten to the release's tag, and the README (`R-REL-3`, `D-161`, `D-165`, `D-167`).
  Done when: the smoke test passes against the example in developer mode; from the unpacked ZIP, with the proxy image built locally and tagged as the published one, the quick start and the smoke test pass; lychee offline passes on the unpacked ZIP.

- [x] **T-117 CI job `compose`.**
  The job of the plan in `ci.yml` (`R-CMP-4`).
  Done when: after the maintainer agrees to push, the job is green on a throwaway pull request that changes code, and keeps the logs as an artifact on a forced failure; its runtime is reported.
  Result: green on pull request #4 in 3 min 11 s; a forced failure of the smoke test uploaded `compose-logs`.

- [x] **T-118 Kubernetes manifests and CI job `kubernetes`.**
  `examples/kubernetes/` with the Operator, PostgreSQL, both `Keycloak` resources, the clone Job and the proxy, and the job of the plan in `ci.yml` (`R-K8S-1`, `R-K8S-2`, `A-61`, `D-162`).
  Done when: the manifests apply on a local kind cluster and the smoke test passes as a Job; after the maintainer agrees to push, the job is green on a throwaway pull request; its runtime and memory are reported, and so is whether `A-61`'s fallback was needed.
  Result: green on pull request #4 in 6 min 10 s; the kind node used 3.2 GiB of the runner's 7.7 GiB; one Operator manages both clusters, so `A-61` holds without its fallback for the example, while the Operator's guide supports one Keycloak version per Operator, so the example's guide advises an Operator per version in production; a forced failure uploaded `kubernetes-logs`.

## Phase D: documentation and closing

- [x] **T-119 Operations guide.**
  The guide restructured for the administrator, the on-call SRE and the migration consultant: the mental model, the checklist, removal, start options, TLS, the load balancer prerequisite, the apply endpoint's rule, log categories, the handover, the image line, the runbook, the Kubernetes notes and the compatibility section (`R-DOC-13`, `R-DOC-16` … `R-DOC-28`, `R-DOC-30`).
  Done when: the docs checks pass; every requirement is found in the guide; the links that specs and the threat model use still resolve.

- [x] **T-120 Other pages.**
  `docs/applications.md`, the internals list in the architecture guide, the README, `SECURITY.md`, and the links from the threat model (`R-DOC-29`, `R-DOC-31` … `R-DOC-34`, `A-62`).
  Done when: the docs checks pass; every requirement is found on its page.

- [x] **T-121 Persona review and closing.**
  A review of each page against its persona by a sub-agent on Opus, the fixes, the extended tests, `AGENTS.md`, the spec's status, and the push of the task commits once the maintainer agrees.
  Done when: the review's findings are fixed or reported; `./mvnw -B verify -Pextended` is green; CI on `main` is green after the push.
  Result: the 16 findings of the review are fixed; the extended verify passed in 218 s.
