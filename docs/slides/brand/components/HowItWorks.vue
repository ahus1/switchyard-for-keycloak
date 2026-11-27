<!-- Switchyard in one picture: the proxy sends the traffic to the active cluster and replays its changes on the other (D-251).
     The slide's click is the switch: GREEN becomes active and the changes flow back to BLUE; the slide sets clicks: 1.
     The queue stays out of this overview, so the slide that numbers the batches introduces it. -->
<script setup lang="ts">
import { computed } from 'vue'
import { useSlideContext } from '@slidev/client'

const { $clicks } = useSlideContext()
const green = computed(() => $clicks.value >= 1)
// a line from a to b, drawn from b to a once GREEN is active, so its arrow and its flow turn around
const seg = (a: string, b: string, fwd: boolean) => fwd ? `M${a} L${b}` : `M${b} L${a}`
</script>

<template>
  <svg class="sy-hiw" viewBox="-6 -4 1224 468" role="img" aria-label="Browsers and applications reach the Switchyard proxy, which sends their traffic to BLUE, the current version, and replays each change of BLUE on GREEN, the new version on a clone; after the switch, it sends the traffic to GREEN and replays GREEN's changes on BLUE">
    <defs>
      <marker id="sy-hiw-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0,0 L10,5 L0,10 z" class="head" /></marker>
    </defs>
    <rect class="box" x="426" y="0" width="360" height="66" rx="14" /><text x="606" y="43">Browsers and applications</text>
    <line class="line" x1="606" y1="66" x2="606" y2="146" />
    <rect class="box" x="406" y="150" width="400" height="300" rx="14" /><text class="name" x="606" y="200">Switchyard proxy</text>
    <text class="small" x="606" y="350">replays each change</text>
    <text class="small" x="606" y="378">on the other cluster</text>
    <path class="line" :class="{ off: green }" d="M406,200 L264,200" /><text x="335" y="186">traffic</text>
    <path class="line" :class="{ off: !green }" d="M806,200 L948,200" /><text x="877" y="186">traffic</text>
    <path class="line flow" :d="seg('264,300', '948,300', !green)" /><text x="335" y="340">changes</text><text x="877" y="340">changes</text>
    <g class="cluster blue" :class="{ on: !green }"><rect x="10" y="150" width="250" height="300" rx="14" /><text class="name" x="135" y="200">BLUE</text><text class="small" x="135" y="232">current version</text>
      <rect class="node" x="35" y="300" width="200" height="110" rx="8" /><text x="135" y="347">Keycloak</text><text class="small" x="135" y="380">with the extension</text></g>
    <g class="cluster green" :class="{ on: green }"><rect x="952" y="150" width="250" height="300" rx="14" /><text class="name" x="1077" y="200">GREEN</text><text class="small" x="1077" y="232">new version,</text><text class="small" x="1077" y="260">on a clone</text>
      <rect class="node" x="977" y="300" width="200" height="110" rx="8" /><text x="1077" y="347">Keycloak</text><text class="small" x="1077" y="380">with the extension</text></g>
  </svg>
</template>

<style scoped>
.sy-hiw { display: block; width: 100%; margin-top: 0.6rem; font-family: inherit; }
.sy-hiw text { fill: var(--sy-text); font-size: 26px; text-anchor: middle; }
.sy-hiw .small { font-size: 23px; fill: var(--sy-muted); }
.sy-hiw .tiny { font-size: 19px; fill: var(--sy-muted); }
.sy-hiw .name { font-size: 28px; font-weight: 600; }
.sy-hiw .line { stroke: var(--sy-text); stroke-width: 2.5; fill: none; marker-end: url(#sy-hiw-arrow); transition: stroke 0.4s; }
.sy-hiw .line.off { stroke: var(--sy-rule); marker-end: none; }
.sy-hiw .flow { stroke-dasharray: 10 8; animation: sy-flow 0.9s linear infinite; }
@keyframes sy-flow { from { stroke-dashoffset: 18; } to { stroke-dashoffset: 0; } }
@media (prefers-reduced-motion: reduce) { .sy-hiw .flow { animation: none; } }
.sy-hiw .head { fill: var(--sy-text); }
.sy-hiw .box { fill: var(--sy-code-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .node { fill: var(--sy-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .slot { fill: var(--sy-bg); stroke: var(--sy-text); stroke-width: 2; }
.sy-hiw .db { fill: var(--sy-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-hiw .cluster { opacity: 0.5; transition: opacity 0.4s; }
.sy-hiw .cluster.on { opacity: 1; }
.sy-hiw .cluster > rect:first-child { stroke-width: 2.5; transition: stroke-width 0.4s; }
.sy-hiw .cluster.on > rect:first-child { stroke-width: 6; }
.sy-hiw .blue > rect:first-child { fill: var(--sy-blue-tint); stroke: var(--sy-blue); }
.sy-hiw .blue > text.name { fill: var(--sy-link); }
.sy-hiw .green > rect:first-child { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); }
.sy-hiw .green > text.name { fill: var(--sy-heading); }
</style>
