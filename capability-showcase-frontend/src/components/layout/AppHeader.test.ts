import { describe, it, expect, beforeEach, afterEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick, watch } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { createRouter, createMemoryHistory, type Router } from 'vue-router'
import { useUiStore } from '../../stores/ui'
import { stubMatchMedia, type ViewportStub } from '../../test/viewport'
import AppHeader from './AppHeader.vue'

const stub = { template: '<div />' }
function makeRouter(): Router {
  return createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/work/notifications', component: stub },{ path: '/', name: 'overview', component: stub }],
  })
}

async function mountHeader(attach = false) {
  const router = makeRouter()
  await router.push('/')
  await router.isReady()
  return mount(AppHeader, {
    attachTo: attach ? document.body : undefined,
    global: {
      plugins: [router],
      stubs: { AuthControl: true, ThemeToggle: true, Breadcrumb: true, DensityToggle: true },
    },
  })
}

beforeEach(() => {
  setActivePinia(createPinia())
  localStorage.clear()
})

describe('AppHeader · 菜单按钮（桌面折叠开关）', () => {
  // jsdom 无 matchMedia → useIsDesktop 回退 isDesktop=true（桌面路径）。
  it('桌面点击 ☰ 切换 navCollapsed，aria-expanded 同步反映', async () => {
    const ui = useUiStore()
    const wrapper = await mountHeader()
    const btn = wrapper.find('.header__menu')
    // 初始展开：navCollapsed=false → aria-expanded=true
    expect(btn.attributes('aria-expanded')).toBe('true')
    expect(btn.attributes('aria-label')).toBe('收起导航菜单')

    await btn.trigger('click')
    expect(ui.navCollapsed).toBe(true)
    expect(btn.attributes('aria-expanded')).toBe('false')
    expect(btn.attributes('aria-label')).toBe('展开导航菜单')

    await btn.trigger('click')
    expect(ui.navCollapsed).toBe(false)
    expect(btn.attributes('aria-expanded')).toBe('true')
  })

  it('菜单按钮在桌面亦可见（有常驻可恢复入口）', async () => {
    const wrapper = await mountHeader()
    const btn = wrapper.find('.header__menu')
    expect(btn.exists()).toBe(true)
  })
})

describe('AppHeader · 菜单按钮（移动抽屉分流）', () => {
  let viewport: ViewportStub | null = null

  afterEach(() => {
    viewport?.restore()
    viewport = null
  })

  it('移动视口点击 ☰ 切换 sidebarOpen（不动 navCollapsed）', async () => {
    viewport = stubMatchMedia({ desktop: false, phone: true })
    const ui = useUiStore()
    const wrapper = await mountHeader()
    const btn = wrapper.find('.header__menu')

    expect(ui.sidebarOpen).toBe(false)
    await btn.trigger('click')
    expect(ui.sidebarOpen).toBe(true)
    expect(ui.navCollapsed).toBe(false)
    expect(btn.attributes('aria-expanded')).toBe('true')

    await btn.trigger('click')
    expect(ui.sidebarOpen).toBe(false)
    expect(btn.attributes('aria-expanded')).toBe('false')
  })
})


describe('AppHeader · 更多选项', () => {
  it('展开控件组，Tab 到面板外收起且不改外部焦点，Esc 归还原触发器', async () => {
    const view = await mountHeader(true)
    const more = view.get<HTMLButtonElement>('.header__more-btn')
    const other = view.get<HTMLButtonElement>('.header__menu')
    try {
      await more.trigger('click')
      const panel = view.get('.header__pop')
      expect(panel.attributes('role')).toBe('group')
      expect(more.attributes('aria-controls')).toBe(panel.attributes('id'))
      expect(panel.find('[role=menuitem]').exists()).toBe(false)
      panel.get('button').element.focus()
      expect(more.attributes('aria-expanded')).toBe('true')
      other.element.focus()
      await nextTick()
      expect(view.find('.header__pop').exists()).toBe(false)
      expect(document.activeElement).toBe(other.element)
      await more.trigger('click')
      const first = view.get<HTMLButtonElement>('.header__pop button')
      first.element.focus()
      await first.trigger('keydown', { key: 'Escape' })
      expect(document.activeElement).toBe(more.element)
      expect(more.attributes('aria-expanded')).toBe('false')
    } finally {
      view.unmount()
    }
  })

  it('搜索、历史与快捷键帮助依次从面板内打开，每次都在弹层记录入口前恢复焦点', async () => {
    const view = await mountHeader(true)
    const ui = useUiStore()
    const remembered: (Element | null)[] = []
    // 三个常驻浮层分别同步记录入口。前一弹层关闭后不能改变后续订阅的归还顺序。
    const stops = (['cmdkOpen', 'historyOpen', 'shortcutsOpen'] as const).map(key =>
      watch(() => ui[key], open => { if (open) remembered.push(document.activeElement) }, { flush: 'sync' }))
    try {
      const more = view.get<HTMLButtonElement>('.header__more-btn')
      for (const toggle of [ui.toggleCmdk, ui.toggleHistory, ui.toggleShortcuts, ui.toggleCmdk]) {
        await more.trigger('click')
        view.get<HTMLButtonElement>('.header__pop button').element.focus()
        toggle()
        expect(remembered[remembered.length - 1]).toBe(more.element)
        await nextTick()
        expect(view.find('.header__pop').exists()).toBe(false)
        toggle()
      }
    } finally {
      stops.forEach(stop => stop())
      view.unmount()
    }
  })
})
