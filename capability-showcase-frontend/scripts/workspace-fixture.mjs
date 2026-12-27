// 独立浏览器上下文隔离身份、偏好、接口样本及写入记录。仅允许本机 Vite 静态资源。
import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { mkdir } from 'node:fs/promises'

// 仅开放本机端口选择，保留同源静态资源限制。可与已有的开发服务同时运行。
const port = Number(process.env.WORKSPACE_UI_PORT || 5187)
assert(Number.isInteger(port) && port >= 1024 && port <= 65535, '工作台预览端口无效')
export const origin = 'http://127.0.0.1:' + port

const { chromium, firefox, webkit } = await import(process.env.PLAYWRIGHT_MODULE_URL || 'playwright')
const engines = { chromium, firefox, webkit }
const suite = process.argv[2]
if (suite) assert(['--tasks', '--confirmations', '--copy', '--chat'].includes(suite), '未知工作台专项')
const selected = process.argv.length > 3 ? [...new Set(process.argv.slice(3))] : ['chromium']
for (const name of selected) assert(Object.hasOwn(engines, name), '未知浏览器')
if (process.env.REPORT_SHOTS) await mkdir(process.env.REPORT_SHOTS, { recursive: true })
const browsers = new Map()
after(async () => {
  for (const browser of browsers.values()) await browser.close()
})

export function scenario(name, exercise, options = {}) {
  if (suite && options.suite !== suite) return
  for (const engine of selected) {
    test(suite ? engine + ' · ' + name : name, async () => {
      if (!browsers.has(engine)) {
        const channel = engine === 'chromium' ? process.env.PLAYWRIGHT_CHANNEL || 'chrome' : undefined
        browsers.set(engine, await engines[engine].launch({ channel }))
      }
      const page = await browsers.get(engine).newPage({
        reducedMotion: 'reduce', hasTouch: options.hasTouch ?? false, serviceWorkers: 'block',
      })
      try {
        const env = await mockWorkspace(page, options)
        await exercise({ ...env, engine })
        assert.deepEqual(env.errors, [])
      } finally {
        await page.context().close()
      }
    })
  }
}

