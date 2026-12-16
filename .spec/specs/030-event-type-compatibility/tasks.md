# 030 Keycloak 27 nightly compatibility: tasks

Status: in implementation.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and its focused checks pass.
At the end of the phase, `./mvnw -B verify` must pass from the repository root, with its runtime reported, before the phase's last task is marked done.
A task that changes only Markdown passes `dev/ci.sh lint docs` and `java .github/scripts/CheckIds.java`.
The coordinator then ticks the box, updates the handover and commits with a first line `030 T-n: what now holds`.
Keycloak internals work stays in the main loop.
Stop when the spec, the plan or a verified fact turns out to be wrong; do not weaken a test to make the nightly pass.

## Handover

Next: T-369 verifies built-in and custom stored events on real clusters in both directions.
The [plan](plan.md#versions-and-evidence) records the preliminary failures and their limits.

## Phase A: compatibility with the Keycloak nightly

- [x] **T-366 The nightly's event APIs and event-store path are identified.**
  Resolve the current nightly image to its index and platform digests, identify its matching Keycloak source and test-provider artifact, and compare the event APIs and event-store path with 26.6.4 and 26.8.2.
  Check built-in identity, name and lookup semantics, custom-type registration and initialization, event-store transactions and rollback, and Keycloak's casts to the JPA event-store provider (`R-SPI-98` to `R-SPI-100`, `R-APL-34`, `R-APL-35`, `D-332`, `D-333`).
  Record the source, image and provider identities, findings and any remaining uncertainty in the plan.
  Done when: the plan's API assumptions are verified against the identified sources and image, or the task stops for a plan change if they are wrong or the matching source cannot be established.

- [x] **T-367 Nightly tests use one committed image pin.**
  Add the plan's version-controlled nightly image pin to `E2eSettings` and `SwitchyardEnvironment`, covering shared, independent and rebuilt environments; the manual nightly workflow tests that pin (`R-TST-22`, `R-TST-25`, `D-335`, `R-CI-11`).
  Make the acceptance evidence identify the index and platform digests and provider snapshot, and detect changed inputs between runs.
  Update the developer testing guide for the test setting.
  Done when: focused tests cover the pinned nightly, supported-version paths, malformed inputs and independent or rebuilt environments, and the manual nightly workflow tests the pin.
  Prerequisites: T-366.

- [x] **T-368 One extension handles both event-type API shapes.**
  Replace the enum switch with built-in identity dispatch and add the cached name and registered-type lookup compatibility helper, preserving the existing unknown-type skip and fail-open event-store boundary (`R-SPI-98` to `R-SPI-100`, `R-APL-34`, `R-APL-35`, `R-TST-26`, `D-332`).
  Add focused checks against enum and interface API shapes, including a non-enum custom type, unknown names and unexpected invocation failures; inspect the extension's bytecode and JAR to ensure no fixture or shape-specific invocation leaks into it.
  Update the architecture guide's internals and guards and the next release notes without claiming Keycloak 27 support.
  Done when: the focused tests pass on both shapes, existing 26 event tests still pass, unexpected failures are not reported as unknown types, and the extension still compiles against 26.6.4 as one JAR.
  Prerequisites: T-367.

- [ ] **T-369 Real clusters verify built-in and custom stored events.**
  Add a nightly-only test provider and real-container tests with the same extension JAR on 26 and the pinned nightly (`R-SPI-98` to `R-SPI-100`, `R-APL-34`, `R-APL-35`, `R-TST-27`, `D-333`).
  Enable event storage on each source in turn; exercise login, refresh, logout, event fields, idempotence and rollback.
  Check a registered custom event through Keycloak's event store, its expected skip on 26, a known custom event applied to 27, and mixed batches with an unknown event and an unrelated item.
  Check that custom events do not trigger built-in session capture and that the test provider is not shipped with the production extension.
  Done when: these focused checks pass in both directions on the pinned image and supported 26, with no unexpected linkage or event-capture errors.
  Prerequisites: T-368.

- [ ] **T-370 Remaining nightly failures are classified.**
  Rerun the previously failing capture, apply, flow, fidelity, direct-route, outbox and SAML cases, then run the default and extended nightly suites on the same pinned inputs (`R-TST-22`, `R-TST-23`, `R-TST-25`).
  Investigate every remaining failure against the matching source and real containers, distinguish independent bugs from consequences of another failure, and inventory skipped or inapplicable tests with retained supported-version coverage.
  Record the commands, results, input identities and findings in the plan.
  When independent fixes are needed, insert a focused ordered task for each logical fix before T-371 and obtain approval of the revised task list before implementing them.
  Done when: each failure and exclusion has an evidence-backed classification and either no fixes remain or approved follow-on tasks describe them; a failing exploratory suite is not recorded as acceptance.
  Prerequisites: T-369.

- [ ] **T-371 Existing suites pass on the nightly and supported versions.**
  After every inserted fix task is complete, run the default and extended nightly suites with one pinned image and unchanged provider inputs, inspect the affected logs for linkage and event-capture errors, and record results and exclusions (`R-TST-22` to `R-TST-25`).
  Run the supported upgrade-path matrix and extended profile under the existing CI rules, plus `./mvnw -B verify` from the root; report the full verify's runtime and raise a budget overrun with the maintainer.
  Done when: the applicable nightly and supported-version tests pass without weakening their coverage, all exclusions have the plan's evidence, the inputs are reproducible, and the full verify is green.
  Prerequisites: T-370 and every inserted fix task.

- [ ] **T-374 Nightly update checks verify the proposed head.**
  Add read-only default and extended nightly verification for a pin-update PR and explicit dispatch, and make the CI summary fail for a failed, missing, skipped or cancelled required nightly check on a pin change (`R-CI-11`, `R-CI-23`, `R-CI-25`, `D-336`).
  Bind results to the exact PR head and image digest, use one verified provider artifact identity for both runs, and report links and results without exposing write credentials to the test jobs.
  Done when: focused workflow checks cover changed and unrelated pins, successful and failing suites, missing or skipped results, differing image or provider identities, changed heads and explicit dispatch.
  Prerequisites: T-371.

- [ ] **T-375 Nightly image updates are proposed for maintainer merge.**
  Add the scheduled and manual digest check and managed update PR using the scoped token and guarded branch handling in the plan (`R-CI-21` to `R-CI-26`, `D-335`, `D-336`).
  Dispatch the read-only verification against the proposed head; do not enable auto-merge, bypass protections, overwrite human work or use release credentials.
  Report unchanged, invalid, failed, pending and permission-blocked outcomes.
  Update the developer guide for the pin and maintainer merge, and the threat model for the workflow's write permissions.
  Done when: focused tests cover schedule and manual triggers, changed and unchanged digests, malformed or failed registry responses, PR ownership, DCO, head races, dispatch failures, pending approval and maintainer-merge fallback; workflow, shell and documentation checks pass.
  Prerequisites: T-374.

- [ ] **T-376 Hosted checks exercise the update without merging.**
  Obtain the maintainer's agreement before pushing an isolated test branch or creating a test PR, and before changing any repository setting.
  Exercise update creation and a no-change run, the dispatched checks and PR approval behavior, head matching, failure reporting and the documented manual-merge path without merging the test PR or publishing an image (`R-CI-21` to `R-CI-26`, `D-336`).
  Record run links, commands, results and any limitations in the plan; if PR creation permission is unavailable, report the blocker instead of bypassing it.
  Run `./mvnw -B verify` from the root after the CI changes, report its runtime and raise a budget overrun with the maintainer.
  Done when: hosted evidence covers the applicable paths without production merge, documentation and workflow checks pass, and the phase's full verify is green.
  Prerequisites: T-375.

- [ ] **T-372 The maintainer accepts the feature.**
  The maintainer reviews the result and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [ ] **T-373 Fold into the capability files.**
  Move the requirements, assumptions and verification into the affected capture, apply, sandbox-and-tests and CI-and-release capability files, and fold single-requirement decisions into their requirements.
  Review the PRFAQ, README, architecture and operations guides, reference, release notes, threat model, roadmap, limitations, follow-ups, personas, feedback and developer guide as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Do not list Keycloak 27 as supported.
  Done when: documentation checks and `CheckIds.java` pass, every requirement is in its capability file, the phase's full verify has passed with its runtime reported, and the spec, plan and tasks are frozen.
  Prerequisites: all other tasks.
