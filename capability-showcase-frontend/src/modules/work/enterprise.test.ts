import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, afterEach, vi, it, expect } from 'vitest'
import {
  buttonByText,
  cleanup,
  jsonResponse,
  setupCatalog,
  RouterLinkStub,
} from '../../test/interactionHarness'
import ResultTable from '../_shared/ResultTable.vue'
import AssetPicker from './AssetPicker.vue'
import RetrievalFeedback from './RetrievalFeedback.vue'
import Readiness from './Readiness.vue'
import Notifications from './Notifications.vue'
import Plugins from './Plugins.vue'
const global = { stubs: { RouterLink: RouterLinkStub } }
beforeEach(() => {
  setupCatalog()
})
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})
it('结果表格数值排序和当前结果筛选', async () => {
  const view = mount(ResultTable, { props: { rows: [{ 值: 11 }, { 值: 2 }] } })
  await view.get('th button').trigger('click')
  expect(view.get('td').text()).toBe('2')
  await view.get('input').setValue('11')
  expect(view.findAll('tbody tr')).toHaveLength(1)
  expect(view.get('td').text()).toBe('11')
  view.unmount()
})
it('通知汇总在单个来源失败时仍保留任务并按用户确认已读', async () => {
  const calls = vi.fn(async (url: string, options: RequestInit) => {
    if (url.includes('quota')) return jsonResponse({}, 503)
    if (url === '/async/tasks') return jsonResponse([{ taskId: 'j1', status: 'FAILED', kind: 'analysis' }])
    if (url.endsWith('mark=true')) return jsonResponse(JSON.parse(String(options.body)))
    return jsonResponse([])
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(Notifications, { global })
  await flushPromises()
  expect(view.text()).toContain('analysis')
  expect(view.text()).toContain('配额')
  await buttonByText(view, '本页全部已读').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('只看未读（0）')
  view.unmount()
})
it('未配置的 MCP 不可启用，放弃停用时不提交', async () => {
  const calls = vi.fn(async (url: string) =>
    jsonResponse(
      url.endsWith('catalog')
        ? { admin: true }
        : [
            { id: 'mcp', name: 'MCP', available: false, enabled: false },
            { id: 'clock', name: '时间', available: true, enabled: true },
          ],
    ),
  )
  vi.stubGlobal('fetch', calls)
  vi.stubGlobal('confirm', () => false)
  const view = mount(Plugins, { global })
  await flushPromises()
  expect(buttonByText(view, '启用').attributes('disabled')).toBeDefined()
  await buttonByText(view, '停用').trigger('click')
  expect(calls).toHaveBeenCalledTimes(2)
  view.unmount()
})

it('依赖选择按生效版本跨页搜索，搜索时重置偏移', async () => {
  const calls = vi.fn(async (url: string) =>
    jsonResponse(
      Array.from({ length: url.includes('offset=50') ? 1 : 50 }, (_, i) => ({
        id: String(i),
        revision: 3,
        title: '路由' + i,
        state: 'TEAM',
      })),
    ),
  )
  vi.stubGlobal('fetch', calls)
  const view = mount(AssetPicker, { props: { kind: 'route', label: '路由', empty: '选择' } })
  await flushPromises()
  await buttonByText(view, '下一页').trigger('click')
  await flushPromises()
  expect(calls.mock.calls.at(-1)?.[0]).toContain('offset=50&live=true')
  await view.get('input').setValue('A&B')
  await buttonByText(view, '搜索').trigger('click')
  await flushPromises()
  expect(calls.mock.calls.at(-1)?.[0]).toContain('offset=0&live=true&term=A%26B')
  await view.get('select').setValue('1')
  expect(view.emitted('update:modelValue')).toEqual([['1']])
  view.unmount()
})

it('接入检查隔离局部错误，不触发付费探测', async () => {
  const calls = vi.fn(async (url: string) => {
    if (url.endsWith('/catalog')) return jsonResponse({ models: ['alpha'], rag: true, mcp: false })
    if (url.includes('kind=agent')) return jsonResponse({}, 503)
    if (url.endsWith('/quota')) return jsonResponse({ userLimit: 10, userUsed: 9 })
    if (url.includes('/summary'))
      return jsonResponse([{ label: 'alpha', calls: 4, failures: 1, elapsed: 800 }])
    return jsonResponse([])
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(Readiness, { global })
  await flushPromises()
  expect(view.text()).toContain('智能体 · 未确认')
  expect(view.text()).toContain('接近上限')
  expect(view.text()).toContain('75.0%')
  expect(calls.mock.calls.some(([url]) => url.includes('/probe'))).toBe(false)
  view.unmount()
})

it('未命中可提交，失败后沿用同一幂等键，不提交原始检索片段', async () => {
  const calls = vi
    .fn()
    .mockRejectedValueOnce(new TypeError('network'))
    .mockResolvedValueOnce(jsonResponse({ id: 'f' }))
  vi.stubGlobal('fetch', calls)
  const view = mount(RetrievalFeedback, { global, props: { question: '原始问题', documents: [] } })
  expect(calls).not.toHaveBeenCalled()
  const form = view.get('form')
  await form.trigger('submit')
  await flushPromises()
  expect(view.get('[role=alert]').text()).toContain('原内容重试')
  await form.trigger('submit')
  await flushPromises()
  const payload = JSON.parse(calls.mock.calls[0][1].body)
  expect(payload).toEqual({
    question: '原始问题',
    documentId: null,
    comment: '',
    reason: 'NO_ANSWER',
    idempotencyKey: expect.any(String),
  })
  expect(JSON.parse(calls.mock.calls[1][1].body)).toEqual(payload)
  expect(view.find('form').exists()).toBe(false)
  view.unmount()
})
