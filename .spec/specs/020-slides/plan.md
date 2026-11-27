# 020 Slides: technical plan

Status: draft; not reviewed.

This plan covers what the [spec](spec.md) leaves to build after the exploration: the decision makers' deck, the conference talk, the checks in CI, the license and the living review questions.
It changes no code of Switchyard's modules.

## What exists

The exploration left a working base on `main`:

- `docs/slides/pitch.md`, the elevator pitch, reviewed from the five perspectives of the spec's Review section.
- `docs/slides/shared/how-it-works.md`, the shared slide with the Mermaid diagram.
- `docs/slides/brand/`, the theme as a local Slidev addon: fonts, colors in both modes, header and footer, the `SwitchyardLogo` component, the Mermaid theme, and the classes `sy-cols`, `sy-card`, `sy-note` and `sy-timeline`.
- `docs/slides/package.json` with Slidev 53.1.0, the fonts and Playwright's Chromium pinned, and `docs/slides/README.md`.
- `docs/slides/.markdownlint.jsonc`, the rules relaxed for Slidev's syntax; the docs job's lint and link check already cover `docs/slides/` (`R-SLD-10`).
- `StageDist.java` already excludes `docs/slides/` from the distribution (`R-SLD-11`).
- The footer of each slide names CC BY 4.0.

## Versions

Slidev 53.1.0 and `@slidev/theme-default` 0.25.0, Playwright 1.65.1, Node.js as below, and the `@fontsource` packages 5.3.0, all pinned exactly in `package.json` with `package-lock.json`, so a deck builds the same in a few years.
Updates stay manual, as for Maven and the root's `package.json`: Dependabot proposes only the pinned actions (`D-151`).

Node.js is pinned exactly in a `.nvmrc` at the repository's root, with the newest LTS release when the task runs, 26.13.1 today, provided the decks build and export with it, else the newest 22, 22.23.5, as Node 22 ends in April 2027.
`nvm use` and other version managers read the file on a developer's machine, for the root's `package.json` and for `docs/slides/` below it, as they search the parent directories.
The docs job's `actions/setup-node` reads the same file with `node-version-file: .nvmrc` instead of its own `'22'`, so CI and the developer run one version and an update changes one line (`D-246`).
`CONTRIBUTING.md` names the file next to the JDK.
The tools job, `tool-updates.sh`, keeps it current, as Dependabot does not (`D-151`): it reads the version from `.nvmrc` and the releases from `https://nodejs.org/dist/index.json`, as Node's GitHub releases name the newest current line, not an LTS one.
It opens one issue for a newer release in the pinned line, and one for a newer LTS line, with the same seven days of cooldown and the same search for an open issue as for the other tools; the issue asks to update `.nvmrc`, rather than `.github/tools.env`, and to build the decks with it.

## Theme

- An agenda for the 20-minute decks, as the spec's style asks: a layout `agenda` in `brand/layouts/` that lists the deck's sections with numbered circles and highlights the current one, read from the `section` frontmatter of the slides, so the agenda cannot drift from the deck.
  The pitch needs none, as it has five slides.
- The timeline moves to `shared/timeline.md`, so the decision makers' deck and the conference talk include it as the pitch does (`R-SLD-1`).
- New classes only where a deck needs a structure the existing ones do not give; each lands in `brand/styles/index.css` with a line in the slides' README, so the agent who edits a deck finds it.
- The slide types of the spec's Style section (`R-SLD-14`), each as a layout or a `sy-` class, with the existing classes reused where they fit:
  - `layout: statement`, one sentence or a big number with a short line below it, centered, in the title's font;
  - `sy-compare`, two columns with a label each, such as "Today" and "With Switchyard", their rows aligned so the eye reads across;
  - `sy-bento`, a CSS grid of tiles with `sy-tile` and `sy-tile-wide`, `sy-tile-tall` or `sy-tile-hero` for the spans, rounded corners and one gap on every side, collapsing to one column in the web page on a narrow screen;
  - `sy-cats`, labeled boxes in a row, the label in the header's small capitals, for categories;
  - the timeline, the diagram, the cards and the note as they are.

  The tiles and boxes take a neutral tint, `--sy-code-bg`, and a thin rule, in both modes, so blue and green stay with the clusters.
- An emoji in a tile, box or list item is a `sy-icon` span before its label, sized to the label's cap height; the font is `@fontsource/noto-color-emoji` under the OFL 1.1, pinned like the other fonts and listed first for `.sy-icon` only, so the text keeps Barlow.
  The decision makers' deck uses none; the check in Checks fails on an emoji there, so the rule does not depend on the review alone.

## Decision makers' deck

`docs/slides/decision-makers.md`, 10 to 20 minutes, structured by the Pyramid Principle: the answer first, then the three arguments that carry it, each with its evidence.

1. Title: the audience named, "Keycloak upgrades without downtime and with a real rollback" (`R-SLD-6`).
2. The answer, as a statement: Switchyard lowers the risk of an upgrade below today's, as it replaces a maintenance window and a restore that loses data with a switch and a rollback that keep both.
3. Agenda: the three arguments.
4. Risk, as a comparison: today's upgrade against Switchyard's: downtime, paperwork for the window, a rollback by restore that loses everything since the backup, versus no downtime and a rollback for days that keeps users' changes.
5. How it works: the shared slide.
6. Effort: the timeline, shared, with who does what, and what stays frozen.
7. Fit, as categories: when it applies, when it does not, and what Switchyard is not: Keycloak 26.6, 26.7 and 26.8, one database per cluster, the freeze, the proxy as a single point of failure during the window, and the README's Limitations.
8. Evidence, as a bento grid: the upgrade paths tested end-to-end in the hero tile, the status, a preview, and what is synced in the smaller tiles.
9. The ask: a rehearsal in a test environment, with the sandbox and the feedback page; the closing cover.

