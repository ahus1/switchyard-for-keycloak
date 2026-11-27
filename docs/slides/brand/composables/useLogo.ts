import { useDarkMode } from '@slidev/client'
import { computed } from 'vue'

// The logos follow the browser's color scheme through media queries, which an image cannot learn from the deck.
// Fix each query to always or never apply, so the logo follows the deck's light or dark mode instead.
function variant(svg: string, dark: boolean): string {
  const fixed = svg
    .replaceAll('@media (prefers-color-scheme: light)', dark ? '@media not all' : '@media all')
    .replaceAll('@media (prefers-color-scheme: dark)', dark ? '@media all' : '@media not all')
  return `data:image/svg+xml;charset=utf-8,${encodeURIComponent(fixed)}`
}

export function useLogo(svg: string) {
  const { isDark } = useDarkMode()
  const light = variant(svg, false)
  const dark = variant(svg, true)
  return computed(() => (isDark.value ? dark : light))
}
