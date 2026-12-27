import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import OperationsReport from './OperationsReport.vue'
import Plugins from './Plugins.vue'
import Agents from './Agents.vue'

vi.mock('vue-router', async (original) => ({
  ...(await original<typeof import('vue-router')>()),
  onBeforeRouteLeave: vi.fn(),
}))

afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

const global = { stubs: { RouterLink: RouterLinkStub } }

it('预警区分未知、真实零值和超阈值，单独重试不刷新活跃统计', async () => {
  setupCatalog()
  let requests = 0
  let audience = 0
  vi.stubGlobal('fetch', async (url: string) => {
    if (String(url).includes('/audience')) {
      audience++
      return jsonResponse({ active: 0, previous: 0, returning: 0, firstSeen: 0 })
    }
    requests++
    if (requests === 1) return jsonResponse({}, 503)
    return jsonResponse(requests === 2 ? [] : [
      { label: '2026-01-01', calls: 10, failures: 1, elapsed: 50, measured: 0, priced: 0, tokens: 0, usd: 0 },
    ])
  })
  const view = mount(OperationsReport, { global })
  expect(view.get('summary').text()).toContain('正在计算')
  await flushPromises()
  expect(view.get('summary').text()).toContain('无法判断')
  expect(view.text()).not.toContain('0 项提醒')
  await buttonByText(view, '重试调用统计').trigger('click')
  await flushPromises()
  expect(view.get('summary').text()).toContain('0 项提醒')
  expect(audience).toBe(1)
  await buttonByText(view, '刷新报表').trigger('click')
  await flushPromises()
  expect(view.get('summary').text()).toContain('1 项提醒')
  expect(view.text()).toContain('失败率达到')
  view.unmount()
})

it('插件权限未知时保留列表，重试权限不重复读列表', async () => {
  setupCatalog()
  let reads = 0
  let failed = true
  vi.stubGlobal('fetch', async (url: string) => {
    if (String(url).includes('/catalog')) return jsonResponse({ admin: true }, failed ? 503 : 200)
    reads++
    return jsonResponse([{ id: 'mcp', name: '示例工具', available: true, enabled: true }])
  })
  const view = mount(Plugins, { global })
  await flushPromises()
  expect(view.text()).toContain('示例工具')
  expect(view.text()).toContain('无法确认管理权限')
  expect(view.text()).not.toContain('检查连接与工具')
  failed = false
  await buttonByText(view, '重试权限检查').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('检查连接与工具')
  expect(reads).toBe(1)
  view.unmount()
})

it('模板读取失败时隐藏无效引导，重试成功才开放新建', async () => {
  setupCatalog()
  let failed = true
  vi.stubGlobal('fetch', async () => jsonResponse([], failed ? 503 : 200))
  const view = mount(Agents, { global })
  await flushPromises()
  expect(view.text()).not.toContain('选择已有模板')
  expect(buttonByText(view, '新建').attributes('disabled')).toBeDefined()
  failed = false
  await buttonByText(view, '重试模板列表').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('点击「新建」')
  expect(buttonByText(view, '新建').attributes('disabled')).toBeUndefined()
  view.unmount()
})
