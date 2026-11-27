<script setup lang="ts">
import { useDarkMode } from '@slidev/client'
import { computed } from 'vue'

// src names the image without its mode: screenshots/replication-lag.webp shows
// screenshots/replication-lag-light.webp or screenshots/replication-lag-dark.webp, as the deck's mode is;
// bare leaves out the theme's frame for an image that brings its own, such as a Grafana panel
const props = defineProps<{ src: string, alt: string, bare?: boolean }>()
const { isDark } = useDarkMode()
const url = computed(() => {
  const dot = props.src.lastIndexOf('.')
  return `${import.meta.env.BASE_URL}${props.src.slice(0, dot)}-${isDark.value ? 'dark' : 'light'}${props.src.slice(dot)}`
})
</script>

<template>
  <img class="sy-screenshot" :class="{ 'sy-bare': bare }" :src="url" :alt="alt" />
</template>
