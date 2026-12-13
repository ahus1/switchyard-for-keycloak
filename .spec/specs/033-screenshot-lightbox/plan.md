# 033 Screenshot lightbox: technical plan

Status: accepted; frozen.

The requirements and verification are consolidated into [Slides](../../capabilities/slides.md) and [Website](../../capabilities/website.md).
`D-322` is folded into `R-SLD-22`; `D-321` and `D-323` remain in the decision log because they span requirements.

This plan implements [spec.md](spec.md) within the [constitution](../../constitution.md).

## Spec changes

The maintainer clarified that PDFs stay unchanged: the existing slide content and layout remain, while the slide-version footer continues to update as before.
During implementation, the maintainer also asked for a click on the enlarged image to close the lightbox.
The maintainer also asked for no visible lightbox controls, which are not essential and disturb presentations: the left and right arrow keys cycle the screenshots of a slide and stop at the first and last one, and a click on the image closes the lightbox.
The maintainer approved fixing the relative-base build with hash routing while keeping the website's absolute-base history routes.

## Versions and boundaries

Use the existing Vue, Slidev and `playwright-chromium` dependencies in `docs/slides/`; add no runtime or test dependency.
This changes the slide theme, deck build, browser checks and slide documentation, not the Java modules or their boundaries (`C-1`).

## Design

### Screenshot and lightbox

Extend `docs/slides/brand/components/Screenshot.vue` without changing the markup in the decks.
Keep the current mode-specific URL and alt text, frame and `bare` behavior, and wrap the slide image in a named button that opens the lightbox without propagating its click to the deck.

On activation, collect the `Screenshot` controls in DOM order within the activating control's closest Slidev slide wrapper (`.slidev-page`), not the document: Slidev may render other slides at the same time.
Keep the activating control as the return-focus target.
The lightbox initially displays that screenshot; the left and right arrow keys select within this slide's collected controls and stop at the first and last one.
Read the current image URL and alt text from the selected control so a change of deck mode also changes the enlarged image.

Render a native modal dialog teleported to the document body, outside Slidev's scaled slide container, with an image fitted inside the viewport, and a backdrop, without visible controls.
Use the theme's existing colors for both modes.
Keep the dialog's image description current when cycling.
Manage focus as a modal: focus the dialog itself on open, keep keyboard focus inside it while open, and return focus to the activating control on close if it still exists.
Close on Escape, a click on the image or the backdrop.

Acquire Slidev's public `lockShortcuts()` while the lightbox is open and release its returned lock on close and unmount.
Handle left and right arrow keys in the dialog for image navigation, without passing them to Slidev; stop click and touch propagation as needed.
Close and release the lock if the slide is left or the component is unmounted, including a navigation initiated outside the dialog.
Once closed, restore normal Slidev keyboard, click and touch navigation.

Show no close or navigation buttons, so no control hides or reveals itself during a presentation.

Add the overlay and focus styles to `docs/slides/brand/styles/index.css`.
Keep the overlay out of print and export: the ordinary image remains visible, the slide content and layout stay unchanged, and the export never opens the dialog.
Keep image selection local to the deck and compatible with its configured base URL.

### Browser verification

Add a small Playwright check under `docs/slides/tests/` using the already pinned Chromium.
Run it from `.github/scripts/ci-slides.sh` against the built conference deck, with a local server that the check starts on an available loopback port and stops on every exit.
The check uses existing slides with paired screenshots and a bare screenshot; it does not start the sandbox or regenerate media.
Exercise the live web build in light and dark modes, including a non-root base path and blocked external network requests.
Leave the browser and server closed even on failure.
The existing slides job still builds every deck and exports every PDF in both modes.

### Relative-base routing

For `build` in `docs/slides/deck.mjs`, default to Slidev's `--router-mode hash` when the selected base is relative and the caller did not choose a router mode.
Keep history routing for an explicit absolute base unless the caller chooses otherwise, so the website's `/slides/<deck>/<number>` addresses stay valid.
The default relative build uses addresses such as `/deck/#/18` and works under any serving prefix.
The CI check serves the actual default build under a non-root path and also checks an absolute-base history build, including a direct slide address and reload for each.
Neither build option changes PDF export.

## Decisions

- **D-321** Use a native modal dialog outside the scaled slide and Slidev's public shortcut lock.
  Why: the lightbox fills the browser viewport, provides modal keyboard behavior and does not accidentally drive the presentation.
  Alternatives rejected: a slide-sized overlay that is clipped or scaled with the slide; a separate page or browser image that loses the presentation context; intercepting Slidev's private keyboard state.
  Revisit: if Slidev provides a supported screenshot lightbox or changes its public shortcut API.
- **D-322** Collect screenshot controls from the activating slide's rendered wrapper when the lightbox opens.
  Why: the component remains usable without extra deck markup, preserves slide order and excludes screenshots rendered for other slides or views.
  Alternatives rejected: a document-wide image query, which can include preloaded slides; a manually maintained list on each slide, which can drift from the displayed screenshots.
  Revisit: if Slidev offers a stable public API for enumerating components on a slide.
- **D-323** Use Slidev's hash router by default for relative-base builds, and retain history routing for explicit absolute bases.
  Why: a relative base cannot supply Vue Router's history base under an unknown hosting prefix, while the website needs its existing path-style slide addresses.
  Alternatives rejected: requiring every relative build to know its eventual hosting prefix; changing the website to hash addresses; patching Slidev's generated router.
  Revisit: if Slidev supports relocatable history routing.

## Requirement → verification mapping

| Requirement | Verified by |
|---|---|
| `R-SLD-17` | Playwright opens framed and bare screenshots, checks that the slide does not advance and that the image fits the viewport without distortion |
| `R-SLD-18` | Playwright checks the selected image URL and alt text in both modes, including a mode change while open |
| `R-SLD-19` | Playwright closes by Escape, image and backdrop, verifies the slide stays put and focus returns to the activating control |
| `R-SLD-20` | Playwright checks the activation control's accessible name, keyboard activation, focus containment, slide navigation suppression while open and normal navigation after close |
| `R-SLD-21` | Playwright opens local images with external requests blocked and under the built deck's relative base; `dev/ci.sh slides` builds and exports every deck in both modes, and review compares the PDFs with the previous exports for unchanged content and layout, except the existing version footer |
| `R-SLD-22` | Playwright uses the arrow keys on a paired slide, checks that the first and last screenshot stop the cycling and verifies that no screenshot from another slide is included |
| `R-SLD-23` | Playwright checks that the open lightbox contains no buttons |
| `R-SLD-24` | Playwright serves the default relative build under a non-root path, navigates to a slide and reloads its hash address |
| `R-WEB-8` | Playwright serves an explicit absolute-base build, opens and reloads a path-style slide address and verifies the lightbox there |

## Documents to update

Update `docs/slides/README.md` with lightbox and keyboard use.
At the last task, fold the requirements, decisions and verification into [Slides](../../capabilities/slides.md) and [Website](../../capabilities/website.md), and review the living documents as [Keeping the documents current](../../../docs/development/keeping-docs-current.md) requires.

## Risks

- Slidev's wrapper and rendering contexts are framework details; a browser check must catch a change that mixes screenshots across slides or includes a preview.
- The PDF exporter and presenter view can render slides differently from the regular deck; check that neither opens an overlay or changes the static slide.
- The shortcut lock must always be released.
