<script setup lang="ts">
import svg from '../../../logo/switchyard.svg?raw'
import { useLogo } from '../composables/useLogo'

const logo = useLogo(svg)
</script>

<template>
  <img :src="logo" alt="Switchyard" />
</template>