About 9 slides; the first draft shows where in the 10 to 20 minutes it lands, as the spec says.
The caveats get one slide, Fit, quieter than the arguments but complete, since decision makers approve on what they were told.

## Conference talk

`docs/slides/conference.md`, 20 minutes or more, structured as three acts.

- Act 1, today: a minor upgrade of Keycloak, the schema migration, the window and the restore; the question "what if both versions ran at once?".
- Act 2, the idea and the mechanics: the two clusters and the proxy (shared), what the extension captures after each transaction, the proxy's queue and its order, the switch with its drain, and a live demo with the sandbox: a user stays logged in, refreshes a token across the switch and changes their profile on `GREEN`.
  Screenshots of each demo step are the fallback for a failed demo, as the spec's scope says.
- Act 3, the way back: the rollback, the changes that flow back to `BLUE`, the timeline (shared), what is frozen and what Switchyard is not, and where to start.

About 15 to 18 slides with an agenda; the demo takes about 5 minutes of the 20.
Each act opens with a statement slide, its question, so the acts stand out; what the extension captures is a bento grid with emoji pictograms, such as 👤 users, 🔑 credentials and 🍪 sessions, and what Switchyard is not is a set of categories.
Diagrams come simplified from the architecture guide (`R-SLD-8`), each a Mermaid block in the deck or in `shared/` when two decks use it.

## Checks

- `ci-docs.sh` runs `npm ci` in `docs/slides/` and builds each deck as a web page with `slidev build`, so a broken deck, a missing shared slide or a broken theme fails the docs job (`R-SLD-9`).
  The PDF export stays local, as it needs Playwright's Chromium, about 300 MB more per run; the web build exercises the same Markdown, layouts and components.
- `CheckIds.java` checks `docs/slides/**/*.md`, apart from `node_modules/`, for spec IDs in the whole file, the speaker notes included: a presenter reads the notes without the history, so an ID there helps nobody (`R-SLD-4`, `R-SLD-7`).
- A check in `ci-docs.sh`, or in `CheckIds.java` beside the IDs, fails on a `style=` attribute and on a `class=` whose classes do not start with `sy-` in a deck, so the decks keep to the theme (the spec's Findings), and on an emoji in `decision-makers.md` (`R-SLD-14`).
- The setup of Node in the docs job caches both lock files, with `cache-dependency-path`.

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
| `D-242` | CI builds the web pages of the decks, not the PDFs. | The web build covers the Markdown, the layouts and the components; the PDF adds Chromium's weight for little more. | Export the PDFs in CI, and upload them as artifacts. |
| `D-243` | The ID check covers the speaker notes too. | Notes are what a presenter without the history reads; the user docs' exemption for comments serves maintainers, who have the history. | Exempt the notes like comments in the user docs. |
| `D-244` | A deck uses the theme's `sy-` classes on a `div`, but no inline styles or other classes. | The pitch needs columns, cards, notes and the timeline, which Markdown alone cannot lay out; a prefix keeps them in the theme and checkable. | Only layouts and frontmatter, which would need a layout per slide shape. |
| `D-245` | The theme offers named slide types, with the Bento Grid as the anchor for boxes, and emojis as pictograms by audience: none for decision makers, one per tile or item elsewhere. | A run of bullet lists bores; a named layout gives the author, the reviewer and an agent the same picture, and its criticism a review question; pictograms help recognition without carrying meaning alone. | Bullet lists only, plain but monotonous; emojis everywhere or nowhere, which ignores the audience; icons from an icon font, which adds a dependency for what the emoji font gives. |
| `D-246` | Node.js pinned exactly in a root `.nvmrc`, which the docs job reads and the tools job keeps current. | One version for CI and developers, and a deck that builds the same in years; the file is the convention version managers and `setup-node` read, and the tools job's issue makes an update visible, as for the other tools. | `engines` in `package.json`, which npm only warns about; a major version in the workflow, which drifts from the developer's. |

They go into `.spec/decisions.md` once the plan is approved.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SLD-1` | Review: each deck is a Markdown file; shared slides included with `src:` |
| `R-SLD-2` | The web build in CI; the PDF export by the review, in both modes |
| `R-SLD-3` | Review, Facts perspective; the slides' README asks a docs change to check the slides |
| `R-SLD-4` | `CheckIds.java` over `docs/slides/` |
| `R-SLD-5`, `R-SLD-6`, `R-SLD-7` | Review, Message, Facts and Presenter perspectives |
| `R-SLD-8` | Review, Facts and Design perspectives |
| `R-SLD-9` | The docs job: `slidev build`, lychee and `CheckIds.java` |
| `R-SLD-10` | The docs job's markdownlint and lychee over `docs/slides/` |
| `R-SLD-11` | `StageDist.java` excludes `docs/slides/`; the Compose job checks the ZIP |
| `R-SLD-12` | Deferred to [010](../010-public/spec.md) |
| `R-SLD-13` | Review: the footer, the README and `docs/slides/LICENSE.md` |
| `R-SLD-14` | The check for emojis in the decision makers' deck; review, Design perspective, on the slide types rendered in both modes |

The decks have no automated test of their content, as the docs have none (`C-15`); the Review section is their test.

## Risks

- A Slidev release changes its layers or its CSS, which the theme relies on; the exact pins and the web build in CI catch it before a talk.
- The docs job grows by `npm ci` for Slidev, about 590 MB with Chromium; `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` keeps Chromium out of CI, as the web build does not need it.
- A live demo fails on a conference network; the conference talk keeps screenshots of each step, and the sandbox pulls its images ahead of time.
- The decision makers' deck may run over 20 minutes; the first draft is timed from its speaker notes before the review.
