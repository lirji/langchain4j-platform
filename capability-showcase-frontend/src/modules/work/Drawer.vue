<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { cycleTab } from '../../composables/useFocusTrap'
defineProps<{ title: string; wide?: boolean; closeLabel?: string }>()
defineEmits<{ close: [] }>()
const panel = ref<HTMLDialogElement>()
onMounted(() => panel.value?.showModal?.())
onBeforeUnmount(() => panel.value?.close?.())
</script>
<template>
  <dialog
    @keydown.tab="panel && cycleTab($event, panel)"
    @keydown.esc.stop
    ref="panel"
    class="work sheet"
    :class="{ wide }"
    :aria-label="title"
    @cancel.prevent="$emit('close')"
  >
    <header class="line">
      <h2>{{ title }}</h2>
      <button type="button" class="btn btn--ghost" @click="$emit('close')" autofocus>
        {{ closeLabel || '关闭详情' }}
      </button>
    </header>
    <slot />
  </dialog>
</template>
<style scoped>
.work.sheet {
  position: fixed;
  margin: 0 0 0 auto;
  width: min(var(--drawer-max), 100%);
  max-width: 100%;
  height: 100dvh;
  max-height: 100dvh;
  overflow: auto;
  overscroll-behavior: contain;
  border: none;
  padding: 0 min(var(--space-5), var(--page-px)) var(--space-5);
  background: var(--surface);
  color: var(--text);
  box-shadow: -12px 0 48px #10244420;
}
.work.sheet.wide {
  width: min(var(--drawer-max-wide), 100%);
}
header {
  position: sticky;
  top: 0;
  background: var(--surface);
  padding: var(--space-4) 0;
  border-bottom: 1px solid var(--border);
  margin-bottom: var(--unit-20);
  z-index: 3;
}
</style>
