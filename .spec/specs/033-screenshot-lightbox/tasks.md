# 033 Screenshot lightbox: tasks

Status: accepted; all tasks done; frozen.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order.
A task is done when its stated checks pass, including `dev/ci.sh lint docs`.
For a slide theme or deck change, also run `dev/ci.sh slides` and report its runtime.
These tasks change no Switchyard Java module, so Maven verify is not needed, as for [020](../020-slides/tasks.md).
The coordinator updates this handover, ticks each completed task and commits it with `033 T-n: what now holds`.
Stop and report if a verified fact contradicts the spec or plan.

## Handover

The spec, plan and task list are accepted.
The maintainer clarified that the lightbox does not affect PDFs.
During T-348 the maintainer chose no visible controls, stopping at the first and last image, and approved fixing the existing relative-base build.
T-348 is complete.
The slide build, browser checks and both PDF modes passed using the installed dependencies, without repeating the CI wrappers' `npm ci`.
The slide builds and exports took 61 seconds.
All 136 PDF pages match the baseline apart from the existing version footer and the phase of the existing animated flow line.
Markdown, links, IDs and the lint job passed.
The maintainer accepted T-349.
T-350 consolidates the requirements and verification into [Slides](../../capabilities/slides.md) and [Website](../../capabilities/website.md).
`D-322` is folded into `R-SLD-22`; `D-321` and `D-323` remain in the log because they span requirements.
The living documents are reviewed: the release notes, slide instructions, testing guide, personas and roadmap reflect the feature.
The README, PRFAQ, architecture, operations, reference, threat model, limitations, feedback and agent instructions need no change for this presentation-only feature.
All tasks are complete; the feature is frozen.

## Implementation and acceptance

- [x] **T-348 Screenshots open and cycle in a lightbox.**
  Before changing the theme, build and preserve the current PDF exports in a git-ignored working directory as the comparison baseline.
  Add the lightbox to `Screenshot.vue` and the theme styles, using the modal, slide-local enumeration, shortcut lock, focus and keyboard behavior of the plan.
  Fix relative-base builds using hash routing while preserving the website's absolute-base history routes.
  Add the Playwright browser check to the slides job and explain the interaction in the slides' README (`R-SLD-17` … `R-SLD-24`, `R-WEB-8`, `D-321` … `D-323`).
  Done when: all plan-mapped browser checks pass; `dev/ci.sh slides` builds and exports every deck in both modes; rendered PDF pages match the baseline in content and layout, apart from the existing slide-version footer; and `dev/ci.sh lint docs` passes.
  Prerequisites: this task list is accepted.

- [x] **T-349 The maintainer accepts the lightbox.**
  The maintainer tries the web presentation, image cycling, keyboard use and the unchanged PDFs, and approves or names a change to make before acceptance.
  Done when: the maintainer has approved the feature.
  Prerequisites: T-348.

- [x] **T-350 The capabilities hold the delivered requirements.**
  Fold the new and restated requirements, verification and any single-requirement decisions into the living slides and website capabilities, retaining cross-requirement decisions in the log.
  Review the living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.
  Done when: `java .github/scripts/CheckIds.java` and `dev/ci.sh lint docs` pass, every requirement and verification mapping resolves, and the spec, plan and tasks are frozen.
  Prerequisites: T-349.
