<script setup lang="ts">
import { useNav, useSlideContext } from '@slidev/client'
import { computed } from 'vue'

// The agenda lists the slides with agenda: true, each by its section frontmatter.
// When the deck repeats the agenda before each act, it fills the circle of the next one; shown once, it fills none.
// Each act shows the question from its frontmatter after its name, if it has one.
// With recap: true, it lists them all as done, each with the answer from its frontmatter instead.
const { slides } = useNav()
const { $page, $frontmatter } = useSlideContext()
const recap = computed(() => $frontmatter?.recap === true)
const repeated = computed(() => slides.value.filter(route => route.meta?.slide?.frontmatter?.layout === 'agenda'
  && route.meta?.slide?.frontmatter?.recap !== true).length > 1)
const acts = computed(() => slides.value
  .filter(route => route.meta?.slide?.frontmatter?.agenda === true)
  .map(route => ({
    no: route.no,
    name: route.meta!.slide!.frontmatter.section as string,
    question: route.meta!.slide!.frontmatter.question as string | undefined,
    answer: route.meta!.slide!.frontmatter.answer as string | undefined,
  })))
const detail = (act: { question?: string, answer?: string }) => recap.value ? act.answer : act.question
const detailed = computed(() => acts.value.some(act => detail(act)))
const current = computed(() => repeated.value && !recap.value ? acts.value.find(act => act.no > $page.value)?.no : undefined)
</script>

<template>
  <div class="slidev-layout agenda">
    <slot />
    <ol class="sy-agenda" :class="{ 'sy-recap': recap, 'sy-overview': !repeated && !recap, 'sy-detail': detailed }">
      <li v-for="(act, i) in acts" :key="act.no" :class="{ 'sy-current': act.no === current }">
        <span>{{ i + 1 }}</span>
        <template v-if="detailed"><b>{{ act.name }}</b><em>{{ detail(act) }}</em></template>
        <template v-else>{{ act.name }}</template>
      </li>
    </ol>
  </div>
</template>
