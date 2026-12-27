// 仅运行于本机独立 Vite。业务请求均拦截，测试凭据绝不提交给实际服务。
import assert from 'node:assert/strict'
import { verifyTaskActions } from './workspace-checks/tasks.mjs'
import { mkdir } from 'node:fs/promises'
// 仅开放本机端口选择，保留同源静态资源限制。可与已有的开发服务同时运行。
const port = Number(process.env.WORKSPACE_UI_PORT || 5187)
assert(Number.isInteger(port) && port >= 1024 && port <= 65535, '工作台预览端口无效')
const origin = 'http://127.0.0.1:' + port
const { chromium, firefox, webkit } = await import(process.env.PLAYWRIGHT_MODULE_URL || 'playwright')
const engines = { chromium, firefox, webkit }
const confirmationsOnly = process.argv[2] === '--confirmations'
const tasksOnly = process.argv[2] === '--tasks'
const selected = (confirmationsOnly || tasksOnly) && process.argv.length > 3 ? process.argv.slice(3) : ['chromium']
if (process.env.REPORT_SHOTS) await mkdir(process.env.REPORT_SHOTS, { recursive: true })
for (const name of selected) {
  assert(Object.hasOwn(engines, name), '未知浏览器')
  const launchOptions = name === 'chromium' ? { channel: process.env.PLAYWRIGHT_CHANNEL || 'chrome' } : {}
  const browser = await engines[name].launch(launchOptions)
  try {
    await verifyWorkspace(browser, name)
  } finally {
    await browser.close()
  }
}

