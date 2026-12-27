// 仅由本机隔离预览调用。记录每次写请求，回执不确定时不得自动补发。
import assert from 'node:assert/strict'

async function visibleFocus(locator, context) {
  await locator.waitFor()
  // 后续的 click / focus 自带滚动，会掩盖标签栏或刷新导致的第二次跳动。
  const result = await locator.evaluate(async el => {
    await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))
    const r = el.getBoundingClientRect()
    const center = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)
    const main = document.querySelector('#main-content').getBoundingClientRect()
    const frame = el.closest('dialog')?.getBoundingClientRect() || main
    return {
      focused: el === document.activeElement,
      visible: r.top >= frame.top - 1 && r.bottom <= Math.min(innerHeight, frame.bottom) + 1 &&
        r.left >= -1 && r.right <= innerWidth + 1,
      reachable: !!center && el.contains(center),
    }
  })
  assert.deepEqual(result, { focused: true, visible: true, reachable: true }, context)
}

async function checkRow(link, width) {
  await visibleFocus(link, '关闭详情后看得到原行 ' + width)
  const row = await link.evaluate(el => {
    const wrapper = el.closest('.scroll')
    const cell = el.closest('td')
    const tr = el.closest('tr, .task-card')
    const style = getComputedStyle(el)
    const record = tr.getBoundingClientRect()
    const frame = document.querySelector('#main-content').getBoundingClientRect()
    const label = tr.querySelector('input').labels[0]
    const bounds = el.getBoundingClientRect()
    const ring = parseFloat(style.outlineWidth) + parseFloat(style.outlineOffset)
    return {
      recordVisible: record.height > frame.height ||
        (record.top >= frame.top - 1 && record.bottom <= frame.bottom + 1),
      position: cell ? getComputedStyle(cell).position : 'card',
      space: wrapper.getBoundingClientRect().right - bounds.right - ring,
      width: Math.min(bounds.width, label.offsetWidth),
      height: Math.min(bounds.height, label.offsetHeight),
      overflow: wrapper.scrollWidth - wrapper.clientWidth,
      colors: cell ? new Set([...tr.cells].map(td => getComputedStyle(td).backgroundColor)).size : 1,
    }
  })
  assert.equal(row.position, width <= 640 ? 'card' : 'sticky')
  assert(row.space >= -0.5, '操作焦点环被列表裁切 ' + width)
  assert(row.recordVisible, '返回时操作可见但整条任务未展示 ' + width)
  assert.equal(row.colors, 1, '同一记录底色分裂 ' + width)
  if (width <= 640) {
    assert(row.width >= 44 && row.height >= 44, '移动端选择和详情热区过小 ' + width)
    assert(row.overflow <= 1, '移动端整条记录应能在列表中完整展示')
  }
}

async function checkTabs(page) {
  await page.setViewportSize({width: 320, height: 568})
  const rail = page.getByRole('navigation', { name: '工作标签' })
  // 检查新旧路由交接的每次插入，不能等动画结束才检查遮挡。
  const changes = await page.evaluateHandle(() => {
    const main = document.querySelector('#main-content')
    const bar = main.querySelector('.desk-tabs')
    const stats = { pages: 0, overlap: 0, changes: 0 }
    const observer = new MutationObserver(() => {
      const bottom = bar.getBoundingClientRect().bottom
      const pages = [...main.children].filter(el => el !== bar && el.getClientRects().length)
      stats.changes++
      stats.pages = Math.max(stats.pages, pages.length)
      if (pages.some(el => el.getBoundingClientRect().top < bottom - 1)) stats.overlap++
    })
    observer.observe(main, { childList: true })
    return () => { observer.disconnect(); return stats }
  })
  const paths = ['通知中心', '流程记录', '审批待办', '智能体配置']
  for (const label of paths) {
    await page.keyboard.press('Control+k')
    await page.locator('.cmdk__input').fill(label)
    await page.locator('.cmdk__title').filter({hasText: label}).first().click()
    await rail.locator('.active a').filter({hasText: label}).waitFor()
  }
  async function aligned() {
    await page.waitForFunction(() => {
      const rail = document.querySelector('.desk-tabs nav')
      const bounds = rail.getBoundingClientRect()
      const tab = rail.querySelector('.active')?.getBoundingClientRect()
      return tab && tab.left >= bounds.left - 1 && tab.right <= bounds.right + 1
    })
  }
  await aligned()
  assert(await rail.evaluate(el => el.scrollWidth > el.clientWidth && el.scrollLeft > 0))
  await page.setViewportSize({width: 640, height: 568})
  await aligned()
  await page.setViewportSize({width: 320, height: 568})
  await aligned()
  await page.emulateMedia({ reducedMotion: 'no-preference' })
  await page.keyboard.press('Alt+]')
  await rail.locator('.active a').filter({hasText: '我的任务'}).waitFor()
  await aligned()
  const params = new URL(page.url()).searchParams
  assert.equal(params.get('q'), 'review')
  assert.equal(params.get('status'), 'active')
  assert(!params.has('id'))
  await page.locator('[data-task="review-1"]').waitFor()
  const stats = await changes.evaluate(stop => stop())
  await changes.dispose()
  await page.emulateMedia({ reducedMotion: 'reduce' })
  assert(stats.changes >= paths.length, '应观察到主工作区的实际切换')
  assert.deepEqual([stats.pages, stats.overlap], [1, 0], '切页期间只能显示一个业务视图且不覆盖标签栏')
}

