import { mountRoutePage } from '../../test/routeHarness'
import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, afterEach, vi, it, expect } from 'vitest'
import {
  buttonByText,
  cleanup,
  deferred,
  jsonResponse,
  setupCatalog,
  RouterLinkStub,
} from '../../test/interactionHarness'
import Access from './Access.vue'
import PermissionSources from './PermissionSources.vue'
import History from './History.vue'
import WorkflowDeskView from '../workflow/WorkflowDeskView.vue'
import Governance from './Governance.vue'
import OperationsReport from './OperationsReport.vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import ResultTable from '../_shared/ResultTable.vue'
import ReleasePreview from './ReleasePreview.vue'
import type { Asset } from './assets'
import AssetPicker from './AssetPicker.vue'
import RetrievalFeedback from './RetrievalFeedback.vue'
import DepartmentBudget from './DepartmentBudget.vue'
import { inAlarm } from './alerts'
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
it('授权影响按权限去重，优先核对所有来源拟移除项，撤回草稿后恢复全部', async () => {
  const permissions = {
    effectiveScopes: ['chat', 'vision', 'eval', 'agent', 'voice', 'approve', 'approve'],
    sources: {
      chat: ['group:sales:reader', 'group:sales-east:reader'],
      vision: ['direct'],
      eval: ['tenant:ops'],
      agent: ['role:sales'],
      approve: ['group:sales:a', 'group:sales:b'],
    },
  }
  vi.stubGlobal('fetch', vi.fn(async () => jsonResponse(permissions)))
  const view = mount(PermissionSources, {
    props: { username: 'alice', membership: true, removed: ['sales'] },
  })
  await flushPromises()
  expect(view.get('[role=status]').text()).toContain('当前 6 项权限')
  expect(view.get('[role=status]').text()).toContain('1 项缺少来源')
  expect(view.findAll('li')).toHaveLength(5)
  expect(view.get('li').text()).toContain('流程审批')
  await buttonByText(view, '展开全部 6 项权限').trigger('click')
  expect(view.findAll('li')).toHaveLength(6)
  await view.get('input').setValue(true)
  expect(view.findAll('li')).toHaveLength(2)
  expect(view.text()).toContain('仍有其他授权来源')
  expect(view.text()).not.toContain('拟移除 · 用户组 sales-east')
  await view.setProps({ removed: [] })
  expect(view.find('input').exists()).toBe(false)
  expect(view.findAll('li')).toHaveLength(5)
  await view.setProps({ membership: false, removed: ['sales'] })
  expect(view.get('li').text()).toContain('个人角色 · sales')
  expect(view.get('[role=status]').text()).toContain('涉及移除 1 项')
  view.unmount()
})
it('权限清单异常时不显示空授权结论，刷新后可恢复，缺损来源不推断', async () => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(jsonResponse({ effectiveScopes: 'chat' }))
    .mockResolvedValueOnce(jsonResponse({ effectiveScopes: ['chat'], sources: { chat: ['role:reader', null] } }))
  vi.stubGlobal('fetch', fetch)
  const view = mount(PermissionSources, {
    props: { username: 'alice', membership: false, removed: ['reader'] },
  })
  await flushPromises()
  expect(view.get('[role=alert]').text()).toContain('权限清单格式异常')
  await buttonByText(view, '刷新来源').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('来源未提供')
  expect(view.text()).not.toContain('所列来源将全部移除')
  view.unmount()
})
it('小数费用按数值排序', async () => {
  const view = mount(ResultTable, { props: { rows: [{ 费用: 0.2 }, { 费用: 0.12 }] } })
  await view.get('th button').trigger('click')
  expect(view.get('td.rt__td').text()).toBe('0.12')
  view.unmount()
})
it('结果表格数值排序和当前结果筛选', async () => {
  const view = mount(ResultTable, { props: { rows: [{ 值: 11 }, { 值: 2 }] } })
  await view.get('th button').trigger('click')
  expect(view.get('td.rt__td').text()).toBe('2')
  await view.get('input').setValue('11')
  expect(view.findAll('tbody tr')).toHaveLength(1)
  expect(view.get('td.rt__td').text()).toBe('11')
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
  expect(view.text()).toContain('数据分析')
  expect(view.text()).toContain('配额')
  await buttonByText(view, '本页全部已读').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('只看未读（0）')
  view.unmount()
})
it('通知分类按当前关键词和未读条件计数，阅读失败任务不等于办结', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string, options: RequestInit) => {
    if (url === '/async/tasks')
      return jsonResponse(['FAILED', 'SUCCEEDED'].map((status, i) => ({
        status, kind: 'analysis', taskId: 'report-' + i,
      })))
    if (url.endsWith('mark=true')) return jsonResponse(JSON.parse(String(options.body)))
    return jsonResponse([])
  }))
  const view = mount(Notifications, { global })
  await flushPromises()
  const counts = () => view.findAll('.count').map(el => el.text())
  expect(counts()).toEqual(['2', '1', '0', '2', '0', '1'])
  await view.get('input[type=search]').setValue('REPORT-0')
  expect(counts()).toEqual(['1', '1', '0', '1', '0', '0'])
  await view.get('article button').trigger('click')
  await flushPromises()
  expect(view.get('article').text()).toContain('已读')
  expect(view.get('article').text()).toContain('优先处理')
  await view.get('input[type=checkbox]').setValue(true)
  expect(view.findAll('article')).toHaveLength(0)
  expect(counts()).toEqual(['0', '0', '0', '0', '0', '0'])
  await buttonByText(view, '清除筛选').trigger('click')
  expect(view.findAll('article')).toHaveLength(2)
  view.unmount()
})
it('需关注批量已读只提交失败任务，保留已完成任务未读', async () => {
  const calls = vi.fn(async (url: string, options: RequestInit) => {
    if (url === '/async/tasks')
      return jsonResponse(
        ['SUCCEEDED', 'FAILED'].map((status, i) => ({ status, kind: 'analysis', taskId: 'job-' + i })),
      )
    if (url.endsWith('mark=true')) return jsonResponse(JSON.parse(String(options.body)))
    return jsonResponse([])
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(Notifications, { global })
  await flushPromises()
  await buttonByText(view, '需关注').trigger('click')
  expect(view.findAll('article')).toHaveLength(1)
  await buttonByText(view, '本类全部已读').trigger('click')
  await flushPromises()
  expect(calls.mock.calls.find(([url]) => url.endsWith('mark=true'))?.[1].body).toBe(
    JSON.stringify(['task:job-1:FAILED']),
  )
  await buttonByText(view, '全部').trigger('click')
  expect(view.text()).toContain('只看未读（1）')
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

const app: Asset = {
  id: 'app',
  kind: 'app',
  config: { model: 'agent' },
  revision: 1,
  title: '客服',
  state: 'DRAFT',
  mine: true,
  createdAt: 0,
}
it('应用核对实际生效的智能体、路由与集合，提示个人资源限制', async () => {
  const calls = vi.fn(async (url: string) => {
    const kind = url.split('/').at(-1)
    return jsonResponse({
      ...app,
      id: kind,
      kind,
      state: kind === 'library' ? 'PERSONAL' : 'TEAM',
      title: kind,
      config: { model: 'route', library: 'library' },
    })
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(ReleasePreview, { props: { asset: app } })
  await flushPromises()
  expect(view.text()).toContain('智能体 · agent')
  expect(view.text()).toContain('模型路由 · route')
  expect(view.text()).toContain('知识集合 · library')
  expect(view.text()).toContain('含个人发布的资源')
  expect(calls).toHaveBeenCalledTimes(3)
  view.unmount()
})
it('重新核对时已撤权的依赖不会继续显示旧版本', async () => {
  const calls = vi
    .fn()
    .mockResolvedValueOnce(
      jsonResponse({ ...app, id: 'route', kind: 'route', title: '先前版本', state: 'TEAM' }),
    )
    .mockResolvedValueOnce(jsonResponse({}, 404))
  vi.stubGlobal('fetch', calls)
  const view = mount(ReleasePreview, {
    props: { asset: { ...app, kind: 'agent', config: { model: 'route' } } },
  })
  await flushPromises()
  expect(view.text()).toContain('先前版本')
  await buttonByText(view, '重新核对').trigger('click')
  await flushPromises()
  expect(view.text()).not.toContain('先前版本')
  expect(view.text()).toContain('依赖未确认')
  view.unmount()
})
function publishedRoutes(url: string, count = 51) {
  const params = new URL(url, 'http://localhost').searchParams
  const start = Number(params.get('offset'))
  const limit = Number(params.get('limit'))
  const routes = Array.from({ length: count }, (_, i) => ({
    id: String(i), title: '路由' + i, state: 'TEAM', revision: 3,
  }))
  return jsonResponse(routes.slice(start, start + limit))
}

it('依赖选择翻回首页沿用已提交的搜索词，组字回车不应用草稿', async () => {
  const calls = vi.fn(async (url: string) => publishedRoutes(url))
  vi.stubGlobal('fetch', calls)
  const view = mount(AssetPicker, { props: { kind: 'route', label: '路由', empty: '选择' } })
  await flushPromises()
  const input = view.get('input')
  await input.setValue('first')
  await buttonByText(view, '搜索').trigger('click')
  await flushPromises()
  await buttonByText(view, '下一页').trigger('click')
  await flushPromises()
  await input.setValue('draft')
  await buttonByText(view, '上一页').trigger('click')
  await flushPromises()
  expect(calls.mock.calls.at(-1)?.[0]).toContain('offset=0&live=true&term=first')
  expect(view.findAll('option')).toHaveLength(51)
  expect(view.text()).toContain('当前条件：first')
  await input.trigger('keydown', { key: 'Enter', isComposing: true })
  expect(calls).toHaveBeenCalledTimes(4)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
  expect(calls.mock.calls.at(-1)?.[0]).toContain('term=draft')
  expect(view.text()).not.toContain('尚未搜索')
  view.unmount()
})

it('发布版刚好满一页时不提供空的下一页', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => publishedRoutes(url, 50)))
  const view = mount(AssetPicker, { props: { kind: 'route', label: '路由', empty: '选择' } })
  await flushPromises()
  expect(view.text()).not.toContain('下一页')
  view.unmount()
})

it('依赖翻页失败后重试原偏移和原条件，不提交搜索草稿', async () => {
  let fail = true
  const calls = vi.fn(async (url: string) => {
    if (fail && url.includes('offset=50')) {
      fail = false
      return jsonResponse({}, 503)
    }
    return publishedRoutes(url)
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(AssetPicker, { props: { kind: 'route', label: '路由', empty: '选择', modelValue: '50' } })
  await flushPromises()
  expect(view.get('option[value="50"]').attributes('disabled')).toBeDefined()
  await buttonByText(view, '下一页').trigger('click')
  await flushPromises()
  await view.get('input').setValue('草稿')
  await buttonByText(view, '重试本页').trigger('click')
  await flushPromises()
  expect(calls.mock.calls[2][0]).toBe(calls.mock.calls[1][0])
  expect(view.get('option[value="50"]').text()).toContain('路由50')
  expect(view.emitted('update:modelValue')).toBeUndefined()
  view.unmount()
})

it('依赖选择按生效版本跨页搜索，搜索时重置偏移', async () => {
  const calls = vi.fn(async (url: string) => publishedRoutes(url))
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
      return jsonResponse([
        { label: 'alpha', calls: 4, failures: 1, elapsed: 800 },
        { label: 'beta', calls: 5, failures: 3, elapsed: 500 },
        { label: 'idle', calls: 0, failures: 0, elapsed: 0 },
      ])
    return jsonResponse([])
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(Readiness, { global })
  await flushPromises()
  const checks = () => view.findAll('.check-row')
  expect(checks()).toHaveLength(7)
  const agent = checks().find(row => row.get('strong').text() === '智能体')!
  expect(agent.get('.check-state').text()).toBe('未确认')
  expect(agent.get('.check-info').text()).not.toBe('')
  expect(agent.find('.problem').exists()).toBe(false)
  const flagged = checks().filter(row => row.find('.check-state.warning').exists())
  expect(view.get('progress').attributes('value')).toBe(String(7 - flagged.length))
  await view.get('.check-filter input').setValue(true)
  expect(checks().map(row => row.text())).toEqual(flagged.map(row => row.text()))
  expect(view.text()).toContain('接近上限')
  expect(view.text()).toContain('75.0%')
  const [alarm, normal, idle] = view.findAll('#models tbody tr')
  expect(alarm.get('b').text()).toBe('beta')
  expect(alarm.get('.check-state').text()).toBe('告警')
  expect(alarm.get('a').attributes('aria-label')).toBe('排查失败 · beta')
  expect(alarm.get('[data-label="平均耗时"]').text()).toBe('100 ms')
  expect(normal.find('.check-state').exists()).toBe(false)
  expect(normal.get('[data-label="成功率"]').text()).toBe('75.0%')
  expect(idle.find('a').exists()).toBe(false)
  expect(idle.findAll('td').map(cell => cell.text())).toEqual(['0', '0', '—', '—', '暂无调用'])
  expect(calls.mock.calls.some(([url]) => url.includes('/probe'))).toBe(false)
  view.unmount()
})

it('未命中可提交，失败后沿用同一幂等键，不提交原始检索片段', async () => {
  const calls = vi
    .fn()
    .mockRejectedValueOnce(new TypeError('network'))
    .mockResolvedValueOnce(jsonResponse({ id: 'f', input: { idempotencyKey: 'other' } }))
    .mockImplementationOnce(async (_url, init) => jsonResponse({ id: 'f', input: JSON.parse(init.body) }))
  vi.stubGlobal('fetch', calls)
  const view = mount(RetrievalFeedback, { global, props: { question: '原始问题', documents: [] } })
  expect(calls).not.toHaveBeenCalled()
  const form = view.get('form')
  await form.trigger('submit')
  await flushPromises()
  expect(view.get('[role=alert]').text()).toContain('原内容重试')
  await form.trigger('submit')
  await flushPromises()
  expect(view.get('[role=alert]').text()).toContain('未收到匹配的反馈回执')
  await form.trigger('submit')
  await flushPromises()
  const payload = JSON.parse(calls.mock.calls[0][1].body)
  expect(JSON.parse(calls.mock.calls[2][1].body)).toEqual(payload)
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

it('部门限额变更区分本人撤回与他人复核，取消确认不写入', async () => {
  const request = {
    id: 'one',
    author: 'alice',
    department: 'sales',
    limit: 50,
    expected: 10,
    expires: Date.now() + 1000,
  }
  const calls = vi.fn(async (url: string, init: RequestInit) => {
    if (init.method === 'POST') return jsonResponse({})
    if (url.endsWith('/pending'))
      return jsonResponse([
        { mine: true, request },
        { mine: false, request: { ...request, id: 'two', department: 'ops' } },
      ])
    return jsonResponse({ department: 'sales', used: 1, limit: 10, admin: true })
  })
  vi.stubGlobal('fetch', calls)
  vi.stubGlobal('confirm', vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true))
  const view = mount(DepartmentBudget)
  await flushPromises()
  expect(view.findAll('button').filter((v) => v.text() === '批准')).toHaveLength(1)
  expect(view.text()).toContain('该部门已有待复核申请')
  await buttonByText(view, '我申请的').trigger('click')
  expect(view.findAll('button').some((b) => b.text() === '批准')).toBe(false)
  await buttonByText(view, '撤回').trigger('click')
  await buttonByText(view, '待我复核').trigger('click')
  expect(view.findAll('button').some((b) => b.text() === '撤回')).toBe(false)
  expect(calls.mock.calls.some(([, init]) => init.method === 'POST')).toBe(false)
  await buttonByText(view, '批准').trigger('click')
  await flushPromises()
  expect(calls.mock.calls.filter(([, init]) => init.method === 'POST').map(([url]) => url)).toEqual([
    '/chat/workspace/departments/two/APPROVE',
  ])
  view.unmount()
})
it('模型失败率与失败次数均达到阈值才告警', () => {
  expect(inAlarm({ label: 'demo', calls: 2, failures: 2 })).toBe(false)
  expect(inAlarm({ label: 'demo', calls: 16, failures: 3 })).toBe(false)
  expect(inAlarm({ label: 'demo', calls: 15, failures: 3 })).toBe(true)
})
it('普通成员可查看个人配额，未授权时不读取租户报表和明细', async () => {
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'member'
  const calls = vi.fn(async (_url: string) => jsonResponse({}))
  vi.stubGlobal('fetch', calls)
  const view = mount(Governance, { global })
  await flushPromises()
  expect(view.text()).toContain('usage.read')
  expect(view.text()).toContain('每日请求配额')
  expect(calls.mock.calls.some(([url]) => /summary|events|traces/.test(url))).toBe(false)
  view.unmount()
})
it('切换分组拒收旧响应，刷新失败清空旧数据，重试可显示空窗口', async () => {
  let release!: (res: Response) => void
  const pending = new Promise<Response>((resolve) => {
    release = resolve
  })
  const row = {
    label: 'demo',
    calls: 4,
    failures: 0,
    elapsed: 120,
    measured: 0,
    priced: 0,
    tokens: 0,
    usd: 0,
  }
  const summary = vi
    .fn()
    .mockResolvedValueOnce(jsonResponse([row]))
    .mockReturnValueOnce(pending)
    .mockResolvedValueOnce(jsonResponse([{ ...row, label: 'new-app' }]))
    .mockResolvedValueOnce(jsonResponse({}, 503))
    .mockResolvedValueOnce(jsonResponse([]))
  vi.stubGlobal('fetch', (url: string) =>
    String(url).includes('/audience?')
      ? Promise.resolve(jsonResponse({ active: 5, previous: 4, returning: 3, firstSeen: 2, calls: 10 }))
      : summary(),
  )
  const view = mount(OperationsReport)
  await flushPromises()
  await buttonByText(view, '按模型').trigger('click')
  await buttonByText(view, '按应用').trigger('click')
  await flushPromises()
  release(jsonResponse([{ ...row, label: 'old-model' }]))
  await flushPromises()
  expect(view.text()).toContain('75.0%')
  expect(view.get('.bar').text()).toContain('new-app')
  await buttonByText(view, '刷新报表').trigger('click')
  await flushPromises()
  expect(view.find('.bar').exists()).toBe(false)
  expect(view.find('.problem').exists()).toBe(true)
  await buttonByText(view, '刷新报表').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('尚无模型调用')
  view.unmount()
})
it('成员角色冲突后保留增删与他人新授权，仅在重读确认后按新版本提交', async () => {
  let version = 3
  const writes: { version: string | null; roles: string[] }[] = []
  vi.stubGlobal(
    'confirm',
    vi.fn(() => true),
  )
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init: RequestInit) => {
      if (url === '/auth/me')
        return jsonResponse({ username: 'admin', tenant: 'demo', scopes: ['role-admin'] })
      if (url.startsWith('/auth/admin/users?'))
        return jsonResponse([{ username: 'alice', roles: ['reader'] }])
      if (url.endsWith('/users/alice'))
        return jsonResponse({ username: 'alice', version, roles: version === 3 ? ['reader'] : ['reader', 'auditor'] })
      if (url.endsWith('/effective-permissions'))
        return jsonResponse({
          effectiveScopes: ['chat'],
          sources: { chat: ['group:sales:helper', 'role:reader'] },
        })
      if (init.method === 'PUT') {
        writes.push({
          version: new Headers(init.headers).get('If-Match'),
          roles: JSON.parse(String(init.body)).roles,
        })
        version++
        return writes.length === 1
          ? jsonResponse({}, 409)
          : jsonResponse({ username: 'alice', version, roles: ['reviewer', 'auditor'] })
      }
      return jsonResponse([{ name: 'reader' }, { name: 'reviewer' }, { name: 'auditor' }])
    }),
  )
  const view = await mountRoutePage(Access)
  await flushPromises()
  await buttonByText(view, '成员').trigger('click')
  await flushPromises()
  await view.get('[aria-label=选择目录记录]').setValue('alice')
  await flushPromises()
  expect(view.text()).toContain('用户组 sales · 角色 helper')
  expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
  await view.get('input[value=reader]').setValue(false)
  expect(view.text()).toContain('仍有其他授权来源')
  expect(view.text()).toContain('拟移除 · 个人角色 · reader')
  await view.get('input[value=reviewer]').setValue(true)
  await buttonByText(view, '确认更新').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('草稿已保留')
  expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
  await buttonByText(view, '重读详情').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('服务端新增 auditor')
  expect(writes).toHaveLength(1)
  await buttonByText(view, '确认更新').trigger('click')
  await flushPromises()
  expect(writes).toEqual([
    { version: '"3"', roles: ['reviewer'] },
    { version: '"4"', roles: ['auditor', 'reviewer'] },
  ])
  expect(view.text()).toContain('alice 已更新')
  view.unmount()
})
it('缺少审批权限时不查询待办、已办或管理目录，仍能看本人申请', async () => {
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'test'
  useAuthStore().user = { username: 'member', tenant: 'demo', scopes: ['chat'] }
  const fetch = vi.fn(async (_url: string) => jsonResponse([]))
  vi.stubGlobal('fetch', fetch)
  const inbox = await mountRoutePage(WorkflowDeskView, { props: { moduleId: 'workflow', inboxOnly: true } })
  const history = mount(History, { global })
  const access = await mountRoutePage(Access)
  await flushPromises()
  expect(inbox.text()).toContain('联系组织管理员')
  expect(access.text()).not.toContain('平台本地账号目录')
  expect(buttonByText(history, '我已审批').attributes('disabled')).toBeDefined()
  expect(fetch.mock.calls.map(([url]) => url)).toEqual(['/workflow/history?handled=false&offset=0&limit=11'])
  for (const view of [inbox, history, access]) view.unmount()
})
it('审批深链失效时不自动切换到其他待办，刷新失败移除过期操作', async () => {
  const tasks = [
    { taskId: 'A', summary: '申请一' },
    { taskId: 'B', assignee: 'alice', summary: '申请二' },
  ]
  vi.stubGlobal(
    'fetch',
    vi
      .fn()
      .mockResolvedValueOnce(jsonResponse(tasks))
      .mockResolvedValueOnce(jsonResponse(tasks))
      .mockResolvedValueOnce(jsonResponse(tasks))
      .mockResolvedValueOnce(jsonResponse({}, 503)),
  )
  const view = await mountRoutePage(WorkflowDeskView, {
    path: '/work/approvals?id=gone',
    props: { moduleId: 'workflow', inboxOnly: true },
  })
  await flushPromises()
  expect(view.text()).toContain('已不在待办列表')
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  await buttonByText(view, '刷新待办').trigger('click')
  await flushPromises()
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  await view.vm.$router.push('/work/approvals?id=B')
  await flushPromises()
  expect(view.get('.wf__detail-card').text()).toContain('申请二')
  await buttonByText(view, '刷新待办').trigger('click')
  await flushPromises()
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  expect(view.find('[role=alert]').exists()).toBe(true)
  view.unmount()
})
it('结果按完整数据排序和筛选，末页缩短后回退，跳页不接受越界值', async () => {
  const rows = Array.from({ length: 63 }, (_, i) => ({ 编号: 63 - i }))
  const view = mount(ResultTable, { props: { rows } })
  expect(view.findAll('tbody tr')).toHaveLength(10)
  const jump = async (n: number) => {
    await view.get('input[type=number]').setValue(n)
    await buttonByText(view, '跳转').trigger('click')
  }
  await jump(8)
  expect(view.get('td.rt__td').text()).toBe('63')
  await jump(7)
  expect(view.findAll('tbody tr')).toHaveLength(3)
  await view.get('th button').trigger('click')
  expect(view.get('td.rt__td').text()).toBe('1')
  await jump(7)
  await view.setProps({ rows: rows.slice(0, 12) })
  expect(view.findAll('tbody tr')).toHaveLength(2)
  await view.get('input[type=search]').setValue('52')
  expect(view.get('td.rt__td').text()).toBe('52')
  expect(view.find('nav').exists()).toBe(false)
  view.unmount()
})
it('通知只标记当前页，未读末页清空后回到上一页', async () => {
  const tasks = Array.from({ length: 13 }, (_, i) => ({
    status: 'FAILED',
    taskId: 't' + i,
    kind: 'analysis',
  }))
  const writes: string[][] = []
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, options: RequestInit) => {
      if (url === '/async/tasks') return jsonResponse(tasks)
      if (url.endsWith('mark=true')) {
        const ids = JSON.parse(String(options.body))
        writes.push(ids)
        return jsonResponse(ids)
      }
      return jsonResponse([])
    }),
  )
  const view = mount(Notifications, { global })
  await flushPromises()
  await view.get('input[type=checkbox]').setValue(true)
  await buttonByText(view, '下一页').trigger('click')
  expect(view.findAll('article')).toHaveLength(3)
  await buttonByText(view, '本页全部已读').trigger('click')
  await flushPromises()
  expect(writes).toEqual([['task:t10:FAILED', 'task:t11:FAILED', 'task:t12:FAILED']])
  expect(view.findAll('article')).toHaveLength(10)
  view.unmount()
})
it('未办结流程只显示发起信息和等待状态，不展示未确认的审批意见', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) =>
    url.includes('/history/')
      ? jsonResponse({ id: 'W-8', started: '2026-12-10T10:00:00Z', outcome: 'WAITING_APPROVAL', comment: '未确认的意见' })
      : jsonResponse([]),
  ))
  const view = mount(History, { global, props: { id: 'W-8' } })
  await flushPromises()
  expect(view.get('.progress').text()).toContain('尚未办结')
  expect(view.get('.progress').findAll('time')).toHaveLength(1)
  expect(view.text()).not.toContain('未确认的意见')
  expect(view.text()).toContain('待审批')
  view.unmount()
})
it('流程详情只显示目标记录，未授权的已办链接不会发出详情请求', async () => {
  const fetch = vi.fn(async (url: string) =>
    url.includes('/history/') ? jsonResponse({ id: 'unrelated', comment: '不得展示' }) : jsonResponse([]),
  )
  vi.stubGlobal('fetch', fetch)
  const view = mount(History, { global, props: { id: 'W-2' } })
  await flushPromises()
  expect(view.text()).toContain('流程编号不匹配')
  expect(view.text()).not.toContain('不得展示')
  view.unmount()
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'member'
  useAuthStore().user = { username: 'member', tenant: 'demo', scopes: ['chat'] }
  fetch.mockClear()
  const denied = mount(History, { global, props: { id: 'W-2', reviewed: true } })
  await flushPromises()
  expect(denied.text()).toContain('无权查阅')
  expect(fetch.mock.calls.some(([path]) => path.includes('handled=true') || path.includes('/history/'))).toBe(
    false,
  )
  denied.unmount()
})

