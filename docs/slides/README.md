# Switchyard's slide decks

The decks are Markdown files for [Slidev](https://sli.dev/), so they change like the rest of the docs.
Their rules for content and style are in the [specification](../../.spec/specs/020-slides/spec.md).

| Deck | Length | Audience |
| --- | --- | --- |
| [`pitch.md`](pitch.md) | 3 minutes | Anyone who runs Keycloak, as an elevator pitch |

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
| [`brand/`](brand) | Switchyard's look as a local Slidev addon: the fonts, the colors, the header and footer, the logo component and the Mermaid theme |
| [`.markdownlint.jsonc`](.markdownlint.jsonc) | The Markdown rules relaxed for Slidev's syntax, each with its reason |

A deck uses the look with `addons: ["@/brand"]` in its first front matter.
The logos come from [`docs/logo`](../logo/README.md); use `<SwitchyardLogo />` instead of an image link, so the logo follows the deck's mode rather than the browser's.
Colors come from the CSS variables in `brand/styles/index.css`, which set both modes; diagrams mark the clusters with `class blue blue` and `class green green` and get their colors from there.
A slide with `section:` in its front matter gets the header and the footer; the title and the last slide leave it out.

## Write a slide

- One sentence per line, as in the other docs.
- Keep the font size the same on every slide; shorten the text instead.
- Put what the speaker says in the notes, an HTML comment at the end of the slide, with a target time.
- Run `dev/ci.sh docs` before you commit; it checks the decks' Markdown and links like the other docs.
