<!-- The switch's cycle, BLUE to GREEN and back through draining, drawn as a circle, which Mermaid lays out as a line (D-249).
     Each click of the slide moves one step: cutover, drain time over, rollback, drain time over; the slide sets clicks: 4. -->
<script setup lang="ts">
import { computed } from 'vue'
import { useSlideContext } from '@slidev/client'

const { $clicks } = useSlideContext()
const step = computed(() => Math.min(Math.max($clicks.value, 0), 4))
const active = computed(() => ['blue', 'top', 'green', 'bottom', 'blue'][step.value])
</script>

<template>
  <svg class="sy-cycle" viewBox="0 0 900 400" role="img" aria-label="BLUE, cutover, draining, GREEN, rollback, draining, BLUE">
    <defs>
      <marker id="sy-cycle-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" class="head" />
      </marker>
      <marker id="sy-cycle-arrow-on" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" class="head-on" />
      </marker>
    </defs>
    <path class="edge" :class="{ on: step >= 1 }" d="M150,165 C160,95 250,62 352,58" />
    <path class="edge" :class="{ on: step >= 2 }" d="M548,58 C650,62 740,95 750,165" />
    <path class="edge" :class="{ on: step >= 3 }" d="M750,235 C740,305 650,338 548,342" />
    <path class="edge" :class="{ on: step >= 4 }" d="M352,342 C250,338 160,305 150,235" />
    <text class="label" :class="{ on: step === 1 }" x="190" y="78" text-anchor="end">cutover</text>
    <text class="label" :class="{ on: step === 2 }" x="710" y="78" text-anchor="start">drain time over</text>
    <text class="label" :class="{ on: step === 3 }" x="710" y="338" text-anchor="start">rollback</text>
    <text class="label" :class="{ on: step === 4 }" x="190" y="338" text-anchor="end">drain time over</text>
    <g class="node blue" :class="{ on: active === 'blue' }"><rect x="60" y="165" width="180" height="70" rx="14" /><text x="150" y="208">BLUE</text></g>
    <g class="node green" :class="{ on: active === 'green' }"><rect x="660" y="165" width="180" height="70" rx="14" /><text x="750" y="208">GREEN</text></g>
    <g class="node drain" :class="{ on: active === 'top' }"><rect x="360" y="25" width="180" height="66" rx="33" /><text x="450" y="66">Draining</text></g>
    <g class="node drain" :class="{ on: active === 'bottom' }"><rect x="360" y="309" width="180" height="66" rx="33" /><text x="450" y="350">Draining</text></g>
    <text class="hub" x="450" y="195">users stay</text>
    <text class="hub" x="450" y="228">logged in</text>
  </svg>
</template>

<style scoped>
.sy-cycle { display: block; width: 86%; margin: 0.6rem auto 0; font-family: inherit; }
.sy-cycle .edge { fill: none; stroke: var(--sy-rule); stroke-width: 3; marker-end: url(#sy-cycle-arrow); transition: stroke 0.4s; }
.sy-cycle .edge.on { stroke: var(--sy-muted); stroke-width: 4; marker-end: url(#sy-cycle-arrow-on); }
.sy-cycle .head { fill: var(--sy-rule); }
.sy-cycle .head-on { fill: var(--sy-muted); }
.sy-cycle .label { fill: var(--sy-muted); font-size: 24px; transition: font-weight 0.4s; }
.sy-cycle .label.on { fill: var(--sy-text); font-weight: 600; }
.sy-cycle .node { opacity: 0.6; transition: opacity 0.4s; }
.sy-cycle .node.on { opacity: 1; }
.sy-cycle .node text { font-size: 28px; font-weight: 600; text-anchor: middle; }
.sy-cycle .node rect { stroke-width: 3; transition: stroke-width 0.4s; }
.sy-cycle .node.on rect { stroke-width: 5; }
.sy-cycle .blue rect { fill: var(--sy-blue-tint); stroke: var(--sy-blue); }
.sy-cycle .blue text { fill: var(--sy-link); }
.sy-cycle .green rect { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); }
.sy-cycle .green text { fill: var(--sy-heading); }
.sy-cycle .drain rect { fill: var(--sy-code-bg); stroke: var(--sy-muted); stroke-dasharray: 8 6; }
.sy-cycle .drain text { fill: var(--sy-text); font-weight: 500; }
.sy-cycle .hub { fill: var(--sy-heading); font-size: 26px; text-anchor: middle; font-style: italic; }
</style>
