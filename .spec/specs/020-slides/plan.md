# 020 Slides: technical plan

Status: accepted; frozen.

The requirements now live in the [slides capability](../../capabilities/slides.md); this plan is history.

This plan covers what the [spec](spec.md) leaves to build after the exploration: the decision makers' deck, the conference talk, the checks in CI, the license and the living review questions.
It changes no code of Switchyard's modules.

## What exists

The exploration left a working base on `main`:

- `docs/slides/pitch.md`, the elevator pitch, reviewed from the five perspectives of the spec's Review section.
- `docs/slides/shared/how-it-works.md`, the shared slide with the `HowItWorks` diagram (`D-251`).
- `docs/slides/brand/`, the theme as a local Slidev addon: fonts, colors in both modes, header and footer, the `SwitchyardLogo` component, the Mermaid theme, and the classes `sy-cols`, `sy-card`, `sy-note` and `sy-timeline`.
- `docs/slides/package.json` with Slidev 53.1.0, the fonts and Playwright's Chromium pinned, and `docs/slides/README.md`.
- `docs/slides/.markdownlint.jsonc`, the rules relaxed for Slidev's syntax; the docs job's lint and link check already cover `docs/slides/` (`R-SLD-10`).
- `StageDist.java` already excludes `docs/slides/` from the distribution (`R-SLD-11`).
- The footer of each slide names CC BY 4.0.

## Versions

Slidev 53.1.0 and `@slidev/theme-default` 0.25.0, Playwright 1.65.1, Node.js as below, the `@fontsource` packages 5.3.0 and `@iconify-json/noto` 1.2.10, all pinned exactly in `package.json` with `package-lock.json`, so a deck builds the same in a few years.
Updates stay manual, as for Maven and the root's `package.json`: Dependabot proposes only the pinned actions (`D-151`).

Node.js is pinned exactly in a `.nvmrc` at the repository's root, with the newest LTS release when the task runs, 26.13.1 today, provided the decks build and export with it, else the newest 22, 22.23.5, as Node 22 ends in April 2027.
`nvm use` and other version managers read the file on a developer's machine, for the root's `package.json` and for `docs/slides/` below it, as they search the parent directories.
The docs and `slides` jobs' `actions/setup-node` reads the same file with `node-version-file: .nvmrc` instead of its own `'22'`, so CI and the developer run one version and an update changes one line (`D-246`).
`CONTRIBUTING.md` names the file next to the JDK.
The tools job, `tool-updates.sh`, keeps it current, as Dependabot does not (`D-151`): it reads the version from `.nvmrc` and the releases from `https://nodejs.org/dist/index.json`, as Node's GitHub releases name the newest current line, not an LTS one.
It opens one issue for a newer release in the pinned line, and one for a newer LTS line, with the same seven days of cooldown and the same search for an open issue as for the other tools; the issue asks to update `.nvmrc`, rather than `.github/tools.env`, and to build the decks with it.

## Theme

- An agenda for the 20-minute decks, as the spec's style asks: a layout `agenda` in `brand/layouts/` that lists the deck's sections with numbered circles and highlights the current one, read from the `section` frontmatter of the slides, so the agenda cannot drift from the deck.
  It lists the slides with `agenda: true`, the acts' section slides in the talk and the arguments' first slides in the decision makers' deck, so the header of the slides in between can name their own topic; a deck marks a shared slide in its `src:` front matter, which overrides the shared slide's own.
  The current one is the next marked slide after the agenda slide, which a deck may repeat before each act; an agenda shown once highlights none, as no act is next.
  Each act shows the `question` from its marked slide's frontmatter after its name, so the audience knows what each act answers.
  With `recap: true`, the same layout closes the argument before the call to action: every act done, each with the `answer` from its marked slide's frontmatter in place of its question, so the recap cannot drift from the deck either.
  The pitch needs none, as it has five slides.
