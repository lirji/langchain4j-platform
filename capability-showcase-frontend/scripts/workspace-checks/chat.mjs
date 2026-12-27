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
}
