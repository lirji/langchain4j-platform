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
  width: min(560px, 100%);
  max-width: 100%;
  height: 100dvh;
  max-height: 100dvh;
  overflow: auto;
  overscroll-behavior: contain;
  border: none;
  padding: 0 22px 24px;
  background: var(--surface);
  color: var(--text);
  box-shadow: -12px 0 48px #10244420;
}
.work.sheet.wide {
  width: min(1040px, 100%);
}
header {
  position: sticky;
  top: 0;
  background: var(--surface);
  padding: 16px 0;
  border-bottom: 1px solid var(--border);
  margin-bottom: 18px;
  z-index: 3;
}
</style>
