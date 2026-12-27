import { defineComponent, nextTick, ref } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useUiStore } from '../stores/ui'
import { useFocusTrap } from './useFocusTrap'
import { useGlobalShortcuts } from './useGlobalShortcuts'

let wrapper: VueWrapper
const enabled = ref(true)
const harness = defineComponent({
  setup() {
    const ui = useUiStore()
    const nav = ref<HTMLElement | null>(null)
    const search = ref<HTMLElement | null>(null)
    const history = ref<HTMLElement | null>(null)
    useGlobalShortcuts(() => enabled.value)
    useFocusTrap({
      active: () => ui.sidebarOpen, suspended: () => ui.cmdkOpen || ui.historyOpen,
      container: nav, initialFocus: () => nav.value, onEscape: ui.closeSidebar,
    })
    useFocusTrap({
      active: () => ui.cmdkOpen, container: search, initialFocus: () => search.value, onEscape: ui.closeCmdk,
    })
    useFocusTrap({
      active: () => ui.historyOpen, container: history, initialFocus: () => history.value, onEscape: ui.closeHistory,
    })
    return { ui, nav, search, history }
  },
  template: `<div>
    <button id="trigger">菜单</button>
    <button v-if="ui.sidebarOpen" ref="nav" id="nav">导航</button>
    <input id="sidenav-filter" />
    <div v-if="ui.cmdkOpen" aria-modal="true"><input ref="search" id="search" /></div>
    <div v-if="ui.historyOpen" aria-modal="true"><button ref="history" id="history">历史</button></div>
  </div>`,
})
beforeEach(() => {
  setActivePinia(createPinia())
  enabled.value = true
  wrapper = mount(harness, { attachTo: document.body })
  document.getElementById('trigger')!.focus()
})
afterEach(() => wrapper.unmount())

async function key(value: string, options: KeyboardEventInit = {}) {
  const event = new KeyboardEvent('keydown', { key: value, bubbles: true, cancelable: true, ...options })
  document.activeElement!.dispatchEvent(event)
  await nextTick()
  await nextTick()
}
it.each([['j', 'k', 'search'], ['k', 'j', 'history']])('从 %s 换到 %s 再关闭，焦点回到原始入口', async (a, b, target) => {
  await key(a, { ctrlKey: true })
  await key(b, { ctrlKey: true })
  expect(document.activeElement?.id).toBe(target)
  await key('Escape', { isComposing: true })
  expect(document.activeElement?.id).toBe(target)
  await key('Escape')
  expect(document.activeElement?.id).toBe('trigger')
})

it('原生抽屉、登录过期和公开页面不唤起全局工具', async () => {
  const ui = useUiStore()
  const dialog = document.createElement('dialog')
  dialog.open = true
  document.body.append(dialog)
  try {
    await key('k', { metaKey: true })
    expect(ui.cmdkOpen).toBe(false)
  } finally {
    dialog.remove()
  }
  ui.openAuthModal('/work/tasks')
  await key('j', { ctrlKey: true })
  expect(ui.historyOpen).toBe(false)
  ui.closeAuthModal()
  enabled.value = false
  await key('/', { ctrlKey: true })
  expect(ui.shortcutsOpen).toBe(false)
})

it('按住快捷键不会反复开关，斜杠不会越过模态层，关闭后恢复侧栏快捷键', async () => {
  await key('j', { ctrlKey: true, isComposing: true })
  expect(document.activeElement?.id).toBe('trigger')
  await key('j', { ctrlKey: true })
  await key('j', { ctrlKey: true, repeat: true })
  await key('/')
  expect(document.activeElement?.id).toBe('history')
  await key('Escape')
  await key('/')
  expect(document.activeElement?.id).toBe('sidenav-filter')
})

it.each([['k', 'search'], ['j', 'history']])('手机导航打开 %s 后逐层退出，保留最初入口', async (shortcut, target) => {
  useUiStore().openSidebar()
  await nextTick()
  await nextTick()
  expect(document.activeElement?.id).toBe('nav')
  await key(shortcut, { ctrlKey: true })
  expect(document.activeElement?.id).toBe(target)
  await key('Escape')
  expect(document.activeElement?.id).toBe('nav')
  await key('Escape')
  expect(document.activeElement?.id).toBe('trigger')
})