async function verifyRecordSwitch(page, open, engine) {
  async function resize(width, locator) {
    await page.setViewportSize({width, height: 600})
    await locator.waitFor()
  }
  const action = page.locator('[data-task="review-6"]')
  await page.setViewportSize({width: 640, height: 600})
  await open('tasks?status=active&q=review&id=review-6')
  await page.locator('.task-card [data-task="review-6"]').waitFor({state: 'attached'})
  await page.getByRole('dialog', {name: '任务详情'}).getByText('取消任务', {exact:true}).waitFor()
  await page.keyboard.press('Escape')
  await visibleFocus(action, '从任务详情回到卡片')
  await resize(641, page.locator('tr [data-task="review-6"]'))
  await visibleFocus(action, '卡片换为表格时跟随原任务')
  const pick = page.getByLabel('选择任务 review-6', {exact:true})
  await pick.press('Space')
  assert(await pick.isChecked())
  await resize(640, page.locator('.task-card [data-task="review-6"]'))
  await visibleFocus(pick, '表格换为卡片时保持勾选焦点')
  assert(await pick.isChecked())
  const info = page.locator('.task-card').filter({has: action}).locator('summary')
  await info.press('Enter')
  await page.locator('.task-card__facts:visible').getByText(/任务 ID review-6/).waitFor()
  await page.waitForFunction(() => {
    const details = document.querySelector('.task-card details[open]')
    const main = document.querySelector('#main-content').getBoundingClientRect()
    const rect = details?.getBoundingClientRect()
    return rect && rect.top >= main.top - 1 && rect.bottom <= main.bottom + 1
  })
  if (process.env.REPORT_SHOTS)
    await page.screenshot({path: process.env.REPORT_SHOTS + '/tasks-' + engine + '-expanded.png'})
  await resize(641, page.locator('tr [data-task="review-6"]'))
  await visibleFocus(action, '桌面无折叠入口时回到原对象详情')
  const search = page.getByLabel('搜索任务 ID 或类型')
  await search.focus()
  await resize(320, page.locator('.task-card [data-task="review-6"]'))
  assert(await search.evaluate(el => el === document.activeElement), '不能把焦点从搜索框抢走')

  await open('approvals?id=T-2')
  const back = page.getByRole('button', {name: '← 返回待办列表', exact: true})
  await back.click()
  const review = page.locator('[data-review="T-2"]')
  await visibleFocus(review, '返回原审批卡片')
  await resize(641, page.locator('tr [data-review="T-2"]'))
  await visibleFocus(review, '审批卡片换为表格时保持核对入口')
  const summary = page.getByRole('button', {name: /^查看摘要 T-2/})
  await summary.focus()
  await resize(390, page.locator('.task-card [data-review="T-2"]'))
  await visibleFocus(summary, '审批表格换为卡片时保持摘要入口')
  await page.keyboard.press('Enter')
  await page.locator('dialog.sheet[open]').waitFor()
  await resize(800, page.locator('tr [data-review="T-2"]'))
  assert(await page.locator('dialog.sheet[open]').evaluate(el => el.contains(document.activeElement)))
  await page.keyboard.press('Escape')
  await page.locator('dialog.sheet[open]').waitFor({state:'hidden'})
  await visibleFocus(summary, '切换布局后关闭摘要仍回到同一任务')
}

