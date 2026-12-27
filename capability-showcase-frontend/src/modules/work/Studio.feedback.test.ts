import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import Studio from './Studio.vue'

vi.mock('vue-router', async (original) => ({
  ...(await original<typeof import('vue-router')>()),
  useRoute: () => ({ query: {} }),
  onBeforeRouteLeave: vi.fn(),
}))

afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it.each([true, false])('模型目录故障保持只读，重试按服务端 admin=%s 恢复操作', async (admin) => {
  setupCatalog()
  let failed = true
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (failed) return jsonResponse({}, 503)
    return jsonResponse(String(url).includes('/catalog') ? { admin, models: [] } : [])
  }))
  const view = mount(Studio, {
    props: { kind: 'route', title: '模型路由' },
    global: { stubs: { RouterLink: RouterLinkStub, ModelDuel: true } },
  })
  await flushPromises()
  expect(view.text()).toContain('模型目录、配置列表加载失败')
  expect(view.text()).toContain('无法确认编辑权限')
  expect(view.text()).not.toContain('查看本人权限')
  const canCreate = () => view.findAll('button').some((button) => button.text() === '新建')
  expect(canCreate()).toBe(false)
  failed = false
  await buttonByText(view, '重新加载失败项').trigger('click')
  await flushPromises()
  expect(view.text()).not.toContain('无法确认编辑权限')
  expect(view.text().includes('查看本人权限')).toBe(!admin)
  expect(canCreate()).toBe(admin)
  view.unmount()
})
