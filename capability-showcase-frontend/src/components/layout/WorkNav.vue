<script setup lang="ts">
import { computed, reactive, watch } from 'vue'
import NavModuleIcon from './navigation/NavModuleIcon.vue'
import { RouterLink, useRoute } from 'vue-router'
import { groups, menuPath } from '../../modules/work/menus'
defineEmits<{ navigate: []; clear: [] }>()
const props = defineProps<{ query: string }>()
import { usePreferences, toggle as pin } from '../../modules/work/preferences'
const prefs = usePreferences()
import { useWorkspacePermissions } from '../../modules/work/permissions'
const { deniedScope } = useWorkspacePermissions()
const route = useRoute()
const open = reactive(new Set(['业务中心']))
watch(
  () => menuPath(route.path),
  (path) => {
    const active = groups.find((g) => g.items.some(([, to]) => to === path))
    if (active) open.add(active.name)
  },
  { immediate: true },
)
const term = computed(() => props.query.trim().toLowerCase())
const matches = computed(() =>
  groups
    .map((g) => ({
      ...g,
      items: g.items.filter(
        ([label, path]) => !deniedScope(path) && (g.name + label).toLowerCase().includes(term.value),
      ),
    }))
    .filter((g) => g.items.length),
)
function toggle(name: string) {
  if (open.has(name)) open.delete(name)
  else open.add(name)
}
</script>
<template>
  <p v-if="!matches.length" role="status">
    未找到业务菜单 <button class="link" @click="$emit('clear')">清除搜索</button>
  </p>
  <section v-for="group in matches" :key="group.name">
    <h2>
      <button :disabled="!!term" :aria-expanded="!!term || open.has(group.name)" @click="toggle(group.name)">
        <NavModuleIcon :name="group.icon" />{{ group.name }}<span aria-hidden="true">›</span>
      </button>
    </h2>
    <div v-show="term || open.has(group.name)">
      <div class="entry" v-for="[label, path] in group.items" :key="path">
        <RouterLink :to="path === menuPath(route.path) && path !== route.path ? route.fullPath : path" @click="$emit('navigate')">{{ label }}</RouterLink
        ><button
          :aria-label="'常用入口 ' + label"
          :aria-pressed="prefs.pins.includes(path)"
          @click="pin(prefs.pins, path)"
        >
          {{ prefs.pins.includes(path) ? '★' : '☆' }}
        </button>
      </div>
    </div>
  </section>
</template>
<style scoped>
.entry {
  display: flex;
  align-items: center;
}
.entry a {
  flex: 1;
  gap: var(--unit-6);
  padding-left: var(--space-5);
}
.entry button {
  color: var(--text-muted);
  background: none;
  border: none;
  cursor: pointer;
  font-size: var(--type-touch);
  padding: var(--space-1);
}
.entry button[aria-pressed='true'] {
  color: var(--primary);
}
@media (hover: hover) {
  .entry:not(:hover, :focus-within) button {
    opacity: 0;
  }
}

section {
  margin: var(--unit-6) 0;
}
h2 {
  margin: 0;
}
h2 button {
  display: flex;
  align-items: center;
  gap: var(--unit-10);
  width: 100%;
  padding: var(--space-3) var(--space-4);
  border: 0;
  background: transparent;
  color: var(--text);
  font-family: inherit;
  font-weight: 600;
  font-size: var(--fs-base);
  cursor: pointer;
  border-radius: var(--radius);
}
h2 button:disabled {
  cursor: default;
}
h2 button:enabled:hover {
  background: var(--surface-2);
}
h2 span {
  margin-left: auto;
  font-size: var(--fs-lg);
  line-height: 1;
  color: var(--text-muted);
}
h2 [aria-expanded='true'] span {
  transform: rotate(90deg);
}
p {
  font-size: var(--fs-base);
  padding: var(--space-3);
}
a {
  display: flex;
  gap: var(--space-3);
  align-items: center;
  color: var(--text);
  text-decoration: none;
  padding: var(--space-2) var(--space-1) var(--space-2) var(--space-6);
  font-size: var(--fs-base);
  border-radius: var(--radius);
}
a::before {
  content: '';
  width: var(--unit-6);
  height: var(--unit-6);
  border-radius: 50%;
  border: 1px solid var(--text-subtle);
}
a:hover {
  background: var(--surface-2);
}
a.router-link-exact-active {
  color: var(--primary);
  background: var(--primary-soft);
  font-weight: 600;
}
a.router-link-exact-active::before {
  background: currentColor;
  border-color: currentColor;
}
</style>
