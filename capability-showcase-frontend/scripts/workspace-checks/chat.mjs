import assert from 'node:assert/strict'

// 在脚本点击或重新聚焦之前量几何。Playwright 的自动滚动会把原本被挡住的按钮带回视口。
async function visibleTargets(targets, count, label) {
  const measured = await targets.evaluateAll(nodes => nodes.map(node => {
    const box = node.getBoundingClientRect()
    const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2)
    return box.width >= 44 && box.height >= 44 && box.top >= 0 && box.bottom <= innerHeight + 1
      && box.left >= 0 && box.right <= innerWidth + 1 && node.contains(hit)
      && node.scrollWidth <= node.clientWidth + 1
  }))
  assert.deepEqual(measured, Array(count).fill(true), label)
}

async function settle(page) {
  await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => done()))))
}

export async function verifyShortChat({ page, open, engine }) {
  const main = page.locator('#main-content')
  const log = page.getByRole('log', {name: '对话消息'})
  const input = page.locator('.chat__textarea')
  const menu = page.locator('.chat-more')
  const summary = menu.locator('summary')
  const latest = page.getByRole('button', {name: '回到最新消息 ↓'})
  const screenshot = async name => {
    if (process.env.REPORT_SHOTS)
      await page.screenshot({path: process.env.REPORT_SHOTS + '/chat-' + engine + '-' + name + '.png'})
  }
  async function resize(width, height) {
    await page.setViewportSize({width, height})
    await settle(page)
    assert(await main.evaluate(m => m.scrollWidth <= m.clientWidth + 1), '工作区溢出 ' + width)
  }
  async function checkMenu(size) {
    await summary.press('Enter')
    await menu.locator('div').waitFor()
    await settle(page)
    await visibleTargets(menu.locator('button'), 3, '菜单操作 ' + size)
    await screenshot('menu-' + size)
    await page.keyboard.press('Escape')
    assert(await summary.evaluate(el => !el.parentElement.open && document.activeElement === el))
  }

  await page.setViewportSize({width: 320, height: 568})
  await open('chat', '/m/')
  await input.waitFor()
  await visibleTargets(page.locator('.chat__starter'), 3, '首屏示例')
  await visibleTargets(page.locator('.chat__textarea,.chat__send'), 2, '首屏输入')
  await screenshot('first')
  await resize(568, 320)
  await checkMenu('empty')
  await page.locator('.agent-query summary').click()
  await page.locator('.chat-agent select').selectOption('a1')
  await input.fill('如何申请退款')
  await page.getByText('将输入框问题发给智能体').click()
  assert((await page.locator('.confirm-box').innerText()).includes('「a1」'))
  await page.locator('.confirm-box').getByRole('button', { name: '发送给智能体', exact: true }).click()
  await page.getByText(/检索参考 · 退款说明/).waitFor()
  await input.focus()
  await settle(page)
  await visibleTargets(page.locator('.chat__textarea,.chat__send'), 2, '横屏输入')
  await screenshot('reply')

  const sizes = [[320,568], [390,844], [479,320], [480,320], [568,320], [640,360], [641,360], [812,375], [1366,768]]
  for (const [width, height] of sizes) {
    await resize(width, height)
    assert(await log.evaluate(e => Math.abs(e.scrollHeight - e.scrollTop - e.clientHeight) < 2), '未跟随最新消息 ' + width)
    // 长消息的隐藏播报节点不能把整个工作区向下撑出空白。
    await main.evaluate(m => { m.scrollTop = m.scrollHeight })
    await settle(page)
    await visibleTargets(page.locator('.chat__textarea,.chat__send'), 2, '工作区末尾 ' + width)
    assert(await log.evaluate(e => {
      const rect = e.getBoundingClientRect()
      const top = Math.max(rect.top, e.closest('main').getBoundingClientRect().top)
      return rect.bottom - top >= 88 && e.contains(document.elementFromPoint(rect.left + rect.width / 2, (top + rect.bottom) / 2))
    }), '消息被遮挡 ' + width)
    if ([320,568,641,812].includes(width)) await screenshot('end-' + width)
    await main.evaluate(m => { m.scrollTop = 0 })
    await checkMenu(width)
  }

  await log.evaluate(e => { e.scrollTop = 90 })
  await latest.waitFor()
  for (const [width, height] of [[320,568], [568,320], [641,360]]) {
    await resize(width, height)
    assert(await log.evaluate(e => e.scrollTop < e.scrollHeight / 2), '回看时被拉到底部 ' + width)
    assert(await latest.isVisible())
  }
  await latest.click()
  await latest.waitFor({ state: 'hidden' })
  assert(await log.evaluate(e => document.activeElement === e && e.scrollHeight - e.scrollTop - e.clientHeight < 2))

  await resize(568,320)
  const params = page.locator('.chat__params-toggle')
  await params.click()
  const id = '编号开始-' + 'session-中文-'.repeat(45) + '-编号结束'
  await page.locator('.chat__param-input').first().fill(id)
  await params.click()
  await summary.click()
  const code = menu.locator('code[tabindex="0"]')
  await code.waitFor()
  assert.equal(await code.innerText(), id)
  await visibleTargets(menu.locator('button'), 3, '长编号')
  await code.press('End')
  await page.waitForFunction(() => {
    const el = document.querySelector('.chat-more code')
    return el.scrollHeight - el.scrollTop - el.clientHeight < 2
  })
  await screenshot('id-end')
  await page.keyboard.press('Escape')
  await summary.press('Enter')
  await menu.locator('div').waitFor()
  await settle(page)
  assert.equal(await code.evaluate(el => el.scrollTop), 0)
  await screenshot('id-start')
  await input.focus()
  assert(await menu.evaluate(el => !el.open))
  await verifyExtraction({ page, engine }, screenshot)
}