it('多笔待办先展示列表，返回后保留筛选和按任务隔离的意见', async () => {
  const tasks = [
    { taskId: 'A', summary: '订单甲' },
    { taskId: 'B', summary: '订单乙', assignee: 'alice' },
  ]
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse(tasks)))
  const view = await mountRoutePage(WorkflowDeskView, { props: { moduleId: 'workflow', inboxOnly: true } })
  await flushPromises()
  expect(view.find('textarea').exists()).toBe(false)
  await view.get('[aria-label="搜索待办"]').setValue('订单')
  await view.get('[aria-label="核对任务 A"]').trigger('click')
  await view.get('textarea').setValue('甲的意见')
  await buttonByText(view, '← 返回待办列表').trigger('click')
  expect((view.get('[aria-label="搜索待办"]').element as HTMLInputElement).value).toBe('订单')
  await view.get('[aria-label="核对任务 B"]').trigger('click')
  expect((view.get('textarea').element as HTMLTextAreaElement).value).toBe('')
  await buttonByText(view, '← 返回待办列表').trigger('click')
  await view.get('[aria-label="核对任务 A"]').trigger('click')
  expect((view.get('textarea').element as HTMLTextAreaElement).value).toBe('甲的意见')
  await buttonByText(view, '← 返回待办列表').trigger('click')
  const draft = view.findAll('label').find(label => label.text().includes('仅看有草稿'))!
  await draft.get('input').setValue(true)
  expect(view.find('[aria-label="核对任务 B"]').exists()).toBe(false)
  await view.get('[aria-label="核对任务 A"]').trigger('click')
  await view.get('textarea').setValue('')
  expect(view.find('textarea').exists()).toBe(true)
  await buttonByText(view, '← 返回待办列表').trigger('click')
  await flushPromises()
  expect(view.find('[aria-label="核对任务 B"]').exists()).toBe(true)
  expect(view.text()).not.toContain('仅看有草稿')
  view.unmount()
})

