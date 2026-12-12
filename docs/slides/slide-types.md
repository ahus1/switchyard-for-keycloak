---
theme: default
favicon: ./switchyard-favicon.svg
title: Switchyard's slide types
colorSchema: auto
aspectRatio: 16/9
canvasWidth: 1280
fonts:
  provider: none
  sans: Barlow
  serif: Barlow Condensed
  mono: JetBrains Mono
mdc: true
addons:
  - "@/brand"
layout: cover
deck: Switchyard's slide types
---

<SwitchyardLogo class="sy-logo-cover" />

Switchyard's slide types

One slide per type, as the theme renders it

<!--
The gallery of the theme: each slide shows one type with its markup in the source.
Change the theme, then look at this deck in both modes before a real one.
-->

---
layout: agenda
section: Agenda
---

# Agenda

<!--
The agenda lists the section of each slide with agenda: true, here the acts' opening slides, and fills the circle of the one that comes next.
Put it before each act, so the audience sees where the talk stands; it reads the acts from the deck, so it cannot drift.
Anchor: Three-Act Structure.
-->

---
layout: section
agenda: true
section: Words
question: How do I say it?
answer: Lists, statements, numbers and comparisons
---

# How do I say it?

Lists, statements, numbers and comparisons

<!--
An act's opening slide: its question as the title, one line below it; the agenda names the act by its section.
Anchor: Three-Act Structure.
-->

---
section: Bullet list
---

# A bullet list, for a few points of equal weight

- The markers sit on the left edge, where the title starts
- The first line starts at the same height on every slide
- Three or four points; more go into a bento grid or categories

<!--
The default; choose another type when the points are not of equal weight.
-->

---
section: Statement
layout: statement
---

# Your users stay logged in

Through the upgrade and through the rollback

<!--
For the one point to remember, with a short line below it.
-->

---
section: Big number
layout: statement
---

# 0 seconds

of downtime for a minor or major upgrade

<!--
The statement with a number as its title.
-->

---
section: Comparison
---

# Today's upgrade against Switchyard's

<div class="sy-compare">
<div>

### Today

- A maintenance window
- Everybody logs in again
- A rollback restores a backup

</div>
<div>

### With Switchyard

- No maintenance window
- Sessions continue on the new version
- A rollback switches back, with the data

</div>
</div>

<!--
Two columns with a label each; the rows line up across, so give both columns the same number of items.
-->

---
section: Cards and notes
---

# A side card, and a note below the text

<div class="sy-cols">
<div>

- Users stay logged in through the switch
- A rollback keeps what changed on the new version

</div>
<div class="sy-card">

### Not synced

- Clients
- Realm settings

</div>
</div>

<div class="sy-note">

The proxy freezes the configuration from wake to sleep.

</div>

<!--
The card holds what qualifies the main text; the note adds a remark the speaker may skip.
-->

---
layout: agenda
section: Agenda
---

# Agenda

<!--
The agenda lists the section of each slide with agenda: true, here the acts' opening slides, and fills the circle of the one that comes next.
Put it before each act, so the audience sees where the talk stands; it reads the acts from the deck, so it cannot drift.
Anchor: Three-Act Structure.
-->

---
layout: section
agenda: true
section: Grids
question: How do I show many things at once?
answer: Tiles, categories, pictograms and steps
---

# How do I show many things at once?

Tiles, categories, pictograms and steps

<!--
Each act opens like this one.
Anchor: Three-Act Structure.
-->

---
section: Bento grid
---

# What Switchyard keeps in sync

<div class="sy-bento">
<div class="sy-tile sy-tile-hero">

### <noto-key class="sy-icon" />Sessions

Logins and refresh tokens, both ways, so a rollback keeps them

</div>
<div class="sy-tile sy-tile-wide">

### <noto-bust-in-silhouette class="sy-icon" />Users

User profiles, passwords and roles

</div>
<div class="sy-tile">

### <noto-door class="sy-icon" />Logouts

Ended on both clusters

</div>
<div class="sy-tile">

### <noto-shuffle-tracks-button class="sy-icon" />Traffic

The proxy switches it

</div>
</div>

<!--
The Bento Grid: tiles of different sizes on one grid of four columns, one idea per tile, the most important in the largest.
Gestalt's proximity and similarity keep the tiles one system; keep to four or five tiles, so the screen does not fill up.
-->

---
section: Bento grid
---

# Tiles span columns, rows or both

<div class="sy-bento">
<div class="sy-tile sy-tile-tall">

### Tall

Two rows

</div>
<div class="sy-tile sy-tile-wide">

### Wide

Two columns

</div>
<div class="sy-tile">

### Plain

One cell

</div>
<div class="sy-tile sy-tile-wide">

### Wide

Two columns

</div>
<div class="sy-tile">

### Plain

One cell

</div>
</div>

