<script setup lang="ts">
import Brand from '../common/Brand.vue'
import PageOutline from './PageOutline.vue'
import WorkHelp from '../../modules/work/WorkHelp.vue'
import NoticeBell from "../../modules/work/NoticeBell.vue"
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import NavModuleIcon from './navigation/NavModuleIcon.vue'
import AuthControl from './AuthControl.vue'
import ThemeToggle from './ThemeToggle.vue'
import Breadcrumb from './Breadcrumb.vue'
import DensityToggle from './DensityToggle.vue'
import { useUiStore } from '../../stores/ui'
import { useHistoryStore } from '../../stores/history'
import { useIsDesktop } from '../../composables/useIsDesktop'
import { CATALOG_URL } from '../../config'

const route = useRoute()
const outline = ref<InstanceType<typeof PageOutline>>()
const help = ref<InstanceType<typeof WorkHelp>>()
const ui = useUiStore()
const history = useHistoryStore()
const { isDesktop } = useIsDesktop()

// 面板中包含普通操作、链接与偏好控件，使用原生 Tab 顺序，离开面板时不抢焦点。
const moreOpen = ref(false)
const moreWrap = ref<HTMLElement>()
const moreTrigger = ref<HTMLButtonElement>()

function toggleMore() {
  moreOpen.value = !moreOpen.value
  // 部分浏览器通过指针点击按钮时不会自动聚焦，确保随后可用 Tab 和 Esc。
  moreTrigger.value?.focus({ preventScroll: true })
}
function closeMore() {
  moreOpen.value = false
}
function dismissMore() {
  if (!moreOpen.value) return
  closeMore()
  moreTrigger.value?.focus({ preventScroll: true })
}
function outside(e: Event) {
  if (moreOpen.value && !moreWrap.value?.contains(e.target as Node)) closeMore()
}
watch(() => route.fullPath, closeMore)
// 通过快捷键打开浮层时，先让新浮层记住一个关闭后还存在的入口。
// 持续订阅每个开关，避免短路求值在搜索开启时退订历史，随后重新订阅落到弹层之后。
watch(
  [() => ui.cmdkOpen, () => ui.historyOpen, () => ui.shortcutsOpen, () => ui.authModalOpen, () => ui.sidebarOpen],
  states => { if (states.some(Boolean)) dismissMore() },
  { flush: 'sync' },
)
onMounted(() => {
  document.addEventListener('click', outside)
  document.addEventListener('focusin', outside)
})
onUnmounted(() => {
  document.removeEventListener('click', outside)
  document.removeEventListener('focusin', outside)
})

/** ☰ 菜单按钮：桌面折叠/展开侧栏、窄屏开合移动抽屉（按断点分流用显式 action）。 */
function toggleNav(): void {
  if (isDesktop.value) ui.toggleNavCollapsed()
  else ui.toggleSidebar()
}
// aria/label 反映按钮在当前断点实际控制的开合态（修复"绑 navCollapsed 却改 sidebarOpen"）。
const navExpanded = computed(() => (isDesktop.value ? !ui.navCollapsed : ui.sidebarOpen))
const navToggleLabel = computed(() => (navExpanded.value ? '收起导航菜单' : '展开导航菜单'))
</script>

<template>
  <header class="header">
    <button
      type="button"
      class="header__menu"
      :aria-label="navToggleLabel"
      :aria-expanded="navExpanded"
      title="开合菜单栏"
      @click="toggleNav()"
    >
      ☰
    </button>

    <RouterLink to="/" class="header__brand">
      <Brand />
    </RouterLink>

    <Breadcrumb class="header__crumbs" />

    <span class="header__spacer" />

    <button
      type="button"
      class="header__search"
      aria-label="搜索工作台… ⌘K" aria-keyshortcuts="Meta+K Control+K"
      @click="ui.openCmdk()"
    >
      <span class="header__search-icon" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/></svg></span>
      <span class="header__search-text">搜索<span>工作台…</span></span>
      <kbd class="header__search-kbd">⌘K</kbd>
    </button>

    <div class="header__inline">
      <NoticeBell/>
    </div>

    <AuthControl />
    <ThemeToggle class="header-theme" />

    <div ref="moreWrap" class="header__morewrap" @keydown.esc.stop="dismissMore">
      <button
        ref="moreTrigger"
        type="button"
        class="header__icon header__more-btn"
        aria-label="更多选项"
        :aria-expanded="moreOpen"
        :aria-controls="moreOpen ? 'workspace-options' : undefined"
        @click="toggleMore"
      >
        ⋯
      </button>
      <div v-if="moreOpen" id="workspace-options" class="header__pop" role="group" aria-label="更多选项">
        <div class="header__page-options">
          <button type="button" class="header__pop-item" aria-keyshortcuts="Alt+J" @click="outline?.open()">
            <NavModuleIcon name="outline" /> 本页目录 <kbd>Alt J</kbd>
          </button>
          <button type="button" class="header__pop-item" @click="dismissMore(); help?.open()">
            <NavModuleIcon name="help" /> 使用帮助
          </button>
          <div class="header__appearance">
            <div class="header__pop-item header__setting mobile-theme">
              <span>主题</span>
              <ThemeToggle />
            </div>
            <div class="header__pop-item header__setting">
              <span>密度</span>
              <DensityToggle />
            </div>
          </div>
        </div>
        <div class="header__resources">
          <button type="button" class="header__pop-item" @click="dismissMore(); ui.openHistory()">
            <NavModuleIcon name="tasks" /> 请求历史
            <span v-if="history.entries.length" class="header__pop-count">{{ history.entries.length }}</span>
          </button>
          <a class="header__pop-item" :href="CATALOG_URL" target="_blank" rel="noopener" @click="dismissMore">
            <NavModuleIcon name="external" /> 接口目录
          </a>
          <button type="button" class="header__pop-item" @click="dismissMore(); ui.openShortcuts()">
            <NavModuleIcon name="keyboard" /> 快捷键帮助
          </button>
        </div>
      </div>
    </div>
    <Teleport to="body">
      <PageOutline ref="outline" @opening="dismissMore" />
      <WorkHelp ref="help" />
    </Teleport>
  </header>
