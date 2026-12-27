<script setup lang="ts">
import { hasOpenDialog } from '../../composables/useFocusTrap'
import { computed, watch, nextTick, ref, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { groups, menuPath } from './menus'
import { useWorkspacePermissions } from './permissions'
const { available: menus } = useWorkspacePermissions()
import { usePreferences, toggle } from './preferences'
const route = useRoute(),
  router = useRouter(),
  prefs = usePreferences()
const tabs = ref<{ path: string; url: string; label: string }[]>([])
const bar = ref<HTMLElement>()
const activePath = computed(() => menuPath(route.path))
const menu = ref<HTMLDetailsElement>()
function dismiss(focus = false) {
  if (!menu.value?.open) return
  menu.value.open = false
  if (focus) menu.value.querySelector('summary')?.focus()
}
function pinCurrent() {
  toggle(prefs.fixed, activePath.value)
  dismiss(true)
}
function closeOthers() {
  tabs.value = tabs.value.filter((t) => t.path === activePath.value)
  dismiss(true)
}
function outside(event: Event) {
  if (!menu.value?.contains(event.target as Node)) dismiss()
}
watch(
  () => route.fullPath,
  () => dismiss(),
)
const group = computed(() => groups.find((g) => g.items.some(([, path]) => path === activePath.value)))
const current = computed(() => menus.value.find((m) => m.path === activePath.value))
watch(
  () => route.fullPath,
  async (url) => {
    if (!current.value) return
    const t = tabs.value.find((t) => t.path === activePath.value)
    if (t) t.url = url
    else tabs.value.push({ ...current.value, url })
    await nextTick()
    bar.value?.querySelector('[aria-current=page]')?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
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
async function close(path: string) {
  if (path === activePath.value) {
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
    i = list.findIndex((t) => t.path === activePath.value)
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
      <span v-for="t in visible" :key="t.path" :class="{ active: t.path === activePath }">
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
          {{ prefs.fixed.includes(activePath) ? '取消固定' : '固定当前标签' }}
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
  gap: var(--unit-6);
}
.desk-tabs {
  position: relative;
  margin: var(--space-2) var(--page-px) 0;
  font-size: var(--fs-sm);
  color: var(--text-muted);
  min-width: 0;
}
nav {
  overflow: auto;
  white-space: nowrap;
  flex: 1;
  padding: var(--space-1);
}
a,
button,
summary {
  font: inherit;
  color: inherit;
  background: none;
  text-decoration: none;
  border: 0;
  padding: var(--unit-6);
  cursor: pointer;
}
span,
summary {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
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
  padding: var(--space-3);
  box-shadow: 0 6px 24px #12265025;
  display: grid;
  gap: var(--unit-6);
  border-radius: var(--radius);
}
summary {
  list-style: none;
}
summary::-webkit-details-marker {
  display: none;
}
</style>