- The timeline moves to `shared/timeline.md`, so the decision makers' deck and the conference talk include it as the pitch does (`R-SLD-1`).
- New classes only where a deck needs a structure the existing ones do not give; each lands in `brand/styles/index.css` with a line in the slides' README, so the agent who edits a deck finds it.
- The slide types of the spec's Style section (`R-SLD-14`), each as a layout or a `sy-` class, with the existing classes reused where they fit:
  - `layout: statement`, one sentence or a big number with a short line below it, centered, in the title's font;
  - `sy-compare`, two columns with a label each, such as "Today" and "With Switchyard", their rows aligned so the eye reads across;
  - `sy-bento`, a CSS grid of tiles with `sy-tile` and `sy-tile-wide`, `sy-tile-tall` or `sy-tile-hero` for the spans, rounded corners and one gap on every side; Slidev scales its fixed canvas on a narrow screen, so the grid keeps its columns;
  - `sy-cats`, labeled boxes in a row, the label in the header's small capitals, for categories;
  - `sy-code-note`, a code block with its highlighted lines and a `sy-note` beside it, both tops level; the lines a highlight leaves out keep 4.5:1, and every code block takes the tiles' rule and corners;
  - Slidev's `layout: section`, an act's opening slide with its question, after the Three-Act Structure;
  - the component `Screenshot` in `brand/components/`, which shows the light or the dark file of a panel as the deck's mode is, with its alt text and the tiles' rule; `sy-shot` puts a wide panel across the slide with one line below it, and `sy-shot-note` a square one with its notes beside it, after Tufte style, for the demo's fallback;
  - the timeline, the diagram, the cards and the note as they are.

  Slidev's other layouts stay out: `two-cols-header` splits evenly and aligns no rows, which the comparison and annotated code need; `fact` and `quote` add nothing the statement does not, and the decks have no user to quote yet; `iframe` needs the network at the venue; `image-right` paints its image as a CSS background, which has no alt text and cannot change with the deck's mode.

  The tiles and boxes take a neutral tint, `--sy-code-bg`, and a thin rule, in both modes, so blue and green stay with the clusters.