</template>

<style scoped>
.header {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  height: var(--header-h);
  padding: 0 var(--space-4);
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  border-bottom: 1px solid var(--glass-border);
  box-shadow: var(--shadow-sm);
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  flex-shrink: 0;
}
/* 菜单按钮：桌面亦可见（折叠后有常驻恢复入口），窄屏切换移动抽屉。 */
.header__menu {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-lg);
  color: var(--text-muted);
  background: transparent;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  cursor: pointer;
}
.header__menu:hover {
  color: var(--text);
  background: var(--surface-2);
}
.header__brand {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  color: var(--text);
  font-weight: var(--fw-bold);
  flex-shrink: 0;
}
.header__brand:hover {
  text-decoration: none;
}
.header__title {
  font-size: var(--fs-md);
  color: var(--primary);
  white-space: nowrap;
}
/* 品牌标题渐变文字：带实色 fallback + @supports 守卫 */
@supports ((background-clip: text) or (-webkit-background-clip: text)) {
  .header__title {
    background: var(--gradient-text);
    -webkit-background-clip: text;
    background-clip: text;
    -webkit-text-fill-color: transparent;
    color: transparent;
  }
}
.header__crumbs {
  min-width: 0;
  overflow: hidden;
}
.header__spacer {
  flex: 1;
  min-width: var(--space-2);
}

/* 命令面板触发（搜索框样式，非渐变） */
.header__search {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  height: var(--control-h);
  min-width: 0;
  padding: 0 var(--space-2) 0 var(--space-3);
  color: var(--text-subtle);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  transition: border-color var(--dur) var(--ease), background var(--dur) var(--ease);
}
.header__search:hover {
  border-color: var(--border-strong);
  background: var(--surface-3);
}
.header__search-icon {
  font-size: var(--fs-md);
}
.header__search-text {
  flex: 1;
  text-align: left;
  font-size: var(--fs-sm);
}
.header__search-kbd {
  flex-shrink: 0;
}

.header__inline {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}
.header__icon {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: var(--control-h);
  height: var(--control-h);
  padding: 0 var(--space-2);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  font-size: var(--fs-sm);
}
.header__icon:hover {
  color: var(--text);
  background: var(--surface-3);
}
/* 溢出菜单 */
.header__morewrap {
  position: relative;
  display: inline-flex;
}
.header__pop {
  position: absolute;
  top: calc(100% + var(--unit-6));
  right: 0;
  z-index: var(--z-popover);
  width: min(var(--header-options-w), calc(100vw - 2 * var(--page-px)));
  max-height: calc(100dvh - var(--header-h) - var(--space-3) - env(safe-area-inset-bottom));
  overflow-y: auto;
  overscroll-behavior: contain;
  scroll-padding-block: var(--space-2);
  padding: var(--space-1);
  background: var(--surface);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius);
  box-shadow: var(--shadow-lg);
}
.header__pop-item {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  width: 100%;
  min-height: var(--control-h);
  padding: var(--row-py) var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text);
  background: transparent;
  border: none;
  border-radius: var(--radius-sm);
  text-align: left;
}
.header__pop-item:focus-visible {
  outline-offset: calc(-1 * var(--unit-2));
}
.header__pop-item :deep(svg) {
  flex-shrink: 0;
  color: var(--text-muted);
}
button.header__pop-item:hover,
a.header__pop-item:hover {
  color: var(--text);
  background: var(--surface-2);
  text-decoration: none;
}
.header__appearance {
  margin-block: var(--space-1);
  padding-block: var(--space-1);
  border-block: thin solid var(--border);
}
.header__setting {
  justify-content: space-between;
  padding-block: var(--space-1);
  color: var(--text-muted);
}
.header__pop-count {
  margin-inline-start: auto;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}

/* 短横屏按两个连续分组排列，Tab 顺序在每列内自上而下。 */
@media (min-width: 480px) and (max-height: 375px) {
  .header__pop {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    width: min(calc(2 * var(--header-options-w)), calc(100vw - 2 * var(--page-px)));
    gap: var(--space-1);
  }
  .header__resources {
    border-inline-start: thin solid var(--border);
    padding-inline-start: var(--space-1);
  }
  .header__appearance {
    border-bottom: none;
    margin-bottom: 0;
    padding-bottom: 0;
  }
}

/* 窄桌面优先留出账户与当前页面的空间。 */
@media (max-width: 1365px) {
  .header__brand :deep(.lan-brand span),
  .header__search-text > span {
    display: none;
  }
}

/* 中屏以下保留品牌图标 */
@media (max-width: 1023px) {
  .header__title {
    display: none;
  }
}
@media (max-width: 640px) {
  .header { gap: var(--unit-6); padding-inline: var(--space-2); }
  .header__crumbs { display: none; }
  .header__search-text,
  .header__search-kbd {
    display: none;
  }
  .header__search {
    min-width: 0;
  }
}
@media (max-width: 375px) {
  .header { gap: var(--unit-2); padding-inline: var(--space-1); }
  .header__brand { display:none; }
}
</style>
