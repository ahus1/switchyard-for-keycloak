# 020 Slides: tasks

Status: accepted; frozen.

The requirements now live in the [slides capability](../../capabilities/slides.md); these tasks are history.

Tasks implement [plan.md](plan.md) for [spec.md](spec.md), one at a time, in this order: the tooling and checks first, so each deck is built, exported and checked from its first commit, then the theme, the two decks and the closing.
A task is done when its "Done when" items hold and `dev/ci.sh docs lint` passes, and `dev/ci.sh slides` too once T-234 is done, with the runtime reported; no task changes Switchyard's modules, so the Maven verify is not needed.
The coordinator then ticks the box, updates the handover, and commits.

Every task follows the rules of the [001 tasks](../001-walking-skeleton/tasks.md) where they apply: SPDX headers on scripts, and a stop with a report when the spec, the plan or a verified fact turns out to be wrong.
The decks are not part of the distribution, so no task adds to the release notes.
The tooling tasks, T-233 to T-236, are well specified with fast checks and go to Sonnet sub-agents, T-235 and T-236 in parallel with T-233; the coordinator reviews and commits each.
The theme and the decks run in the main loop, as their review needs rendered slides and the maintainer's judgment.
A deck's task may propose a slide type beyond those of T-237, as long as a semantic anchor grounds it and the proposal names it, as the spec's Style section allows; once the maintainer agrees, the type joins the theme and the slides' README in the same task.

## Handover

The tasks are approved.
T-240's demo ran from its notes in a fresh sandbox, and the maintainer approved the talk.
T-242 added profiles to the pitch's list of what stays in sync, and two review questions to the spec.
T-241 moved the review questions into the slides' README.
The maintainer added T-247 after the closing: the decision makers' deck shows that a pipeline can run the upgrade, and the maintainer approved it.
All tasks are done, and the feature is accepted.

## Phase A: tooling and checks

- [x] **T-233 Node.js pinned and kept current.**
  `.nvmrc` at the root with the newest LTS release, if the pitch builds and exports with it, else the newest 22; the docs job's `setup-node` with `node-version-file: .nvmrc`; `CONTRIBUTING.md` names the file next to the JDK; `tool-updates.sh` checks Node.js from nodejs.org's release index, for a newer release in the pinned line and a newer LTS line, with the cooldown, the search for an open issue, and an issue body that asks to update `.nvmrc` and to build the decks (`D-246`).
  Done when: the pitch builds and exports with the pinned version; `tool-updates.sh` without `--issues` lists Node.js when `.nvmrc` holds an older version and not when it holds the newest; `dev/ci.sh lint` passes, actionlint and shellcheck included.

- [x] **T-234 The slides job.**
  The output `slides` of `changes.sh` for `docs/slides/`, `docs/logo/` and `.nvmrc`; `.github/scripts/ci-slides.sh` with `npm ci`, `slidev build` and `slidev export` in both modes for each deck, the Markdown files at the top of `docs/slides/` apart from `README.md` and `LICENSE.md`; `dev/ci.sh slides`; the `slides` job in `ci.yml`, with Node from `.nvmrc`, the caches of `docs/slides/package-lock.json` and of Playwright's Chromium, the artifact kept 14 days, and its place in the final job's `needs` (`R-SLD-2`, `R-SLD-9`, `D-242`).
  Prerequisites: T-233.
  Done when: `dev/ci.sh slides` builds the pitch's web page and exports its PDF in both modes, and fails on a deck with a missing shared slide, tried locally and not committed; `changes.sh` sets `slides` for a change in each of the three paths and not for a change elsewhere in `docs/`; `dev/ci.sh lint` passes.

- [x] **T-235 The checks of the decks.**
  `CheckIds.java` checks `docs/slides/**/*.md`, apart from `node_modules/`, for spec IDs in the whole file, the speaker notes included, and fails on a `style=` attribute, a `class=` with a class that does not start with `sy-`, and an emoji in `decision-makers.md` (`R-SLD-4`, `R-SLD-14`, `D-243`, `D-244`).
  Done when: `CheckIds.java` passes on the pitch and fails on each of an ID in a note, a `style=`, a foreign class and an emoji in `decision-makers.md`, tried locally and not committed.

- [x] **T-236 The slides' license.**
  `docs/slides/LICENSE.md` with CC BY 4.0, the attribution "Switchyard contributors" and the link to the legal code, the logo under the README's terms; the README's License section names it (`R-SLD-13`).
  Done when: `dev/ci.sh docs` passes, lychee included.

## Phase B: theme

