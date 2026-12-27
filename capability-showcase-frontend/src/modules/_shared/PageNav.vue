<script setup lang="ts">
import { takeActionKey } from '../../utils/keyboard'
import { computed, ref } from 'vue'
import { pageSize } from './pagination'
const props = defineProps<{ page: number; count: number; label: string; disabled?: boolean; size?: number }>()
const emit = defineEmits<{ change: [page: number] }>()
const destination = ref<HTMLInputElement>()
const last = computed(() => Math.ceil(props.count / (props.size ?? pageSize)))
function jump() {
  if (!props.disabled && destination.value?.reportValidity()) emit('change', destination.value.valueAsNumber)
}
</script>
<template>
  <nav v-if="last > 1" class="list-pages" :aria-label="label + '分页'">
    <button
      type="button"
      class="btn btn--ghost"
      :disabled="disabled || page <= 1"
      @click="emit('change', page - 1)"
    >
      上一页
    </button>
    <span aria-live="polite"
      >第 {{ page }} / {{ last }} 页 · {{ (page - 1) * (size ?? pageSize) + 1 }}–{{
        Math.min(page * (size ?? pageSize), count)
      }}
      / {{ count }} 条</span
    >
    <button
      type="button"
      class="btn btn--ghost"
      :disabled="disabled || page >= last"
      @click="emit('change', page + 1)"
    >
      下一页
    </button>
    <div v-if="last > 5" class="jump">
      <input
        :key="page + '-' + last"
        ref="destination"
        @keydown.enter="takeActionKey($event) && jump()"
        type="number"
        required
        :min="1"
        :max="last"
        :aria-label="label + '目标页'"
        :value="page"
      />
      <button type="button" @click="jump" class="btn btn--ghost" :disabled="disabled">跳转</button>
    </div>
  </nav>
</template>
<style scoped>
.list-pages,
.list-pages .jump {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  justify-content: center;
}
.list-pages {
  margin: var(--space-3) 0;
  font-size: var(--fs-sm);
  font-variant-numeric: tabular-nums;
}
.list-pages input {
  max-width: var(--column-min);
}
.list-pages .btn {
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-sm);
}
</style>
