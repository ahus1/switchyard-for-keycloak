# Switchyard's slide decks

The decks are Markdown files for [Slidev](https://sli.dev/), so they change like the rest of the docs.
Their rules for content and style are in the [specification](../../.spec/specs/020-slides/spec.md).

| Deck | Length | Audience |
| --- | --- | --- |
| [`pitch.md`](pitch.md) | 3 minutes | Anyone who runs Keycloak, as an elevator pitch |
| [`conference.md`](conference.md) | 26 minutes with a live demo, plus questions | Keycloak administrators and developers at a conference: today's upgrade, the mechanics, the way back |
| [`decision-makers.md`](decision-makers.md) | 12 minutes, plus questions | Those who approve a Keycloak upgrade: risk, effort, fit and evidence |
| [`slide-types.md`](slide-types.md) | — | Authors: the gallery of slide types, each with when to use it in its notes |

## Present a deck

You need Node.js with npm.

```bash
cd docs/slides
npm ci
npm run dev
```

The browser opens the deck; press `o` for the overview and open the presenter view with the speaker notes from the menu at the bottom left.
The moon button in the menu switches between the light mode, for projectors and print, and the dark mode, for dim rooms and screen recordings; the deck starts in the browser's mode.
`npm run export` writes the PDF to `dist/pitch.pdf`, which git ignores.
`npm run export -- --dark` writes it in the dark mode.
For another deck, run `npx slidev <deck>.md` or `npx slidev export <deck>.md --output dist/<deck>.pdf`.

## What is where

| Path | Contents |
| --- | --- |
| `*.md` | One deck per file |
| [`shared/`](shared) | Slides that several decks include with `src:` |
| [`brand/`](brand) | Switchyard's look as a local Slidev addon: the fonts, the colors, the header and footer, the `agenda` layout, the logo, screenshot and diagram components and the Mermaid theme |
| [`.markdownlint.jsonc`](.markdownlint.jsonc) | The Markdown rules relaxed for Slidev's syntax, each with its reason |

A deck uses the look with `addons: ["@/brand"]` in its first front matter.
The logos come from [`docs/logo`](../logo/README.md); use `<SwitchyardLogo />` instead of an image link, so the logo follows the deck's mode rather than the browser's.
Colors come from the CSS variables in `brand/styles/index.css`, which set both modes; diagrams mark the clusters with `class blue blue` and `class green green` and get their colors from there.
A slide with `section:` in its front matter gets the header and the footer; the title and the last slide leave it out.

## Slide types

Pick the type that fits the slide's idea; [`slide-types.md`](slide-types.md) shows each in both modes.
A new type needs a semantic anchor and joins the theme, the gallery and this list in the same change.

| Type | Use | How | Anchor |
| --- | --- | --- | --- |
| Agenda | Where the talk stands, before each act or argument | `layout: agenda` and a title; it lists the `section` of each slide with `agenda: true`, followed by its `question` if it has one; repeated before each act, it fills the circle of the next one, shown once it fills none; a deck marks a shared slide in its `src:` front matter | Three-Act Structure, Pyramid Principle |
| Recap | What the audience was told, before the call to action | `layout: agenda` with `recap: true` and the deck's answer as the title; it lists each act with the `answer` from its slide's front matter in place of the question | Pyramid Principle |
| Section | An act's opening, its question | `layout: section` with `agenda: true`, `section:` naming the act, `question:` and `answer:` for the agenda and the recap, the question as the title and one line below | Three-Act Structure |
| Bullet list | A few points of equal weight | Markdown list | — |
| Statement | The one point to remember, or a big number | `layout: statement`, a title and one short line | — |
| Comparison | Today against Switchyard | `sy-compare` with two `div`s, each a `###` label and a list of the same length | — |
| Bento grid | Several items of unequal weight | `sy-bento` with `sy-tile` divs, spanned by `sy-tile-wide`, `sy-tile-tall` or `sy-tile-hero` | Bento Grid, with Gestalt's proximity and similarity |
| Categories | Items that fall into groups | `sy-cats` with a `div` per group, each a `###` label and a list | — |
| Cards and notes | The main text with what qualifies it | `sy-cols` with a `sy-card`; `sy-note` below | — |
| Timeline | Steps in order, with their durations | `sy-timeline` around a numbered list | — |
| Code | What an operator types | A code block, short and shortened | — |
| Annotated code | Code that needs a why | `sy-code-note` with a code block whose lines `{1,2}` are highlighted and a `sy-note` | Tufte style |
| Wide screenshot | A time series that needs the slide's width | `sy-shot` with `<Screenshot src="screenshots/NAME.webp" alt="…" />` and one line below | Tufte style |
| Screenshot with notes | A square panel that needs a why | `sy-shot-note` with a `Screenshot` and a `sy-note` | Tufte style |
| Two screenshots with notes | A before and an after, such as the account console on BLUE and on GREEN | `sy-shot-note` with a `sy-shot-pair` of two `Screenshot`s above each other, and a `sy-note` | Tufte style |
| Overview | Which cluster is active and which way the changes flow, with a click for the switch | `<HowItWorks />` on the shared slide, with `clicks: 1`; an exception to Mermaid | — |
| Diagram | How the parts connect | Mermaid, with `class blue blue` and `class green green` | — |
| Cycle of the switch | BLUE to GREEN and back, step by step | `<SwitchCycle />` with `clicks: 4` in the slide's front matter; each click moves one step; an exception to Mermaid | — |
| Proxy's queue | One batch numbered and delivered in order; the queue spilling to disk | `<ProxyQueue />` and `<ProxySpill />`, the second growing the first; exceptions to Mermaid | — |

A pictogram is a Noto emoji as an SVG, `<noto-NAME class="sy-icon" />`, before the label it illustrates: at most one per tile, group or item, never in a title, and none in the decision makers' deck, which the docs job checks.
Find the names on [icones.js.org](https://icones.js.org/collection/noto); the build bundles only those a deck uses.

A screenshot is one panel, not a dashboard, in `public/screenshots/` as two files, `NAME-light.webp` and `NAME-dark.webp`; `Screenshot` takes `NAME.webp` and shows the file of the deck's mode, framed like the tiles; `bare` leaves the frame out for an image that has its own, such as a Grafana panel.
The alt text says what the panel shows, for a screen reader.

## Write a slide

- One sentence per line, as in the other docs.
- Keep the font size the same on every slide; shorten the text instead.
- Put what the speaker says in the notes, an HTML comment at the end of the slide.
- End the notes of each section's first slide with a rule (`***`) and the time by which the speaker should reach it, such as `**By 4:30**`; the last slide adds the end time.
- Run `dev/ci.sh docs` before you commit; it checks the decks' Markdown and links like the other docs.
