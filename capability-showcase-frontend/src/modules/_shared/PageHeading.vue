<script setup lang="ts">
import NavModuleIcon from '../../components/layout/navigation/NavModuleIcon.vue'

defineProps<{ icon: string; title: string; hint?: string }>()
</script>

<template>
  <header class="page-heading">
    <div class="heading-copy">
      <span class="heading-icon" aria-hidden="true"><NavModuleIcon :name="icon" /></span>
      <div>
        <div v-if="$slots.primary" class="heading-line">
          <h1>{{ title }}</h1>
          <slot name="primary" />
        </div>
        <h1 v-else>{{ title }}</h1>
        <div v-if="hint || $slots.hint" class="heading-help">
          <slot name="hint">{{ hint }}</slot>
        </div>
      </div>
    </div>
    <div v-if="$slots.default" class="heading-actions"><slot /></div>
  </header>
</template>

<style scoped>
header.page-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-4);
  margin-block-end: var(--space-4);
  padding-block: var(--space-2) var(--unit-20);
  border-bottom: 1px solid var(--border);
}
.heading-copy {
  flex: 1 1 var(--sidenav-w);
  display: flex;
  gap: var(--space-3);
  align-items: flex-start;
  min-width: 0;
}
.heading-copy > div { min-width: 0; flex: 1; }
.heading-line {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-2);
}
.heading-icon {
  display: grid;
  place-items: center;
  flex: none;
  width: var(--unit-40);
  height: var(--unit-40);
  color: var(--primary);
  background: var(--primary-soft);
  border: 1px solid var(--primary-border);
  border-radius: var(--radius);
}
.heading-icon svg {
  width: var(--unit-20);
  height: var(--unit-20);
}
#app .page-heading h1 {
  margin: 0;
  font-size: var(--fs-xl);
  line-height: 1.3;
}

.heading-help {
  margin-top: var(--space-1);
  color: var(--text-muted);
  font-size: var(--fs-sm);
  line-height: 1.6;
}
.heading-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
  min-width: 0;
  max-width: 100%;
}
.heading-actions :deep(a:not(.btn)) {
  font-weight: 600;
  font-size: var(--fs-sm);
}
@media (max-width: 640px) {
  .heading-copy {
    flex-basis: 100%;
    gap: var(--space-2);
  }
  .heading-icon {
    width: var(--unit-28);
    height: var(--unit-28);
  }
  #app .page-heading h1 {
    font-size: var(--type-subtitle);
  }
  .heading-actions {
    width: 100%;
  }
}
</style>