it('运营概览不预读事件和配额，切换审计排除模型和 GET 记录', async () => {
  const calls = vi.fn(async (url: string) =>
    jsonResponse(
      url.includes('/events?')
        ? ['GET', 'MODEL', 'PUT'].map((operation) => ({ operation, at: 1, status: 200 }))
        : [],
    ),
  )
  vi.stubGlobal('fetch', calls)
  const view = mount(Governance, { global })
  await flushPromises()
  expect(calls.mock.calls.some(([url]) => /events|quota|departments/.test(url))).toBe(false)
  await buttonByText(view, '操作审计').trigger('click')
  await flushPromises()
  expect(view.findAll('tbody tr')).toHaveLength(1)
  expect(view.get('tbody').text()).toContain('PUT')
  await buttonByText(view, '调用记录').trigger('click')
  await flushPromises()
  expect(view.findAll('tbody tr')).toHaveLength(3)
  view.unmount()
})

it('按字段筛选，跨页选择，隐藏列后清除不可见的筛选条件', async () => {
  const rows = Array.from({ length: 25 }, (_, i) => ({ 编号: i, 归属: i < 2 ? '甲' : '乙' }))
  const view = mount(ResultTable, { props: { rows } })
  await view.get('[aria-label="每页条数"]').setValue('20')
  expect(view.findAll('tbody tr')).toHaveLength(20)
  await view.get('[aria-label="选择本页"]').setValue(true)
  await buttonByText(view, '下一页').trigger('click')
  expect(view.findAll('tbody tr')).toHaveLength(5)
  expect(view.text()).toContain('导出已选 20 条')
  await view.get('[aria-label="筛选字段"]').setValue('归属')
  await view.get('input[type=search]').setValue('甲')
  expect(view.findAll('tbody tr')).toHaveLength(2)
  await view.get('details input').setValue(false)
  await view.get('input[type=search]').setValue('')
  expect(view.findAll('tbody tr')).toHaveLength(20)
  expect(view.find('tbody').text()).not.toContain('甲')
  view.unmount()
})

