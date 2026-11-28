# 022 Cutover request in the body: tasks

Status: accepted; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the proxy first, then its callers, then the decks and the closing review.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes markdownlint, lychee and `CheckIds.java` instead.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md): SPDX headers, only the tests the plan maps to the requirements it covers, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
Each task updates the docs that describe what it changes, in the same commit, and a change that operators notice adds its line to the release notes of 0.3.0.
The tasks run in the main loop, as they are small and touch the proxy, the scripts and the docs together.

## Handover

All tasks are done, and the feature is accepted.
1.0 removes the query parameters (`R-PRX-89`).

## Tasks

- [x] **T-244 The proxy reads the cutover from its body.**
  The body with `mode`, `drain` and `force`, its `400` answers, the query parameters with a `WARN` line per request, and `400` for both (`R-PRX-87` … `R-PRX-89`, `D-253`, `D-254`); the advice and the refusals' `next` texts write the body (`R-PRX-90`); the reference, the operations guide, the threat model's mention of `force=true`, and the release notes' Highlights and Upgrading lines.
  Done when: the plan's tests for `R-PRX-87` … `R-PRX-90` pass, and the full verify is green.

- [x] **T-245 The scripts and the end-to-end tests send the body.**
  `dev/cutover.sh` (`R-SBX-27`), `examples/smoke-test.sh` and `ProxyNode` of `switchyard-e2e`.
  Prerequisites: T-244.
  Done when: the full verify, `dev/ci.sh compose` and `dev/ci.sh slides-media` are green, and the proxy's log of these runs has no deprecation warning.

- [x] **T-246 The decks and the closing review.**
  The talk's and the pitch's slides of the calls and `docs/slides/slide-types.md` show the body; the review of the living documents against the feature's commits, and the decisions `D-253` and `D-254` in the decision log.
  Prerequisites: T-245.
  Done when: `dev/ci.sh docs slides lint` passes, and the spec, plan and tasks are accepted with all tasks done.