// 同一条回答重复打开、覆盖确认、空响应重试以及会话切换。仅使用当前浏览器内的合成数据。
async function verifyExtraction({ page, engine }, screenshot) {
  const action = page.locator('.msg__reuse').getByRole('button', {name: '抽取工单'})
  const tool = page.locator('[data-tool="extract"]')
  const field = tool.locator('textarea')
  const submit = tool.locator('.btn--primary')
  const tools = page.locator('.chat__tools > button')
  const draft = '核对工单草稿'
  const requests = []
  const endpoint = u => u.pathname.endsWith('/extract')
  const respond = route => {
    const req = route.request()
    const headers = {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Headers': '*',
      'Access-Control-Allow-Methods': 'POST, OPTIONS',
    }
    if (req.method() === 'OPTIONS') return route.fulfill({headers, json: {}})
    requests.push(req.postDataJSON())
    return route.fulfill({
      headers,
      contentType: 'application/json',
      json: requests.length === 1 ? null : {title: '合成工单', summary: '核对订单号'.repeat(60)},
    })
  }
  await page.route(endpoint, respond)
  try {
    for (let i = 0; i < 2; i++) {
      if (i) await tools.click()
      await action.click()
      await field.waitFor()
      await settle(page)
      assert(await field.evaluate(el => {
        const box = el.getBoundingClientRect()
        const scroll = el.closest('.chat__tools-body').getBoundingClientRect()
        const ring = parseFloat(getComputedStyle(el).outlineOffset) + parseFloat(getComputedStyle(el).outlineWidth)
        return el === document.activeElement && el.value.length > 1000 &&
          el.contains(document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2)) &&
          box.left - ring >= scroll.left - 1 && box.right + ring <= scroll.right + 1 &&
          box.top >= 0 && box.bottom <= innerHeight
      }), '待抽取文本焦点或可见范围')
    }
    await screenshot('extract-open')
    await field.fill(draft)
    await action.click()
    await page.locator('.confirm-box').getByRole('button', {name: '替换工单草稿'}).waitFor()
    await page.keyboard.press('Escape')
    assert.equal(await field.inputValue(), draft)
    assert(await action.evaluate(el => document.activeElement === el))
    assert.deepEqual(requests, [])
    await field.focus()
    // 这个 WebKit 测试环境的 Tab 默认跳过普通按钮，Option+Tab 遍历全部控件。
    await field.press(engine === 'webkit' ? 'Alt+Tab' : 'Tab')
    assert(await submit.evaluate(el => document.activeElement === el))
    for (const [name, feedback] of [
      ['empty', tool.getByRole('alert').filter({hasText: '未返回抽取结果'})],
      ['success', tool.getByText('合成工单', {exact: true})],
    ]) {
      await page.keyboard.press('Enter')
      await feedback.waitFor()
      await settle(page)
      await visibleTargets(submit, 1, '工单重试')
      assert(await submit.evaluate(el => document.activeElement === el))
      assert(await feedback.evaluate(el => {
        const box = el.getBoundingClientRect()
        return el.contains(document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2))
      }), '工单反馈 ' + name)
      await screenshot('extract-' + name)
    }
    assert.deepEqual(requests, [{text: draft}, {text: draft}])
    await page.getByText('新会话', { exact: true }).click()
    assert.equal(await field.inputValue(), '')
    assert.equal(await tool.locator('[data-ticket]').count(), 0)
    const agent = page.locator('.agent-query')
    await agent.locator('summary').click()
    await agent.locator('option[value="a1"]').waitFor({state: 'attached'})
    assert.equal(await agent.locator('select').inputValue(), '')
    await page.getByText('会话记录', { exact: true }).click()
    await page.getByText(/继续会话 · 2 条/).click()
    assert.equal(await field.inputValue(), draft)
    await agent.locator('summary').click()
    await agent.locator('option[value="a1"]').waitFor({state: 'attached'})
    assert.equal(await agent.locator('select').inputValue(), 'a1')
    await page.locator('.chat-more summary').click()
    await page.locator('.chat-more button').last().click()
    await page.locator('.confirm-box').getByRole('button', {name: '清空对话', exact: true}).click()
    assert.equal(await field.inputValue(), '')
    assert.equal(requests.length, 2)
  } finally {
    await page.unroute(endpoint, respond)
  }
}
