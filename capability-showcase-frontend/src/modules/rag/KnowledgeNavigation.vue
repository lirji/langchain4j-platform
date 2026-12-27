<script setup lang="ts">
import { computed } from 'vue'
import { knowledgeItems } from '../work/menus'
import { useWorkspacePermissions } from '../work/permissions'

const { deniedScope } = useWorkspacePermissions()
const links = computed(() => [
  ...knowledgeItems.map(([label, path]) => ({ label, path })).filter(link => !deniedScope(link.path)),
  { path: '/m/rag', label: '知识库总览' },
])
</script>

<template>
  <nav class="knowledge-navigation" aria-label="知识库功能">
    <RouterLink v-for="link in links" :key="link.path" :to="link.path">{{ link.label }}</RouterLink>
  </nav>
</template>

<style scoped>
.knowledge-navigation {
  display: flex;
  flex-wrap: wrap;
  padding: var(--space-1);
  gap: var(--space-1);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.knowledge-navigation a {
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--fs-sm);
  text-align: center;
  line-height: var(--lh-base);
  padding: var(--space-2) var(--space-3);
  font-weight: var(--fw-medium);
  color: var(--text-muted);
  text-decoration: none;
  border-radius: var(--radius-sm);
}
.knowledge-navigation a:is(:hover, [aria-current='page']) {
  background: var(--primary-soft);
  color: var(--primary);
}
@media (max-width: 640px) {
  .knowledge-navigation {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .knowledge-navigation a {
    padding: var(--space-2) var(--unit-2);
    min-height: var(--unit-40);
    text-wrap: balance;
  }
}
</style>
