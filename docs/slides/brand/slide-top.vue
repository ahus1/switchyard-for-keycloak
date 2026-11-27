<script setup lang="ts">
import { useSlideContext } from '@slidev/client'
import svg from '../../logo/switchyard-mark.svg?raw'
import { useLogo } from './composables/useLogo'
const { $frontmatter, $page, $slidev } = useSlideContext()
const mark = useLogo(svg)
</script>

<template>
  <template v-if="$frontmatter.section">
    <header class="sy-header">
      <span>{{ $frontmatter.section }}</span>
      <img :src="mark" alt="" />
    </header>
    <footer class="sy-footer">
      <span>CC BY 4.0 | {{ $slidev.configs.title.includes('Switchyard') ? '' : 'Switchyard for Keycloak | ' }}{{ $slidev.configs.title }}</span>
      <span>{{ $page }}</span>
    </footer>
  </template>
</template>
