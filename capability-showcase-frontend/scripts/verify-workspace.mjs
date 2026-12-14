// 仅运行于本机独立 Vite。业务请求均拦截，测试凭据绝不提交给实际服务。
import assert from 'node:assert/strict'
const { chromium } = await import(process.env.PLAYWRIGHT_MODULE_URL || 'playwright')
const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL || 'chrome' })
try {
  const page = await browser.newPage({ reducedMotion: 'reduce' })
  page.setDefaultTimeout(6000)
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  const calls = []
  await page.route('**/*', (route) => {
    const request = route.request()
    const url = new URL(request.url())
    const path = url.pathname
    if (
      ['document', 'script', 'stylesheet', 'font', 'image'].includes(request.resourceType()) ||
      path === '/catalog.json'
    ) {
      return url.origin === 'http://127.0.0.1:5187' ? route.continue() : route.abort()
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
    if (path.startsWith('/auth/')) return route.fulfill({ status: 401, json: {} })
    if (path.endsWith('/catalog')) return reply({ admin: true, models: ['demo'], rag: true, mcp: false })
    if (path.endsWith('/assets')) {
      const kind = url.searchParams.get('kind')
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
          ? Array.from({ length: offset ? 1 : 50 }, (_, i) => ({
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
    if (path.endsWith('/feedback')) return reply({ id: 'fixture' })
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
    if (path.endsWith('/quota')) return reply({ userUsed: 9, userLimit: 10 })
    if (path.endsWith('/documents')) {
      const items =
        url.searchParams.get('size') === '20'
          ? [
              { docId: 'doc-1', displayName: '员工手册', version: 2, category: '制度' },
              { docId: 'doc-2', displayName: '报销须知', version: 1, category: '财务' },
            ]
          : []
      return reply({ items, page: 1, total: items.length, totalPages: items.length ? 1 : 0 })
    }
    if (path.endsWith('/async/tasks'))
      return reply([
        { taskId: 'qa-1', kind: 'agent.readonly', status: 'FAILED', updatedAt: new Date().toISOString() },
      ])
    if (path.endsWith('/summary'))
      return reply([
        { label: 'demo', calls: 4, failures: 1, elapsed: 100 },
        { label: 'beta', calls: 4, failures: 3, elapsed: 100 },
      ])
    return reply([])
  })
  async function open(path, prefix = '/work/') {
    await page.goto('http://127.0.0.1:5187' + prefix + path)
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
  await open('notifications')
  await page.locator('#sidenav-filter').fill('审批')
  await page.locator('a[href="/work/approvals"]').first().waitFor()
  await page.locator('#sidenav-filter').fill('')
  await page.locator('.nav__overview[href="/"]').click()
  await page.locator('.tabs').getByText('失败任务').click()
  await page.locator('.desk').getByText('智能体只读任务').waitFor()
  await page.setViewportSize({ width: 390, height: 844 })
  assert(await page.locator('.desk').evaluate((el) => el.scrollWidth <= el.clientWidth + 2), 'home overflow')
  await page.locator('.shortcuts a[href="/work/notifications"]').click()
  await page.getByRole('button', { name: '需关注' }).click()
  await page.getByText('检查模型 →').click()
  await page.waitForFunction(() => document.activeElement?.id === 'models')
  await page.setViewportSize({ width: 1280, height: 720 })
  await open('studio')
  await page.getByRole('button', { name: '新建', exact: true }).click()
  const picker = page.getByRole('group', { name: '模型路由', exact: true })
  await picker.getByText('下一页').click()
  await picker.locator('select').selectOption('r50')
  await picker.locator('input').fill('测试 & 1')
  const searched = page.waitForResponse((r) => new URL(r.url()).searchParams.get('term') === '测试 & 1')
  await picker.locator('input').press('Enter')
  await searched
  await page.setViewportSize({ width: 390, height: 844 })
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'studio overflow',
  )
  await open('libraries')
  await page.getByRole('button', { name: '新建集合' }).click()
  await page.getByText('清空跨页选择').waitFor()
  await page.getByRole('button', { name: /验收集合/ }).click()
  await page.getByText('全选本页').click()
  await page.getByRole('button', { name: '批量加入 (1)' }).waitFor()
  await page.getByRole('button', { name: '批量移出 (1)' }).waitFor()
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
  await open('operations')
  await page.getByRole('button', { name: '刷新', exact: true }).last().click()
  await page.getByRole('button', { name: '按模型' }).click()
  await page.getByRole('button', { name: '刷新部门预算' }).click()
  await page.getByRole('button', { name: '撤回', exact: true }).waitFor()
  assert.equal(await page.getByRole('button', { name: '批准', exact: true }).count(), 0)
  await page.getByPlaceholder('留空查本人部门').fill('ops')
  await page.getByRole('button', { name: '查询部门' }).click()
  await page.getByText('ops · 今日 9 / 10').waitFor()
  await page.getByLabel('调用标识', { exact: true }).fill('11111111-1111-1111-1111-111111111111')
  await page.getByRole('button', { name: '查询调用链' }).click()
  await page.getByText(/route-alpha/).waitFor()
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'operations overflow',
  )
  await page.getByText('demo', { exact: true }).first().waitFor()
  await open('readiness')
  await page.getByRole('button', { name: '重新检查' }).click()
  await page.getByText('个人请求配额 · 接近上限').waitFor()
  await page.getByText(/成功率 75/).waitFor()
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'readiness overflow',
  )
  assert(!calls.some((u) => u.pathname.includes('/probe')))
  assert.deepEqual(errors, [])
  console.log('PASS workspace picker, scope search, mobile layout, model and quota status')
} finally {
  await browser.close()
}