async function mockWorkspace(page, { many, browsingTasks, longAnswer, routeCount = 51, incompleteFeedback, noReleases } = {}) {
  page.setDefaultTimeout(6000)
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  const taskRows = Array.from({length: 11}, (_, i) => ({
    taskId: 'report-' + (i + 1),
    kind: 'analysis',
    status: 'FAILED',
    createdAt: '2026-12-16T09:25:00Z',
    updatedAt: '2026-12-16T09:25:10Z',
    error: '第 ' + (i + 1) + ' 次分析超时',
  }))
  const receipt = (i) => ({
    id: 'W-' + i,
    started: '2026-12-14T00:00:00Z',
    finished: '2026-12-14T00:30:00Z',
    summary: '退款申请 ' + i,
    reviewer: 'alice',
    outcome: 'granted',
    comment: '已核对凭证 ' + i,
  })
  const calls = []
  const writes = []
  const agent = {
    id: 'a1',
    kind: 'agent',
    title: '售后助手',
    revision: 3,
    mine: true,
    state: 'TEAM',
    config: { prompt: '核对政策', model: 'r1', library: 'library-1', tool: 'none' },
  }
  const application = {
    id: 'app1',
    kind: 'app',
    title: '客服工作台',
    revision: 2,
    mine: true,
    state: 'OFF',
    config: { model: 'a1' },
  }
  const liveAssets = {
    a1: agent,
    r1: { id: 'r1', kind: 'route', title: '演示路由1', revision: 2, state: 'TEAM' },
    'library-1': { id: 'library-1', kind: 'library', title: '验收集合', revision: 1, state: 'PERSONAL' },
  }
  await page.route('**/*', (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const path = url.pathname
    if (
      ['document', 'script', 'stylesheet', 'font', 'image'].includes(request.resourceType()) ||
      path === '/catalog.json'
    ) {
      return url.origin === origin ? route.continue() : route.abort()
    }
    calls.push(url)
    const reply = (json) =>
      route.fulfill({
        json,
        headers: {
          'Access-Control-Allow-Origin': '*',
          'Access-Control-Allow-Headers': '*',
          'Access-Control-Allow-Methods': 'GET, POST, PUT, OPTIONS',
        },
      })
    if (request.method() === 'OPTIONS') return reply({})
    if (path === '/memory/governance') return reply({enabled:true,generation:0,items:[]})
    if (path === '/auth/me')
      return reply({
        username: '管理员',
        tenant: '示例组织',
        scopes: ['role-admin', 'approve', 'usage.read'],
      })
    if (path === '/auth/admin/users')
      return reply([{ username: 'alice', roles: ['reader'], tenant: '示例组织', enabled: true }])
    if (path === '/auth/admin/users/alice') return reply({ username: 'alice', tenant: '示例组织', roles: ['reader'], version: 3 })
    if (path.endsWith('/effective-permissions'))
      return reply({
        effectiveScopes: ['chat', 'approve', 'voice'],
        sources: { chat: ['role:reader', 'group:sales:assistant'], approve: ['role:reader'], voice: ['direct'] },
      })
    if (path === '/auth/admin/roles') return reply([{ name: 'reader', scopes: ['chat', 'approve'] }, { name: 'reviewer', scopes: ['approve'] }])
    if (path.endsWith('/read') && url.searchParams.get('mark') === 'true')
      return reply(request.postDataJSON())
    if (many && path === '/workflow/history') {
      if (!url.searchParams.has('limit')) return reply([receipt(12)])
      const offset = Number(url.searchParams.get('offset'))
      return reply(
        Array.from({ length: 12 }, (_, i) => receipt(i + 1)).slice(
          offset,
          offset + Number(url.searchParams.get('limit')),
        ),
      )
    }
    if (many && path === '/workflow/history/W-12') return reply(receipt(12))
    if (many && path === '/workflow/tasks')
      return reply(
        Array.from({ length: 13 }, (_, i) => ({
          taskId: 'T-' + (i + 1),
          name: '申请审批 ' + (i + 1),
          summary: '核对申请 ' + (i + 1),
          instanceId: 'W-' + (i + 1),
        })),
      )
    if (path === '/workflow/tasks')
      return reply([
        { taskId: 'T-1', name: '退款审批', summary: '核对订单退款', priority: 'P0', instanceId: 'W-1' },
        {
          taskId: 'T-2',
          name: '退款审批',
          summary: '已退货，请检查入库记录',
          assignee: 'alice',
          priority: 'P1',
        },
      ])
    if (path.startsWith('/auth/')) return route.fulfill({ status: 401, json: {} })
    if (path.endsWith('/audience'))
      return reply({ active: 18, previous: 16, returning: 12, firstSeen: 4, calls: 647 })
    if (path.includes('/compare/route/'))
      return reply({
        answer: { model: path.split('/').at(-1), elapsed: 320, input: 14, output: 70, reply: '模拟回答' },
        usd: null,
      })
    if (path.endsWith('/workspace/plugins') && request.method() === 'GET')
      return reply([
        { id: 'search', name: '知识检索', enabled: true, available: true, description: '查找团队文档' },
        { id: 'mcp', name: '工具连接', enabled: false, available: false, description: '外部工具' },
      ])
    if (path.endsWith('/catalog')) return reply({ admin: true, models: ['demo'], rag: true, mcp: false })
    if (request.method() === 'PUT' && path.includes('/workspace/assets/')) {
      const data = request.postDataJSON()
      writes.push(data)
      const saved = { ...data, id: path.split('/').at(-1), revision: data.expected + 1, mine: true }
      if (data.state === 'PERSONAL') liveAssets[saved.id] = saved
      return reply(saved)
    }
    if (path.endsWith('/assets/app1')) return route.fulfill({ status: 404, json: {} })
    if (path.includes('/workspace/assets/') && liveAssets[path.split('/').at(-1)])
      return reply(liveAssets[path.split('/').at(-1)])
    if (path.endsWith('/run/a1'))
      return reply({
        reply: longAnswer ? '请核对订单号及提交时间，确认退款凭据。'.repeat(160) : '请核对订单号',
        trace: 'test',
        elapsed: 32,
        sources: [
          { document: 'doc-1', title: '退款说明', segment: '3', version: '2', excerpt: '核对订单号后再申请' },
        ],
      })
    if (path.endsWith('/test/a1')) return reply({ reply: '已核对政策', model: 'demo', elapsed: 25 })
    if (path.endsWith('/assets')) {
      const kind = url.searchParams.get('kind')
      if (noReleases && url.searchParams.get('live') === 'true') return reply([])
      if (kind === 'agent')
        return reply([
          url.searchParams.get('live') === 'true' ? agent : { ...agent, state: 'DRAFT', revision: 4 },
        ])
      if (kind === 'app') return reply([application])
      if (kind === 'library')
        return reply([
          {
            id: 'library-1',
            title: '验收集合',
            state: 'TEAM',
            mine: true,
            revision: 1,
            kind,
            config: { documents: ['doc-1'] },
          },
        ])
      const offset = Number(url.searchParams.get('offset'))
      return reply(
        kind === 'route'
          ? Array.from({ length: Math.min(Number(url.searchParams.get('limit') || 50), Math.max(0, routeCount - offset)) }, (_, i) => ({
              id: 'r' + (offset + i),
              revision: 2,
              title: '演示路由' + (offset + i),
              state: 'TEAM',
              kind,
              config: {},
            }))
          : [],
      )
    }
    if (path === '/rag/query') return reply({ hits: [] })
    if (path.endsWith('/feedback') && request.method() === 'POST') {
      if (incompleteFeedback) return reply({ id: 'fixture' })
      return reply({ id: 'fixture', input: request.postDataJSON(), tenantId: '示例组织', userId: '管理员', createdAt: Date.now() })
    }
    if (path.endsWith('/departments'))
      return reply({
        admin: true,
        department: url.searchParams.get('department') || 'sales',
        used: 9,
        limit: 10,
      })
    if (path.endsWith('/departments/pending'))
      return reply([
        {
          mine: true,
          request: {
            author: 'alice',
            department: 'ops',
            expected: 0,
            limit: 15,
            id: 'qa',
            expires: Date.now() + 60000,
          },
        },
      ])
    if (path.includes('/traces/'))
      return reply([{ at: Date.now(), model: 'route-alpha', tokens: 3, status: 200, elapsed: 57 }])
    if (path.endsWith('/quota')) return reply({
      user: url.searchParams.get('user') || '管理员', userUsed: 9, userLimit: 10,
      admin: true, tenantUsed: 26, tenantLimit: 100,
    })
    if (path.endsWith('/documents')) {
      const items =
        ['10', '20'].includes(url.searchParams.get('size')) &&
        new URL(page.url()).pathname === '/work/libraries'
          ? [
              { docId: 'doc-1', displayName: '员工手册', version: 2, category: '制度' },
              { docId: 'doc-2', displayName: '报销须知', version: 1, category: '财务' },
            ]
          : []
      return reply({ items, page: 1, total: items.length, totalPages: items.length ? 1 : 0 })
    }
    if (path.endsWith('/agent-metrics'))
      return reply([{ agent: 'agent-qa', runs: 20, succeeded: 18, retrievals: 12, matched: 9, tools: 7 }])
    if (browsingTasks && path === '/async/tasks') return reply(taskRows)
    if (browsingTasks && path.startsWith('/async/tasks/report-'))
      return reply(taskRows.find(t => path.endsWith('/' + t.taskId)))
    if (path.endsWith('/async/tasks/qa-1'))
      return reply({
        taskId: 'qa-1',
        kind: 'agent.readonly',
        status: 'FAILED',
        error: '模拟超时',
        updatedAt: new Date().toISOString(),
      })
    if (path.endsWith('/async/tasks'))
      return reply([
        { taskId: 'qa-1', kind: 'agent.readonly', status: 'FAILED', updatedAt: new Date().toISOString() },
      ])
    if (path.endsWith('/chat/usage'))
      return reply({
        tenant: 'demo',
        day: '2026-12-15',
        timezone: 'Asia/Shanghai',
        used: 7400,
        budget: 10000,
        enforced: true,
        tokenStore: 'redis',
        usd: 0.51,
        costStore: 'redis',
        currency: 'USD',
      })
    if (many && path.endsWith('/events'))
      return reply(
        Array.from({ length: 63 }, (_, i) => ({
          operation: 'MODEL',
          status: 200,
          at: Date.now(),
          model: 'check-' + (i + 1),
          elapsed: 100 + i,
        })),
      )
    if (path.endsWith('/events'))
      return reply([
        { at: Date.now(), operation: 'MODEL', model: 'failed-model', status: 503, elapsed: 10 },
        { at: Date.now(), operation: 'GET', status: 500, resource: 'gateway-error' },
        { at: Date.now() - 90000000, operation: 'MODEL', model: 'older-model', status: 500 },
      ])
    if (path.endsWith('/summary') && url.searchParams.get('group') === 'date')
      return reply(
        ['2026-12-13', '2026-12-14', '2026-12-15'].map((label, i) => ({
          label,
          calls: [120, 322, 205][i],
          elapsed: 23000,
          failures: i,
          tokens: 78000,
          measured: 100,
          priced: 80,
          usd: 3.62,
        })),
      )
    if (path.endsWith('/summary'))
      return reply([
        {
          label: 'demo',
          measured: 3,
          priced: 2,
          tokens: 4300,
          usd: 0.31,
          calls: 4,
          failures: 1,
          elapsed: 100,
        },
        { label: 'beta', measured: 0, priced: 0, tokens: 0, usd: 0, calls: 4, failures: 3, elapsed: 100 },
      ])
    return reply([])
  })
  async function open(path, prefix = '/work/') {
    await page.goto(origin + prefix + path)
    await page
      .locator('main h1, main h2')
      .first().waitFor()
      .catch(async (e) => {
        console.log(
          page.url(),
          errors,
          (await page.locator('body').innerText()).slice(-280),
          calls.map((u) => u.pathname).slice(-8),
        )
        throw e
      })
    await page.evaluate(async () => {
      const { useSessionStore } = await import('/src/stores/session.ts')
      useSessionStore().setApiKey('test-fixture')
    })
  }
  return { page, open, calls, writes, errors }
}