import DraftSegments from './DraftSegments.vue'
import FolderTree from './FolderTree.vue'
it('目录子路径筛选支持跨目录移动，根目录外文档不误选', async () => {
  const asset: Asset = {
    id: 'L',
    title: '集合',
    kind: 'library',
    mine: true,
    state: 'DRAFT',
    revision: 1,
    createdAt: 1,
    config: { documents: ['a', 'b'], locations: { a: { folder: '财务/采购', tags: '待查' } } },
  }
  const view = mount(FolderTree, { props: { asset, busy: false } })
  await view.get('[aria-label="集合目录"]').setValue('财务')
  expect(view.findAll('input[type=checkbox]')).toHaveLength(1)
  await view.get('input[type=checkbox]').setValue(true)
  await view.get('[placeholder^=目标]').setValue('售后/核对')
  await buttonByText(view, '保存目录草稿').trigger('click')
  expect(view.emitted('move')?.[0]).toEqual([['a'], '售后/核对', ''])
  view.unmount()
})
it('分段编辑保留相邻内容，应用前不写入正文', async () => {
  const view = mount(DraftSegments, { props: { modelValue: '前'.repeat(500) + '后段' } })
  await buttonByText(view, '重新切分正文').trigger('click')
  await view.get('textarea').setValue('已修订')
  expect(view.emitted('update:modelValue')).toBeUndefined()
  await buttonByText(view, '应用到正文').trigger('click')
  expect(view.emitted('update:modelValue')?.[0]).toEqual(['已修订\n\n后段'])
  view.unmount()
})
it('列表命名视图恢复字段筛选和结果', async () => {
  const view = mount(ResultTable, {
    props: {
      rows: [
        { 名称: '订单', 分类: '已解决' },
        { 名称: '使用', 分类: '需跟进' },
      ],
    },
  })
  await view.get('[aria-label="筛选字段"]').setValue('分类')
  await view.get('input[type=search]').setValue('需跟进')
  await view.get('[aria-label="视图名称"]').setValue('我的跟进')
  await buttonByText(view, '保存视图').trigger('click')
  await buttonByText(view, '清除筛选').trigger('click')
  expect(view.findAll('tbody tr')).toHaveLength(2)
  await buttonByText(view, '我的跟进').trigger('click')
  expect(view.findAll('tbody tr')).toHaveLength(1)
  expect(view.get('tbody').text()).toContain('使用')
  view.unmount()
})

