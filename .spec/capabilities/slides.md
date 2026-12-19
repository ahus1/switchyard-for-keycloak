# Slides

Status: living; pilot of the living specs (`D-278`).

This is the current contract of Switchyard's slides.
It started as the [020 spec](../specs/020-slides/spec.md), which is now frozen history with the exploration and its findings; a change to the slides' requirements edits this file, and its feature adds only a delta, as the [recipe](../../docs/development/recipes/new-requirement.md) says.
A requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-SLD-n`)", and none of these means it is live.

## Goal

Developer relations presents Switchyard from a set of decks kept as code in this repository: a 3-minute elevator pitch, a deck for decision makers and a conference talk (user input).
The decks take their facts from the user docs, so a release that changes a fact changes the slides in the same review, and an AI agent edits them like any other text file.
The style is minimal and clean, like the talk [Delegate authentication and a lot more to Keycloak with OpenID Connect](https://files.speakerdeck.com/presentations/17be5266e8ac482199ab542ffe41888e/2025-08-17-keycloak-delegating-the-chores-of-authenticating-users-froscon.pdf), and picks up the logo's design and colors.

The slides change no code of Switchyard.
The tool and the theme come from an exploration whose findings are in the 020 spec (`D-240`).

Personas: the community evangelist, who presents the decks; the audiences are anyone at a booth, decision makers who approve an upgrade's approach, and a technical conference audience such as administrators, on-call SREs and Keycloak maintainers.

## Scope

In scope:

- Three decks: the elevator pitch, the decision makers' deck and the conference talk (user input).
- Their theme, their speaker notes and their build into a PDF and a web page.
- A screenshot lightbox in the web decks, with keyboard navigation within the current slide and unchanged PDF exports.
- A check in CI that the decks build.

Out of scope:

- Decks for operations, for Keycloak's internals and for security; they follow in a spec of their own if the three decks in scope show they are needed, or fold into the conference talk (user input).
- Recorded talks, videos and blog posts; the silent recording of the demo, the fallback of `R-SLD-15`, is in scope.
- The demo kit of [010](../specs/010-public/spec.md); a deck links to the sandbox and shows screenshots as the fallback for a failed demo.

## Decks

| Deck | Target length | Audience | Content | Structure |
|---|---|---|---|---|
| Elevator pitch | 3 minutes, about 5 slides | Anyone, such as at a booth or before a longer talk | The problem of upgrading Keycloak without downtime, what Switchyard does, the rollback, an upgrade's timeline, where to start | AIDA Model |
| Decision makers | 10 to 20 minutes (user input) | Decision makers: architects with a CIO, CTO or VP | The problem, how Switchyard solves it, whether it applies to them, and the risk and the effort compared with today's upgrade: a scheduled downtime with its paperwork, and no fallback but a restore that loses data | Pyramid Principle |
| Conference talk | 20 minutes or more | Conference audience, more technical | The idea, the technical concepts such as the two clusters, the replicated changes, the queues and the switch, a live demo of a user staying logged in across the switch and the rollback, where to start | Three-Act Structure |

The structure is a semantic anchor from the [Semantic Anchors catalog](https://llm-coding.github.io/Semantic-Anchors/): a known name that gives an author, a reviewer and an AI agent the same outline, so each deck names one, and only one, as two structures pull against each other (user input).
The elevator pitch follows AIDA: the title slide draws attention, the problem raises interest, how it works, the switch and the timeline build the desire, and the sandbox is the action.
The decision makers' deck puts the conclusion first, as the Pyramid Principle does, since decision makers want the outcome before the reasons; the conference talk tells a story in three acts: today's upgrade, Switchyard's idea and the demo, and the rollback.

The decision makers' deck comes first, as the maintainer decided: adoption starts with their approval, and its message, that Switchyard lowers today's risk rather than adding one, frames the other decks.
It runs 10 to 20 minutes, as the maintainer confirmed: decision makers want the outcome, not the mechanics; the first draft shows where in that range the content lands.
Each deck follows its own structure, as the maintainer decided, since each audience needs a different one; this replaces the earlier decision that the three decks share one structure.
A deck reuses another deck's slide where it fits its structure, such as how it works, so the facts stay in one place.
The decision makers' deck is finished first; the conference talk follows.

## Requirements

- **R-SLD-1** THE decks SHALL be Markdown files under `docs/slides/`, one per deck, with slides that several decks share kept once and included by each.
- **R-SLD-2** THE build SHALL turn each deck into a PDF in 16:9 and a web page with a presenter view, and SHALL work offline, with its fonts and images in the repository, so a talk runs on a conference network.
- **R-SLD-3** WHEN a fact on a slide is in the user docs, THE slide SHALL state it as the docs do, and a change of that fact in the docs SHALL update the slides in the same commit, as for the release notes.
- **R-SLD-4** THE slides SHALL show no spec IDs, as the user docs do (`R-DOC-15`).
  Why the speaker notes too (`D-243`): `CheckIds.java` checks the decks for spec IDs, the speaker notes included, as the notes are what a presenter without the history reads; the user docs' exemption for comments serves maintainers, who have the history.
  Rejected: exempting the notes like comments in the user docs.
- **R-SLD-5** EACH deck SHALL stand on its own: it SHALL assume the audience has read nothing about Switchyard before, not even the README, SHALL explain each term it uses, and SHALL end with where to read next, as the audience reads the docs after the talk, if at all (user input).
- **R-SLD-6** EACH deck SHALL name its audience on the title slide, state the pain in the problem's headline rather than describe today's process, back its claims with what the docs and the CI show, such as the tested upgrade paths, show the call that switches where it promises one, keep the caveats visible but quieter than the benefits, and invite feedback through `docs/feedback.md` on its last slide (user input).
- **R-SLD-7** EACH slide SHALL carry speaker notes with what to say, and each deck its target time per section, so a devrel presenter can give it without the history.
- **R-SLD-8** THE diagrams SHALL be Mermaid in the deck, or a theme component where Mermaid's layout loses the diagram's point, such as a cycle or a queue whose order is the message (user input), simplified from the user docs' diagrams, as the architecture guide's diagram is too detailed to read on a slide; a change of a docs diagram SHALL be checked against the slides' versions in the same review.
  Why the switch's cycle as a component (`D-249`): the cycle, `BLUE` to draining to `GREEN` and back, is the theme component `<SwitchCycle />`, an SVG that each click of the slide moves one step around, and the deck check allows it next to `div`, `SwitchyardLogo`, `Screenshot` and the pictograms; it is an exception to Mermaid for diagrams, not a new slide type.
  Mermaid lays a cycle out as a line or with a long back edge, while the cycle's shape is the point of the slide; inline SVG in a deck would break the theme's rule of `sy-` classes and no styles (`D-244`), and a component keeps the colors of both modes in the theme.
  Rejected: Mermaid's state diagram, which showed the cycle as a line with white space around it; inline SVG with an exception per slide; a general cycle slide type, which needs a semantic anchor and a second use first.
  Revisit: when a second slide needs a cycle, for a slide type with its anchor.
  Why the queue as components (`D-250`): the conference talk draws the proxy's queue with two theme components, which the deck check allows as further exceptions to Mermaid, not a slide type.
  In `<ProxyQueue />`, `BLUE` sends one batch per transaction, and the proxy numbers it behind the earlier ones and delivers in order to `GREEN` once ready; `<ProxySpill />` is the same proxy, whose queue keeps the lowest numbers in memory, writes the newest batch and all later ones to encrypted files and reads them back before the switch.
  The batches' numbers in their order are the point of both slides, which Mermaid's sequence diagram and flowchart leave out, and the second drawing grows the first, so the audience recognizes the queue; components keep the colors of both modes in the theme (`D-244`).
  Rejected: the Mermaid diagrams; a redrawn sequence, a strip of numbered batches without the proxy and a redrawn flowchart, which the maintainer compared on the slides; inline SVG per slide.
  Revisit: when a third diagram needs a drawing, for a diagram slide type with its anchor.
  Why the overview as a component (`D-251`): the shared slide `shared/how-it-works.md` draws Switchyard's overview with the theme component `<HowItWorks />`, which the deck check allows as a further exception to Mermaid.
  Browsers and applications sit above the proxy, `BLUE` to its left and `GREEN` to its right; the active cluster is highlighted, the traffic goes to it, and the changes flow from it through the proxy to the other; the slide's one click is the switch, which moves the highlight and the traffic to `GREEN` and turns the changes around, and the queue stays out of it.
  The overview's point is which cluster is active and which way the changes flow, which the Mermaid flowchart showed neither as a highlight nor as a change of direction; the queue waits for the conference slide that numbers it (`D-250`), and the pitch and the decision makers' deck do not need it.
  Rejected: the Mermaid flowchart; redrawn with the clusters stacked beside the proxy, side by side with the queue in the proxy, and top-down with each cluster's database, which the maintainer compared on the slides.
  Revisit: `D-250`'s trigger, a third drawing, is reached; when a fifth diagram needs one, for a diagram slide type with its anchor.
- **R-SLD-9** WHEN a change touches the slides, THE CI SHALL build each deck's web page, export its PDF in both modes and keep them as an artifact of the run, and SHALL fail on a broken build or export; its `docs` job SHALL fail on a broken link or a spec ID on a slide (user input).
  Why (`D-242`): a `slides` job builds each deck's web page and exports its PDF in both modes only when a change touches `docs/slides/`, `docs/logo/` or `.nvmrc`, and uploads them as an artifact for 14 days; only the export shows faults on the page, such as a missing font, text over the footer, a diagram caught before it rendered or the dark mode; gating the job keeps Chromium's weight of about 300 MB to the runs that change a slide, and the artifact lets a reviewer see the slides without a local setup.
  Rejected: the web build only, which leaves those faults for the presenter to find before a talk; the export in the docs job on every Markdown change.
  Revisit: when the website of [010](../specs/010-public/spec.md) publishes the PDFs.
- **R-SLD-10** THE docs job's Markdown lint and link check SHALL cover `docs/slides/` like the other docs, by default, so the slides keep the docs' common format, which also keeps them easy for an AI agent to read and edit; a rule that conflicts with the slides' syntax MAY be relaxed for `docs/slides/` only, with the reason next to the exception (user input).
- **R-SLD-11** THE distribution and the release SHALL NOT contain the decks, for now: `StageDist.java` excludes `docs/slides/` as it does `docs/logo/` and `docs/development/` (user input).
- **R-SLD-12** THE PDFs and web pages of the decks SHALL eventually be published on Switchyard's website, once it exists (user input).
  The web pages are published by `R-WEB-6`, see [Website](website.md); the PDFs are not yet.
- **R-SLD-13** THE slides SHALL be under CC BY 4.0, which lets others reuse them with credit, while the rest of the repository stays under the Apache License 2.0; the footer of each slide and the README's license section SHALL say so (user input).
- **R-SLD-14** THE theme SHALL offer the slide types of the Style section as layouts or `sy-` classes, and EACH deck SHALL use emojis only as its audience allows: none for decision makers, and elsewhere as pictograms next to the word they illustrate, never in place of it (user input).
  Why the named slide types (`D-245`): the theme offers a statement or big number, a comparison, a bento grid, categories, the timeline, a diagram, code and annotated code, with the Bento Grid of the Semantic Anchors catalog as the anchor for boxes of different sizes, and the list is open to further types that a semantic anchor grounds, named in the proposal.
  Emojis appear only as pictograms next to the word they illustrate, never in a title, none in the decision makers' deck and at most one per tile, box or item elsewhere, from a pinned package (`D-247`).
  A run of bullet lists bores the audience; a named layout gives the author, the reviewer and an AI agent the same picture, and its criticism, too much on one screen, a review question; pictograms help recognition without carrying meaning alone, while decision makers read them as unserious.
  Rejected: bullet lists only, plain but monotonous; emojis everywhere or nowhere, which ignores the audience; an icon set other than the emojis, which audiences recognize less.
- **R-SLD-15** THE screenshots of the demo's steps and of the Grafana dashboard, and a recording of the demo, SHALL come from a scripted scenario in the sandbox, which a CI job runs on demand and whose output it keeps as artifacts, so they can be made again when the product, the dashboard or the story changes (user input).
  Why (`D-248`): the `slides-media` workflow runs the scenario on demand and keeps the screenshots and a silent video of the demo as artifacts for 7 days; the screenshots a deck uses are committed as WebP under `docs/slides/public/screenshots/`, the video is not.
  The dashboard shows each phase only after a cycle of 12 to 15 minutes, which nobody repeats by hand when the product, the dashboard or the story changes; committed images let the decks build offline and keep the `slides` job free of the sandbox; on demand rather than weekly, as the minutes cost while the repository was private (`D-153`).
  Rejected: screenshots by hand, which drift from the product; the scenario in the `slides` job, which would start the sandbox on every slide change; the video committed, megabytes that change with every run.
  Revisit: the repository is now public, so review whether a weekly run is worth finding a broken scenario early.
- **R-SLD-16** THE export SHALL name each PDF `switchyard-<deck>-<title>.pdf`, with the deck's title in lowercase and dashed, and `-dark` before `.pdf` in the dark mode, and the footer of each slide SHALL show the date and commit of the slides' last change, so a PDF shared with others tells what it is and which version (user input).
- **R-SLD-17** WHEN a presenter or reader activates a screenshot in a web deck, THE deck SHALL open that screenshot in a lightbox above the current slide without advancing the deck.
  THE lightbox SHALL enlarge the screenshot to fit the available viewport while preserving its aspect ratio.
- **R-SLD-18** WHILE a lightbox is open, THE deck SHALL show the screenshot for the deck's current light or dark mode and SHALL keep the screenshot's alternative text available to assistive technology.
- **R-SLD-19** WHEN a lightbox is open, THE presenter or reader SHALL be able to close it using the Escape key, a click on the image or a click outside it, without advancing the deck.
  Closing SHALL return keyboard focus to the screenshot's activation control.
- **R-SLD-20** THE screenshot activation control SHALL be keyboard operable and have an accessible name, and THE lightbox SHALL be operable with the keyboard alone.
  WHILE the lightbox is open, THE deck SHALL NOT navigate slides in response to interactions with the lightbox.
- **R-SLD-21** THE lightbox SHALL work offline with the deck's existing local images.
  WHEN a deck is exported to PDF, THE export SHALL retain the existing slide content and layout, including the original screenshots, without an open lightbox or added interactive controls.
  The existing slide-version footer continues to update as `R-SLD-16` requires.
- **R-SLD-22** WHILE a lightbox is open on a slide with multiple screenshots, THE presenter or reader SHALL be able to show the previous or next screenshot on that slide using the left and right arrow keys.
  Moving past either end SHALL keep the first or last screenshot, without wrapping and without changing slides.
  Why slide-local enumeration (`D-322`): collecting screenshot controls from the activating slide's rendered wrapper preserves their order and excludes screenshots rendered for other slides or views, without extra deck markup.
  Rejected: a document-wide image query, which can include preloaded slides; a manually maintained list on each slide, which can drift from the displayed screenshots.
  Revisit if Slidev offers a stable public API for enumerating components on a slide.
- **R-SLD-23** THE lightbox SHALL show only the screenshot, without visible close or navigation controls, so that it does not distract from a presentation.
- **R-SLD-24** WHEN a deck built with the default relative base is served from a root or subdirectory, THE deck SHALL open, navigate and reopen a shared slide address without a client-side not-found page.
  The default relative build uses hash routing; an explicit absolute base keeps history routing unless the caller selects another router mode (`D-323`, `R-WEB-8`).

## Style

Taken from the reference deck, which stays current: plain and typographic rather than decorated, with each slide's type chosen by its idea, so a deck does not read as a run of bullet lists (user input).

- A white page, the title of the slide in color, a small label of the section above it, and a thin rule below the header.
- A footer in small grey text with the license, CC BY 4.0, the name Switchyard for Keycloak unless the deck's title names Switchyard, the deck's title and the slide's number.
- One left edge and one right edge, equally far from the slide's sides, for the header, the title, the text and the footer; the markers of a list sit on it, not in the margin, and a diagram scales to fill the space below the title, centered both ways (user input).
  The first line of text below the title starts at the same height on every slide, whether it is a bullet, a paragraph or a column, and a paragraph there is text, not a subtitle (user input).
- A title slide with the full logo (`docs/logo/switchyard.svg`), and only the symbol (`docs/logo/switchyard-mark.svg`) in a corner of the other slides, so the heading leads and the header stays balanced; the footer names the deck.
  The last slide mirrors the title slide: the full logo, then the call to action and the link, without header or footer, so the deck ends as it starts and the logo does not weigh down the bottom of a content slide (user input).
  On the title slide, the logo is at least as wide as the text beneath it, which keeps to one or two short lines, so the logo leads (user input).
- An agenda with numbered circles that highlights the current section.
- Few words per slide, a diagram or a screenshot where it explains more, and one idea per slide.
- Slide types beyond the bullet list, each for one kind of idea, so a deck does not read as a run of bullet lists (user input).
  The [slides' README](../../docs/slides/README.md#slide-types) lists the types with their use, markup and anchor, and the gallery deck shows each rendered, so an author sees the types before choosing one (user input).
  Each type is grounded in a semantic anchor from the catalog, one the decks already name or another, and a proposed type names it; the type then joins the theme, the gallery and the README with its anchor (user input).
  Boxes differ by label, size and position, not by color, since blue and green mark only the clusters.
- Emojis as pictograms, with care and depending on the audience (user input): none in the decision makers' deck, where they read as unserious; at most one per tile, category or list item in the pitch and the conference talk, next to the label it illustrates, never in a title and never in place of a word, so a slide reads the same without them and a screen reader does not break up a sentence.
  The pictograms come from a pinned package as images in the build, not from a font of the system or a remote one, so a pictogram looks the same on every machine and in the PDF.
- The logo's colors:
  - slate `#363f4d` for text;
  - green `#0cb87f` for accents, with `#07875d` for text on white, as the logo does in its light scheme;
  - blue `#0f81eb`.
  Blue and green also mark the clusters `BLUE` and `GREEN` in every diagram, and nothing else.
  The outline of the active `GREEN` cluster uses the darker green of the text, so it is no brighter than `BLUE`'s.
  The overview slide, shared by the decks, shows the diagram with the steps of how Switchyard works beside it, as the website does, and the third step appears with the click.
