import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, deferred, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import History from './History.vue'

const global = { stubs: { RouterLink: RouterLinkStub } }
const pending = { id: 'A', started: '2026-12-14T10:00:00Z', outcome: 'WAITING_APPROVAL' }
const done = { ...pending, finished: '2026-12-14T11:00:00Z', outcome: 'granted', reviewer: 'alice', comment: '凭证已核实' }
beforeEach(() => setupCatalog())
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it('详情先办结，迟到的待审批列表不覆盖结果，也不插入其他页记录', async () => {
  const page = deferred<Response>()
  vi.stubGlobal('fetch', vi.fn(async (url: string) =>
    url.includes('/history/') ? jsonResponse(done) : page.promise))
  const view = mount(History, { global, props: { id: 'A' } })
  await flushPromises()
  expect(view.get('.outcome').text()).toBe('已通过')
  page.resolve(jsonResponse([pending]))
  await flushPromises()
  expect(view.get('tbody').text()).toContain('凭证已核实')
  expect(view.get('tbody').text()).not.toContain('待审批')
  vi.stubGlobal('fetch', vi.fn(async () => jsonResponse([{ ...pending, id: 'B' }])))
  await view.setProps({ position: 10 })
  await flushPromises()
  expect(view.get('tbody').text()).not.toContain('凭证已核实')
  expect(view.findAll('[data-flow]')).toHaveLength(1)
  view.unmount()
})

it('刷新列表后详情同步终态，未办结时不显示提前写入的审批意见', async () => {
  const early = { ...pending, reviewer: 'bob', comment: '未确认意见' }
  let current = early
  vi.stubGlobal('fetch', vi.fn(async (url: string) =>
    jsonResponse(url.includes('/history/') ? early : [current])))
  const view = mount(History, { global, props: { id: 'A' } })
  await flushPromises()
  expect(view.text()).not.toContain('未确认意见')
  expect(view.text()).not.toContain('bob')
  current = done
  await buttonByText(view, '刷新列表').trigger('click')
  await flushPromises()
  expect(view.get('.decision').text()).toContain('凭证已核实')
  expect(view.get('.outcome').text()).toBe('已通过')
  view.unmount()
})

it('当前页刷新失败后保留筛选字段与查询，重试仍请求原分页', async () => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(jsonResponse([pending, done].map((r, i) => ({ ...r, id: String(i) }))))
    .mockResolvedValueOnce(jsonResponse({}, 503))
    .mockResolvedValueOnce(jsonResponse([done]))
  vi.stubGlobal('fetch', fetch)
  const view = mount(History, { global, props: { position: 10, reviewed: true } })
  await flushPromises()
  await view.get('[aria-label="筛选字段"]').setValue('意见')
  await view.get('[type="search"]').setValue('凭证')
  await buttonByText(view, '刷新列表').trigger('click')
  await flushPromises()
  expect(view.get('[role="alert"]').text()).toContain('第 2 页加载失败')
  expect(view.find('[data-flow]').exists()).toBe(false)
  await buttonByText(view, '重试').trigger('click')
  await flushPromises()
  expect((view.get('[type="search"]').element as HTMLInputElement).value).toBe('凭证')
  expect((view.get('[aria-label="筛选字段"]').element as HTMLSelectElement).value).toBe('意见')
  expect(fetch.mock.calls.map(([url]) => url)).toEqual(Array(3).fill('/workflow/history?handled=true&offset=10&limit=11'))
  view.unmount()
})

it('审批权限变化后移除已审详情，查询本人申请从第一页开始', async () => {
  useSessionStore().setApiKey('')
  const auth = useAuthStore()
  auth.accessToken = 'test'
  auth.user = { username: 'member', tenant: 'demo', scopes: ['approve'] }
  const fetch = vi.fn(async (url: string) =>
    jsonResponse(url.includes('/history/') ? done : url.includes('handled=true') ? [done] : []))
  vi.stubGlobal('fetch', fetch)
  const view = mount(History, { global, props: { reviewed: true, position: 10, id: 'A' } })
  await flushPromises()
  expect(view.text()).toContain('凭证已核实')
  auth.user = { username: 'member', tenant: 'demo', scopes: ['chat'] }
  await flushPromises()
  expect(view.text()).not.toContain('凭证已核实')
  expect(view.text()).toContain('无权查阅')
  expect(fetch.mock.calls.at(-1)?.[0]).toBe('/workflow/history?handled=false&offset=0&limit=11')
  view.unmount()
})
