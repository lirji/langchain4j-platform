import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createRouter, createMemoryHistory, type Router } from 'vue-router'
import { setActivePinia, createPinia } from 'pinia'
import { useAuthStore } from '../../stores/auth'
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

async function mountAuth() {
  const router = makeRouter()
  router.push('/')
  await router.isReady()
  const wrapper = mount(AuthControl, { global: { plugins: [router] } })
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
      const { wrapper } = await mountAuth()
      const panel = wrapper.get('details')
      expect(panel.get('summary').text()).toBe('账号')
      expect(panel.text()).toContain('一个很长的账号名称')
      expect(panel.text()).toContain('示例组织')
      expect(panel.text()).toContain('Bearer')
      panel.element.setAttribute('open', '')
      await panel.trigger('keydown.esc')
      expect(panel.element.hasAttribute('open')).toBe(false)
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
