<!-- One batch through the controller: BLUE sends it, the controller numbers and queues it, and delivers it in order to GREEN once ready (D-250).
     The numbered slots show the order that a sequence diagram leaves out. -->
<template>
  <svg class="sy-queue" viewBox="-6 -4 1212 468" role="img" aria-label="BLUE sends one batch per transaction to the controller, which numbers it 43 behind 42 and 41 and accepts it; the controller delivers in order to GREEN once ready, which applies it and does not send it back">
    <defs>
      <marker id="sy-queue-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" class="head" />
      </marker>
    </defs>
    <g class="blue"><rect x="10" y="150" width="200" height="130" rx="14" /><text class="name" x="110" y="208">BLUE</text><text x="110" y="248">login commits</text></g>
    <rect class="box" x="470" y="60" width="360" height="330" rx="14" /><text class="name" x="650" y="110">Controller</text>
    <rect class="slot new" x="500" y="170" width="90" height="90" rx="8" /><text class="name" x="545" y="226">43</text>
    <rect class="slot" x="605" y="170" width="90" height="90" rx="8" /><text class="name" x="650" y="226">42</text>
    <rect class="slot" x="710" y="170" width="90" height="90" rx="8" /><text class="name" x="755" y="226">41</text>
    <text class="small" x="650" y="310">numbered, then queued</text><text class="small" x="650" y="342">for GREEN</text>
    <line class="line" x1="210" y1="195" x2="494" y2="195" /><text x="350" y="150">one batch per</text><text x="350" y="182">transaction</text>
    <line class="line dash" x1="470" y1="240" x2="214" y2="240" /><text x="340" y="278">accepted</text>
    <line class="line" x1="830" y1="215" x2="986" y2="215" /><text x="908" y="165">in order,</text><text x="908" y="197">once ready</text>
    <g class="green"><rect x="990" y="150" width="200" height="130" rx="14" /><text class="name" x="1090" y="208">GREEN</text><text x="1090" y="248">applies</text></g>
    <text class="small" x="1090" y="320">not sent back</text>
  </svg>
</template>

<style scoped>
.sy-queue { display: block; width: 100%; margin-top: 0.6rem; font-family: inherit; }
.sy-queue text { fill: var(--sy-text); font-size: 28px; text-anchor: middle; }
.sy-queue .small { font-size: 24px; fill: var(--sy-muted); }
.sy-queue .name { font-size: 30px; font-weight: 600; }
.sy-queue .line { stroke: var(--sy-text); stroke-width: 2.5; fill: none; marker-end: url(#sy-queue-arrow); }
.sy-queue .dash { stroke-dasharray: 8 6; }
.sy-queue .head { fill: var(--sy-text); }
.sy-queue .box { fill: var(--sy-code-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-queue .blue rect { fill: var(--sy-blue-tint); stroke: var(--sy-blue); stroke-width: 2.5; }
/* the link and heading colors keep BLUE and GREEN readable on their tints in both modes */
.sy-queue .blue text { fill: var(--sy-link); }
.sy-queue .green rect { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); stroke-width: 2.5; }
.sy-queue .green text { fill: var(--sy-heading); }
.sy-queue .slot { fill: var(--sy-code-bg); stroke: var(--sy-text); stroke-width: 2; }
.sy-queue .slot.new { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); stroke-width: 3; }
</style>
