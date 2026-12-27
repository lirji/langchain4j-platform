<script setup lang="ts">
import { hasOpenDialog } from '../../composables/useFocusTrap'
import { computed, watch, ref, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { groups } from './menus'
import { useWorkspacePermissions } from './permissions'
const { available: menus } = useWorkspacePermissions()
import { usePreferences, toggle } from './preferences'
const route = useRoute(),
  router = useRouter(),
  prefs = usePreferences()
const tabs = ref<{ path: string; url: string; label: string }[]>([])
const bar = ref<HTMLElement>()
const menu = ref<HTMLDetailsElement>()
function dismiss(focus = false) {
  if (!menu.value?.open) return
  menu.value.open = false
  if (focus) menu.value.querySelector('summary')?.focus()
}
function pinCurrent() {
  toggle(prefs.fixed, route.path)
  dismiss(true)
}
function closeOthers() {
  tabs.value = tabs.value.filter((t) => t.path === route.path)
  dismiss(true)
}
function outside(event: Event) {
  if (!menu.value?.contains(event.target as Node)) dismiss()
}
watch(
  () => route.fullPath,
  () => dismiss(),
)
const group = computed(() => groups.find((g) => g.items.some(([, path]) => path === route.path)))
const current = computed(() => menus.value.find((m) => m.path === route.path))
watch(
  [() => route.fullPath, current],
  ([url, item]) => {
    if (!item) return
    const t = tabs.value.find((t) => t.path === item.path)
    if (t) t.url = url
    else tabs.value.push({ ...item, url })
  },
  { immediate: true },
)
const visible = computed(() => [
  ...prefs.fixed.flatMap((path) =>
    menus.value
      .filter((m) => m.path === path)
      .map((m) => ({ ...m, url: tabs.value.find((t) => t.path === path)?.url ?? path })),
  ),
  ...tabs.value.filter((t) => !prefs.fixed.includes(t.path)),
])
// 仅平移标签栏。scrollIntoView 会连带滚动上层工作区，覆盖详情关闭后恢复的行位置。
function alignTab() {
  const rail = bar.value
  const tab = rail?.querySelector<HTMLElement>('.active')
  if (!rail || !tab || rail.scrollWidth <= rail.clientWidth) return
  const left = rail.getBoundingClientRect().left + rail.clientLeft
  const bounds = tab.getBoundingClientRect()
  const delta = bounds.left < left ? bounds.left - left : Math.max(0, bounds.right - left - rail.clientWidth)
  if (delta) rail.scrollLeft += delta
}
watch([() => route.path, visible], alignTab, { flush: 'post' })
watch(bar, (rail, _, cleanup) => {
  if (!rail) return
  // 一帧内先放宽再缩回时，浏览器会把 scrollLeft 归零，观察器可能只收到相同的最终宽度。
  window.addEventListener('resize', alignTab)
  const observer = typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(alignTab)
  observer?.observe(rail)
  cleanup(() => {
    observer?.disconnect()
    window.removeEventListener('resize', alignTab)
  })
})
async function close(path: string) {
  if (path === route.path) {
    const index = visible.value.findIndex((tab) => tab.path === path)
    const dest = visible.value[index + 1]?.url ?? visible.value[index - 1]?.url ?? '/'
    if (await router.push(dest)) return
  }
  tabs.value = tabs.value.filter((t) => t.path !== path)
}
function shortcut(e: KeyboardEvent) {
  if (
    e.isComposing ||
    e.keyCode === 229 ||
    e.defaultPrevented ||
    e.shiftKey ||
    (e.target as HTMLElement)?.closest?.('input, textarea, select, [contenteditable]') ||
    !e.altKey ||
    e.ctrlKey ||
    e.metaKey ||
    !['[', ']'].includes(e.key) ||
    hasOpenDialog()
  )
    return
  const list = visible.value,
    i = list.findIndex((t) => t.path === route.path)
  if (!list.length || i < 0) return
  e.preventDefault()
  void router.push(list[(i + (e.key === '[' ? -1 : 1) + list.length) % list.length].url)
}
onMounted(() => {
  window.addEventListener('keydown', shortcut)
  document.addEventListener('pointerdown', outside)
  document.addEventListener('focusin', outside)
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', shortcut)
  document.removeEventListener('pointerdown', outside)
  document.removeEventListener('focusin', outside)
})
</script>
<template>
  <div class="desk-tabs" v-if="visible.length">
    <nav ref="bar" aria-label="工作标签" title="Alt + [ 或 ] 切换标签">
      <RouterLink to="/">首页</RouterLink>
      <span v-for="t in visible" :key="t.path" :class="{ active: t.path === route.path }">
        <RouterLink :to="t.url">{{ prefs.fixed.includes(t.path) ? '◆ ' : '' }}{{ t.label }}</RouterLink>
        <button
          v-if="!prefs.fixed.includes(t.path)"
          :aria-label="'关闭标签 ' + t.label"
          @click="close(t.path)"
        >
          ×
        </button></span
      >
    </nav>
    <details v-if="current" ref="menu" @keydown.esc.prevent.stop="dismiss(true)">
      <summary aria-label="管理标签">···</summary>
      <div>
        <small>{{ group?.name }} / {{ current.label }}</small>
        <button @click="pinCurrent">
          {{ prefs.fixed.includes(route.path) ? '取消固定' : '固定当前标签' }}
        </button>
        <button @click="closeOthers">
          关闭其他未固定标签
        </button>
        <small>Alt + [ 或 ] 切换</small>
        <small>Alt + J 打开本页目录</small>
      </div>
    </details>
  </div>
</template>
<style scoped>
.desk-tabs,
nav,
span {
  display: flex;
  align-items: center;
  gap: 6px;
}
.desk-tabs {
  position: relative;
  margin: var(--space-2) var(--page-px) 0;
  font-size: 13px;
  color: var(--text-muted);
  min-width: 0;
}
nav {
  overflow: auto;
  white-space: nowrap;
  flex: 1;
  padding: 3px;
}
a,
button,
summary {
  font: inherit;
  color: inherit;
  background: none;
  text-decoration: none;
  border: 0;
  padding: 6px;
  cursor: pointer;
}
span,
summary {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 8px;
}
.active,
button:hover,
a:hover {
  color: var(--primary);
  background: var(--surface-2);
}
.active {
  border-color: currentColor;
}
details div {
  position: absolute;
  right: 0;
  z-index: 12;
  background: var(--surface);
  padding: 12px;
  box-shadow: 0 6px 24px #12265025;
  display: grid;
  gap: 6px;
  border-radius: 10px;
}
summary {
  list-style: none;
}
summary::-webkit-details-marker {
  display: none;
}
</style>
