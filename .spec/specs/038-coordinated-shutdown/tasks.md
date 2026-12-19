# 038 Coordinated controller and proxy shutdown: tasks

Status: accepted; all tasks done; frozen.

Tasks implement the accepted [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items and focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `038 T-n: what now holds`.
Stop and report a verified fact that contradicts the spec or plan.

## Handover

The specification, plan and task list are accepted.
The maintainer accepted the feature, and its requirements and verification are in the living capability files.
The full verify passed in 8m51s, above the 7m30s budget.
The Kubernetes job passed in the isolated `switchyard-038-t402` profile; its retained overlap evidence is named by `examples/kubernetes/.generated/rollout-evidence-switchyard-038-t402.path`.
PR [#48](https://github.com/ahus1/switchyard-for-keycloak/pull/48) is merged on `main`, and the feature branch is based on that merge.
Preserve unrelated work, including `todo.txt`, and do not push without the maintainer's agreement.

## Phase A: coordinated shutdown

- [x] **T-399 Each role gets its own shutdown defaults.**
  Supply the controller's one-second delay and five-second timeout and the proxy's five-second delay and 20-second timeout through the plan's low-priority role-aware configuration source (`R-PRX-145`, `R-PRX-50`, `D-354`).
  Preserve each explicit operator override and the existing development and test profile behavior, without adding an option.
  Update the operator guidance and next release notes where the defaults change.
  Done when: focused configuration tests and a packaged-runtime check verify both roles, independent overrides, profiles and required-role validation, and the documentation checks pass.
  Prerequisites: task-list approval and the feature work based on the updated `main`.

- [x] **T-400 Controller shutdown wakes polls without interrupting normal requests.**
  Add the pre-shutdown signal and race-safe registry of pending controller polls; answer each with its current desired state and the boolean shutdown flag (`R-PRX-145`, `R-PRX-151`, `D-353`).
  Process each poll's report normally, release disconnected polls and timers, and keep departures and all other requests normal while the controller can accept them.
  Teach `ControllerClient` to validate and apply the response before scheduling the five-second jittered retry, acknowledge only in the next poll and retain the existing failure and reconnect paths (`R-PRX-146`, `R-PRX-131`).
  Update stubs and focused tests with the same-version response contract, and update the architecture guide and next release notes.
  Done when: focused controller and client tests cover outstanding, new and racing polls, report contents, malformed flags, delayed retries, preserved state and normal requests during shutdown, including HTTP/1.1 and HTTP/2; documentation checks pass.
  Prerequisites: T-399.

- [x] **T-401 Proxy departure uses the remaining shutdown budget.**
  Record the effective delay and timeout at pre-shutdown and use one conservative monotonic deadline for Quarkus's request wait and the later departure (`R-PRX-147` to `R-PRX-150`, `R-PRX-50`, `R-PRX-124`, `R-PRX-125`, `D-354` to `D-356`).
  Replace the fixed three-attempt departure with bounded retries, keeping the incarnation, cancellation and ordering protections, cancelling any scheduled poll retry, and never waiting again after the deadline.
  Continue applying controller state while Quarkus waits for requests; follow Quarkus's request handling without an additional admission guard.
  Update the operations and architecture guides, next release notes, threat model and `L-52` with the shared budget, the unconfirmed-departure remedy and the accepted late-request window.
  Done when: fake-clock tests cover successful and unavailable controllers, exhausted and extended timeouts, the 20-second departure cap, pending retry and stalled cancellation, permanent refusal and late results; a packaged-process test verifies Quarkus lifecycle ordering and a usable client at departure; documentation checks pass.
  Prerequisites: T-400.

- [x] **T-402 Overlapping replacement records real departures.**
  Extend the Kubernetes rollout test to capture the old proxy UIDs and evidence, trigger controller replacement while an old proxy is actually terminating, keep public requests flowing, and verify the stopped proxy's departure and the replacement's applied state (`R-TST-28`, `R-SBX-32`).
  Preserve failure diagnostics, do not fence a proxy to pass the test, and do not treat rollout completion as proof of termination.
  Exercise unavailable-then-reachable controller behavior deterministically in the focused lifecycle or client tests as the plan requires.
  Run the plan's focused checks, `dev/ci.sh verify docs lint` and `dev/ci.sh kubernetes`; report the full verify runtime and raise a budget overrun.
  Before running Kubernetes, confirm the target is the dedicated example cluster and namespace; do not delete a shared or unrelated namespace without permission.
  Done when: the tests prove actual shutdown overlap and confirmed departure, public traffic succeeds in the observed rollout, the default grace is unchanged and the required checks pass.
  Prerequisites: T-401 and an appropriate Kubernetes test environment.

- [x] **T-403 The maintainer accepts the feature.**
  The maintainer tries the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: T-402.

- [x] **T-404 The living documents describe coordinated shutdown.**
  Fold the new and restated requirements and their verification into the relevant capability files, and fold single-requirement decisions into their requirements.
  Review the PRFAQ, roadmap, personas, feedback, release notes, user guides, threat model and slides as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: the full verify and documentation checks pass, `CheckIds.java` passes, every requirement is in a capability file, and the spec, plan and tasks are frozen.
  Prerequisites: T-403.
