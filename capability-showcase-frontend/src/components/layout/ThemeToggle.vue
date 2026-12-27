<script setup lang="ts">
import { computed } from 'vue'
import { useUiStore } from '../../stores/ui'
import NavModuleIcon from './navigation/NavModuleIcon.vue'

const ui = useUiStore()
const label = computed(() =>
  ui.theme === 'system' ? '跟随系统' : ui.theme === 'dark' ? '深色' : '浅色',
)
</script>

<template>
  <button
    type="button"
    class="theme-toggle"
    :title="`主题：${label}（点击切换）`"
    :aria-label="`当前主题 ${label}，点击切换`"
    @click="ui.cycleTheme()"
  >
    <NavModuleIcon :name="ui.theme" />
    <span class="theme-toggle__text">{{ label }}</span>
  </button>
</template>

<style scoped>
.theme-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  min-height: var(--control-h-sm);
  padding: var(--unit-6) var(--unit-10);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  font-size: var(--fs-sm);
}
.theme-toggle:hover {
  color: var(--text);
  background: var(--surface-3);
}
</style>
