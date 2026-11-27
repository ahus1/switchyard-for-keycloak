<script setup lang="ts">
import { useDarkMode } from '@slidev/client'
import { computed } from 'vue'

// src names the image without its mode: screenshots/replication-lag.webp shows
// screenshots/replication-lag-light.webp or screenshots/replication-lag-dark.webp, as the deck's mode is
const props = defineProps<{ src: string, alt: string }>()
const { isDark } = useDarkMode()
const url = computed(() => {
  const dot = props.src.lastIndexOf('.')
  return `${import.meta.env.BASE_URL}${props.src.slice(0, dot)}-${isDark.value ? 'dark' : 'light'}${props.src.slice(dot)}`
})
</script>

<template>
  <img class="sy-screenshot" :src="url" :alt="alt" />
</template>
