<script setup lang="ts">
import { takeActionKey } from '../../utils/keyboard'
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { useKnowledgeScope } from '../../modules/rag/useKnowledgeScope'
import { useRoute } from 'vue-router'
import { hasOpenDialog } from '../../composables/useFocusTrap'
import Drawer from '../../modules/work/Drawer.vue'

const emit = defineEmits<{ opening: [] }>()
const route = useRoute()
const query = ref('')
const input = ref<HTMLInputElement>()
const entries = shallowRef<{ title: string; el: HTMLElement }[]>([])
const matches = computed(() =>
  entries.value.filter(({ title }) => title.toLowerCase().includes(query.value.trim().toLowerCase())),
)
function close() {
  entries.value = []
  query.value = ''
}
watch([() => route.fullPath, useKnowledgeScope()], close, { flush: 'sync' })
async function open() {
  const main = document.getElementById('main-content')
  if (!main || hasOpenDialog()) return
  emit('opening')
  // 只在用户打开时读取本页可见标题，避免保留其他页面或账号的内容。
  const headings = main.querySelectorAll<HTMLElement>('h2, h3, button .wb-sec__title')
  entries.value = [{ title: '回到页首', el: main }]
  for (const el of headings) {
    if (!el.getClientRects().length || el.closest('dialog, [hidden], [inert], [aria-hidden=true]')) continue
    const title = el.innerText.trim()
    if (title) entries.value.push({ title, el })
  }
  await nextTick()
  input.value?.focus()
}
async function jump(el: HTMLElement) {
  close()
  await nextTick()
  if (!el.isConnected) return
  const target = el.closest('button') ?? el
  if (!target.hasAttribute('tabindex') && target.tabIndex < 0) {
    target.tabIndex = -1
    target.addEventListener('blur', () => target.removeAttribute('tabindex'), { once: true })
  }
  target.focus({ preventScroll: true })
  if (el.id === 'main-content') el.scrollTop = 0
  else target.scrollIntoView({ block: 'start' })
}
function shortcut(e: KeyboardEvent) {
  if (
    !e.defaultPrevented &&
    !e.repeat &&
    e.keyCode !== 229 &&
    e.altKey &&
    !e.ctrlKey &&
    !e.metaKey &&
    !e.shiftKey &&
    e.code === 'KeyJ' &&
    !e.isComposing &&
    !(e.target as HTMLElement)?.closest?.('input, textarea, select, [contenteditable]')
  ) {
    e.preventDefault()
    void open()
  }
}
onMounted(() => window.addEventListener('keydown', shortcut))
onUnmounted(() => window.removeEventListener('keydown', shortcut))
defineExpose({ open })
</script>

<template>
  <Drawer v-if="entries.length" title="本页目录" close-label="关闭目录" @close="close">
    <div class="outline">
      <input
        ref="input"
        v-model="query"
        type="search"
        placeholder="搜索本页标题"
        aria-label="搜索本页标题"
        @keydown.enter="takeActionKey($event) && matches[0] && jump(matches[0].el)"
      />
      <p class="muted" role="status">{{ matches.length ? '按 Enter 跳到首项' : '没有匹配的标题' }}</p>
      <button v-for="({ title, el }, index) in matches" :key="index" type="button" @click="jump(el)">
        {{ title }} <span aria-hidden="true">→</span>
      </button>
    </div>
  </Drawer>
</template>

<style scoped>
.outline {
  display: grid;
  gap: var(--space-2);
  grid-template-columns: minmax(0, 1fr);
}
.outline button {
  display: flex;
  gap: var(--space-3);
  align-items: center;
  justify-content: space-between;
  min-height: var(--nav-touch-min);
  text-align: left;
  padding: var(--space-3);
  border: 1px solid var(--border);
  background: var(--surface);
  border-radius: var(--radius);
  color: var(--text);
  font: inherit;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.outline button:hover {
  background: var(--primary-soft);
  color: var(--primary);
}
.outline span {
  color: var(--primary);
}
</style>
