<!-- The controller's queue of ProxyQueue, grown beyond memory: the lowest numbers stay in memory, the newest batch and all later ones go to encrypted files,
     which the controller reads back before the switch (D-250). -->
<template>
  <svg class="sy-spill" viewBox="-6 -4 1212 432" role="img" aria-label="The controller's queue for GREEN: memory holds batches 46 to 48, the lowest numbers; once memory is full, batch 51 and all later ones go to encrypted files with 49 and 50; files are read back before the switch; memory delivers in order to GREEN once ready">
    <defs>
      <marker id="sy-spill-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
        <path d="M0,0 L10,5 L0,10 z" class="head" />
      </marker>
    </defs>
    <g class="blue"><rect x="0" y="175" width="170" height="120" rx="14" /><text class="name" x="85" y="228">BLUE</text><text x="85" y="268">all day</text></g>
    <rect class="box" x="330" y="40" width="540" height="380" rx="14" /><text class="name" x="600" y="90">Controller</text>
    <rect class="frame file" x="350" y="180" width="240" height="112" rx="12" /><text class="small" x="470" y="162">encrypted files</text>
    <rect class="frame" x="610" y="180" width="240" height="112" rx="12" /><text class="small" x="730" y="162">memory</text>
    <rect class="slot new" x="362" y="200" width="64" height="72" rx="8" /><text class="name" x="394" y="247">51</text>
    <rect class="slot file" x="438" y="200" width="64" height="72" rx="8" /><text class="name" x="470" y="247">50</text>
    <rect class="slot file" x="514" y="200" width="64" height="72" rx="8" /><text class="name" x="546" y="247">49</text>
    <rect class="slot" x="622" y="200" width="64" height="72" rx="8" /><text class="name" x="654" y="247">48</text>
    <rect class="slot" x="698" y="200" width="64" height="72" rx="8" /><text class="name" x="730" y="247">47</text>
    <rect class="slot" x="774" y="200" width="64" height="72" rx="8" /><text class="name" x="806" y="247">46</text>
    <!-- one symmetric arc, so the arrowhead follows the line and both ends keep the same gap to their boxes -->
    <path class="line" d="M470,298 Q600,425 730,298" /><text class="small" x="600" y="398">read back before the switch</text>
    <line class="line" x1="170" y1="235" x2="344" y2="235" /><text x="250" y="218">batches</text>
    <line class="line" x1="850" y1="235" x2="1024" y2="235" /><text x="945" y="190">in order,</text><text x="945" y="222">once ready</text>
    <g class="green"><rect x="1030" y="175" width="170" height="120" rx="14" /><text class="name" x="1115" y="228">GREEN</text><text x="1115" y="268">upgrading</text></g>
  </svg>
</template>

<style scoped>
.sy-spill { display: block; width: 100%; margin-top: 0.6rem; font-family: inherit; }
.sy-spill text { fill: var(--sy-text); font-size: 28px; text-anchor: middle; }
.sy-spill .small { font-size: 24px; fill: var(--sy-muted); }
.sy-spill .name { font-size: 30px; font-weight: 600; }
.sy-spill .line { stroke: var(--sy-text); stroke-width: 2.5; fill: none; marker-end: url(#sy-spill-arrow); }
.sy-spill .head { fill: var(--sy-text); }
.sy-spill .box { fill: var(--sy-code-bg); stroke: var(--sy-muted); stroke-width: 2; }
.sy-spill .blue rect { fill: var(--sy-blue-tint); stroke: var(--sy-blue); stroke-width: 2.5; }
/* the link and heading colors keep BLUE and GREEN readable on their tints in both modes */
.sy-spill .blue text { fill: var(--sy-link); }
.sy-spill .green rect { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); stroke-width: 2.5; }
.sy-spill .green text { fill: var(--sy-heading); }
.sy-spill .frame { fill: none; stroke: var(--sy-rule); stroke-width: 2; }
.sy-spill .frame.file { stroke-dasharray: 8 6; stroke: var(--sy-muted); }
.sy-spill .slot { fill: var(--sy-code-bg); stroke: var(--sy-text); stroke-width: 2; }
.sy-spill .slot.new { fill: var(--sy-green-tint); stroke: var(--sy-green-accent); stroke-width: 3; }
.sy-spill .slot.file { fill: var(--sy-cluster-bg); stroke: var(--sy-muted); stroke-dasharray: 6 5; }
</style>