<!--
The spans: sy-tile-wide, sy-tile-tall and sy-tile-hero for both; a plain sy-tile fills one cell.
-->

---
section: Categories
---

# Categories, for items that fall into groups

<div class="sy-cats">
<div>

### Keycloak

- <noto-puzzle-piece class="sy-icon" />The extension
- Reports each change

</div>
<div>

### Proxy

- <noto-package class="sy-icon" />The queues
- Routes the traffic

</div>
<div>

### Operator

- <noto-hammer-and-wrench class="sy-icon" />Starts the switch
- Watches the status

</div>
</div>

<!--
Labeled boxes in a row; the label names the group, so it carries no pictogram.
-->

---
section: Pictograms
---

# Pictograms, next to the word they illustrate

- <noto-rocket class="sy-icon" />Upgrade without downtime
- <noto-fast-reverse-button class="sy-icon" />Roll back with the data

<!--
At most one per item, tile or box, never in a title and never in place of a word; none in the decision makers' deck.
The icons are Google's Noto emojis as SVG; find their names on icones.js.org under Noto Emoji.
-->

---
section: Timeline
---

# A timeline, for steps in order

<div class="sy-timeline">

1. **Wake** Switchyard starts recording changes _seconds_
2. **Clone** GREEN upgrades a copy _minutes to hours_
3. **Switch** Traffic moves to GREEN _an instant_

</div>

<!--
A numbered list in sy-timeline: the step in bold, then the text, then its duration in italics.
-->

---
layout: agenda
section: Agenda
---

# Agenda

<!--
The agenda lists the section of each slide with agenda: true, here the acts' opening slides, and fills the circle of the one that comes next.
Put it before each act, so the audience sees where the talk stands; it reads the acts from the deck, so it cannot drift.
Anchor: Three-Act Structure.
-->

---
layout: section
agenda: true
section: Code and pictures
question: How do I show the product?
answer: Code, screenshots and diagrams
---

# How do I show the product?

Code, screenshots and diagrams

<!--
Each act opens like this one.
Anchor: Three-Act Structure.
-->

---
section: Code
---

# Code, for what an operator types

```bash
curl -X POST -d '{"mode":"GREEN"}' "$PROXY/q/switchyard/cutover"   # switch
curl -X POST -d '{"mode":"BLUE"}'  "$PROXY/q/switchyard/cutover"   # and back
```

<!--
Short and shortened; the notes say what the slide leaves out.
-->

---
section: Annotated code
---

# Annotated code, for code that needs a why

<div class="sy-code-note">

```bash {1,2}
SWITCHYARD_CLUSTERS_BLUE_URL=https://kc-blue:8443
SWITCHYARD_CLUSTERS_GREEN_URL=https://kc-green:8443
SWITCHYARD_SECRET=…
```

<div class="sy-note">

The proxy reaches each cluster on its internal URL.

Both stay reachable, so a rollback changes nothing here.

</div>
</div>

<!--
The code on the left, one to three short points beside it, and the lines they explain highlighted.
Anchor: Tufte style, where caption, annotation and graphic sit in one place; the highlight points at the lines the note explains.
Plain code stays on the code slide.
-->

---
section: Screenshot
---

# The lag falls back once GREEN is ready

<div class="sy-shot">

<Screenshot bare src="screenshots/replication-lag.webp" alt="Replication lag to GREEN from just before the switch until after the rollback: the 99th percentile at about 25 ms during both switches, and no data while GREEN serves" />

The 99th percentile stays at about 25 ms through both switches.

</div>

<!--
One wide panel across the slide, its caption below; the title says what to see.
The component shows the image's light or dark file, as the deck's mode is, with the alt text for a screen reader.
Anchor: Tufte style, where caption, annotation and graphic sit in one place.
-->

---
section: Screenshot
---

# The mode shows which cluster serves

<div class="sy-shot-note">

<Screenshot bare src="screenshots/mode.webp" alt="The mode panel over the cycle: BLUE, draining to GREEN, GREEN, draining to BLUE, BLUE again" />

<div class="sy-note">

The proxy switched after the drain.

A rollback shows BLUE here again.

</div>
</div>

<!--
A square panel with one to three notes beside it, as annotated code does for code.
Anchor: Tufte style.
-->

---
src: ./shared/how-it-works.md
---

---
layout: agenda
section: Summary
recap: true
---

# Three acts, each with its slide types

<!--
The recap: the agenda again before the call to action, every act done, each with the answer from its slide's answer frontmatter.
It tells the audience what they were told, so the call to action lands on the argument.
Anchor: Pyramid Principle.
-->

---
layout: cover
---

<SwitchyardLogo class="sy-logo-end" />

# The last slide mirrors the first

<div />

The full logo, the call to action and the link, without header or footer: [github.com/ahus1/switchyard-for-keycloak](https://github.com/ahus1/switchyard-for-keycloak#switchyard)

<!--
Each deck ends like this.
-->