async function verifyWorkspace(browser, engine) {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' })
  page.setDefaultTimeout(6000)
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  let many = false
  let browsingTasks = false
  let longAnswer = false
  let noReleases = false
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
      // 选择器多读一项判断是否还有下一页，普通清单仍受实际 limit 约束。
      const limit = Number(url.searchParams.get('limit') || 50)
      return reply(
        kind === 'route'
          ? Array.from({ length: Math.max(0, Math.min(51 - offset, limit)) }, (_, i) => ({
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
    if (path.endsWith('/feedback')) {
      if (request.method() !== 'POST') return reply([])
      return reply({
        id: 'fixture', input: request.postDataJSON(), userId: 'tester', tenantId: 'sandbox', createdAt: Date.now(),
      })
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
      user: '管理员', userUsed: 9, userLimit: 10, tenantUsed: 37, tenantLimit: 100, admin: true,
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
      .locator('.work h1, .rag h1')
      .waitFor()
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
  async function verifyConfirmations() {
    // 从业务模块进入审批，跨页时经过实际共用的 /m/:moduleId 记录。
    await page.goto(origin + '/m/workflow')
    await page.locator('.wf').first().waitFor()
    await page.evaluate(async () =>
      (await import('/src/stores/session.ts')).useSessionStore().setApiKey('test-fixture'),
    )
    await page.getByText('刷新待办', { exact: true }).first().click()
    const comment = page.locator('.wf__comment-area').first()
    const draft = '核对订单和附件编号，原申请金额仍需补充。'.repeat(45) + '末笔核对说明'
    const confirmation = page.getByRole('dialog', { name: '请核对操作' })
    await comment.fill(draft)
    for (const [width, height] of [[320, 568], [568, 320], [812, 375], [1366, 768]]) {
      await page.setViewportSize({ width, height })
      for (const action of ['通过', '驳回']) {
        const trigger = page.locator('.wf__detail-actions').getByRole('button', { name: new RegExp(action) })
        if (action === '通过') await trigger.press('Enter')
        else await trigger.click()
        await confirmation.getByRole('button', { name: '确认' + action, exact: true }).waitFor()
        assert(await confirmation.getByRole('button', { name: '取消', exact: true })
          .evaluate(el => document.activeElement === el))
        if (process.env.REPORT_SHOTS && action === '驳回')
          await page.screenshot({ path: process.env.REPORT_SHOTS + '/' + engine + '-decision-start' + width + '.png' })
        assert(await confirmation.evaluate(el => {
          const body = document.getElementById(el.getAttribute('aria-describedby'))
          const within = child => {
            const rect = child.getBoundingClientRect()
            return rect.top >= 0 && rect.bottom <= innerHeight && rect.left >= 0 && rect.right <= innerWidth
          }
          return body?.tabIndex === 0 && body.scrollHeight > body.clientHeight && body.scrollTop === 0 &&
            el.scrollHeight <= el.clientHeight + 1 && el.scrollWidth <= el.clientWidth + 1 &&
            [...el.querySelectorAll('h2, button')].every(within)
        }), engine + ' ' + width + ' ' + action + ' 标题、说明起点和操作应同时可见')
        await page.keyboard.press(engine === 'webkit' ? 'Alt+Shift+Tab' : 'Shift+Tab')
        assert(await confirmation.locator('p').evaluate(el => el === document.activeElement))
        await page.keyboard.press('End')
        await page.waitForFunction(() => {
          const el = document.querySelector('.confirm-box p')
          return el?.textContent.endsWith('末笔核对说明') && el.scrollHeight - el.clientHeight - el.scrollTop <= 2
        })
        if (process.env.REPORT_SHOTS && action === '驳回')
          await page.screenshot({ path: process.env.REPORT_SHOTS + '/' + engine + '-decision-end' + width + '.png' })
        await page.keyboard.press('Escape')
        await confirmation.waitFor({ state: 'hidden' })
        assert(await trigger.evaluate(el => el === document.activeElement))
        assert.equal(await comment.inputValue(), draft)
      }
    }
    assert(!calls.some(u => u.pathname.endsWith('/complete')), '取消审批不能触发提交')
    async function switchToChat() {
      await page.keyboard.press('Control+k')
      await page.locator('.cmdk__input').fill('智能对话')
      await page.locator('.cmdk__title').filter({ hasText: '智能对话' }).first().click()
      await confirmation.getByRole('button', { name: '放弃意见并离开' }).waitFor()
    }
    await comment.focus()
    await switchToChat()
    assert.equal(await confirmation.locator('p[tabindex]').count(), 0)
    await page.keyboard.press('Escape')
    await confirmation.waitFor({ state: 'hidden' })
    assert.equal(new URL(page.url()).pathname, '/m/workflow')
    assert.equal(await comment.inputValue(), draft)
    await page.waitForFunction(() => document.activeElement?.classList.contains('wf__comment-area'))
    await switchToChat()
    await confirmation.getByRole('button', { name: '放弃意见并离开' }).click()
    await page.waitForURL('**/m/chat')
    await page.locator('.chat__textarea').waitFor()
    assert.equal(await comment.count(), 0)
  }
  if (tasksOnly) {
    await verifyTaskActions(page, open, engine)
    assert.deepEqual(errors, [])
    console.log('PASS', engine, '5 个视口的列表返回、单笔和批量取消、延迟回执和工作标签')
    return
  }
  if (confirmationsOnly) {
    await verifyConfirmations()
    assert.deepEqual(errors, [])
    console.log('PASS', engine, '4 个视口的审批正文首尾、取消、重开和切换模块')
    return
  }
  // 真实展开通知预览，单测按钮本身无法发现父容器对浮层宽度的限制。
  for (const width of [1366, 641, 390, 320]) {
    await page.setViewportSize({ width, height: 844 })
    await open('models')
    const cards = page.locator('.asset .card')
    await cards.first().waitFor()
    const bell = page.locator('.bell > button')
    await bell.click()
    const preview = page.getByRole('region', {name: '未读通知'})
    await preview.locator('.notice-link').first().waitFor()
    const bounds = await preview.boundingBox()
    assert(bounds.x >= 0 && bounds.width >= 300 && bounds.x + bounds.width <= width + 1)
    assert(bounds.y >= 0 && bounds.y + bounds.height <= 845)
    assert((await bell.getAttribute('aria-label')).includes(await bell.locator('b').innerText()))
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/preview' + width + '.png' })
    await page.keyboard.press('Escape')
    assert(await bell.evaluate(el => document.activeElement === el))
    await bell.click()
    await page.keyboard.press('Tab')
    assert(await preview.isVisible())
    await page.locator('.header__menu').focus()
    await preview.waitFor({ state: 'hidden' })
    for (const label of ['列表视图', '卡片视图']) {
      assert(await cards.evaluateAll(rows => rows.length > 1 && rows.every(el =>
        el.offsetHeight >= 44 && el.parentElement.scrollHeight <= el.parentElement.clientHeight + 1
      )), '配置卡片被裁切 ' + width)
      await page.getByText(label, {exact: true}).click()
    }
    await page.getByRole('navigation', {name:'配置分页'}).getByText('下一页').click()
    await page.waitForFunction(() => document.activeElement?.classList.contains('sidebar'))
    await cards.first().click()
    await page.getByText('切换配置', {exact:true}).click()
    await page.waitForFunction(() => document.activeElement?.matches('.card[aria-pressed=true]'))
  }
  browsingTasks = true
  for (const width of [1366, 390]) {
    await page.setViewportSize({width, height: 844})
    await open('tasks?status=FAILED&q=report')
    await page.locator('[data-task="report-10"]').click()
    const drawer = page.getByRole('dialog', {name: '任务详情'})
    await drawer.getByText('第 10 次分析超时').waitFor()
    await drawer.getByRole('button', {name: '下一项'}).click()
    await drawer.getByText('第 11 次分析超时').waitFor()
    assert(await drawer.getByRole('button', {name: '下一项'}).isDisabled())
    assert.equal(new URL(page.url()).searchParams.get('page'), '2')
    if (process.env.REPORT_SHOTS)
      await page.screenshot({path: process.env.REPORT_SHOTS + '/tasks' + width + '.png'})
    await page.keyboard.press('Escape')
    await page.waitForFunction(() => document.activeElement.dataset.task === 'report-11')
    await page.keyboard.press('Enter')
    await drawer.getByRole('button', {name: '上一项'}).click()
    await drawer.getByText('第 10 次分析超时').waitFor()
    await drawer.getByRole('button', {name: '关闭详情'}).click()
    await page.waitForFunction(() => document.activeElement.dataset.task === 'report-10')
    assert.equal(await page.getByLabel('搜索任务 ID 或类型').inputValue(), 'report')
    assert.equal(await page.getByLabel('任务状态', {exact:true}).inputValue(), 'FAILED')
  }
  browsingTasks = false
  await verifyTaskActions(page, open, engine)
  await page.setViewportSize({width: 1280, height: 720})
  await open('plugins')
  await page.getByLabel('搜索插件').fill('团队')
  await page.getByText('匹配 1 / 2 个插件').waitFor()
  await page.getByLabel('插件状态').selectOption({ label: '服务未配置' })
  await page.getByText(/没有匹配的插件/).waitFor()
  await page.getByRole('button', { name: '重置', exact: true }).click()
  await page.getByText('匹配 2 / 2 个插件').waitFor()
  if (process.env.REPORT_SHOTS) await page.screenshot({ path: process.env.REPORT_SHOTS + '/plugins.png' })
  await page.keyboard.press('Alt+j')
  await page.getByLabel('搜索本页标题').fill('工具连接')
  await page.keyboard.press('Enter')
  await page.waitForFunction(() => document.activeElement?.textContent === '工具连接')
  await open('notifications')
  await page.locator('#sidenav-filter').fill('审批')
  await page.locator('a[href="/work/approvals"]').first().waitFor()
  await page.locator('#sidenav-filter').fill('')
  await page.locator('.nav__overview[href="/"]').click()
  await page.locator('.tabs').getByText('失败任务').click()
  await page.locator('.desk').getByText('智能体只读任务').waitFor()
  await page.setViewportSize({ width: 390, height: 844 })
  assert(await page.locator('.desk').evaluate((el) => el.scrollWidth <= el.clientWidth + 2), 'home overflow')
  assert((await page.locator('.queue h2').boundingBox()).y < 480)
  await page.setViewportSize({ width: 320, height: 720 })
  const menu = page.getByRole('button', { name: '更多选项' })
  await menu.focus()
  await page.keyboard.press('Enter')
  const options = page.getByRole('group', { name: '更多选项', exact: true })
  await options.waitFor()
  await page.keyboard.press('Tab')
  assert(await options.evaluate(el => el.contains(document.activeElement)))
  await page.keyboard.press('Escape')
  assert.equal(await menu.getAttribute('aria-expanded'), 'false')
  const returned = () => page.waitForFunction(() => document.activeElement?.classList.contains('header__more-btn'))
  await returned()
  await menu.click()
  await options.getByRole('button', { name: '使用帮助' }).click()
  await page.getByRole('dialog', { name: '使用帮助' }).waitFor()
  await page.getByText('关闭详情', { exact: true }).click()
  await returned()
  // 先开搜索再开历史才能覆盖短路订阅顺序变化，检查焦点不会丢到 body。
  for (const key of ['Control+k', 'Control+j']) {
    await menu.click()
    await options.getByRole('button', { name: '使用帮助' }).focus()
    await page.keyboard.press(key)
    await page.locator('[role=dialog]:visible').waitFor()
    await options.waitFor({ state: 'hidden' })
    await page.keyboard.press('Escape')
    await returned()
  }
  await page.setViewportSize({ width: 568, height: 320 })
  await menu.click()
  const shortcuts = options.getByRole('button', { name: '快捷键帮助' })
  assert(await shortcuts.evaluate(el => {
    const rect = el.getBoundingClientRect()
    return rect.bottom <= innerHeight && el.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2))
  }), '横屏展开后末项应可直接点击')
  if (process.env.REPORT_SHOTS) await page.screenshot({ path: process.env.REPORT_SHOTS + '/options568.png' })
  await shortcuts.click()
  const area = page.getByRole('region', { name: '快捷键列表' })
  await area.waitFor()
  await page.keyboard.press('Tab')
  assert(await area.evaluate(el => el === document.activeElement))
  await page.keyboard.press('End')
  await page.waitForFunction(() => {
    const row = document.querySelector('.sc__item:last-child')
    if (!row) return false
    const box = row.getBoundingClientRect()
    return box.bottom <= innerHeight && row.contains(document.elementFromPoint(box.x + box.width / 2, box.bottom - 2))
  })
  if (process.env.REPORT_SHOTS) await page.screenshot({ path: process.env.REPORT_SHOTS + '/shortcuts568.png' })
  await page.keyboard.press('Escape')
  await returned()
  await page.setViewportSize({ width: 320, height: 720 })
  await menu.click()
  await page.locator('.mobile-theme .theme-toggle').click()
  await page.getByRole('button', { name: /当前主题 深色/ }).waitFor()
  assert(await page.locator('.header').evaluate((e) => e.scrollWidth <= e.clientWidth))
  await page.keyboard.press('Escape')
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByText('偏好设置').click()
  await page.getByRole('dialog', { name: '工作台偏好' }).getByLabel('每页条数').selectOption('20')
  await page.keyboard.press('Escape')
  await page.locator('.bell>button').click()
  await page.locator('.pop').getByText('查看全部通知 →').waitFor()
  await page.keyboard.press('Escape')
  await page.locator('.launchpad a[href="/work/notifications"]').click()
  await page.getByRole('button', { name: '需关注' }).click()
  await page.locator('a[href="/work/operations#department"]').first().click()
  await page.waitForFunction(() => document.activeElement?.id === 'department')
  await page.getByRole('button', { name: '调用概览', exact: true }).click()
  await page.locator('#department').waitFor({ state: 'hidden' })
  await page.goBack()
  await page.getByRole('button', { name: '模型与配额' }).click()
  await page.getByText('检查模型 →').click()
  await page.waitForFunction(() => document.activeElement?.id === 'models')
  await page.locator('#models').getByRole('link', { name: '排查失败 · beta', exact: true }).click()
  const modelFilter = page.locator('.model-filter')
  await modelFilter.getByText('当前模型', { exact: true }).waitFor()
  assert.equal(await modelFilter.locator('strong').innerText(), 'beta')
  await page.waitForFunction(() => document.querySelector('main')?.textContent.includes('本批没有匹配'))
  assert(
    calls.some((u) => u.searchParams.get('model') === 'beta' && u.searchParams.get('failures') === 'true'),
  )
  await page.getByRole('button', { name: '智能体分析' }).click()
  await page.getByText('agent-qa', { exact: true }).waitFor()
  await page.locator('.stats').getByText('75.0%').waitFor()
  await page.locator('.header__search').click()
  await page.locator('.cmdk__input').fill('qa-1')
  await page
    .locator('.cmdk__list')
    .getByText(/智能体只读任务 · qa-1/)
    .click()
  await page
    .getByRole('dialog', { name: '任务详情' })
    .getByText(/模拟超时/)
    .waitFor()
  await page.keyboard.press('Escape')
  assert.equal(await page.getByLabel('每页条数').inputValue(), '20')
  await page.setViewportSize({ width: 1280, height: 720 })
  await open('studio')
  await page.getByRole('button', { name: '新建', exact: true }).click()
  const picker = page.getByRole('group', { name: '模型路由', exact: true })
  await picker.getByText('下一页').click()
  assert(calls.some(u => u.searchParams.get('kind') === 'route' && u.searchParams.get('limit') === '51'))
  await picker.locator('select').selectOption('r50')
  assert.equal(await picker.getByText('下一页').count(), 0)
  await picker.locator('input').fill('测试 & 1')
  const searched = page.waitForResponse((r) => new URL(r.url()).searchParams.get('term') === '测试 & 1')
  await picker.locator('input').press('Enter')
  await searched
  await page.waitForFunction(() => document.querySelector('select[aria-label="模型路由"]')?.disabled === false)
  assert.equal(await picker.locator('select').inputValue(), 'r50')
  await page.setViewportSize({ width: 390, height: 844 })
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'studio overflow',
  )
  await open('studio')
  await page.locator('.card').filter({ hasText: '售后助手' }).click()
  await page.getByText('切换配置', { exact: true }).click()
  assert(await page.locator('.editor').isHidden())
  await page.getByText('返回编辑', { exact: true }).click()
  assert(await page.locator('.sidebar').isHidden())
  await page.getByText('当前生效 · v3 · 租户共享').waitFor()
  await page.getByText('v4 · 草稿', { exact: true }).waitFor()
  await page.locator('.steps').getByText('调试效果').click()
  await page.getByLabel('本次测试问题').fill('能否退款')

  await page.getByText('测试已保存版本').click()
  await page.locator('.confirm-box').getByText('取消', { exact: true }).click()
  assert(!calls.some((u) => u.pathname.endsWith('/test/a1')))

  await page.getByText('测试已保存版本').click()
  await page.locator('.confirm-box').getByRole('button', { name: '开始测试', exact: true }).click()
  await page.getByText('本次调试记录').waitFor()
  await page.getByLabel('本次测试问题').fill('新问题')
  await page.getByText(/本次提问 · 能否退款/).waitFor()
  await open('applications')
  await page.locator('.card').filter({ hasText: '客服工作台' }).click()
  await page.locator('.steps').getByText('发布设置').click()
  await page.getByText(/含个人发布的资源/).waitFor()
  assert(await page.getByRole('button', { name: '共享给租户' }).isDisabled())
  await page.locator('.steps').getByText('调用与密钥').click()
  await page.getByText('暂无可访问的发布版').waitFor()
  assert.equal(await page.getByText('生成或轮换密钥').count(), 0)
  await page.getByText('撤销密钥').waitFor()
  assert(!calls.some((u) => u.pathname.includes('/keys/')))
  await page.getByRole('button', { name: '新建', exact: true }).click()
  await page.getByPlaceholder('例如，客服工作台').fill('测试应用')
  await page.getByRole('combobox', { name: '发布的智能体' }).selectOption('a1')
  await page.getByText('保存草稿', { exact: true }).click()
  await page.getByText(/含个人发布的资源/).waitFor()
  assert.equal(writes[0].state, 'DRAFT')
  assert.equal(writes[0].config.model, 'a1')

  await page.getByRole('button', { name: '个人发布' }).click()
  await page.locator('.confirm-box').getByRole('button', { name: '发布个人版', exact: true }).click()
  await page.getByText('调用说明 · 生效版 v2').waitFor()
  assert.equal(writes[1].expected, 1)
  assert.equal(writes[1].state, 'PERSONAL')
  assert(!calls.some((u) => u.pathname.includes('/keys/')))
  await open('libraries')
  await page.getByRole('button', { name: '新建集合' }).click()
  await page.getByRole('button', { name: '文档维护', exact: true }).click()
  await page.getByText('清空跨页选择').waitFor()
  await page.getByRole('button', { name: '返回集合列表', exact: true }).click()
  await page.getByLabel('跨页搜索集合').fill('验收')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await page.getByRole('button', { name: /验收集合/ }).click()
  assert(calls.some((u) => u.searchParams.get('term') === '验收' && u.searchParams.get('limit') === '11'))
  await page.getByRole('button', { name: '文档维护', exact: true }).click()
  await page.getByText('全选本页').click()
  await page.getByRole('button', { name: '批量加入 (1)' }).waitFor()
  await page.getByRole('button', { name: '批量移出 (1)' }).waitFor()
  await page.getByRole('button', { name: '检索对比', exact: true }).click()
  await page.getByPlaceholder('测试问题').fill('未命中测试')
  await page.getByRole('button', { name: '运行对比' }).click()
  await page.getByText(/检索问题 · 未命中测试/).waitFor()
  assert(!calls.some((u) => u.pathname.endsWith('/feedback')))
  await page.getByRole('button', { name: '提交检索反馈' }).click()
  await page.getByText(/反馈已记录/).waitFor()
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'libraries overflow',
  )
  await page.getByPlaceholder('测试问题').fill('新问题')
  assert.equal(await page.getByText(/检索问题 · 未命中测试/).count(), 0)
  await page.getByRole('button', { name: '新建集合' }).click()
  if (await page.locator('.confirm-box').isVisible())
    await page.locator('.confirm-box').getByRole('button', { name: '放弃修改并切换', exact: true }).click()
  await page.getByRole('button', { name: '检索对比', exact: true }).click()
  await page.getByText('请先将文档加入集合', { exact: false }).waitFor()
  assert.equal(await page.getByRole('button', { name: '运行对比' }).count(), 0)
  await open('rag.documents.list', '/m/rag/')
  await page.getByText('上传第一份文档 →').click()
  const drop = page.locator('.ki-field .dropzone')
  await drop.waitFor()
  assert(
    await drop.evaluate(
      (el) =>
        el.getBoundingClientRect().right <= el.closest('.wb-sec').getBoundingClientRect().right &&
        el.scrollWidth <= el.clientWidth + 2,
    ),
    'upload overflow',
  )
  await page.locator('.rag__nav').getByText('知识检索').click()
  await page.getByLabel('检索查询').fill('退款政策')
  await page.getByRole('button', { name: '检索', exact: true }).click()
  await page.getByText('检索结果 · 退款政策').waitFor()
  await page.getByLabel('检索查询').fill('新问题')
  await page.getByText(/输入已更改/).waitFor()
  for (const width of [1366, 390]) {
    await page.setViewportSize({ width, height: 844 })
    await open('usage')
    await page.getByText(/剩余 2,600/).waitFor()
    await page.getByText(/查看模型趋势/).click()
    await page.getByText('647', { exact: true }).waitFor()
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/' + width + '.png' })
    await page.getByRole('button', { name: '按模型' }).click()
    await page.getByLabel('分析指标').selectOption('usd')
    await page.locator('.bar').getByText('未计价').waitFor()
    assert.equal(await page.locator('.bar span').first().innerText(), 'demo')
    await page.locator('.report summary').filter({ hasText: '明细' }).click()
    await page.locator('.report input[type=search]').fill('beta')
    assert.equal(await page.locator('.report tbody tr').count(), 1)
    await page.getByLabel('统计范围').selectOption('1')
    await page.getByText('排查 4 次失败 →').click()
    await page.getByText('failed-model').waitFor()
    assert.equal(await page.getByText(/gateway-error|older-model/).count(), 0)
    assert(await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2))
  }
  await open('operations')
  await page.getByRole('button', { name: '操作审计', exact: true }).click()
  await page.getByRole('button', { name: '刷新本批', exact: true }).click()
  await page.getByRole('button', { name: '调用概览', exact: true }).click()
  await page.getByRole('button', { name: '按模型' }).click()
  await page.getByRole('button', { name: '配额管理', exact: true }).click()
  await page.getByRole('button', { name: '刷新部门预算' }).click()
  await page.getByRole('button', { name: '撤回', exact: true }).waitFor()
  assert.equal(await page.getByRole('button', { name: '批准', exact: true }).count(), 0)
  await page.getByPlaceholder('留空查本人部门').fill('ops')
  await page.getByRole('button', { name: '查询部门' }).click()
  await page.getByText('ops · 今日 9 / 10').waitFor()
  await page.getByRole('button', { name: '调用记录', exact: true }).click()
  await page.getByLabel('调用标识', { exact: true }).fill('11111111-1111-1111-1111-111111111111')
  await page.getByRole('button', { name: '查询调用链' }).click()
  await page.getByText(/route-alpha/).waitFor()
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'operations overflow',
  )
  await page.getByRole('button', { name: '调用概览', exact: true }).click()
  await page.getByText('demo', { exact: true }).first().waitFor()
  noReleases = true
  await open('readiness')
  await page.getByRole('button', { name: '重新检查' }).click()
  const checks = page.locator('.checks .check-row')
  const quota = checks.filter({ hasText: '个人请求配额' })
  await quota.getByText('接近上限', { exact: true }).waitFor()
  assert.equal(await quota.locator('.check-info').innerText(), '今日 9 / 10')
  assert.equal(await page.locator('#models tbody tr').filter({ hasText: 'demo' })
    .locator('[data-label="成功率"]').textContent(), '75.0%')
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'readiness overflow',
  )
  assert(!calls.some((u) => u.pathname.includes('/probe')))
  const missing = checks.filter({ hasText: '待发布' })
  await missing.nth(2).waitFor()
  assert.deepEqual(await missing.locator('strong').allTextContents(), ['模型路由', '智能体', '应用'])
  assert.equal(await missing.getByText('尚无可见发布版', { exact: true }).count(), 3)
  const attention = page.getByLabel('仅看需关注项')
  const count = await checks.count()
  await attention.check()
  assert.equal(await missing.count(), 3)
  assert((await checks.count()) < count)
  await attention.uncheck()
  assert.equal(await checks.count(), count)
  // 标签、说明、操作受到不同样式规则影响。先查各自的边界，不能只测整页有没有水平滚动。
  for (const width of [320, 390, 640, 641, 1023, 1024, 1366, 1920]) {
    await page.setViewportSize({ width, height: 900 })
    await missing.nth(1).hover()
    const issues = await checks.evaluateAll(async rows => {
      await document.fonts.ready
      return rows.flatMap((row, index) => {
        const gap = parseFloat(getComputedStyle(row).getPropertyValue('--space-2'))
        const parts = [...row.querySelectorAll('strong, .check-state, .check-info, .check-action')]
        const boxes = parts.map(el => el.getBoundingClientRect())
        const bounds = row.getBoundingClientRect()
        const invalid = !Number.isFinite(gap) || boxes.length !== 4 || boxes.some((rect, i) =>
          !rect.width || !rect.height || rect.top < bounds.top - 1 || rect.bottom > bounds.bottom + 1 ||
          rect.left < bounds.left - 1 || rect.right > bounds.right + 1 ||
          parts[i].scrollWidth > parts[i].clientWidth + 1 ||
          boxes.slice(i + 1).some(other => Math.max(
            other.left - rect.right, rect.left - other.right, other.top - rect.bottom, rect.top - other.bottom,
          ) < gap - 1))
        return invalid ? [index] : []
      })
    })
    assert.deepEqual(issues, [], '业务检查标签、说明或操作越界、间距不足，视口宽度 ' + width)
    if (process.env.REPORT_SHOTS)
      await page.locator('.checks').screenshot({ path: process.env.REPORT_SHOTS + '/checks' + width + '.png' })
  }
  noReleases = false
  for (const width of [1366, 390]) {
    await page.setViewportSize({ width, height: 844 })
    await open('access')
    await page.getByRole('button', { name: '成员', exact: true }).click()
    if (width === 390) await page.getByRole('button', {name:'核对成员 alice'}).click()
    else await page.getByLabel('选择目录记录').selectOption('alice')
    await page.getByText('个人角色 · reader').first().waitFor()
    await page.getByLabel('reader', { exact: true }).uncheck()
    const sources = page.getByRole('region', { name: '当前有效权限来源' })
    await sources.getByText('仍有其他授权来源。').waitFor()
    await sources.getByText('1 项所列来源将全部移除').waitFor()
    await sources.getByLabel(/只看涉及移除/).check()
    assert.equal(await sources.getByRole('listitem').count(), 2)
    assert.match(await sources.getByRole('listitem').first().innerText(), /流程审批/)
    await sources.getByLabel(/只看涉及移除/).uncheck()
    assert.equal(await sources.getByRole('listitem').count(), 3)
    await page.getByLabel('reviewer', { exact: true }).check()
    await page.getByText(/新增 · reviewer/).waitFor()

    await page.getByText('确认更新', { exact: true }).click()
    await page.locator('.confirm-box').getByText('取消', { exact: true }).click()
    assert(!calls.some((u) => u.pathname.endsWith('/alice/roles')))
    assert(
      await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
      'access overflow',
    )
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/access' + width + '.png' })
    await page.getByRole('button', { name: '本人权限', exact: true }).click()
    await page.getByText('处理审批 →', { exact: true }).click()
    await page.locator('.confirm-box').getByRole('button', { name: '放弃修改', exact: true }).click()
    await page.getByText('租户待办 2 · 待认领 1').waitFor()
    await page.getByLabel('仅待认领').check()
    assert.equal(await page.locator('.inbox tbody button[aria-label^="核对任务"]').count(), 1)
    await page.getByRole('button', { name: '查看摘要 T-1' }).click()
    await page.getByRole('dialog', { name: '申请摘要' }).getByText('进入核对').click()
    await page.getByLabel('任务 T-1 审批意见').fill('核对退货凭据')

    await page.locator('.wf__detail-actions').getByText('✓ 通过').click()
    await page.locator('.confirm-box').getByText('取消', { exact: true }).click()
    assert(!calls.some((u) => u.pathname.endsWith('/T-1/complete')))
    await page.getByText('← 返回待办列表').click()
    await page.getByText('意见待提交').waitFor()
    assert.equal(await page.evaluate(() => document.activeElement.dataset.review), 'T-1')
    await page.getByLabel('仅待认领').uncheck()
    await page.getByLabel(/仅看有草稿/).check()
    assert.equal(await page.locator('.inbox tbody tr').count(), 1)
    await page.getByLabel('仅待认领').check()
    assert(await page.getByLabel('仅待认领').isChecked())
    await page.getByRole('button', { name: '核对任务 T-1' }).click()
    await page.locator('.wf').getByText('流程记录',{exact:true}).click()
    await page.locator('.confirm-box').getByText('取消',{exact:true}).click()
    await page.getByText('清除意见',{exact:true}).click()
    await page.keyboard.press('Escape')
    assert.equal(await page.getByLabel('任务 T-1 审批意见').inputValue(), '核对退货凭据')
    assert(await page.locator('.wf').evaluate((el) => el.scrollWidth <= el.clientWidth + 2), 'inbox overflow')
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/inbox' + width + '.png' })
    await page.evaluate(async () => {
      const { useSessionStore } = await import('/src/stores/session.ts')
      useSessionStore().setApiKey('other-fixture')
    })
    await page.waitForFunction(() => !document.querySelector('.wf textarea')?.value)
    await page.getByRole('button', { name: '核对任务 T-1', exact: true }).click()
    await page.getByLabel('任务 T-1 审批意见').waitFor()
    assert.equal(await page.getByLabel('任务 T-1 审批意见').inputValue(), '')
  }
  await verifyConfirmations()
  many = true
  for (const width of [1366, 390]) {
    await page.setViewportSize({ width, height: 844 })
    await open('operations')
    await page.getByRole('button', { name: '调用记录', exact: true }).click()
    const table = page.locator('.work .rt').first()
    await table.getByLabel('每页条数').selectOption('20')
    assert.equal(await table.locator('tbody tr').count(), 20)
    await table.getByLabel('选择本页').check()
    await table.getByText('导出已选 20 条').waitFor()
    await table.getByLabel('选择本页').uncheck()
    await table.locator('tbody button').first().click()
    const detail = page.getByRole('dialog', { name: '记录详情' })
    await detail.waitFor()
    await detail.getByRole('button', { name: '下一条' }).click()
    await detail.getByText('2 / 63', { exact: true }).waitFor()
    await page.keyboard.press('Escape')
    await page.waitForFunction(() => document.activeElement?.getAttribute('aria-label') === '查看第 2 条详情')
    if (width === 390) {
      assert(await table.locator('.rt__scroll').evaluate(el => el.scrollWidth <= el.clientWidth + 1))
      const first = table.locator('tbody tr').first()
      const count = await first.locator('.rt__td:visible').count()
      await table.getByText('显示空值', { exact: true }).click()
      assert(await first.locator('.rt__td:visible').count() > count)
      await table.getByText('收起空值', { exact: true }).click()
      await table.getByLabel('排序字段').selectOption({ index: 1 })
      await table.getByText('升序 ↑').click()
      await table.getByText('取消排序').click()
    }
    await table.locator('tbody tr').first().scrollIntoViewIfNeeded()
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/records' + width + '.png' })
    await table.getByLabel('每页条数').selectOption('10')
    await table.getByLabel('结果目标页').fill('7')
    await table.getByText('跳转', { exact: true }).click()
    assert.equal(await table.locator('tbody tr').count(), 3)
    await table.getByText('check-63', { exact: true }).waitFor()
    await table.locator('input[type=search]').fill('check-1')
    assert.equal(await table.locator('tbody tr').count(), 10)
    const download = page.waitForEvent('download')
    await table.getByText('导出筛选结果 JSON').click()
    const file = await download
    const stream = await file.createReadStream()
    let content = ''
    stream.setEncoding('utf8')
    for await (const chunk of stream) content += chunk
    assert.equal(JSON.parse(content).length, 11)
    await file.delete()
    assert(
      await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
      'table pager overflow',
    )
    await open('notifications')
    await page.getByLabel('搜索通知').fill('不存在的通知')
    await page.getByText('没有匹配的通知，请更换关键词。').waitFor()
    await page.getByRole('button', { name: '清除筛选' }).click()
    await page.getByLabel(/只看未读/).check()
    const firstMark = page.locator('.entries article button').first()
    await firstMark.focus()
    await page.keyboard.press('Enter')
    await page.waitForFunction(() => document.activeElement === document.querySelector('.entries article a'))
    await page.getByLabel(/只看未读/).uncheck()
    await page.locator('.entries article').first().getByText(/· 已读/).waitFor()
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/notifications' + width + '.png' })
    await page.getByRole('button', { name: '审批', exact: true }).click()
    await page.locator('[aria-label="通知分页"]').getByText('下一页').click()
    await page.getByRole('button', {name:'刷新',exact:true}).click()
    await page.getByLabel('通知分页').getByText(/第 2 \/ 2 页/).waitFor()
    await page.locator('a[href="/work/approvals?id=T-12"]').click()
    await page.getByLabel('任务 T-12 审批意见').waitFor()
    await page.getByRole('button', { name: '← 返回待办列表', exact: true }).click()
    assert.equal(await page.locator('.inbox tbody button[aria-label^="核对任务"]').count(), 3)
    await page.getByLabel('搜索待办').fill('核对申请 3')
    await page.getByRole('button', { name: '核对任务 T-3' }).waitFor()
    assert.equal(await page.locator('.wf__detail-card').count(), 0)
    await open('notifications')
    await page.getByRole('button', { name: '审批', exact: true }).click()
    await page.locator('[aria-label="通知分页"]').getByText('下一页').click()
    await page.getByText('查看流程 →').click()
    await page.getByText(/审批意见 · 已核对凭证 12/).waitFor()
    assert.equal(await page.locator('.work tbody tr').count(), 10)
    await page.locator('.row').getByText('下一页', { exact: true }).click()
    await page.getByText('查看 · W-12', { exact: true }).waitFor()
    assert.equal(await page.locator('.work tbody tr').count(), 2)
    await page.getByText('查看 · W-12', { exact: true }).click()
    await page.getByText(/审批意见 · 已核对凭证 12/).waitFor()
    assert(
      await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
      'flow history overflow',
    )
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/history' + width + '.png' })
    await page.goBack()
    await page.getByText('收起详情').waitFor({ state: 'hidden' })
    assert.equal(await page.evaluate(() => document.activeElement.dataset.flow), 'W-12')
    await page.keyboard.press('Enter')
    await page.getByText('收起详情').click()
    await page.waitForFunction(() => document.activeElement.dataset.flow === 'W-12')
    assert.equal(await page.locator('.work tbody tr').count(), 2)
  }
  await page.setViewportSize({ width: 1440, height: 900 })
  await open('studio')
  await page.locator('.desk-tabs summary').click()
  await page.getByText('固定当前标签', { exact: true }).click()
  assert.equal(await page.locator('.desk-tabs details').evaluate((el) => el.open), false)
  await page.getByText('管理模型路由 →').click()
  await page.locator('.duel summary').click()
  await page.locator('.duel select').nth(0).selectOption('r1')
  await page.locator('.duel select').nth(1).selectOption('r2')
  await page.getByLabel('对比问题').fill('退款时效')
  await page.getByText('运行两条路由').click()
  await page.locator('.confirm-box').getByRole('button', { name: '开始对比', exact: true }).click()
  await page.locator('.duel').getByText('模拟回答').nth(1).waitFor()
  assert.equal(calls.filter((u) => u.pathname.includes('/compare/route/')).length, 2)
  await page.locator('.desk-tabs a').filter({ hasText: '智能体配置' }).click()
  await page.locator('.work h1').getByText('智能体配置').waitFor()
  await page.keyboard.press('Alt+]')
  await page.locator('.duel summary').waitFor()
  await page.goto(origin + '/m/chat')
  await page.locator('.chat__textarea').waitFor()
  await page.evaluate(async () =>
    (await import('/src/stores/session.ts')).useSessionStore().setApiKey('test-fixture'),
  )
  await page.locator('.agent-query summary').click()
  await page.locator('.agent-query select').selectOption('a1')
  await page.locator('.chat__textarea').fill('如何申请退款')
  await page.getByText('将输入框问题发给智能体').click()
  await page.locator('.confirm-box').getByRole('button', { name: '发送给智能体', exact: true }).click()
  await page.getByText(/检索参考 · 退款说明/).click()
  await page.getByText('核对订单号后再申请').waitFor()
  for (const width of [1440, 390, 320]) {
    await page.setViewportSize({ width, height: 900 })
    assert(
      await page.locator('.chat').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
      'chat overflow ' + width,
    )
    await page.getByText('请核对订单号', { exact: true }).scrollIntoViewIfNeeded()
    const answer = await page.getByText('请核对订单号', { exact: true }).boundingBox()
    const composer = await page.locator('.chat__composer').boundingBox()
    assert(
      answer && composer && answer.y > 40 && answer.y + answer.height < composer.y,
      'message hidden ' + width,
    )
    if (process.env.REPORT_SHOTS)
      await page.screenshot({ path: process.env.REPORT_SHOTS + '/chat68-' + width + '.png' })
  }
  await page.getByText('新会话', { exact: true }).click()
  await page.getByText('会话记录', { exact: true }).click()
  await page.getByLabel('搜索会话').fill('退款')
  await page.getByText(/继续会话 · 2 条/).click()
  await page.getByText('请核对订单号', { exact: true }).waitFor()
  await page.evaluate(async () =>
    (await import('/src/stores/session.ts')).useSessionStore().setApiKey('second-fixture'),
  )
  await page.getByText('会话记录', { exact: true }).click()
  await page.getByText('没有匹配的会话').waitFor()
  assert.deepEqual(errors, [])
  // 长回答只在隔离的模拟接口中生成，验证回看、回到最新和菜单退出。
  await page.setViewportSize({width:390,height:844})
  await page.goto(origin + '/m/chat')
  await page.locator('.chat__textarea').waitFor()
  await page.evaluate(async () =>
    (await import('/src/stores/session.ts')).useSessionStore().setApiKey('test-fixture'),
  )
  const more = page.getByLabel('导出与清空会话')
  await more.click()
  await page.keyboard.press('Escape')
  assert(await more.evaluate(el => !el.parentElement.open && document.activeElement === el))
  await more.click()
  await page.locator('.chat__textarea').focus()
  assert(await more.evaluate(el => !el.parentElement.open))
  longAnswer = true
  await page.locator('.agent-query summary').click()
  await page.locator('.agent-query select').selectOption('a1')
  await page.locator('.chat__textarea').fill('如何申请退款')
  await page.getByText('将输入框问题发给智能体').click()
  await page.locator('.confirm-box').getByRole('button', { name: '发送给智能体', exact: true }).click()
  await page.getByText(/检索参考 · 退款说明/).waitFor()
  const log = page.getByRole('log', {name:'对话消息'})
  await log.evaluate(el => { el.scrollTop = 0 })
  const latest = page.getByRole('button', {name:'回到最新消息 ↓'})
  await latest.waitFor()
  if (process.env.REPORT_SHOTS)
    await page.screenshot({path:process.env.REPORT_SHOTS+'/chat-latest.png'})
  await latest.click()
  await latest.waitFor({state:'hidden'})
  assert(await log.evaluate(el => document.activeElement === el && el.scrollHeight - el.clientHeight - el.scrollTop < 2))
  longAnswer = false

  // 从真实菜单读取入口。新页面须满足相同的主栏宽度与移动端边距约定。
  const routes = await page.evaluate(async () => {
    const { menus } = await import('/src/modules/work/menus.ts')
    return [...new Set(['/', '/developer', ...menus.map(menu => menu.path)])]
  })
  console.log('Checking', routes.length, 'workspace entries')
  for (const path of routes) {
    await page.goto(origin + path)
    const view = page.locator('#main-content > :is(.page,.work,.wf,.rag,.chat,.ag,.al,.mm,.ch)')
    await view.waitFor()
    await page.evaluate(async () => {
      const { useSessionStore } = await import('/src/stores/session.ts')
      useSessionStore().setApiKey('test-fixture')
    })
    await view.locator('h1,h2').first().waitFor()
    for (const width of [1920, 1440, 1024, 1023, 641, 640, 390, 320]) {
      await page.setViewportSize({ width, height: 920 })
      await page.waitForFunction(() => !document.querySelector('.app-main')?.getAnimations().length)
      const widths = await view.evaluate((el) => {
        const main = el.parentElement
        const rect = el.getBoundingClientRect()
        const left = rect.left - main.getBoundingClientRect().left
        const css = getComputedStyle(el)
        return [left + parseFloat(css.paddingLeft), main.clientWidth - rect.width - left + parseFloat(css.paddingRight),
          parseFloat(css.getPropertyValue('--page-px')), main.scrollWidth - main.clientWidth]
      })
      const [left, right, gutter, overflow] = widths
      assert(Math.abs(left - gutter) <= 1 && Math.abs(right - gutter) <= 1 && overflow <= 1, path + ' ' + width + ' ' + widths)
    }
  }
  assert.deepEqual(errors, [])
  console.log('PASS workspace picker, scope search, mobile layout, model and quota status')
}
