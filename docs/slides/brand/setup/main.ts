import { defineAppSetup } from '@slidev/types'

// Mermaid renders into a shadow root; fit its SVG to the space left on the slide.
// The viewBox keeps the aspect ratio, which centers the diagram both ways.
const fit = new CSSStyleSheet()
fit.replaceSync(':host(.mermaid) > svg { position: absolute; inset: 0; width: 100%; height: 100%; max-width: none !important; overflow: visible; }')
const attachShadow = Element.prototype.attachShadow
Element.prototype.attachShadow = function (init) {
  const root = attachShadow.call(this, init)
  root.adoptedStyleSheets = [...root.adoptedStyleSheets, fit]
  return root
}

export default defineAppSetup(() => {})
