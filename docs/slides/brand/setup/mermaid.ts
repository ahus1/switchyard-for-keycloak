import { defineMermaidSetup } from '@slidev/types'

// Slidev switches Mermaid to its dark theme in dark mode, which ignores most theme variables.
// So the colors come from the deck's CSS variables, which reach into the diagram's shadow root and follow the mode.
const colors = [
  '.node .label-container { fill: var(--sy-code-bg) !important; stroke: var(--sy-text) !important; }',
  '.nodeLabel, .nodeLabel p, .cluster-label span, .cluster-label p, .edgeLabel p, .edgeLabel span { color: var(--sy-text) !important; }',
  '.cluster > rect { fill: var(--sy-cluster-bg) !important; stroke: var(--sy-muted) !important; }',
  '.cluster.blue > rect { fill: var(--sy-blue-tint) !important; stroke: var(--sy-blue) !important; }',
  '.cluster.green > rect { fill: var(--sy-green-tint) !important; stroke: var(--sy-green-accent) !important; }',
  '.flowchart-link { stroke: var(--sy-text) !important; }',
  '.marker, .arrowMarkerPath { fill: var(--sy-text) !important; stroke: var(--sy-text) !important; }',
  '.labelBkg, .edgeLabel, .edgeLabel p { background-color: var(--sy-bg) !important; opacity: 1; }',
]

export default defineMermaidSetup(() => ({
  theme: 'base',
  flowchart: { diagramPadding: 0 },
  // Sequence diagrams scale to the slide's height, which leaves Mermaid's 16 px labels small.
  // Their renderer takes the size from the top-level fontSize, which overrides the sizes under sequence; flowcharts take theirs from the theme variables.
  fontSize: 26,
  sequence: { diagramMarginY: 0, boxMargin: 4 },
  // Room around edge labels on a solid background; their foreignObject is sized to the bare text.
  // Mermaid 12 sets an inline dash on every edge, which hides the dotted pattern.
  themeCSS: '.edgeLabel foreignObject, foreignObject { overflow: visible; } .labelBkg, .edgeLabel p { padding: 0 0.2em; } path.edge-pattern-dotted { stroke-dasharray: 3 3 !important; } '
    + colors.join(' '),
  themeVariables: { fontFamily: 'Barlow, sans-serif' },
}))
