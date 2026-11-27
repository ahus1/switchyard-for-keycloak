# 020 Slides

Status: accepted.

## Goal

Developer relations presents Switchyard from a set of decks kept as code in this repository: a 3-minute elevator pitch, a deck for decision makers and a conference talk (user input).
The decks take their facts from the user docs, so a release that changes a fact changes the slides in the same review, and an AI agent edits them like any other text file.
The style is minimal and clean, like the talk [Delegate authentication and a lot more to Keycloak with OpenID Connect](https://files.speakerdeck.com/presentations/17be5266e8ac482199ab542ffe41888e/2025-08-17-keycloak-delegating-the-chores-of-authenticating-users-froscon.pdf), and picks up the logo's design and colors.

This spec runs alongside Milestone 2 and changes no code of Switchyard.
An exploration settles the tool and the theme before the spec is reviewed (user input).

Personas: the community evangelist, who presents the decks; the audiences are anyone at a booth, decision makers who approve an upgrade's approach, and a technical conference audience such as administrators, on-call SREs and Keycloak maintainers.

## Scope

In scope:

- Three decks: the elevator pitch, the decision makers' deck and the conference talk (user input).
- Their theme, their speaker notes and their build into a PDF and a web page.
- A check in CI that the decks build.

Out of scope:

- Decks for operations, for Keycloak's internals and for security; they follow in a spec of their own if the three decks in scope show they are needed, or fold into the conference talk (user input).
- Recorded talks, videos and blog posts; the silent recording of the demo, the fallback of `R-SLD-15`, is in scope.
- The demo kit of [010](../010-public/spec.md); a deck links to the sandbox and shows screenshots as the fallback for a failed demo.

## Decks

| Deck | Length | Audience | Content | Structure |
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
- **R-SLD-5** EACH deck SHALL stand on its own: it SHALL assume the audience has read nothing about Switchyard before, not even the README, SHALL explain each term it uses, and SHALL end with where to read next, as the audience reads the docs after the talk, if at all (user input).
- **R-SLD-6** EACH deck SHALL name its audience on the title slide, state the pain in the problem's headline rather than describe today's process, back its claims with what the docs and the CI show, such as the tested upgrade paths, show the call that switches where it promises one, keep the caveats visible but quieter than the benefits, and invite feedback through `docs/feedback.md` on its last slide (user input).
- **R-SLD-7** EACH slide SHALL carry speaker notes with what to say, and each deck its target time per section, so a devrel presenter can give it without the history.
- **R-SLD-8** THE diagrams SHALL be Mermaid in the deck, or a theme component where Mermaid's layout loses the diagram's point, such as a cycle or a queue whose order is the message (user input), simplified from the user docs' diagrams, as the architecture guide's diagram is too detailed to read on a slide; a change of a docs diagram SHALL be checked against the slides' versions in the same review.
- **R-SLD-9** WHEN a change touches the slides, THE CI SHALL build each deck's web page, export its PDF in both modes and keep them as an artifact of the run, and SHALL fail on a broken build or export; its `docs` job SHALL fail on a broken link or a spec ID on a slide (user input).
- **R-SLD-10** THE docs job's Markdown lint and link check SHALL cover `docs/slides/` like the other docs, by default, so the slides keep the docs' common format, which also keeps them easy for an AI agent to read and edit; a rule that conflicts with the slides' syntax MAY be relaxed for `docs/slides/` only, with the reason next to the exception (user input).
- **R-SLD-11** THE distribution and the release SHALL NOT contain the decks, for now: `StageDist.java` excludes `docs/slides/` as it does `docs/logo/` and `docs/development/` (user input).
- **R-SLD-12** THE PDFs and web pages of the decks SHALL eventually be published on Switchyard's website, once it exists (user input).
- **R-SLD-13** THE slides SHALL be under CC BY 4.0, which lets others reuse them with credit, while the rest of the repository stays under the Apache License 2.0; the footer of each slide and the README's license section SHALL say so (user input).
- **R-SLD-14** THE theme SHALL offer the slide types of the Style section as layouts or `sy-` classes, and EACH deck SHALL use emojis only as its audience allows: none for decision makers, and elsewhere as pictograms next to the word they illustrate, never in place of it (user input).
- **R-SLD-15** THE screenshots of the demo's steps and of the Grafana dashboard, and a recording of the demo, SHALL come from a scripted scenario in the sandbox, which a CI job runs on demand and whose output it keeps as artifacts, so they can be made again when the product, the dashboard or the story changes (user input).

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
- Slide types beyond the bullet list, each for one kind of idea (user input):
  - a statement or a big number, for the one point to remember;
  - a comparison, for today's upgrade against Switchyard's;
  - a bento grid, for several items of unequal weight, the most important in the largest tile;
  - categories, as labeled boxes, for items that fall into groups;
  - the timeline, a diagram and code, as the pitch has them;
  - annotated code, the code beside a note that explains its highlighted lines, after Tufte style, where caption, annotation and graphic sit in one place (user input).

  The Bento Grid from the Semantic Anchors catalog names the boxes, as AIDA names a structure: tiles of different sizes on one grid, one idea per tile, size carrying the hierarchy.
  Gestalt's proximity and similarity keep the tiles one system, and the anchor's criticism, too much on one screen, becomes a review question.
  Boxes differ by label, size and position, not by color, since blue and green mark only the clusters.

  The list is open: an author or an agent may propose another slide type, as long as a semantic anchor grounds it, one the decks already name or another from the catalog, and the proposal names it; the type then joins the theme and the slides' README with its anchor (user input).
  A gallery deck shows every slide type with a note on when to use it and its anchor, and changes with the theme, so an author sees the types rendered before choosing one (user input).
- Emojis as pictograms, with care and depending on the audience (user input): none in the decision makers' deck, where they read as unserious; at most one per tile, category or list item in the pitch and the conference talk, next to the label it illustrates, never in a title and never in place of a word, so a slide reads the same without them and a screen reader does not break up a sentence.
  The pictograms come from a pinned package as images in the build, not from a font of the system or a remote one, so a pictogram looks the same on every machine and in the PDF.
- The logo's colors:
  - slate `#363f4d` for text;
  - green `#0cb87f` for accents, with `#07875d` for text on white, as the logo does in its light scheme;
  - blue `#0f81eb`.
  Blue and green also mark the clusters `BLUE` and `GREEN` in every diagram, and nothing else.
- An open-licensed sans-serif font, and an open-licensed monospace font for code, both kept in the repository, so code looks the same on every machine.
- Contrast of at least 4.5:1 for text (WCAG AA) and text no smaller than about 18 pt on a projector.

A light and a dark mode, as the maintainer decided: light for projectors and printed PDFs, dark for dim rooms and screen recordings.
The logo already follows both schemes, the green for text is `#0cb87f` on dark, and the contrast rule applies to both modes.

## Review

The elevator pitch reached its shape through rounds of review from several perspectives, each of which found what the others missed (user input).
A deck is reviewed from each of them before it is accepted, on slides rendered in both modes, as the live preview can be stale, and the export too after a change of the theme until Vite's cache in `node_modules/.vite` is cleared.
A review names its anchor for each finding, ranks the findings by the difference they make, and changes only those that make one, so the deck does not churn (user input).
Each deck's wording follows Plain Language (ISO 24495), as the user docs do, and the perspectives check against semantic anchors of the same catalog: the Curse of Knowledge for the facts, the Premortem for the caveats, and the Gestalt Principles, Tufte Style, the Bento Grid and WCAG 2.2 AA for the design (user input).
The questions below are what the pitch's reviews asked; each review that finds a gap they miss adds its question.

- **Message**, as marketing reviews it:
  - Does the title slide name the audience, and does the problem's headline state the pain rather than describe today's process, with the cause after it and quieter?
  - Is the claim exact about its scope, such as minor and major upgrades, as patch releases already update without downtime?
  - Does the deck show the full value, such as everything Switchyard syncs, rather than the first item that comes to mind?
  - Is each claim backed by what the docs and the CI show, such as the tested upgrade paths and the call that switches?
  - Are the caveats, such as the freeze, visible but quieter than the benefits?
  - Does the deck answer the question the audience asks next, such as how long an upgrade takes, and where the decisions and the point of no return are?
  - Does it end with one call to action and an invitation for feedback?
  - Does it state the project's status, such as a preview, so the audience does not assume it is ready for production (Premortem)?
  - Does each slide carry one idea, with a caveat stated once, on the slide where it is quietest, rather than as a card beside the benefits?
- **Facts**, as the maintainer reviews them:
  - Does each fact, duration and step match the user docs, such as the timeline's phases and their durations?
  - Does each term name what it refers to, such as what the freeze covers, even when an earlier slide said it?
  - Do the speaker notes explain each term the slide uses, such as the extension and the clone, for an audience that has read nothing before?
  - Does the slide use the audience's words rather than the project's, such as "tested end-to-end" rather than "tested in CI" (Curse of Knowledge)?
  - Does a range name every version it covers, so a listener on a version in between sees it included, such as "26.6, 26.7 and 26.8" rather than "26.6 to 26.8"?
  - Does a diagram show every flow a claim relies on, such as the changes going back to `BLUE` after the switch, which make the rollback keep them?
  - Does each word keep one meaning across the deck, such as one decision called go or no-go, and is each sentence unambiguous, such as users who change their profiles rather than users who "can be updated" (Plain Language)?
- **Design**:
  - Do the header, title, text and footer share one left and one right edge, does the first line start at the same height on every slide, and is the font size the same on all slides?
  - Does each short line fit on one line, with the text shortened rather than wrapped, and an explicit break where a wrap is needed, such as in a diagram's label?
  - Do the diagram, the logos and the cards fill their space and stay balanced, with the last slide mirroring the first?
  - Do both modes keep the contrast, the logos and the diagram's colors?
  - Do list-like elements, such as the timeline, put their markers and text where the bullets of the other slides do, measured on the rendered slides rather than judged by eye?
  - Does each note fit above the footer in both modes?
  - Does each slide's type fit its idea, and do consecutive slides vary their type rather than repeat bullet lists?
  - Does a bento grid's largest tile hold the most important item, with one idea per tile and not too much on one screen (Bento Grid)?
  - Does each emoji stand next to the word it illustrates, does the slide read the same without it, and does the deck's audience allow it?
  - Does a chart's range and scale show the value its caption cites, rather than letting an earlier peak flatten it?
- **Presenter**:
  - Does the last time mark in the speaker notes match the deck's length, and do the title, the footer, this spec and the README state the same length?
  - Can a presenter who has not followed the history give the deck from the notes alone?
  - Do the notes answer the objections a premortem predicts, such as Keycloak's rolling updates, the proxy as a single point of failure, and whether a rollback is a downgrade?
  - Does each step the demo slide promises have its fallback screenshot, such as the change on GREEN that the rollback keeps?
- **Source**:
  - Is the Markdown free of theme settings, with the look in `docs/slides/brand/`, and do the docs job's lint and link check pass?

These questions move into the slides' README once the spec is accepted and stay a living document there, kept current like the developer guide; this spec keeps why they exist.

## Exploration

Before the review, build the elevator pitch from `docs/prfaq.md` twice, once with each candidate, with the theme above, and compare them.
The prototypes stay in the git-ignored `dev/.generated/020/`; the findings go into this spec.

Candidates:

- **[Slidev](https://sli.dev/)**: Markdown with frontmatter in a Vue and Vite project.
  It has layouts, slides imported from other files, Mermaid, a presenter view with notes, light and dark schemes, and export to PDF, PNG and PPTX through Playwright, including PPTX with editable text.
  It weighs more: a Node project with `node_modules` and a Chromium for the export, pinned to build the same in a few years.
- **[Marp](https://marp.app/)**: one Markdown file per deck and a theme as one CSS file, converted to HTML, PDF and PPTX by a CLI.
  It is lighter and more predictable to edit, but it cannot include one file in another, has no Mermaid, and lays out two columns only through CSS.

Both are Markdown, which AI agents edit well; the difference is how much an agent can get wrong.
Slidev's components and utility classes let a slide drift from the theme, while Marp's single CSS keeps every slide alike.

What the exploration compares:

- Effort for the theme, and how close it gets to the reference deck.
- Sharing slides between decks.
- Mermaid diagrams from the docs, rendered offline.
- Presenter view with notes and a timer.
- Quality of the PDF, and of the PPTX for presenters who want it.
- Weight of the build in CI and on a presenter's laptop, and offline use.
- How an AI agent fares when it adds a slide, changes a fact and fixes a layout.

## Findings

The elevator pitch was built with both tools, Slidev 53.1 and Marp CLI 4.5, from the PRFAQ, with the theme of the style above, a shared slide with a Mermaid diagram, and speaker notes with target times.
Both reach the reference deck's look, and both build offline with Barlow and Barlow Condensed, the logo's typeface, and JetBrains Mono for code, from `@fontsource` under the SIL Open Font License.

| | Slidev | Marp |
|---|---|---|
| Theme | A CSS file and a Vue component with the header and the footer, about 60 lines; the header shows the section from each slide's frontmatter | A CSS file of about 25 lines; the header is a directive repeated on each slide |
| Pitfalls met | A white slide background hid the global layers; per-slide layers fixed it | The default theme does not lay out a slide as a flex column, and the header's logo needed absolute positioning |
| Shared slides | Built in: `src: ./shared/how-it-works.md` | None; a script would have to concatenate files |
| Mermaid | Built in, rendered with the theme's colors and font | Pre-rendered to SVG with `mermaid-cli`, a second Chromium; the SVG shown as an image falls back to Arial, as it cannot load the page's font |
| PDF | 5 seconds | 2 seconds |
| Web page | A 6.6 MB single-page app with a presenter view, notes, a timer and the next slide | A 115 KB HTML file with a presenter view and notes |
| PPTX | Images with notes, or with editable text and shapes | Images with notes; editable only through LibreOffice |
| Install | 590 MB of `node_modules` and Playwright's Chromium | 580 MB, mostly for `mermaid-cli` |

Both are Markdown that an AI agent edits well: adding a slide, changing a fact and moving the header needed no knowledge beyond the theme.
Each tool needed one look into its source or its compiled CSS for the theme, once.

Decision of the maintainer, as recommended: Slidev, for the shared slides that the decks need, the Mermaid diagrams in the theme's colors without a second toolchain, and the editable PPTX that some presenters ask for.
To keep slides from drifting from the theme, a deck uses only the theme's layouts, the `section` frontmatter and the theme's own classes, such as `sy-note`, on a `div`, and no inline styles or utility classes; the docs job checks that (user input).

## Open questions

None.
