import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory, type Router } from 'vue-router'
import { setActivePinia, createPinia } from 'pinia'
import { useAuthStore } from '../../stores/auth'
import { nextTick } from 'vue'
import { useCatalogStore } from '../../stores/catalog'
import { useUiStore } from '../../stores/ui'
import { useSessionStore } from '../../stores/session'
import AuthControl from './AuthControl.vue'

// 隔离真实 router：AuthControl → ApiKeyInput → catalog store → api/client → authorizedFetch → ../router，
// 真实 router 会懒加载尚未创建的 register 视图，故按既有约定 mock 掉。
vi.mock('../../router', () => ({
  router: { currentRoute: { value: { name: 'overview', fullPath: '/' } }, replace: vi.fn(), push: vi.fn() },
  sanitizeRedirect: () => null,
}))

function makeRouter(): Router {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'overview', component: { template: '<div/>' } },
      { path: '/login', name: 'login', component: { template: '<div/>' } },
    ],
  })
}

async function mountAuth(attach = false) {
  const router = makeRouter()
  router.push('/')
  await router.isReady()
  const wrapper = mount(AuthControl, { attachTo: attach ? document.body : undefined, global: { plugins: [router], stubs: { teleport: true } } })
  return { wrapper, router }
}

beforeEach(() => setActivePinia(createPinia()))

describe('AuthControl', () => {
  it('已登录：身份 chip 展示 用户名 · 租户 · Bearer 凭证模式', async () => {
    const auth = useAuthStore()
    auth.accessToken = 'tok'
    auth.user = { username: 'alice', tenant: 'acme', scopes: ['chat'] }
    const { wrapper } = await mountAuth()

    const text = wrapper.text()
    expect(text).toContain('alice')
    expect(text).toContain('acme')
    expect(text).toContain('Bearer')
  })

  it('手机可展开完整账号与租户，Esc 关闭面板', async () => {
    vi.stubGlobal('matchMedia', (query: string) => ({
      matches: query.includes('max-width'),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }))
    try {
      const auth = useAuthStore()
      auth.accessToken = 'tok'
      auth.user = { username: '一个很长的账号名称', tenant: '示例组织', scopes: ['chat'] }
      const { wrapper } = await mountAuth(true)
      const trigger = wrapper.get<HTMLButtonElement>('.authctl__advbtn')
      expect(trigger.text()).toBe('账号')
      await trigger.trigger('click')
      const panel = wrapper.get('#key-options')
      expect(panel.text()).toContain('一个很长的账号名称')
      expect(panel.text()).toContain('示例组织')
      expect(panel.text()).toContain('Bearer')
      await panel.trigger('keydown', { key: 'Escape' })
      expect(wrapper.find('#key-options').exists()).toBe(false)
      expect(trigger.attributes('aria-expanded')).toBe('false')
      expect(document.activeElement).toBe(trigger.element)
      wrapper.unmount()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('api-key 覆盖登录会话：高对比警告 + 清除入口，可一键清除', async () => {
    const auth = useAuthStore()
    auth.accessToken = 'tok'
    auth.user = { username: 'alice', tenant: 'acme', scopes: ['chat'] }
    const session = useSessionStore()
    session.setApiKey('sk-secret')
    const { wrapper } = await mountAuth()

    expect(wrapper.text()).toContain('账号权限预判暂停')
    // 凭证模式徽章切到 API Key
    expect(wrapper.text()).toContain('API Key')

    const clearBtn = wrapper.find('.authctl__warn-clear')
    expect(clearBtn.exists()).toBe(true)
    await clearBtn.trigger('click')

    expect(session.hasApiKey).toBe(false)
    expect(wrapper.find('.authctl__warn').exists()).toBe(false)
  })
})

it('凭证输入在选词、空值和取消时保留原选择，逐层退出时返回可见入口', async () => {
  const catalog = useCatalogStore()
  const lookup = vi.spyOn(catalog, 'refreshLive').mockResolvedValue()
  const session = useSessionStore()
  const { wrapper } = await mountAuth(true)
  const trigger = wrapper.get<HTMLButtonElement>('.authctl__advbtn')
  try {
    await trigger.trigger('click')
    await wrapper.get('.apikey__chip').trigger('click')
    const input = wrapper.get<HTMLInputElement>('.apikey__input')
    await input.setValue('   ')
    await input.trigger('keydown', { key: 'Enter' })
    expect(wrapper.find('.apikey__input').exists()).toBe(true)
    await input.setValue('fixture-only')
    for (const init of [{ isComposing: true }, { keyCode: 229 }, { ctrlKey: true }, { repeat: true }]) {
      await input.trigger('keydown', { key: 'Enter', ...init })
      await input.trigger('keydown', { key: 'Escape', ...init })
      expect(input.element.value).toBe('fixture-only')
      expect(session.hasApiKey).toBe(false)
      expect(document.activeElement).toBe(input.element)
    }
    await input.trigger('keydown', { key: 'Escape' })
    await nextTick()
    expect(document.activeElement).toBe(wrapper.get('.apikey__chip').element)
    await wrapper.get('.apikey__chip').trigger('keydown', { key: 'Escape' })
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(document.activeElement).toBe(trigger.element)
    expect(lookup).not.toHaveBeenCalled()
  } finally {
    wrapper.unmount()
    lookup.mockRestore()
  }
})

it('保存后显示账号覆盖提示，只触发一次加载，清除后返回高级入口，浮层互斥', async () => {
  const auth = useAuthStore()
  auth.accessToken = 'local-only'
  auth.user = { username: 'sample', tenant: 'acme', scopes: ['chat'] }
  const lookup = vi.spyOn(useCatalogStore(), 'refreshLive').mockResolvedValue()
  const { wrapper, router } = await mountAuth(true)
  const trigger = wrapper.get<HTMLButtonElement>('.authctl__advbtn')
  try {
    await trigger.trigger('click')
    await wrapper.get('.apikey__chip').trigger('click')
    const input = wrapper.get<HTMLInputElement>('.apikey__input')
    await input.setValue('fixture-only')
    await input.trigger('keydown', { key: 'Enter' })
    await nextTick()
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(lookup).toHaveBeenCalledOnce()
    expect(wrapper.text()).not.toContain('fixture-only')
    expect(wrapper.get('.authctl__warn').text()).toContain('账号权限预判暂停')
    await wrapper.get('.authctl__warn-clear').trigger('click')
    await nextTick()
    expect(document.activeElement).toBe(trigger.element)
    expect(useSessionStore().hasApiKey).toBe(false)
    await trigger.trigger('click')
    await wrapper.get('.apikey__chip').trigger('click')
    useUiStore().openCmdk()
    await nextTick()
    expect(trigger.attributes('aria-expanded')).toBe('false')
    expect(document.activeElement).toBe(trigger.element)
    useUiStore().closeCmdk()
    await trigger.trigger('click')
    await router.push('/login')
    expect(trigger.attributes('aria-expanded')).toBe('false')
  } finally {
    wrapper.unmount()
    lookup.mockRestore()
  }
})