import BatchIngest from './BatchIngest.vue'
it('批量入库回执不全时保留提交身份，重试跳过已受理文件', async () => {
  vi.stubGlobal('confirm', () => true)
  const attempts: { id: string; key: string | null }[] = []
  vi.stubGlobal('fetch', async (_: unknown, init: RequestInit) => {
    const form = init.body as FormData
    const id = String(form.get('documentId'))
    attempts.push({ id, key: new Headers(init.headers).get('Idempotency-Key') })
    return jsonResponse(
      attempts.length === 2
        ? {}
        : { jobId: 'job-' + id, documentId: id, documentVersion: 1, status: 'RECEIVED' },
    )
  })
  const view = mount(BatchIngest, { props: { allowed: true } })
  const input = view.get('input[type=file]')
  Object.defineProperty(input.element, 'files', {
    value: [new File(['a'], 'one.txt'), new File(['b'], 'two.txt')],
  })
  await input.trigger('change')
  await buttonByText(view, '提交剩余文件').trigger('click')
  await flushPromises()
  expect(view.emitted('accepted')).toHaveLength(1)
  await buttonByText(view, '提交剩余文件').trigger('click')
  await flushPromises()
  expect(attempts).toHaveLength(3)
  expect(attempts[1].key).toBeTruthy()
  expect(attempts[1]).toEqual(attempts[2])
  expect(view.emitted('accepted')).toHaveLength(2)
  view.unmount()
})
it('模型追踪只为带合法回执的推理提供跨工作台链接', async () => {
  const id = '00000000-0000-4000-8000-000000000001'
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) =>
      jsonResponse(
        url.includes('/traces/')
          ? [
              { at: Date.now(), inferenceRequest: id, nexusProject: 7, deployment: 'mock-chat', revision: 2 },
              { at: Date.now(), inferenceRequest: 'bad&token=x', nexusProject: 7 },
            ]
          : [],
      ),
    ),
  )
  const view = mount(Governance, { global })
  await buttonByText(view, '调用记录').trigger('click')
  await flushPromises()
  await view.get('[aria-label="调用标识"]').setValue(id)
  await view.get('form').trigger('submit')
  await flushPromises()
  const links = view.findAll('a[target="_blank"]')
  expect(links).toHaveLength(1)
  expect(links[0].attributes('href')).toContain('/#/usage?project=7&trace=' + id)
  expect(links[0].attributes('rel')).toBe('noopener noreferrer')
  view.unmount()
})

