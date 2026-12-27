import { defineComponent, h } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { cleanup, deferred, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { provideFeed, useFeed, useNoticeUpdates } from './feed'
import { type Review } from './requestLimits'
import type { Job } from './read'

const quota = { user: 'alice', admin: true, userLimit: 100, userUsed: 86, tenantLimit: 0, tenantUsed: 150 }
const dept = { department: 'east', admin: true, used: 9, limit: 10 }
const review = (id: string, mine = false): Review => ({
  mine, request: { id, author: 'peer', department: id, expected: 40, limit: 95, expires: Date.now() + 60000 },
})
const a = { taskId: 'A', name: '合同', instanceId: 'F1' }
const b = { taskId: 'B', summary: '用印' }
const job = { taskId: 'J', kind: 'report', status: 'FAILED', updatedAt: '2026-06-01T08:00:00Z' } as Job
let view: VueWrapper
let feed: ReturnType<typeof useFeed>
let sync: NonNullable<ReturnType<typeof useNoticeUpdates>>
let calls: string[]
let reads: string[][]
let reply: (url: string, ids: string[]) => Response | Promise<Response> | undefined

beforeEach(() => {
  setupCatalog()
  calls = []
  reads = []
  reply = () => undefined
  vi.stubGlobal('fetch', vi.fn(async (url: string, init: RequestInit) => {
    calls.push(url)
    const ids = init?.body ? JSON.parse(String(init.body)) : []
    if (url.endsWith('/read')) reads.push(ids)
    const response = reply(url, ids)
    if (response) return response
    if (url.endsWith('/quota')) return jsonResponse(quota)
    if (url.endsWith('/departments')) return jsonResponse(dept)
    if (url.endsWith('/pending')) return jsonResponse([review('north'), review('south'), review('west', true)])
    if (url === '/workflow/tasks') return jsonResponse([a, b])
    if (url.endsWith('/read')) return jsonResponse(ids.filter((id: string) => id === 'approve:B'))
    if (url.endsWith('mark=true')) return jsonResponse(ids)
    return jsonResponse([])
  }))
})

afterEach(() => {
  cleanup(view)
  vi.unstubAllGlobals()
})

async function open() {
  const child = defineComponent({
    setup() {
      feed = useFeed()
      sync = useNoticeUpdates()!
      return () => h('span', feed.remaining.value.map(item => item.id).join(' '))
    },
  })
  view = mount(defineComponent({ setup() { provideFeed(); return () => h(child) } }))
  await flushPromises()
}

it('预算与审批只更新本来源，复核数变化重新核对已读，移除时不重拉其他来源', async () => {
  await open()
  expect(view.text()).toContain('review:south:2')
  const initial = calls.length
  sync.reviews([review('north'), review('west', true)])
  await flushPromises()
  expect(view.text()).toContain('review:north:1')
  expect(view.text()).not.toContain('review:south')
  expect(feed.data.value?.items.find(n => n.id === 'review:north:1')?.summary).toBe('1 笔申请')
  sync.reviews([review('west', true)])
  sync.completed('A')
  sync.approvals([b])
  await flushPromises()
  expect(view.text()).not.toMatch(/review:|approve:/)
  expect(feed.isRead('approve:B')).toBe(true)
  expect(feed.data.value?.items.some(n => n.id === 'approve:B')).toBe(true)
  expect(calls.slice(initial)).toEqual(['/chat/workspace/read'])
})

it('查询别的用户或部门不会替换本人提醒，当前上限生效后撤下旧提醒', async () => {
  await open()
  sync.quota({ ...quota, user: 'bob', userLimit: 0 }, false)
  sync.department({ ...dept, department: 'west', limit: 0 }, false)
  await flushPromises()
  expect(view.text()).toContain('limit:个人:')
  expect(view.text()).toContain('dept:east:')
  sync.quota({ ...quota, userLimit: 0 }, false)
  sync.department({ ...dept, limit: 90 }, false)
  await flushPromises()
  expect(view.text()).not.toMatch(/limit:|dept:/)
  expect(reads).toHaveLength(1)
  sync.quota({ ...quota, userLimit: 0, tenantLimit: 150 }, true)
  await flushPromises()
  expect(view.text()).toContain('limit:租户:')
  expect(reads).toHaveLength(2)
})

it('全量刷新中的旧列表返回更晚，也不能把已完成的任务和已清空的复核加回来', async () => {
  await open()
  const slow = deferred<Response>()
  reply = url => url === '/workflow/tasks' ? slow.promise : undefined
  const loading = feed.load()
  await flushPromises()
  expect(feed.busy.value).toBe(true)
  sync.completed('A')
  sync.reviews([])
  sync.jobs([job])
  slow.resolve(jsonResponse([a, b]))
  await loading
  await flushPromises()
  expect(view.text()).not.toMatch(/review:|approve:A/)
  expect(view.text()).toContain('task:J:FAILED')
  expect(reads.at(-1)).not.toContain('approve:A')
})

it('标记已读期间收到局部结果，先确认原回执再合并，不恢复已结束事项', async () => {
  await open()
  const saved = deferred<Response>()
  reply = url => url.endsWith('mark=true') ? saved.promise : undefined
  const marking = feed.mark(['approve:A'])
  sync.reviews([])
  await feed.mark(['approve:A'])
  saved.resolve(jsonResponse(['approve:A']))
  await marking
  await flushPromises()
  expect(feed.isRead('approve:A')).toBe(true)
  expect(view.text()).not.toMatch(/review:|approve:A/)
  expect(calls.filter(c => c.endsWith('mark=true'))).toHaveLength(1)
  expect(reads).toHaveLength(1)
})

it('已读查询被更新的任务状态取代，晚到的旧回执不污染新状态', async () => {
  await open()
  const old = deferred<Response>()
  reply = (url, ids) => url.endsWith('/read') && ids.includes('task:J:FAILED') ? old.promise : undefined
  sync.jobs([job])
  sync.jobs([{ ...job, status: 'CANCELLED' }])
  await flushPromises()
  expect(view.text()).toContain('task:J:CANCELLED')
  old.resolve(jsonResponse(['task:J:FAILED']))
  await flushPromises()
  expect(feed.data.value?.read).toEqual(['approve:B'])
  expect(view.text()).not.toContain('FAILED')
})

it('新身份不接收上一身份的局部更新、正在保存的已读回执或复核列表', async () => {
  await open()
  const old = deferred<Response>()
  reply = url => url.endsWith('mark=true') ? old.promise : undefined
  const marking = feed.mark(['approve:A'])
  sync.jobs([job])
  useSessionStore().setApiKey('')
  useAuthStore().user = { username: 'bob', tenant: 'other', scopes: ['chat'] }
  const start = calls.length
  useAuthStore().accessToken = 'test'
  sync.approvals([a])
  sync.jobs([job])
  old.resolve(jsonResponse(['approve:A']))
  await marking
  await flushPromises()
  expect(calls.slice(start).filter(url => /pending|workflow\/tasks|summary/.test(url))).toEqual([])
  expect(view.text()).not.toMatch(/approve:|review:|task:J/)
  expect(feed.isRead('approve:A')).toBe(false)
  expect(feed.saving.value).toBe(false)
})

it('已读查询失败仍保留内容，移除已完成审批不能把已读未知改成未读', async () => {
  reply = url => url.endsWith('/read') ? jsonResponse({}, 503) : undefined
  await open()
  sync.completed('A')
  await flushPromises()
  expect(feed.readKnown.value).toBe(false)
  expect(feed.remaining.value).toEqual([])
  expect(feed.data.value?.items.find(n => n.id === 'approve:B')?.summary).toBe('用印')
  expect(feed.data.value?.items.some(n => n.id === 'approve:A')).toBe(false)
  expect(reads).toHaveLength(1)
})

it('坏编号即使在预览上限之外也整组隔离，正常来源仍可用', async () => {
  reply = url => {
    if (url === '/workflow/tasks') return jsonResponse([a, ...Array.from({ length: 50 }, (_, i) => ({ taskId: String(i) })), a])
    if (url === '/workflow/history') return jsonResponse([{ id: '../F', finished: '2026-05-15' }])
    if (url === '/async/tasks') return jsonResponse([job, job])
  }
  await open()
  expect(feed.data.value?.issues).toHaveLength(3)
  expect(feed.data.value?.unavailable).toBe(false)
  expect(view.text()).toContain('review:')
  expect(reads.flat().join(' ')).not.toMatch(/flow:|approve:|task:/)
  sync.jobs([job])
  sync.approvals([b])
  await flushPromises()
  expect(feed.data.value?.issues).toHaveLength(1)
  expect(view.text()).toContain('task:J:FAILED')
})

it('局部更新只有在注入现有工作台时可用，离线组件不额外拉取通知', async () => {
  view = mount(defineComponent({
    setup() {
      expect(useNoticeUpdates()).toBeUndefined()
      return () => null
    },
  }))
  await flushPromises()
  expect(calls).toEqual([])
})

it('手动刷新等待已读结果后再恢复通知列表和焦点', async () => {
  await open()
  const slow = deferred<Response>()
  reply = url => url.endsWith('/read') ? slow.promise : undefined
  let finished = false
  const loading = Promise.resolve(feed.load()).then(() => { finished = true })
  await flushPromises()
  expect(feed.busy.value).toBe(true)
  expect(finished).toBe(false)
  expect(feed.data.value).toBeUndefined()
  slow.resolve(jsonResponse(['approve:A']))
  await loading
  expect(feed.isRead('approve:A')).toBe(true)
})

it('局部快照带入其他账号的回执时不覆盖已确认的个人额度', async () => {
  await open()
  sync.quota({ ...quota, user: 'other', userLimit: 9999 }, true)
  await flushPromises()
  expect(view.text()).toContain('limit:个人:')
})

it('自动刷新在业务来源和已读两阶段都保留可见结果，核对期间不能标记旧通知', async () => {
  await open()
  const snapshot = feed.data.value
  const use = deferred<Response>()
  const marked = deferred<Response>()
  reply = url => url.endsWith('/quota') ? use.promise : url.endsWith('/read') ? marked.promise : undefined
  document.dispatchEvent(new Event('visibilitychange'))
  await flushPromises()
  expect(feed.busy.value).toBe(true)
  expect(feed.data.value).toBe(snapshot)
  sync.completed('A')
  use.resolve(jsonResponse(quota))
  await flushPromises()
  expect(feed.data.value).toBe(snapshot)
  expect(reads).toHaveLength(2)
  await feed.mark(['approve:A'])
  expect(calls.some(url => url.endsWith('mark=true'))).toBe(false)
  marked.resolve(jsonResponse(['approve:B']))
  await flushPromises()
  expect(feed.busy.value).toBe(false)
  expect(feed.data.value).not.toBe(snapshot)
  expect(feed.isRead('approve:B')).toBe(true)
  expect(feed.data.value?.items.some(item => item.id === 'approve:A')).toBe(false)
})

it('后台刷新时移除凭证立即清空快照，旧请求晚到不能恢复', async () => {
  await open()
  const old = deferred<Response>()
  reply = url => url.endsWith('/quota') ? old.promise : undefined
  document.dispatchEvent(new Event('visibilitychange'))
  await flushPromises()
  expect(feed.busy.value).toBe(true)
  expect(feed.data.value?.items.length).toBeGreaterThan(0)
  useSessionStore().setApiKey('')
  expect(feed.data.value).toBeUndefined()
  old.resolve(jsonResponse(quota))
  await flushPromises()
  expect(feed.data.value).toBeUndefined()
})
