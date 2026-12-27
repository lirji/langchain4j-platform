<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'

defineOptions({ inheritAttrs: false })
const props = withDefaults(
  defineProps<{ text: string; label?: string; compact?: boolean }>(),
  { label: '复制', compact: false },
)

const state = ref<'idle' | 'pending' | 'done' | 'failed'>('idle')
const feedback = computed(() => {
  switch (state.value) {
    case 'pending': return '复制中…'
    case 'done': return '已复制'
    case 'failed': return '复制失败'
    default: return props.label
  }
})
const announcement = computed(() => {
  switch (state.value) {
    case 'pending': return '正在' + props.label
    case 'done': return props.label + '成功'
    case 'failed': return props.label + '失败，请重试或手动选择原文复制。'
    default: return ''
  }
})
let timer: ReturnType<typeof setTimeout> | undefined
let version = 0
function reset() {
  version++
  clearTimeout(timer)
  state.value = 'idle'
}
watch([() => props.text, () => props.label], reset, { flush: 'sync' })
onScopeDispose(reset)

// 只在没有异步剪贴板接口时兼容旧环境。原生模态打开时，外面的输入框无法选中。
function legacyCopy(trigger: HTMLElement, text: string) {
  const prior = document.activeElement
  const field = document.createElement('textarea')
  field.className = 'visually-hidden'
  field.readOnly = true
  field.tabIndex = -1
  field.value = text
  const parent = trigger.closest('dialog[open]') ?? document.body
  parent.append(field)
  try {
    field.focus({ preventScroll: true })
    field.select()
    return document.execCommand('copy')
  } finally {
    const restore = document.activeElement === field
    field.remove()
    if (restore && prior instanceof HTMLElement && prior.isConnected)
      prior.focus({ preventScroll: true })
  }
}

async function copy(event: MouseEvent) {
  if (state.value === 'pending') return
  reset()
  if (!props.text) {
    state.value = 'failed'
    return
  }
  const current = version
  state.value = 'pending'
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(props.text)
    } else if (!legacyCopy(event.currentTarget as HTMLElement, props.text)) {
      state.value = 'failed'
      return
    }
    if (version !== current) return
    state.value = 'done'
    timer = setTimeout(reset, 1600)
  } catch {
    if (version === current) state.value = 'failed'
  }
}
</script>

<template>
  <button
    v-bind="$attrs"
    type="button"
    class="copy-btn"
    :class="{ 'copy-btn--compact': compact, 'copy-btn--done': state === 'done', 'copy-btn--failed': state === 'failed' }"
    :aria-label="label"
    :aria-disabled="state === 'pending' || undefined"
    :title="state === 'failed' ? announcement : undefined"
    @click="copy"
  >
    <span class="copy-label" :data-reserve="label.length > 4 ? label : '复制失败'">
      <span>{{ feedback }}</span>
    </span>
  </button>
  <span class="visually-hidden" role="status">{{ announcement }}</span>
</template>

<style scoped>
.copy-btn {
  padding: var(--space-1) var(--space-3);
  font-size: var(--fs-xs);
  font-weight: 600;
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  transition: color var(--dur), background var(--dur);
}
.copy-btn:hover {
  color: var(--text);
  background: var(--surface-3);
}
.copy-btn--compact {
  padding: var(--unit-2) var(--space-2);
}
.copy-btn--done {
  color: var(--success);
  border-color: var(--success-border);
  background: var(--success-soft);
}
.copy-btn--failed {
  color: var(--danger);
  background: var(--danger-soft);
}
.copy-btn[aria-disabled='true'] {
  cursor: progress;
}
.copy-label {
  display: inline-grid;
  text-align: center;
}
.copy-label::before,
.copy-label > span {
  grid-area: 1 / 1;
}
.copy-label::before {
  content: attr(data-reserve);
  visibility: hidden;
}
</style>
