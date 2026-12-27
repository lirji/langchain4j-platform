<script setup lang="ts">
import { computed } from 'vue'
import CopyButton from '../../components/common/CopyButton.vue'
const props = defineProps<{ title: string; id: string; flow?: string }>()
const hint = computed(() => props.id.length > 20 ? props.id.slice(0, 6) + '…' + props.id.slice(-10) : props.id)

// 一行位于视口底部时，展开的编号可能完全落在屏外。只移动必要距离，保留折叠入口。
function revealFacts(event: Event) {
  const details = event.currentTarget as HTMLDetailsElement
  const main = details.closest('main')
  if (!details.open || !details.isConnected || !main) return
  const frame = main.getBoundingClientRect()
  const bounds = details.getBoundingClientRect()
  const summary = details.querySelector('summary')!
  if (bounds.top >= frame.bottom || summary.getBoundingClientRect().bottom <= frame.top) return
  const inset = parseFloat(getComputedStyle(details.parentElement!).paddingBottom) || 0
  const delta = Math.min(bounds.bottom + inset - frame.bottom, bounds.top - inset - frame.top)
  if (delta > 0) main.scrollTop += delta
}
</script>

<template>
  <li class="task-card">
    <div class="task-card__head">
      <div class="task-card__title">
        <slot name="select" />
        <strong>{{ title }}</strong>
      </div>
      <slot name="action" />
    </div>
    <div class="task-card__status"><slot name="status" /></div>
    <slot />
    <details @toggle="revealFacts">
      <summary>编号{{ $slots.time ? '与时间' : '' }} · {{ hint }}</summary>
      <div class="task-card__facts">
        <div class="row">任务 ID {{ id }} <CopyButton :text="id" label="复制任务编号" compact /></div>
        <div v-if="flow" class="row">流程 ID {{ flow }} <CopyButton :text="flow" label="复制流程编号" compact /></div>
        <slot name="time" />
      </div>
    </details>
  </li>
</template>

<style scoped>
.task-card {
  display: grid;
  min-width: 0;
  gap: var(--space-1);
  border-top: 1px solid var(--border);
  padding: var(--space-3) var(--space-2);
  overflow-wrap: anywhere;
}
.task-card:focus-within, .task-card:has(input:checked) {
  border-radius: var(--radius);
  background: var(--primary-soft);
}
.task-card__head {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: var(--space-2);
}
.task-card__title, .task-card__status {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
}
.task-card__status { flex-wrap: wrap; font-size: var(--fs-sm); }
.task-card details {
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.task-card summary { cursor: pointer; }
.task-card__facts {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-2);
  background: var(--surface-2);
  border-radius: var(--radius-sm);
}
</style>
