<script setup lang="ts">
import WorkNav from './WorkNav.vue'
import { computed, reactive, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { storeToRefs } from 'pinia'
import { useCatalogStore } from '../../stores/catalog'
import { useUiStore } from '../../stores/ui'
import { useFavoritesStore } from '../../stores/favorites'
import { buildNavigationModel, type NavModuleVM } from '../../navigation/navigationModel'
import { STATE_META, STATE_ORDER } from '../../config/stateMeta'
import NavGroupSection from './navigation/NavGroupSection.vue'
import NavCapabilityRow from './navigation/NavCapabilityRow.vue'
import NavEmptyState from './navigation/NavEmptyState.vue'

/**
 * 侧栏编排容器：只负责连接 store/route、搜索框、折叠/展开状态、焦点与子组件装配。
 * 纯导航建模在 navigationModel（可单测）；三级渲染在 NavGroupSection/NavModuleRow/NavCapabilityRow。
 * 唯一主 active：总览用 route.name、模块/能力用 params —— 互不误亮。
 */
const catalog = useCatalogStore()
const ui = useUiStore()
const favorites = useFavoritesStore()
const route = useRoute()
const { modules } = storeToRefs(catalog)

const FAV_GROUP_ID = '__fav'
const GROUP_STATE_KEY = 'showcase.navGroups'

// ── 当前路由 → 唯一 active 判定（总览不再借 !moduleId 误亮）──
const activeModuleId = computed(() => String(route.params.moduleId ?? ''))
const activeCapId = computed(() => String(route.params.capId ?? ''))
const isOverview = computed(() => route.name === 'overview')

const model = computed(() =>
  buildNavigationModel({
    modules: modules.value,
    favoriteIds: favorites.ids,
    query: ui.filter,
    activeModuleId: activeModuleId.value,
    activeCapId: activeCapId.value,
  }),
)
const hasQuery = computed(() => model.value.hasQuery)
const developer = ref(route.name === 'developer')
watch(() => route.path, () => {
  if (route.name === 'developer') developer.value = true
  if (route.name === 'overview' || route.path.startsWith('/work/')) developer.value = false
  clearFilter()
  onNavigate()
})

// ── 分组折叠态（持久化，严格校验：只接受 plain object 的 boolean 值）──
function readGroupState(): Record<string, boolean> {
  try {
    const raw = localStorage.getItem(GROUP_STATE_KEY)
    if (!raw) return {}
    const p: unknown = JSON.parse(raw)
    if (!p || typeof p !== 'object' || Array.isArray(p)) return {}
    const out: Record<string, boolean> = {}
    for (const [k, v] of Object.entries(p as Record<string, unknown>)) {
      if (typeof v === 'boolean') out[k] = v
    }
    return out
  } catch {
    return {}
  }
}
const groupCollapsed = reactive<Record<string, boolean>>(readGroupState())
function persistGroupState(): void {
  try {
    localStorage.setItem(GROUP_STATE_KEY, JSON.stringify(groupCollapsed))
  } catch {
    /* 忽略 */
  }
}
function isGroupOpen(id: string): boolean {
  if (hasQuery.value) return true // 搜索命中自动展开所有组
  return !groupCollapsed[id]
}
function toggleGroup(id: string): void {
  groupCollapsed[id] = !groupCollapsed[id]
  persistGroupState()
}

// ── 模块展开态（内存态；当前模块强制展开但不写回偏好）──
const manualExpand = reactive<Record<string, boolean>>({})
function isModuleOpen(m: NavModuleVM): boolean {
  if (hasQuery.value) return true
  if (m.id in manualExpand) return manualExpand[m.id]
  return m.ancestorActive
}
const openModuleIds = computed<string[]>(() => {
  const ids: string[] = []
  for (const g of model.value.groups) for (const m of g.modules) if (isModuleOpen(m)) ids.push(m.id)
  return ids
})
function onToggleModule(id: string): void {
  manualExpand[id] = !openModuleIds.value.includes(id)
}

function onNavigate(): void {
  ui.closeSidebar()
}
function clearFilter(): void {
  ui.filter = ''
}
</script>

<template>
  <nav class="nav" :class="{ 'nav--business': !developer }" aria-label="能力导航">
    <div class="nav__scroll">
      <div class="nav__search">
        <svg class="nav__search-ico" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="11" cy="11" r="7" /><path d="M20 20l-3.4-3.4" /></svg>
        <input
          id="sidenav-filter"
          v-model="ui.filter"
          type="search"
          class="nav__search-input"
          :placeholder="developer ? '搜索开发能力…' : '搜索业务菜单…'"
          :aria-label="developer ? '搜索开发能力' : '搜索业务菜单'"
        />
        <kbd class="nav__search-kbd" title="按 / 聚焦筛选">/</kbd>
      </div>

      <!-- 总览 -->
      <RouterLink
        to="/"
        class="nav__overview"
        :class="{ active: isOverview }"
        :aria-current="isOverview ? 'page' : undefined"
        @click="onNavigate"
      >
        <span class="nav__overview-chip" aria-hidden="true">
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><rect x="4" y="4" width="7" height="7" rx="1.5" /><rect x="13" y="4" width="7" height="7" rx="1.5" /><rect x="4" y="13" width="7" height="7" rx="1.5" /><rect x="13" y="13" width="7" height="7" rx="1.5" /></svg>
        </span>
        工作台
      </RouterLink>

      <div class="nav-modes" aria-label="导航模式">
        <button :aria-pressed="!developer" @click="developer=false">业务</button>
        <button :aria-pressed="developer" @click="developer=true">开发者</button>
      </div>
      <WorkNav v-if="!developer" :query="ui.filter" @clear="clearFilter" @navigate="onNavigate" />
      <div v-show="developer">
      <RouterLink to="/developer" class="nav__overview" @click="onNavigate">开发者中心</RouterLink>
      <!-- 收藏虚拟分组：gold 强调，扁平能力行 -->
      <section v-if="model.favorites.length" class="nav__fav" data-accent="gold">
        <button
          type="button"
          class="nav__fav-head"
          :aria-expanded="isGroupOpen(FAV_GROUP_ID)"
          @click="toggleGroup(FAV_GROUP_ID)"
        >
          <span class="nav__fav-star" aria-hidden="true">
            <svg width="13" height="13" viewBox="0 0 24 24" fill="currentColor" stroke="none"><path d="M12 3.6l2.6 5.2 5.8.9-4.2 4.1 1 5.7-5.2-2.7-5.2 2.7 1-5.7-4.2-4.1 5.8-.9z" /></svg>
          </span>
          <span class="nav__grp-label">收藏</span>
          <span class="nav__grp-count">{{ model.favorites.length }}</span>
        </button>
        <ul v-if="isGroupOpen(FAV_GROUP_ID)" class="nav__fav-list">
          <li v-for="c in model.favorites" :key="c.id">
            <NavCapabilityRow :cap="c" flat @navigate="onNavigate" />
          </li>
        </ul>
      </section>

      <!-- 搜索零结果 -->
      <NavEmptyState v-if="model.isEmpty" :query="model.query" @clear="clearFilter" />

      <!-- 语义分组 -->
      <NavGroupSection
        v-for="g in model.groups"
        :key="g.id"
        :group="g"
        :open="isGroupOpen(g.id)"
        :open-module-ids="openModuleIds"
        @toggle-group="toggleGroup(g.id)"
        @toggle-module="onToggleModule"
        @navigate="onNavigate"
      />
      </div>
    </div>

    <div v-show="developer" class="nav__footer">
      <div v-show="developer" class="nav__legend" aria-label="状态图例">
        <span v-for="s in STATE_ORDER" :key="s" class="nav__lg">
          <i class="nav__lg-dot" :data-state="s" aria-hidden="true" />{{ STATE_META[s].label }}
        </span>
      </div>
      <div class="nav__footer-bar">
        接口目录
        <span class="nav__version" :title="`目录版本 ${catalog.catalog?.version ?? '未知'}`">
          v{{ catalog.catalog?.version ?? '—' }}
        </span>
      </div>
    </div>
  </nav>
</template>

<style scoped>
.nav-modes { display:flex; gap:var(--space-1); background:var(--surface-2); padding:var(--space-1); margin:var(--space-2); border-radius:var(--radius) }
.nav-modes button { flex:1; background:transparent; color:var(--text-muted); font-size:var(--fs-sm); border:0; padding:var(--space-2); border-radius:var(--radius); cursor:pointer }
.nav-modes button[aria-pressed=true] { background:var(--surface); color:var(--primary); font-weight:600; box-shadow:0 1px 4px #0f172a14 }
.nav {
  display: flex;
  flex-direction: column;
  min-height: 100%;
  font-size: var(--nav-fs);
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
}
.nav__scroll {
  flex: 1 1 auto;
  padding: var(--space-3);
}

/* 搜索 */
.nav__search {
  position: relative;
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  padding: 0 var(--unit-10);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  transition: border-color var(--dur) var(--ease), box-shadow var(--dur) var(--ease);
}
.nav__search:focus-within {
  border-color: var(--primary);
  box-shadow: 0 0 0 3px var(--primary-border);
  background: var(--surface);
}
.nav__search-ico {
  flex: 0 0 auto;
  color: var(--text-subtle);
}
.nav__search-input {
  flex: 1;
  min-width: 0;
  height: var(--unit-36);
  color: var(--text);
  background: transparent;
  border: none;
  outline: none;
  font-size: var(--nav-fs);
}
.nav__search-input::placeholder {
  color: var(--text-subtle);
}
/* 触屏 16px 防 iOS 聚焦缩放：<16px 输入聚焦会放大页面，残留 zoom 使 fixed 抽屉错位 */
@media (pointer: coarse) {
  .nav__search-input {
    font-size: var(--type-touch);
  }
}
.nav__search-kbd {
  flex: 0 0 auto;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: 0 var(--unit-6);
  line-height: 16px;
}

/* 总览 */
.nav__overview {
  display: flex;
  align-items: center;
  gap: var(--unit-10);
  padding: var(--unit-6) var(--space-2);
  margin-bottom: var(--space-2);
  color: var(--text);
  border-radius: var(--radius);
  font-size: var(--nav-fs);
  font-weight: var(--fw-semibold);
  text-decoration: none;
}
.nav__overview-chip {
  width: var(--nav-chip);
  height: var(--nav-chip);
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--radius);
  background: var(--surface-2);
  color: var(--text-subtle);
}
.nav__overview:hover {
  background: var(--surface-2);
  text-decoration: none;
}
.nav__overview.active {
  background: var(--primary-soft);
  color: var(--primary);
}
.nav__overview.active .nav__overview-chip {
  background: var(--surface);
  color: var(--primary);
  box-shadow: inset 0 0 0 1px var(--primary-border);
}

/* 分组通用小件（组头标签/计数），复用于 fav 与 NavGroupSection 保持一致视觉 */
.nav__grp-label {
  flex: 1;
  min-width: 0;
  font-size: var(--nav-fs);
  font-weight: var(--fw-bold);
  letter-spacing: 0.02em;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.nav__grp-count {
  flex: 0 0 auto;
  font-size: var(--nav-fs);
  color: var(--text-subtle);
  font-variant-numeric: tabular-nums;
}

/* 收藏 */
.nav__fav {
  margin-top: var(--space-3);
}
.nav__fav-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  width: 100%;
  padding: var(--unit-6) var(--space-2) var(--space-1);
  background: transparent;
  border: none;
  border-radius: var(--radius-sm);
  text-align: left;
  cursor: pointer;
}
.nav__fav-head:hover {
  background: var(--surface-2);
}
.nav__fav-star {
  display: inline-flex;
  color: var(--g);
}
.nav__fav-list {
  list-style: none;
  margin: var(--space-1) 0 0;
  padding: 0;
}

/* 底部固定条 */
.nav__footer {
  position: sticky;
  bottom: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  background: var(--glass-bg-strong);
  border-top: 1px solid var(--glass-border);
}
.nav__legend {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1) var(--unit-10);
}
.nav__lg {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.nav__lg-dot {
  width: var(--space-2);
  height: var(--space-2);
  flex: 0 0 auto;
  border-radius: 50%;
  background: var(--neutral);
}
.nav__lg-dot[data-state='ready'] {
  background: var(--success);
}
.nav__lg-dot[data-state='ready-degraded'] {
  background: var(--success);
  box-shadow: 0 0 0 1.4px var(--surface), 0 0 0 2.6px var(--warning);
}
.nav__lg-dot[data-state='flag-off'] {
  background: transparent;
  box-shadow: inset 0 0 0 1.5px var(--neutral);
}
.nav__lg-dot[data-state='scope-required'] {
  width: var(--space-2);
  height: var(--space-2);
  border-radius: var(--radius-xs);
  transform: rotate(45deg);
  background: var(--warning);
}
.nav__lg-dot[data-state='display-only'] {
  width: var(--space-2);
  height: var(--space-2);
  border-radius: var(--radius-xs);
  background: var(--danger);
}
.nav__footer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}
.nav__version {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
</style>