it.each([
  [
    '用户组',
    'groups',
    'groups/sales',
    { name: 'sales', roles: [], description: '运营' },
    { roles: ['reader'], description: '运营' },
  ],
  ['租户', 'tenants', 'tenants/sales/roles', { tenant: 'sales', baseRoles: [] }, { roles: ['reader'] }],
  ['成员', 'users', 'users/sales/groups', { username: 'sales', groups: [] }, { groups: ['reader'] }],
  [
    '角色',
    'roles',
    'roles/sales',
    { name: 'sales', scopes: [], description: '运营' },
    { scopes: ['chat'], description: '运营' },
  ],
] as const)(
  '%s 只提交所选字段和记录版本，取消与拒绝均不清空草稿',
  async (title, type, path, record, body) => {
    const writes: unknown[] = []
    vi.stubGlobal('confirm', vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true))
    const root = '/auth/admin/'
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string, init: RequestInit) => {
        if (url === '/auth/me')
          return jsonResponse({ username: 'admin', tenant: 'demo', scopes: ['role-admin'] })
        if (init.method === 'PUT') {
          writes.push([url, new Headers(init.headers).get('If-Match'), JSON.parse(String(init.body))])
          return jsonResponse({ error: 'last_admin' }, 409)
        }
        if (url.split('?')[0] === root + type) return jsonResponse([record])
        if (url === root + type + '/sales') return jsonResponse({ ...record, version: 8 })
        if (url.endsWith('/effective-permissions')) return jsonResponse({ effectiveScopes: [], sources: {} })
        return jsonResponse([{ name: 'reader' }])
      }),
    )
    const view = await mountRoutePage(Access)
    await flushPromises()
    await buttonByText(view, title).trigger('click')
    await flushPromises()
    if (type === 'users') await buttonByText(view, '所属用户组').trigger('click')
    await view.get('[aria-label=选择目录记录]').setValue('sales')
    await flushPromises()
    await view
      .get(type === 'roles' ? 'fieldset input[value=chat]' : 'fieldset input[value=reader]')
      .setValue(true)
    await buttonByText(view, '确认更新').trigger('click')
    await flushPromises()
    expect(writes).toHaveLength(0)
    await buttonByText(view, '确认更新').trigger('click')
    await flushPromises()
    expect(writes).toEqual([[root + path, '"8"', body]])
    expect(view.text()).toContain('至少一名启用的管理员')
    expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
    view.unmount()
  },
)

