<script setup lang="ts">
import { lockShortcuts, onSlideLeave, useDarkMode, useNav } from '@slidev/client'
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'

// src names the image without its mode: screenshots/replication-lag.webp shows
// screenshots/replication-lag-light.webp or screenshots/replication-lag-dark.webp, as the deck's mode is;
// bare leaves out the theme's frame for an image that brings its own, such as a Grafana panel
const props = defineProps<{ src: string, alt: string, bare?: boolean }>()
const { isDark } = useDarkMode()
const { isPrintMode, next, nextSlide, prev, prevSlide } = useNav()
const imageUrl = (src: string) => {
  const dot = src.lastIndexOf('.')
  return `${import.meta.env.BASE_URL}${src.slice(0, dot)}-${isDark.value ? 'dark' : 'light'}${src.slice(dot)}`
}
const url = computed(() => imageUrl(props.src))

type Screenshot = { src: string, alt: string }
const trigger = ref<HTMLButtonElement>()
const dialog = ref<HTMLDialogElement>()
const screenshots = shallowRef<Screenshot[]>([])
const current = ref(0)
const isOpen = ref(false)
const selected = computed(() => screenshots.value[current.value])
const selectedUrl = computed(() => selected.value ? imageUrl(selected.value.src) : '')
let unlock: (() => void) | undefined

async function open() {
  if (isOpen.value || !trigger.value)
    return
  const slide = trigger.value.closest('.slidev-page')
  const controls = Array.from(slide?.querySelectorAll<HTMLButtonElement>('.sy-screenshot-trigger') ?? [])
  current.value = controls.indexOf(trigger.value)
  if (current.value < 0)
    return
  screenshots.value = controls.map(control => ({
    src: control.dataset.screenshotSrc!,
    alt: control.dataset.screenshotAlt!,
  }))
  unlock = lockShortcuts()
  isOpen.value = true
  await nextTick()
  if (!isOpen.value || !dialog.value)
    return
  dialog.value.showModal()
  dialog.value.focus()
}

function close(restoreFocus = true) {
  if (!isOpen.value)
    return
  dialog.value?.close()
  isOpen.value = false
  unlock?.()
  unlock = undefined
  if (restoreFocus && trigger.value?.isConnected)
    trigger.value.focus({ preventScroll: true })
}

// stops at the first and last screenshot of the slide instead of wrapping around
function navigate(offset: number) {
  current.value = Math.min(Math.max(current.value + offset, 0), screenshots.value.length - 1)
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
    event.preventDefault()
    event.stopPropagation()
    if (screenshots.value.length > 1)
      navigate(event.key === 'ArrowLeft' ? -1 : 1)
  }
}

function onTriggerKeydown(event: KeyboardEvent) {
  if (event.altKey || event.ctrlKey || event.metaKey)
    return
  const action = {
    ArrowLeft: event.shiftKey ? prevSlide : prev,
    ArrowRight: event.shiftKey ? nextSlide : next,
    ArrowUp: prevSlide,
    ArrowDown: nextSlide,
    PageUp: prev,
    PageDown: next,
  }[event.key]
  if (action) {
    event.preventDefault()
    event.stopPropagation()
    trigger.value?.blur()
    action()
  }
}

onSlideLeave(() => close(false))
onBeforeUnmount(() => close(false))
</script>

<template>
  <img v-if="isPrintMode" class="sy-screenshot" :class="{ 'sy-bare': bare }" :src="url" :alt="alt" />
  <button
    v-else
    ref="trigger"
    type="button"
    class="sy-screenshot-trigger"
    :aria-label="`Enlarge screenshot: ${alt}`"
    :data-screenshot-src="src"
    :data-screenshot-alt="alt"
    @pointerdown.stop
    @click.stop="open"
    @keydown="onTriggerKeydown"
  >
    <img class="sy-screenshot" :class="{ 'sy-bare': bare }" :src="url" :alt="alt" />
  </button>
  <Teleport to="body">
    <dialog
      v-if="isOpen"
      ref="dialog"
      class="sy-lightbox"
      aria-label="Screenshot viewer"
      aria-modal="true"
      tabindex="-1"
      @cancel.prevent="close()"
      @click.self="close()"
      @pointerdown.stop
      @keydown.capture="onKeydown"
    >
      <img class="sy-lightbox-image" :src="selectedUrl" :alt="selected?.alt" @click.stop="close()" />
    </dialog>
  </Teleport>
</template>
