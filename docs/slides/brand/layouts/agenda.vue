<script setup lang="ts">
import { useNav, useSlideContext } from '@slidev/client'
import { computed } from 'vue'

// The agenda lists the slides with agenda: true, each by its section frontmatter; the current one is the next after this slide
const { slides } = useNav()
const { $page } = useSlideContext()
const acts = computed(() => slides.value
  .filter(route => route.meta?.slide?.frontmatter?.agenda === true)
  .map(route => ({ no: route.no, name: route.meta!.slide!.frontmatter.section as string })))
const current = computed(() => acts.value.find(act => act.no > $page.value)?.no)
</script>

<template>
  <div class="slidev-layout agenda">
    <slot />
    <ol class="sy-agenda">
      <li v-for="(act, i) in acts" :key="act.no" :class="{ 'sy-current': act.no === current }">
        <span>{{ i + 1 }}</span>{{ act.name }}
      </li>
    </ol>
  </div>
</template>