export async function verifyTaskActions(page, open, engine) {
  const routePattern = /\/async\/tasks(?:[/?].*)?$/
  const rows = Array.from({length: 9}, (_, index) => ({
    taskId: 'review-' + (index + 1), kind: 'report', status: 'PENDING',
    createdAt: '2026-12-26T08:00:00Z', updatedAt: '2026-12-26T09:00:00Z',
  }))
  const calls = []
  let release
  const paused = new Promise(resolve => { release = resolve })
  const handler = async route => {
    const request = route.request()
    const reply = (json, status = 200) => route.fulfill({
      status, json,
      headers: {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Headers': '*',
        'Access-Control-Allow-Methods': 'GET, DELETE, OPTIONS',
      },
    })
    if (request.method() === 'OPTIONS') return reply({})
    const id = new URL(request.url()).pathname.split('/async/tasks')[1].slice(1)
    const job = rows.find(row => row.taskId === id)
    if (request.method() === 'GET') return !id ? reply(rows) : job ? reply(job) : reply({}, 404)
    calls.push([request.method(), id])
    if (request.method() !== 'DELETE' || !job) return reply({}, 400)
    if (id === 'review-5') await paused
    job.status = 'CANCELLED'
    job.error = 'cancelled by user'
    // 另一会话先取消，服务端对已结束的这条任务返回 404。
    return id === 'review-2' ? reply({}, 404) : reply({ taskId: id, cancelled: true })
  }
  await page.route(routePattern, handler)
  const drawer = page.getByRole('dialog', { name: '任务详情' })
  const confirmation = page.locator('dialog.confirm-box[open]')
  const source = n => page.locator('[data-task="review-' + n + '"]')
  const cancel = drawer.getByRole('button', { name: '取消任务', exact: true })
  async function shot(name) {
    if (process.env.REPORT_SHOTS)
      await page.screenshot({path: process.env.REPORT_SHOTS + '/tasks-' + engine + '-' + name + '.png'})
  }
  async function escape(modal) {
    await page.keyboard.press('Escape')
    await modal.waitFor({state: 'hidden'})
  }
  try {
    for (const [width, height] of [[320,568], [568,320], [640,720], [641,720], [1366,768]]) {
      await page.setViewportSize({width, height})
      await open('tasks?status=active&q=review')
      await source(7).click()
      await cancel.waitFor()
      await escape(drawer)
      await checkRow(source(7), width)
      await shot('return-' + width)
    }
    await page.setViewportSize({width: 320, height: 568})
    await open('tasks?status=active&q=review&id=review-8')
    await cancel.waitFor()
    await source(8).waitFor({state: 'attached'})
    await escape(drawer)
    await checkRow(source(8), 320)
    await shot('deep-link')
    await source(7).click()
    await cancel.click()
    await visibleFocus(confirmation.getByRole('button', {name: '保留任务'}), '默认保留任务')
    await escape(confirmation)
    await visibleFocus(cancel, '放弃取消后留在详情')
    assert.deepEqual(calls, [])
    await cancel.click()
    await confirmation.getByRole('button', {name: '确认取消任务'}).click()
    await drawer.locator('[data-status="CANCELLED"]').waitFor()
    await visibleFocus(drawer.getByText(/已收到取消回执/), '取消后回执可见')
    await shot('cancel')
    await escape(drawer)
    await checkRow(source(8), 320)
    assert.deepEqual(calls, [['DELETE', 'review-7']])

    await source(5).click()
    await cancel.click()
    await confirmation.getByRole('button', {name: '确认取消任务'}).click()
    await visibleFocus(drawer.getByText('正在提交取消请求…'), '等待回执时提供进度')
    await escape(drawer)
    await visibleFocus(source(5), '先关闭详情，暂回未刷新行')
    release()
    await page.waitForFunction(() => document.activeElement?.dataset.task === 'review-6')
    await visibleFocus(source(6), '回执迟到，刷新后定位相邻项')

    for (const id of [2, 3]) {
      const pick = page.getByLabel('选择任务 review-' + id, {exact: true})
      await pick.locator('..').click({position: {x: 3, y: 3}})
      assert(await pick.isChecked(), '点击选择框外围应能选中')
    }
    await page.getByRole('button', {name: '取消进行中的任务（2）'}).click()
    await visibleFocus(confirmation.getByRole('button', {name: '保留任务'}), '批量操作默认保留')
    await confirmation.getByRole('button', {name: '批量取消'}).click()
    const result = page.locator('.receipts > [role=status]')
    await result.getByText('待核对 1 项').waitFor()
    assert.match(await result.innerText(), /已确认 1 项/)
    await visibleFocus(result, '部分失败也能看到结果')
    await shot('mixed')
    await page.locator('.receipts > details > summary').click()
    const receipt = page.locator('[data-receipt="review-2"]')
    await receipt.click()
    await drawer.locator('[data-status="CANCELLED"]').waitFor()
    assert.equal(new URL(page.url()).searchParams.get('id'), 'review-2')
    await escape(drawer)
    await visibleFocus(receipt, '查看回执后返回原记录')
    assert.deepEqual(calls, [7, 5, 2, 3].map(id => ['DELETE', 'review-' + id]))
    await checkTabs(page)
    await shot('tabs')
    await verifyRecordSwitch(page, open, engine)
  } finally {
    release()
    await page.unroute(routePattern, handler)
  }
}