it('角色矩阵只显示差异，单个角色提示补选，并能恢复全量对比', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url === '/auth/me') return jsonResponse({ username: 'admin', tenant: 'demo', scopes: ['role-admin'] })
    return jsonResponse([
      { name: 'reader', scopes: ['chat'] },
      { name: 'reviewer', scopes: ['chat', 'approve'] },
    ])
  }))
  const view = await mountRoutePage(Access)
  await flushPromises()
  await buttonByText(view, '角色').trigger('click')
  await flushPromises()
  const panel = view.get('details')
  const boxes = panel.findAll('input[type=checkbox]')
  expect(panel.text()).toContain('对话 · chat')
  await boxes[2].setValue(true)
  expect(panel.text()).not.toContain('对话 · chat')
  expect(panel.text()).toContain('流程审批 · approve')
  await boxes[0].setValue(true)
  expect(panel.text()).toContain('至少选择两个角色')
  await buttonByText(view, '比较全部角色').trigger('click')
  expect(panel.text()).toContain('流程审批 · approve')
  view.unmount()
})

it.each(['服务失败', '返回其他通知'])('已读查询%s时保留通知，刷新后恢复操作', async (failure) => {
  let recovered = false
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url === '/async/tasks') return jsonResponse([{ taskId: 'j1', status: 'FAILED', kind: 'analysis' }])
    if (url.endsWith('/read') && !recovered)
      return failure === '服务失败' ? jsonResponse({}, 503) : jsonResponse(['other'])
    return jsonResponse([])
  }))
  const view = mount(Notifications, { global })
  await flushPromises()
  expect(view.get('article').text()).toContain('已读状态未知')
  expect(view.get('article').text()).toContain('数据分析')
  expect(view.find('article button').exists()).toBe(false)
  expect(view.get('input[type=checkbox]').attributes('disabled')).toBeDefined()
  expect(view.get('.batch').attributes('disabled')).toBeDefined()
  expect(view.text()).not.toContain('本页未读')
  recovered = true
  await buttonByText(view, '刷新').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('本页未读 1 条')
  expect(view.get('.batch').attributes('disabled')).toBeUndefined()
  view.unmount()
})

it('批量已读回执不完整时暂停未读筛选，刷新以服务端为准', async () => {
  let partial = true
  vi.stubGlobal('fetch', vi.fn(async (url: string, options: RequestInit) => {
    if (url === '/async/tasks')
      return jsonResponse(['j1', 'j2'].map(taskId => ({ taskId, status: 'FAILED', kind: 'analysis' })))
    if (url.endsWith('mark=true')) {
      const ids = JSON.parse(String(options.body))
      return jsonResponse(partial ? ids.slice(0, 1) : ids)
    }
    return jsonResponse([])
  }))
  const view = mount(Notifications, { global })
  await flushPromises()
  const checkbox = view.get<HTMLInputElement>('input[type=checkbox]')
  await checkbox.setValue(true)
  async function click(label: string) {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await click('本页全部已读')
  expect(view.text()).toContain('无法确认本次已读标记')
  expect(checkbox.element.checked).toBe(false)
  expect(checkbox.element.disabled).toBe(true)
  expect(view.findAll('article')).toHaveLength(2)
  partial = false
  await click('刷新')
  expect(checkbox.element.checked).toBe(true)
  expect(view.text()).not.toContain('无法确认')
  await click('本页全部已读')
  expect(view.findAll('article')).toHaveLength(0)
  await click('刷新')
  expect(view.findAll('article')).toHaveLength(2)
  view.unmount()
})

it('全部来源失败时不显示零条未读，刷新后区分部分可用与真正空列表', async () => {
  let state = 'failed'
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (state === 'failed' || (state === 'partial' && url === '/workflow/tasks'))
      return jsonResponse({}, 503)
    if (url.endsWith('/quota'))
      return jsonResponse({ user: 'alice', userUsed: 0, userLimit: 0, tenantUsed: 0, tenantLimit: 0, admin: false })
    if (url.endsWith('/departments'))
      return jsonResponse({ department: '', used: 0, limit: 0, admin: false })
    return jsonResponse([])
  }))
  const view = mount(Notifications, { global })
  await flushPromises()
  expect(view.get('[role=alert]').text()).toContain('通知来源暂不可用')
  expect(view.find('.count').exists()).toBe(false)
  expect(view.find('.empty').exists()).toBe(false)
  expect(view.text()).not.toContain('已读状态暂不可用')
  expect(view.get('input[type=checkbox]').attributes('disabled')).toBeDefined()
  await view.get('input[type=search]').setValue('退款')
  state = 'partial'
  await buttonByText(view, '刷新').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('1 个来源不可用，仅统计已加载项')
  expect(view.get('.empty').text()).toContain('已加载的来源')
  expect(view.get<HTMLInputElement>('input[type=search]').element.value).toBe('退款')
  state = 'empty'
  await buttonByText(view, '刷新').trigger('click')
  await flushPromises()
  expect(view.text()).not.toContain('来源不可用')
  expect(view.get('.empty').text()).toContain('更换关键词')
  await buttonByText(view, '清除筛选').trigger('click')
  expect(view.get('.empty').text()).toContain('当前分类暂无通知')
  view.unmount()
})

it('模型失败第二批读取异常时保留时间范围，重试相同批次后可返回', async () => {
  const queries: string[] = []
  let failed = false
  const event = { at: Date.now(), operation: 'MODEL', status: 503, model: 'chat-a' }
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (!url.includes('/events?')) return jsonResponse([])
    queries.push(url)
    const params = new URL(url, 'http://localhost').searchParams
    if (params.get('days') !== '7') return jsonResponse([])
    if (params.get('offset') === '0') return jsonResponse(Array(500).fill(event))
    if (failed) return jsonResponse([event])
    failed = true
    return jsonResponse({}, 503)
  }))
  const view = mount(Governance, { global })
  async function click(label: string) {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await click('调用记录')
  await click('模型失败')
  await view.get('.log-range select').setValue('7')
  await flushPromises()
  await click('下一批')
  expect(view.get('.log-error').text()).toContain('第 2 批读取失败')
  expect(view.find('tbody').exists()).toBe(false)
  const target = queries.at(-1)
  expect(target).toContain('offset=500&failures=true&days=7')
  await click('重试本批')
  expect(queries.at(-1)).toBe(target)
  expect(view.findAll('tbody tr')).toHaveLength(1)
  await click('上一批')
  expect(queries.at(-1)).toContain('offset=0&failures=true&days=7')
  view.unmount()
})