- A pictogram in a tile, box or list item is a Noto emoji as an SVG component before its label, `<noto-NAME class="sy-icon" />`, sized to the label's text; Slidev's icon plugin resolves it from `@iconify-json/noto` under the Apache License 2.0 and bundles only the icons a deck uses (`D-247`).
  The names are on [icones.js.org](https://icones.js.org/collection/noto).
  The decision makers' deck uses none; the check in Checks fails on an emoji or a `<noto-` there, so the rule does not depend on the review alone.
- `docs/slides/slide-types.md` is the gallery: one slide per type, with a note on when to use it and its anchor; a new type or class joins it in the same change, and the `slides` job builds it like the other decks.

## Decision makers' deck

`docs/slides/decision-makers.md`, 10 to 20 minutes, structured by the Pyramid Principle: the answer first, then the three arguments that carry it, each with its evidence.

1. Title: the audience named, "Keycloak upgrades without downtime and with a real rollback" (`R-SLD-6`).
2. The answer, as a statement: Switchyard lowers the risk of an upgrade below today's, as it replaces a maintenance window and a restore that loses data with a switch and a rollback that keep both.
3. Agenda: the three arguments.
4. Risk, as a comparison: today's upgrade against Switchyard's: downtime, paperwork for the window, a rollback by restore that loses everything since the backup, versus no downtime and a rollback for days that keeps users' changes.
5. How it works: the shared slide.
6. Effort: the timeline, shared, with who does what, and what stays frozen.
   A second slide shows that a pipeline can run the steps: the preflight check before each, one call to switch or roll back, and what to watch, with a partial screenshot of the status page.
7. Fit, as categories: when it applies, when it does not, and what Switchyard is not: Keycloak 26.6, 26.7 and 26.8, one database per cluster, the freeze, the proxy as a single point of failure during the window, and the README's Limitations.
8. Evidence, as a bento grid: the upgrade paths tested end-to-end in the hero tile, the status, a preview, and what is synced in the smaller tiles.
9. Summary: the recap, the answer again with each argument's answer.
10. The ask: a rehearsal in a test environment, with the sandbox and the feedback page; the closing cover.

About 10 slides; the first draft shows where in the 10 to 20 minutes it lands, as the spec says.
The caveats get one slide, Fit, quieter than the arguments but complete, since decision makers approve on what they were told.

## Conference talk

`docs/slides/conference.md`, 20 minutes or more, structured as three acts.

- Act 1, today: a minor upgrade of Keycloak, the schema migration, the window and the restore; the question "what if both versions ran at once?".
- Act 2, the idea and the mechanics: the two clusters and the proxy (shared), what the extension captures after each transaction, the proxy's queue and its order, the switch with its drain, and a live demo with the sandbox: a user stays logged in, refreshes a token across the switch and changes their profile on `GREEN`.
  Screenshots of each demo step are the fallback for a failed demo, as the spec's scope says.
- Act 3, the way back: the rollback, the changes that flow back to `BLUE`, the timeline (shared), what is frozen and what Switchyard is not, and where to start.

About 15 to 18 slides with an agenda; the demo takes about 5 minutes of the 20.
Each act opens with a section slide, its question, so the acts stand out; what the extension captures is a bento grid with pictograms, such as a bust for users, a key for credentials and a cookie for sessions, and what Switchyard is not is a set of categories.
Diagrams come simplified from the architecture guide (`R-SLD-8`), each a Mermaid block in the deck or in `shared/` when two decks use it, or a theme component where Mermaid's layout loses the point: `SwitchCycle` for the switch's cycle (`D-249`), `ProxyQueue` and `ProxySpill` for the proxy's queue (`D-250`), `HowItWorks` for the overview on the shared slide (`D-251`).

## Screenshots and the recording

A Grafana panel fills only after a full cycle: the sandbox starts in about a minute, `rebuild-green` takes one or two, Prometheus scrapes every 5 seconds and the panels' rates need about 40 seconds, so each phase needs about two minutes of steady load to show as a plateau, about 12 to 15 minutes in all.
A scenario script runs the cycle in the sandbox: steady logins and token requests, two minutes on `BLUE`, `rebuild-green`, two minutes, the switch to `GREEN`, two minutes, the rollback and two minutes more, noting the time of each step.
Playwright, which `docs/slides/` pins, then:

- screenshots each step of the demo in the account console, in the light and the dark color scheme;
- captures the chosen panels from Grafana's single-panel URL, `d-solo`, with the cycle's absolute `from` and `to`, once with `theme=light` and once with `theme=dark`;
- records the demo's browser as a video, without sound, the fallback when the live demo fails.

A `slides-media` workflow runs it on GitHub on demand, `workflow_dispatch` only, as its runtime costs minutes while the repository is private (`D-153`), and uploads the screenshots and the video as artifacts for 7 days; `dev/ci.sh slides-media` runs the same script locally.
The maintainer commits the screenshots a deck uses as WebP to `docs/slides/public/screenshots/`, cropped to the panel, so the decks build offline and in the `slides` job without the sandbox; the video stays an artifact, downloaded before a talk (`D-248`).
A slide shows one panel, not a dashboard, which a projector makes unreadable: a square panel in `sy-shot-note` with its notes beside it, a wide one in `sy-shot` across the slide with one line below it, each through the component `Screenshot`, which chooses the light or the dark image by the deck's mode, after Tufte style.

## Elevator pitch

The pitch exists; once the other two decks are done, it is revisited with what their making taught, such as the new slide types, the shared slides they changed and the review questions they added, and changed only where that makes a difference, as the spec's Review section asks (user input).
It keeps its three minutes and its AIDA structure, and may use pictograms, as its audience allows.

## Checks

- A `slides` job in `ci.yml`, run only when the new output `slides` of `changes.sh` is true, as the Compose and Kubernetes jobs are: a change under `docs/slides/`, in `docs/logo/`, whose files the theme loads, or in `.nvmrc`; a run by hand and the nightly run set it, like every output (`D-154`).
  It runs `.github/scripts/ci-slides.sh`, which `dev/ci.sh slides` runs locally: `npm ci` in `docs/slides/` with Playwright's Chromium, then for each deck `slidev build` for the web page and `slidev export` for the PDF in both modes, so a broken deck, a missing shared slide, a broken theme or a page that renders wrong in the PDF fails the job (`R-SLD-2`, `R-SLD-9`).
  The PDFs and the web pages are uploaded as an artifact, kept 14 days, so a reviewer sees the slides without a local setup; the release does not take them (`R-SLD-11`).
  The docs job keeps the Markdown lint, the link check and `CheckIds.java` over `docs/slides/`, as before, without Node packages for Slidev.
- `CheckIds.java` checks `docs/slides/**/*.md`, apart from `node_modules/`, for spec IDs in the whole file, the speaker notes included: a presenter reads the notes without the history, so an ID there helps nobody (`R-SLD-4`, `R-SLD-7`).
- A check in `ci-docs.sh`, or in `CheckIds.java` beside the IDs, fails on a `style=` attribute and on a `class=` whose classes do not start with `sy-` in a deck, so the decks keep to the theme (the spec's Findings), on an element other than `div`, `SwitchyardLogo`, `Screenshot`, `SwitchCycle`, `ProxyQueue`, `ProxySpill`, `HowItWorks` and the `noto-` pictograms, which replaces markdownlint's list of elements, and on an emoji or a pictogram in `decision-makers.md` (`R-SLD-14`, `D-247`, `D-249`, `D-250`, `D-251`).
- The `slides` job sets up Node from `.nvmrc` like the docs job, caches `docs/slides/package-lock.json` with `cache-dependency-path`, and caches Playwright's Chromium by its version, so a run downloads it once per update.

## License

- The README's License section adds that `docs/slides/` is under CC BY 4.0, with a link to the license (`R-SLD-13`).
- `docs/slides/LICENSE.md` names CC BY 4.0, the attribution "Switchyard contributors", and links to the license's legal code, so a copied deck carries its terms; the logo stays under the README's terms for the logo.

## Documentation

- The slides' README lists the three decks, the agenda layout and the classes, and gains the review questions from the spec's Review section as a living list (the spec's Review section).
- The roadmap moves 020 to Done once accepted.
- No release notes: the decks are not part of the distribution.
- `R-SLD-12`, publishing on a website, waits for the website of [010](../010-public/spec.md); this plan builds nothing for it.

## Decisions

| ID | Decision | Why | Alternatives |
|---|---|---|---|
| `D-240` | Slidev for the decks, with the theme as a local addon. | The shared slides, Mermaid in the theme's colors and the editable PPTX (the spec's Findings). | Marp, lighter, but no includes and no Mermaid. |
| `D-241` | Each deck names its own structure from the Semantic Anchors catalog: AIDA for the pitch, the Pyramid Principle for the decision makers' deck, three acts for the conference talk. | Each audience needs a different order; a named structure gives the author, the reviewer and an agent the same outline. | One shared structure for all decks, dropped by the maintainer. |
| `D-242` | A `slides` job builds the web pages and exports the PDFs in both modes, only when the slides, the logo or `.nvmrc` change, and uploads them as an artifact. | Only the export shows what goes wrong on the page, such as a missing font, text over the footer, a diagram caught before it rendered or the dark mode; gating the job keeps Chromium's weight to the runs that change a slide. | The web build only, which finds those faults when a presenter exports before a talk; the export in the docs job on every Markdown change. |
| `D-243` | The ID check covers the speaker notes too. | Notes are what a presenter without the history reads; the user docs' exemption for comments serves maintainers, who have the history. | Exempt the notes like comments in the user docs. |
| `D-244` | A deck uses the theme's `sy-` classes on a `div`, but no inline styles or other classes. | The pitch needs columns, cards, notes and the timeline, which Markdown alone cannot lay out; a prefix keeps them in the theme and checkable. | Only layouts and frontmatter, which would need a layout per slide shape. |
| `D-245` | The theme offers named slide types, with the Bento Grid as the anchor for boxes, and emojis as pictograms by audience: none for decision makers, one per tile or item elsewhere; further types join when a semantic anchor grounds them. | A run of bullet lists bores; a named layout gives the author, the reviewer and an agent the same picture, and its criticism a review question; pictograms help recognition without carrying meaning alone. | Bullet lists only, plain but monotonous; emojis everywhere or nowhere, which ignores the audience; an icon font, a dependency for what the emoji gives; the source is `D-247`. |
| `D-246` | Node.js pinned exactly in a root `.nvmrc`, which the docs and `slides` jobs read and the tools job keeps current. | One version for CI and developers, and a deck that builds the same in years; the file is the convention version managers and `setup-node` read, and the tools job's issue makes an update visible, as for the other tools. | `engines` in `package.json`, which npm only warns about; a major version in the workflow, which drifts from the developer's. |
| `D-247` | Pictograms are the Noto emojis as SVG from `@iconify-json/noto`, pinned exactly, which Slidev's icon plugin bundles per deck. | The fontsource Noto Color Emoji is an OpenType-SVG font, whose glyphs Chromium paints empty, so the PDF lost them; SVGs render the same in every browser and the export, without a binary in git or a request at the talk. | A COLRv1 build of the font from a small package with one maintainer; the font vendored into the repository, its first binary; Google Fonts at runtime, which fails offline and sends the audience's addresses to Google. |
| `D-248` | Screenshots and the demo's video come from a scenario script in the sandbox, which a workflow runs on demand; the screenshots a deck uses are committed as WebP, the video stays an artifact. | A dashboard fills only after a cycle of 12 to 15 minutes, which nobody repeats by hand for each change; committed images keep the decks building offline and the `slides` job light. | Screenshots by hand, which drift from the product; the script in the `slides` job, which would start the sandbox on every slide change; the video committed, megabytes that change with every run. |
| `D-249` | The switch's cycle is a theme component, `<SwitchCycle />`, which each click moves one step; an exception to Mermaid, not a slide type. | Mermaid lays a cycle out as a line, and the cycle's shape is the slide's point; a component keeps both modes' colors in the theme, where inline SVG would break `D-244`. | Mermaid's state diagram; inline SVG per slide; a cycle slide type, which waits for an anchor and a second use. |
| `D-250` | The proxy's queue is drawn by two theme components, `<ProxyQueue />` for one batch's way and `<ProxySpill />` for the queue that spills to disk, with numbered batches; further exceptions to Mermaid, not a slide type. | The numbers in their order are the slides' point, which a sequence diagram and a flowchart leave out; the second drawing grows the first, so the audience sees the same queue again. | Mermaid's sequence diagram and flowchart; the drawings redrawn as a sequence, a strip or a flowchart, which the maintainer compared on the slides; inline SVG per slide. |
| `D-251` | The shared overview is drawn by the theme component `<HowItWorks />`: BLUE, the proxy and GREEN side by side, with a click for the switch that moves the traffic and the highlight to GREEN and turns the changes around; no queue in it. | The overview's point is which cluster is active and which way the changes flow, which Mermaid draws neither as a highlight nor as a change of direction; the queue waits for the slide that numbers it, and the pitch and the decision makers' deck do not need it. | The Mermaid flowchart; redrawn with the clusters stacked, side by side with the queue, and top-down with each cluster's database, which the maintainer compared on the slides. |

They are in the [decision log](../../decisions.md).

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SLD-1` | Review: each deck is a Markdown file; shared slides included with `src:` |
| `R-SLD-2` | The `slides` job: the web build and the PDF export in both modes; the review looks at the artifact |
| `R-SLD-3` | Review, Facts perspective; the slides' README asks a docs change to check the slides |
| `R-SLD-4` | `CheckIds.java` over `docs/slides/` |
| `R-SLD-5`, `R-SLD-6`, `R-SLD-7` | Review, Message, Facts and Presenter perspectives |
| `R-SLD-8` | Review, Facts and Design perspectives |
| `R-SLD-9` | The `slides` job: `slidev build` and `slidev export`; the docs job: lychee and `CheckIds.java` |
| `R-SLD-10` | The docs job's markdownlint and lychee over `docs/slides/` |
| `R-SLD-11` | `StageDist.java` excludes `docs/slides/`; the Compose job checks the ZIP |
| `R-SLD-12` | Deferred to [010](../010-public/spec.md) |
| `R-SLD-13` | Review: the footer, the README and `docs/slides/LICENSE.md` |
| `R-SLD-14` | The check for emojis in the decision makers' deck; review, Design perspective, on the slide types rendered in both modes |
| `R-SLD-15` | The `slides-media` workflow, run on demand: its artifacts hold each demo step and each chosen panel in both modes, and the video |

The decks have no automated test of their content, as the docs have none (`C-15`); the Review section is their test.

## Risks

- A Slidev release changes its layers or its CSS, which the theme relies on; the exact pins and the web build in CI catch it before a talk.
- The `slides` job installs about 590 MB with Chromium and takes a few minutes; it runs only when a slide changes, and the caches keep the download to an update of the pins.
- The PDF can differ between Chromium on the runner and on a presenter's machine, such as in a font's rendering; the fonts in the repository and the pinned Playwright keep that small, and the artifact is the reference.
- A live demo fails on a conference network; the conference talk keeps screenshots of each step, and the sandbox pulls its images ahead of time.
- The decision makers' deck may run over 20 minutes; the first draft is timed from its speaker notes before the review.
