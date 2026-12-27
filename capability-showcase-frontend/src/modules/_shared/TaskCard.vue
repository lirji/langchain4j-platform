<script setup lang="ts">
import { computed } from 'vue'
import CopyButton from '../../components/common/CopyButton.vue'
const props = defineProps<{ title: string; id: string; flow?: string }>()
const hint = computed(() => props.id.length > 20 ? props.id.slice(0, 6) + '…' + props.id.slice(-10) : props.id)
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
    <details>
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
  padding-block: var(--space-3);
  overflow-wrap: anywhere;
}
.task-card:has(input:checked) {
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
