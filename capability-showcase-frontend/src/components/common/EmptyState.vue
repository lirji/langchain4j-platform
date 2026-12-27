<script setup lang="ts">
withDefaults(
  defineProps<{
    variant?: 'empty' | 'loading' | 'error'
    title: string
    description?: string
    actionLabel?: string
    icon?: string
  }>(),
  { variant: 'empty' },
)
defineEmits<{ action: [] }>()
</script>

<template>
  <div class="empty" :class="`empty--${variant}`" role="status" aria-live="polite">
    <div v-if="variant === 'loading'" class="empty__spinner" aria-hidden="true" />
    <div v-else class="empty__icon" aria-hidden="true">
      <span v-if="icon">{{ icon }}</span>
      <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
        <path v-if="variant === 'error'" d="M12 3 2 21h20L12 3Zm0 6v5m0 3v.2" />
        <path v-else d="M3 13 7 5h10l4 8v6H3zM3 13h5l2 3h4l2-3h5" />
      </svg>
    </div>
    <p class="empty__title">{{ title }}</p>
    <p v-if="description" class="empty__desc">{{ description }}</p>
    <button v-if="actionLabel" type="button" class="empty__action" @click="$emit('action')">
      {{ actionLabel }}
    </button>
    <slot />
  </div>
</template>

<style scoped>
.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--space-2);
  padding: var(--space-8) var(--space-4);
  text-align: center;
  color: var(--text-muted);
  min-height: var(--empty-min);
}
.empty__icon {
  font-size: var(--type-display);
  opacity: 0.6;
}
/* 空态图标：轻柔浮动 */
.empty--empty .empty__icon {
  animation: float 3.2s var(--ease-in-out) infinite;
}
.empty--error .empty__icon {
  color: var(--danger);
  opacity: 1;
  text-shadow: 0 0 12px var(--danger);
}
@keyframes float {
  0%,
  100% {
    transform: translateY(0);
  }
  50% {
    transform: translateY(-6px);
  }
}
.empty__title {
  font-size: var(--fs-md);
  font-weight: 600;
  color: var(--text);
}
.empty__desc {
  font-size: var(--fs-sm);
  max-width: 46ch;
}
.empty__action {
  margin-top: var(--space-2);
  padding: var(--space-2) var(--space-4);
  border: 1px solid var(--primary-border);
  background: var(--primary-soft);
  color: var(--primary);
  border-radius: var(--radius);
  font-weight: 600;
}
.empty__action:hover {
  background: var(--primary);
  color: var(--primary-fg);
}
/* 渐变环 spinner：conic-gradient + mask 挖空 + 柔光 */
.empty__spinner {
  width: var(--space-6);
  height: var(--space-6);
  border-radius: 50%;
  background: conic-gradient(from 90deg, transparent 0%, var(--primary) 100%);
  -webkit-mask: radial-gradient(farthest-side, transparent calc(100% - 3px), #000 calc(100% - 3px));
  mask: radial-gradient(farthest-side, transparent calc(100% - 3px), #000 calc(100% - 3px));
  filter: drop-shadow(0 0 6px var(--primary));
  animation: spin 0.8s linear infinite;
}
</style>
