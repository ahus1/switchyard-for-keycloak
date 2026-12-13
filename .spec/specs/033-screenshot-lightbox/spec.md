# 033 Screenshot lightbox

Status: accepted; frozen.

The current requirements live in [Slides](../../capabilities/slides.md) and [Website](../../capabilities/website.md).
This feature is frozen history.

## Goal

A presenter or reader can enlarge a slide's screenshot without leaving the deck, so details that are too small on the slide are easier to show.

Personas: the [community evangelist](../../personas.md#community-evangelist), who presents the demo's screenshots, and the [conference audience](../../personas.md#conference-audience), who read them.

## Scope

In scope:

- Screenshots rendered by the shared `Screenshot` component in the decks and slide gallery, including framed, bare, paired and wide screenshots.
- An interactive lightbox in the web presentation, in both light and dark modes.
- Keyboard access, cycling through a slide's screenshots, dismissal, slide navigation and the existing offline and PDF export behavior.
- Navigation of the existing relative-base web build when served from a subdirectory.

Out of scope:

- Zooming diagrams, videos or other slide content.
- Changing the screenshots or their captions.

## Terms

- **Lightbox**: an overlay above the current slide that shows one screenshot enlarged while keeping the deck behind it.

## Requirements

### [Slides](../../capabilities/slides.md)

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
- **R-SLD-23** THE lightbox SHALL show only the screenshot, without visible close or navigation controls, so that it does not distract from a presentation.
- **R-SLD-24** WHEN a deck built with the default relative base is served from a root or subdirectory, THE deck SHALL open, navigate and reopen a shared slide address without a client-side not-found page.

## Restated and withdrawn from earlier specs

The existing offline and export requirements of [Slides](../../capabilities/slides.md), including `R-SLD-2` and `R-SLD-9`, remain in force.

- **R-WEB-8** (restated; [Website](../../capabilities/website.md)) THE site's build SHALL build each deck with the absolute base path of its own URL, `/slides/<deck>/`, and history routing, so the website keeps the slide addresses of `R-WEB-14`.
  The decks' default relative-base build uses hash routing instead, so it also works under a subdirectory.

## Assumptions

- The presenter or reader uses a browser that runs the existing Slidev deck.

## Ideas for the plan

- Reuse the shared `Screenshot` component so the decks need no new screenshot markup.
- Check the live deck and PDF exports in both modes, including keyboard use and normal slide navigation.

## Open questions

None.
