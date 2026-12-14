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
    if (path.endsWith('/quota')) return reply({ userUsed: 9, userLimit: 10 })
    if (path.endsWith('/documents')) return reply({ items: [], total: 0, totalPages: 0 })
    if (path.endsWith('/summary')) return reply([{ label: 'demo', calls: 4, failures: 1, elapsed: 100 }])
    return reply([])
  })
  async function open(path) {
    await page.goto('http://127.0.0.1:5187/work/' + path)
    await page
      .locator('.work h1')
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
  await open('operations')
  await page.getByRole('button', { name: '刷新', exact: true }).last().click()
  await page.getByRole('button', { name: '按模型' }).click()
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
