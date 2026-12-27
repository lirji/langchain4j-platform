// 在本机临时 Vite 验证真实 DOM、原生表单和浏览器事件顺序。服务端只使用合成响应。
import assert from 'node:assert/strict'
import { mkdtemp, rm, mkdir } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

const { chromium, firefox, webkit } = await import(process.env.PLAYWRIGHT_MODULE_URL || 'playwright')
const engines = { chromium, firefox, webkit }
const chosen = process.argv.length > 2 ? process.argv.slice(2) : ['chromium']
const shots = process.env.REPORT_SHOTS
if (shots) await mkdir(shots, { recursive: true })

async function preview(mode, cacheDir) {
  // 不读项目环境文件、已有服务或代理。阻断任何向真实网关和身份提供方的访问。
  return createServer({
    configFile: false,
    envFile: false,
    envPrefix: 'SHOWCASE_UI_FIXTURE_',
    cacheDir,
    plugins: [vue(), {
      name: 'isolated-auth',
      configResolved(config) {
        Object.assign(config.env, {
          VITE_AUTH_MODE: mode, VITE_REQUIRE_LOGIN: 'true',
          VITE_CASDOOR_ISSUER: 'https://identity.invalid',
          VITE_CASDOOR_TENANTS: 'acme,globex',
          VITE_DEMO_LOGIN_ENABLED: 'false', VITE_LIVE_DISCOVERY: 'false',
        })
      },
    }],
    logLevel: 'error',
    server: { host: '127.0.0.1', port: 0, hmr: false },
  })
}