- [x] **T-237 The slide types and the pictograms.**
  The layout `statement` and the classes `sy-compare`, `sy-bento` with `sy-tile`, `sy-tile-wide`, `sy-tile-tall` and `sy-tile-hero`, `sy-cats`, `sy-code-note` and `sy-icon`, in neutral tints in both modes; `@iconify-json/noto` pinned exactly; the gallery `docs/slides/slide-types.md`; a line per type in the slides' README (`R-SLD-14`, `D-245`, `D-247`).
  Done when: the gallery with each type, exported in both modes, shows the types on the edges and heights of the spec's Style section, measured on the PNGs, with the contrast of 4.5:1 and the pictograms in color, also with the system's emoji fonts hidden.

- [x] **T-238 The agenda and the shared timeline.**
  The layout `agenda` in `brand/layouts/`, which lists the deck's sections from the slides' `section` frontmatter with numbered circles and highlights the current one; the timeline moved to `shared/timeline.md`, which the pitch includes; Slidev's `section` layout styled in the theme, with its slide in the gallery and its line in the slides' README (`R-SLD-1`, `R-SLD-14`).
  Done when: the pitch's export is unchanged, compared on the PNGs; the gallery's agenda highlights each of its sections in turn in both modes; the section and screenshot slides keep the edges and heights of the other types.

## Phase C: decks

- [x] **T-239 The decision makers' deck.**
  `docs/slides/decision-makers.md`, about 9 slides in the Pyramid Principle's order, with the slide types of the plan, no emojis, speaker notes with the target times, and its line in the slides' README (`R-SLD-3` … `R-SLD-8`, `R-SLD-14`).
  Prerequisites: T-234, T-235, T-237, T-238.
  Done when: the deck passes the review from the five perspectives of the spec's Review section on its export in both modes, the target times add up to between 10 and 20 minutes, the maintainer approves it, and `dev/ci.sh docs slides` passes.

- [x] **T-243 The scenario for the screenshots and the recording.**
  The scenario script, its `dev/ci.sh slides-media` job and the `slides-media` workflow, `workflow_dispatch` only, with the cycle, the screenshots of the demo's steps and of Grafana's panels in both modes, each panel alone through Grafana's `d-solo` view with `theme=light` or `theme=dark` at a fixed size, without the dashboard around it, and the video of the demo as artifacts for 7 days; the developer guide's testing page names the job (`R-SLD-15`, `D-248`).
  Prerequisites: T-234.
  Done when: `dev/ci.sh slides-media` produces the screenshots and the video locally, the workflow does on GitHub once the maintainer agrees to the push, the panels show each phase as a plateau, and `dev/ci.sh lint` passes.

- [x] **T-240 The conference talk.**
  `docs/slides/conference.md`, about 15 to 18 slides in three acts with an agenda and a section slide opening each act, the live demo in the sandbox and a screenshot of each of its steps as the fallback through the component `Screenshot`, from T-243's artifacts, committed as WebP, the slide types and pictograms of the plan, speaker notes with the target times, and its line in the slides' README (`R-SLD-3` … `R-SLD-8`, `R-SLD-14`).
  Prerequisites: T-239, T-243.
  Done when: the demo runs from its notes in a fresh sandbox, the deck passes the review from the five perspectives on its export in both modes, the target times add up to 20 minutes or more, the maintainer approves it, and `dev/ci.sh docs slides` passes.

- [x] **T-242 The pitch revisited.**
  The elevator pitch reviewed again from the five perspectives with what T-237 to T-240 taught: the slide types and pictograms where a slide's idea calls for one, the shared slides as the other decks changed them, and the review questions they added; a change only where it makes a difference, with its anchor named (`R-SLD-5` … `R-SLD-7`, `R-SLD-14`).
  Prerequisites: T-240.
  Done when: the findings are ranked with their anchors, the maintainer approves the changes, the target times still add up to 3 minutes, and `dev/ci.sh docs slides` passes.

## Phase D: closing

- [x] **T-241 The living documents and closing.**
  The review questions of the spec's Review section move into the slides' README as a living list, with the questions the reviews of T-239, T-240 and T-242 added; the roadmap moves 020 to Done; the review of the living documents against the feature's commits, such as the developer guide's testing page for `dev/ci.sh slides` and `AGENTS.md`.
  Prerequisites: T-233 … T-240, T-242, T-243.
  Done when: `dev/ci.sh docs lint slides` passes, and the spec, plan and tasks are accepted with all tasks done.

## Phase E: after the closing

- [x] **T-247 The decision makers' deck: the steps a pipeline runs.**
  A plain slide after the timeline, in the Effort argument, without pictograms: the proxy's preflight check before each step, which refuses a step that would fail, the switch and the rollback as one call each to the proxy's management API, and the status page, metrics and example alerts to watch; the screenshot of the passed preflight check as a partial view of the status page; the plan's slide list, the target times and the deck's length where the deck, the slides' README and the roadmap state it (`R-SLD-6`, `R-SLD-14`, user input).
  Prerequisites: T-241.
  Done when: the slide passes the review from the five perspectives on its export in both modes, the maintainer approves it, the target times add up to the stated length, and `dev/ci.sh docs lint slides` passes.
