# NNN Feature title: tasks

Status: draft; not reviewed.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its "Done when" items hold and `./mvnw -B verify` is green from the repository root, with the runtime reported; a task that changes only Markdown passes `dev/ci.sh lint docs` instead.
The coordinator then ticks the box, updates the handover, and commits with a first line `NNN T-n: what now holds`.
A task stops with a report when the spec, the plan or a verified fact turns out to be wrong.
A task that depends on Keycloak's internals runs in the main loop; a well-specified task with fast tests may go to a Sonnet sub-agent, which prepares the change and reports.

## Handover

Nothing done yet; next is T-n.

## Tasks

- [ ] **T-n Title.**
  What changes, with the requirements it covers (`R-AREA-n`).
  Done when: the plan's tests for `R-AREA-n` pass.
  Prerequisites: …

- [ ] **T-l The maintainer accepts the feature.**
  The maintainer tries the result, as the audience will see it, and approves it or names what to change; a change becomes a task before this one.
  Done when: the maintainer has approved the feature.
  Prerequisites: all tasks before it.

- [ ] **T-m Fold into the capability files.**
  The requirements of this spec, as added, restated or withdrawn, move into their capability files; each decision that shaped one requirement moves into that requirement's **Why** and leaves the decision log; the PRFAQ, the README, the release notes and the threat model are current (see [Keeping the documents current](../../../docs/development/keeping-docs-current.md)).
  Done when: `java .github/scripts/CheckIds.java` passes, every requirement of the spec is in a capability file, and the spec, plan and tasks are `frozen`.
  Prerequisites: all other tasks.