- An open-licensed sans-serif font, and an open-licensed monospace font for code, both kept in the repository, so code looks the same on every machine.
- Contrast of at least 4.5:1 for text (WCAG AA) and text no smaller than about 18 pt on a projector.

A light and a dark mode, as the maintainer decided: light for projectors and printed PDFs, dark for dim rooms and screen recordings.
The logo already follows both schemes, the green for text is `#0cb87f` on dark, and the contrast rule applies to both modes.

## Review

The elevator pitch reached its shape through rounds of review from several perspectives, each of which found what the others missed (user input).
A deck is reviewed from each of them before it is accepted, on slides rendered in both modes, as the live preview can be stale, and the export too after a change of the theme until Vite's cache in `node_modules/.vite` is cleared.
A review names its anchor for each finding, ranks the findings by the difference they make, and changes only those that make one, so the deck does not churn (user input).
Each deck's wording follows Plain Language (ISO 24495), as the user docs do, and the perspectives check against semantic anchors of the same catalog: the Curse of Knowledge for the facts, the Premortem for the caveats, and the Gestalt Principles, Tufte Style, the Bento Grid and WCAG 2.2 AA for the design (user input).
The questions started with what the pitch's reviews asked; each review that finds a gap they miss adds its question.

The questions live in the [slides' README](../../docs/slides/README.md#review-a-deck), kept current like the developer guide; this section keeps why they exist.

## Verification

The decks have no automated test of their content, as the docs have none (`C-15`); the Review section is their test.
The lightbox and deck routing are interactive behavior, checked by `docs/slides/tests/lightbox.mjs` in the slides job.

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
| `R-SLD-12` | The web pages: `R-WEB-6` in [Website](website.md); the PDFs are deferred |
| `R-SLD-13` | Review: the footer, the README and `docs/slides/LICENSE.md` |
| `R-SLD-14` | The check for emojis in the decision makers' deck; review, Design perspective, on the slide types rendered in both modes |
| `R-SLD-15` | The `slides-media` workflow, run on demand: its artifacts hold each demo step and each chosen panel in both modes, and the video |
| `R-SLD-16` | The `slides` job's artifact: the PDFs' names and footers |
| `R-SLD-17` | Playwright opens framed and bare screenshots, checks that the slide does not advance and that the image fits the viewport without distortion |
| `R-SLD-18` | Playwright checks the selected image URL and alt text in both modes, including a mode change while open |
| `R-SLD-19` | Playwright closes by Escape, image and backdrop, verifies the slide stays put and focus returns to the activating control |
| `R-SLD-20` | Playwright checks the activation control's accessible name, keyboard activation, focus containment, slide navigation suppression while open and normal navigation after close |
| `R-SLD-21` | Playwright opens local images with external requests blocked and checks print mode; the slides job exports every deck in both modes, and review compares PDF content and layout after a theme change |
| `R-SLD-22` | Playwright uses the arrow keys on a paired slide, checks that the first and last screenshot stop the cycling and verifies that no screenshot from another slide is included |
| `R-SLD-23` | Playwright checks that the open lightbox contains no buttons |
| `R-SLD-24` | Playwright serves the default relative build under a non-root path, navigates to a slide and reloads its hash address; the slides job also checks an explicit router-mode override |

## History

- The [020 spec](../specs/020-slides/spec.md) holds the exploration of Slidev and Marp and its findings, the [plan](../specs/020-slides/plan.md) how the decks, the theme and the CI jobs were built, and the [tasks](../specs/020-slides/tasks.md) the order of the work.
- The 020 decisions `D-240`, `D-241`, `D-244`, `D-246` and `D-247` are in the [decision log](../decisions.md), and `D-239` is in [User docs](docs.md); `D-242`, `D-243`, `D-245` and `D-248` to `D-251` are folded into `R-SLD-9`, `R-SLD-4`, `R-SLD-14`, `R-SLD-15` and `R-SLD-8`.
- [033](../specs/033-screenshot-lightbox/spec.md) added the screenshot lightbox (`R-SLD-17` to `R-SLD-23`) and fixed relative-base web routing (`R-SLD-24`).
  Its slide-local enumeration decision (`D-322`) is folded into `R-SLD-22`; its modal and shortcut-lock decision (`D-321`) and routing decision (`D-323`) remain in the log because they span requirements.
- A change to the slides adds its requirements to its own spec as a delta against this file, and the feature's last task folds it in here.