async function verify(browser, mode, origin, engine) {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' })
  page.setDefaultTimeout(8000)
  const errors = []
  let signedIn = false
  let registrationEnabled = false
  let submitted = 0
  page.on('pageerror', e => errors.push(e.name))
  await page.route('**/*', route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    const path = url.pathname
    if (request.method() === 'GET' && (!['fetch', 'xhr'].includes(request.resourceType()) || path === '/catalog.json'))
      return route.continue()
    const respond = (json, status = 200) => route.fulfill({ json, status })
    if (path === '/auth/public-config')
      return respond({ registrationEnabled, passwordMinLength: 8, passwordMaxLength: 64 })
    if (path === '/auth/refresh') {
      if (!signedIn) return respond({}, 401)
      return respond({
        accessToken: 'offline-session', expiresInSeconds: 3600,
        user: { username: 'sample', tenant: 'acme', scopes: ['chat'] },
      })
    }
    if (['/auth/login', '/auth/register'].includes(path)) submitted++
    return respond({}, 503)
  })
  const field = page.locator('.apikey__input')
  const trigger = page.locator('.authctl__advbtn')
  const panel = page.locator('#key-options')
  const warning = page.locator('.authctl__warn')
  const focused = async node => assert(await node.evaluate(el => el === document.activeElement))
  const visible = async node => {
    const result = await node.evaluate(el => {
      const r = el.getBoundingClientRect()
      return r.height > 0 && r.width > 0 && r.top >= -1 && r.bottom <= innerHeight + 1 &&
        r.left >= -1 && r.right <= innerWidth + 1 &&
        el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2))
    })
    assert(result, '控件或反馈未完整出现在当前屏幕')
  }
  const capture = async label => {
    const { width } = page.viewportSize()
    if (shots) await page.screenshot({ path: join(shots, [engine, mode, label, width].join('-') + '.png') })
  }
  const openEditor = async () => {
    await trigger.click()
    // 真实点击才能覆盖原按钮在冒泡途中被卸载的情况。
    await page.locator('.apikey__chip').click()
    await focused(field)
    await visible(panel)
  }
  try {
    for (const [width, height] of [[320, 640], [568, 320], [640, 720], [641, 720], [1023, 768], [1024, 768], [1366, 768]]) {
      await page.setViewportSize({ width, height })
      signedIn = false
      registrationEnabled = false
      await page.goto(origin + '/login')
      const tenant = page.locator('#login-tenant')
      if (mode === 'oidc') {
        await tenant.fill('not-enabled')
        await tenant.dispatchEvent('keydown', { key: 'Enter', isComposing: true })
        await tenant.dispatchEvent('compositionend', { data: 'd' })
        await tenant.dispatchEvent('keyup', { key: 'Enter', isComposing: false })
        assert.equal(await page.getByRole('alert').count(), 0)
        await tenant.press('Enter')
        await visible(page.getByRole('alert'))
        assert.match(await page.getByRole('alert').innerText(), /不存在或未开放/)
        await capture('tenant')
        continue
      }
      if (width === 320) {
        await page.goto(origin + '/register')
        await page.waitForURL(origin + '/login')
        assert.equal(await page.locator('#reg-username').count(), 0)
      }
      for (const path of ['login', 'register']) {
        if (path === 'register') {
          registrationEnabled = true
          await page.goto(origin + '/register')
          await page.locator('#reg-username').waitFor()
        }
        const button = page.locator('.lp-fields button[type=submit]')
        await button.focus()
        await page.keyboard.press('Enter')
        await visible(page.getByRole('alert'))
        assert(await page.locator('.lp-card').evaluate(el =>
          el.scrollHeight <= el.clientHeight + 1 && el.scrollWidth <= el.clientWidth + 1))
        await capture(path)
      }
      assert.equal(submitted, 0, '无效表单不能发起登录或注册')
      signedIn = true
      await page.goto(origin + '/')
      await openEditor()
      await field.fill('local-example')
      await field.dispatchEvent('keydown', { key: 'Enter', isComposing: true })
      await focused(field)
      assert.equal(await warning.count(), 0)
      assert(await page.locator('.apikey__actions').evaluate(el => {
        const [a, b] = [...el.children].map(x => x.getBoundingClientRect())
        return a.top === b.top && b.left > a.right && a.width >= a.height && b.width >= b.height
      }))
      await capture('editing')
      await field.press('Enter')
      await visible(warning)
      await focused(trigger)
      assert(await panel.isHidden())
      assert(await page.locator('.app-body').evaluate(el =>
        el.getBoundingClientRect().top >= document.querySelector('.authctl__warn').getBoundingClientRect().bottom - 1))
      await capture('override')
      await page.locator('.authctl__warn-clear').click()
      await focused(trigger)
      assert(await warning.isHidden())
      await openEditor()
      await field.press('Escape')
      await focused(page.locator('.apikey__chip'))
      await page.keyboard.press('Escape')
      await focused(trigger)
      assert(await panel.isHidden())
      await openEditor()
      await field.press('Control+k')
      const search = page.locator('.cmdk__input')
      await search.waitFor()
      assert(await panel.isHidden())
      await page.keyboard.press('Escape')
      await page.waitForFunction(() => document.activeElement?.classList.contains('authctl__advbtn'))
      assert(await page.locator('.header').evaluate(el => el.scrollWidth <= el.clientWidth + 1))
    }
    assert.deepEqual(errors, [])
    console.log('PASS', engine, mode, '7 个视口')
  } finally {
    await page.close()
  }
}

for (const mode of ['oidc', 'apikey']) {
  const cache = await mkdtemp(join(tmpdir(), 'showcase-auth-'))
  let server
  try {
    server = await preview(mode, cache)
    await server.listen()
    const origin = new URL(server.resolvedUrls.local[0]).origin
    for (const name of chosen) {
      assert(Object.hasOwn(engines, name), '未知浏览器')
      const browser = await engines[name].launch(name === 'chromium' ? { channel: process.env.PLAYWRIGHT_CHANNEL || 'chrome' } : {})
      try {
        await verify(browser, mode, origin, name)
      } finally {
        await browser.close()
      }
    }
  } finally {
    await server?.close()
    await rm(cache, { recursive: true, force: true })
  }
}