it('审计抽屉翻条时清空旧版本与发布影响，迟到响应不能串到下一条', async () => {
  const ids = ['11111111', '22222222'].map(prefix => prefix + '-1111-1111-1111-111111111111')
  const delayed = deferred<Response>()
  let pending = false
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.includes('/events?')) return jsonResponse(ids.map(id => ({
      at: Date.now(), operation: 'PUT', resource: 'workspace/assets/' + id, status: 200, trace: id,
    })))
    const name = url.includes(ids[0]) ? 'Alpha' : 'Beta'
    if (url.endsWith('/history')) {
      if (pending) return delayed.promise
      return jsonResponse([3, 2, 1].map(revision => ({
        revision, title: name + revision, state: 'TEAM', createdAt: Date.now(), config: {},
      })))
    }
    if (url.endsWith('/references'))
      return jsonResponse([{ kind: 'app', title: name + '-app', revision: 1, config: {} }])
    return jsonResponse([])
  }))
  const view = mount(Governance, { global })
  async function click(label: string) {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await click('操作审计')
  await view.get('[aria-label="查看第 1 条详情"]').trigger('click')
  await click('核对配置版本与影响')
  await view.get('[aria-label="审计版本对比"]').setValue('1')
  await click('检查发布影响')
  expect(view.get('dialog').text()).toContain('Alpha-app')
  await click('下一条')
  expect(view.get('dialog').text()).not.toContain('Alpha')
  expect(view.find('[aria-label="审计版本对比"]').exists()).toBe(false)
  await click('核对配置版本与影响')
  expect(view.get('dialog').text()).toContain('新值 Beta3')
  pending = true
  await click('核对配置版本与影响')
  await click('上一条')
  delayed.resolve(jsonResponse([{ title: 'late', revision: 4, config: {} }]))
  await flushPromises()
  expect(view.get('dialog').text()).not.toContain('可见版本不足')
  await click('追踪此请求')
  expect(view.find('dialog').exists()).toBe(false)
  expect(view.get<HTMLInputElement>('[aria-label="调用标识"]').element.value).toBe(ids[0])
  view.unmount()
})

it('配额查询草稿不改变刷新目标，失败后可改查且不沿用旧上限', async () => {
  const queries: string[] = []
  const writes: unknown[] = []
  vi.stubGlobal('confirm', vi.fn(() => true))
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (init.method === 'PUT') {
      writes.push(JSON.parse(String(init.body)))
      return jsonResponse({})
    }
    if (!url.includes('/quota?')) return jsonResponse([])
    const user = new URL(url, 'http://localhost').searchParams.get('user') || 'alice'
    queries.push(user)
    if (user === 'bad') return jsonResponse({}, 503)
    return jsonResponse({ user, admin: true, userLimit: 15, tenantLimit: 60, userUsed: 1, tenantUsed: 5 })
  })
  const view = mount(Governance, { global })
  await buttonByText(view, '配额管理').trigger('click')
  await flushPromises()
  const input = () => view.get('#quota input[type=number]')
  const query = () => view.get('#quota input[maxlength]')
  await input().setValue('22')
  await query().setValue('bad')
  expect(buttonByText(view, '修改 alice 配额').attributes('disabled')).toBeDefined()
  await buttonByText(view, '刷新配额').trigger('click')
  await flushPromises()
  expect(queries).toEqual(['alice', 'alice'])
  await view.get('#quota form').trigger('submit')
  await flushPromises()
  expect(view.get('#quota').text()).toContain('bad的配额读取失败')
  await query().setValue('bob')
  await view.get('#quota form').trigger('submit')
  await flushPromises()
  expect((input().element as HTMLInputElement).value).toBe('')
  for (const value of ['15', '-1', '2.5', '100000001']) {
    await input().setValue(value)
    expect(buttonByText(view, '修改 bob 配额').attributes('disabled')).toBeDefined()
  }
  await input().setValue('0')
  await buttonByText(view, '修改 bob 配额').trigger('click')
  await flushPromises()
  expect(writes).toEqual([{ user: 'bob', limit: 0, expected: 15 }])
  view.unmount()
})

it('目录筛选提示隐藏选择，可一次清空，失去入库权限后只读', async () => {
  const asset: Asset = {
    id: 'L', title: '集合', kind: 'library', mine: true, state: 'DRAFT',
    revision: 1, createdAt: 1, config: { documents: ['docA', 'docB'] },
  }
  const view = mount(FolderTree, { props: { asset, busy: false } })
  await view.get('input[type=checkbox]').setValue(true)
  await view.get('[aria-label="筛选集合目录"]').setValue('docB')
  expect(view.text()).toContain('1 份在筛选范围外')
  await buttonByText(view, '清空选择').trigger('click')
  expect(buttonByText(view, '保存目录草稿').attributes('disabled')).toBeDefined()
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'member'
  await flushPromises()
  expect(view.text()).toContain('docB')
  expect(view.text()).not.toContain('保存目录草稿')
  expect(view.find('input[type=checkbox]').exists()).toBe(false)
  view.unmount()
})

it('反馈失败后聚焦重试，异步回执不抢走已转移的焦点', async () => {
  const pending = deferred<Response>()
  const calls = vi.fn().mockRejectedValueOnce(new TypeError('network')).mockReturnValueOnce(pending.promise)
  vi.stubGlobal('fetch', calls)
  const other = document.createElement('button')
  document.body.append(other)
  const view = mount(RetrievalFeedback, {
    attachTo: document.body, global, props: { question: '测试', documents: [] },
  })
  try {
    await view.get('form').trigger('submit')
    await flushPromises()
    expect(document.activeElement).toBe(view.get('button').element)
    await view.get('form').trigger('submit')
    other.focus()
    pending.resolve(jsonResponse({ id: 'ok', input: JSON.parse(calls.mock.calls[1][1].body) }))
    await flushPromises()
    expect(view.get('[role=status]').text()).toContain('反馈已记录')
    expect(document.activeElement).toBe(other)
  } finally {
    view.unmount()
    other.remove()
  }
})
