// 仅运行于本机独立 Vite。业务请求均拦截，测试凭据绝不提交给实际服务。
import assert from 'node:assert/strict'
import { origin, scenario } from './workspace-fixture.mjs'
import './workspace-guardrails.mjs'
import { verifyShortChat } from './workspace-checks/chat.mjs'
import { verifyCopy } from './workspace-checks/copy.mjs'
import { verifyTaskActions } from './workspace-checks/tasks.mjs'

scenario('通知预览边界、配置列表键盘与焦点', async ({ page, open }) => {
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
})

scenario('任务编号和整条记录的复制拒绝、兼容处理与迟到反馈', verifyCopy, {suite: '--copy', many: true})

scenario('任务卡片、延迟回执、部分失败和工作标签', async ({ page, open, engine }) => {
  await verifyTaskActions(page, open, engine)
}, { suite: '--tasks' })

scenario('任务详情跨页前后项和返回焦点', async ({ page, open }) => {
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
}, { browsingTasks: true })

scenario('插件搜索、状态和页内目录', async ({ page, open }) => {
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
})

scenario('首页偏好、通知跳转、模型排查和任务搜索', async ({ page, open, calls }) => {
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
  const shortcutHelp = options.getByRole('button', { name: '快捷键帮助' })
  assert(await shortcutHelp.evaluate(el => {
    const rect = el.getBoundingClientRect()
    return rect.bottom <= innerHeight && el.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2))
  }), '横屏展开后末项应可直接点击')
  if (process.env.REPORT_SHOTS) await page.screenshot({ path: process.env.REPORT_SHOTS + '/options568.png' })
  await shortcutHelp.click()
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
  const shortcuts = page.getByRole('navigation', { name: '常用操作' })
  assert.equal(await shortcuts.getByRole('link').count(), 4)
  assert(await shortcuts.evaluate(el => el.scrollWidth <= el.clientWidth))
  await page.getByRole('button', { name: /全部操作/ }).click()
  assert.equal(await shortcuts.getByRole('link').count(), 7)
  await shortcuts.getByRole('link', { name: '通知中心' }).click()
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
  await page.locator('.model-filter small').getByText('当前模型', { exact: true }).waitFor()
  await page.locator('.model-filter strong').getByText('beta', { exact: true }).waitFor()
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
})

scenario('模型路由恰好满页时没有空白下一页', async ({ page, open }) => {
  await page.setViewportSize({ width: 1280, height: 720 })
  await open('studio')
  await page.getByRole('button', { name: '新建', exact: true }).click()
  const picker = page.getByRole('group', { name: '模型路由', exact: true })
  await picker.locator('option[value="r49"]').waitFor({ state: 'attached' })
  assert.equal(await picker.getByText('下一页').count(), 0)
}, { routeCount: 50 })

scenario('第 51 个模型路由可翻页，特殊字符可搜索', async ({ page, open, calls }) => {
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
})

scenario('智能体配置切换、调试和取消', async ({ page, open, calls }) => {
  await page.setViewportSize({ width: 390, height: 844 })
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
})

scenario('应用发布和密钥操作边界', async ({ page, open, calls, writes }) => {
  await page.setViewportSize({ width: 390, height: 844 })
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
})

scenario('集合跨页操作和有效反馈回执', async ({ page, open, calls }) => {
  await page.setViewportSize({ width: 390, height: 844 })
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
})

scenario('缺少原始输入的检索反馈回执不能报成功', async ({ page, open, calls }) => {
  await open('libraries')
  await page.getByRole('button', { name: /验收集合/ }).click()
  await page.getByRole('button', { name: '检索对比', exact: true }).click()
  await page.getByPlaceholder('测试问题').fill('未命中测试')
  await page.getByRole('button', { name: '运行对比' }).click()
  await page.getByText(/检索问题 · 未命中测试/).waitFor()
  assert(!calls.some((u) => u.pathname.endsWith('/feedback')))
  await page.getByRole('button', { name: '提交检索反馈' }).click()
  await page.getByRole('alert').filter({ hasText: '未收到匹配的反馈回执' }).waitFor()
  assert.equal(await page.getByText(/反馈已记录/).count(), 0)
}, { incompleteFeedback: true })

scenario('上传与检索间导航、检索结果上下文', async ({ page, open }) => {
  await page.setViewportSize({ width: 390, height: 844 })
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
  await page.getByRole('navigation', { name: '知识库功能' }).getByText('知识检索').click()
  await page.getByLabel('检索查询').fill('退款政策')
  await page.getByRole('button', { name: '检索', exact: true }).click()
  await page.getByText('检索结果 · 退款政策').waitFor()
  await page.getByLabel('检索查询').fill('新问题')
  await page.getByText(/输入已更改/).waitFor()
})

scenario('用量、模型费用排行、失败追查', async ({ page, open }) => {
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
})

scenario('操作审计刷新必须读取同一批', async ({ page, open, calls }) => {
  await open('operations')
  await page.getByRole('button', { name: '操作审计', exact: true }).click()
  const audit = page.locator('section').filter({ has: page.getByRole('heading', { name: '操作审计' }) })
  const refresh = audit.getByRole('button', { name: '刷新本批', exact: true })
  await refresh.waitFor()
  const batches = () => calls.filter(u => u.pathname.endsWith('/events'))
  const before = batches().at(-1)
  assert.equal(before?.searchParams.get('offset'), '0')
  const count = batches().length
  const reloaded = page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/events'))
  await refresh.click()
  await reloaded
  assert.equal(batches().length, count + 1)
  assert.equal(batches().at(-1).search, before.search)
})

scenario('配额、本人申请和调用链', async ({ page, open }) => {
  await open('operations')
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
})

scenario('接入检查只读权限', async ({ page, open, calls }) => {
  await open('readiness')
  await page.getByRole('button', { name: '重新检查' }).click()
  const quota = page.locator('.check-row').filter({ hasText: '个人请求配额' })
  await quota.locator('.check-state').getByText('接近上限', { exact: true }).waitFor()
  const model = page.locator('#models tbody tr').filter({ has: page.getByText('demo', { exact: true }) })
  await model.locator('td[data-label="成功率"]').getByText('75.0%', { exact: true }).waitFor()
  assert(
    await page.locator('.work').evaluate((el) => el.scrollWidth <= el.clientWidth + 2),
    'readiness overflow',
  )
  assert(!calls.some((u) => u.pathname.includes('/probe')))
})

scenario('未发布资产按需关注项过滤，检查行在各断点完整显示', async ({ page, open, calls }) => {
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
}, { noReleases: true })

scenario('成员授权、审批草稿与身份隔离', async ({ page, open, calls }) => {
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
    assert.equal(await page.locator('.inbox button[data-review][aria-label^="核对任务"]').count(), 1)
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
    assert.equal(await page.locator('.inbox [data-review]').count(), 1)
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
})

scenario('审批长意见确认和跨业务模块离开保护', async ({ page, calls, engine }) => {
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
      }), '标题、说明起点和操作应同时可见')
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
  assert(!calls.some(u => u.pathname.endsWith('/complete')))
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
  assert(await comment.evaluate(el => el === document.activeElement))
  await switchToChat()
  await confirmation.getByRole('button', { name: '放弃意见并离开' }).click()
  await page.waitForURL('**/m/chat')
  await page.locator('.chat__textarea').waitFor()
  assert.equal(await comment.count(), 0)
}, { suite: '--confirmations' })

scenario('多页调用、通知、审批和流程记录', async ({ page, open }) => {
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
    assert.equal(await page.locator('.inbox button[data-review][aria-label^="核对任务"]').count(), 3)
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
}, { many: true })

scenario('固定标签、对比模型和键盘切换', async ({ page, open, calls }) => {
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
})

scenario('智能体会话、恢复和身份隔离', async ({ page }) => {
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
})

scenario('短屏会话、长编号和横竖屏回看', verifyShortChat, { suite: '--chat', hasTouch: true, longAnswer: true })

scenario('长回答回看和导出菜单', async ({ page, open }) => {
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
}, { longAnswer: true })

scenario('模型排查链接刷新和返回保留对应报表范围', async ({ page, open, calls }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  for (const days of ['7', '30']) {
    await open('operations')
    await page.getByLabel('统计范围').selectOption(days)
    await button('按模型').click()
    await button('排查模型 beta').click()
    await page.locator('.model-filter strong').getByText('beta').waitFor()
    const url = new URL(page.url())
    for (const [key, value] of Object.entries({ panel: 'logs', failures: 'true', model: 'beta', days })) {
      assert.equal(url.searchParams.get(key), value)
    }
    calls.length = 0
    await open('operations' + url.search)
    await page.locator('.model-filter strong').getByText('beta').waitFor()
    await page.getByText(/本批没有匹配/).waitFor()
    const request = calls.filter(u => u.pathname.endsWith('/events')).at(-1)
    assert.equal(request.searchParams.get('model'), 'beta')
    assert.equal(request.searchParams.get('days'), days)
    await page.getByLabel('失败范围').selectOption('1')
    await button('查看所有模型').click()
    await page.waitForFunction(() => !new URLSearchParams(location.search).has('model'))
    await button('全部调用').click()
    await page.waitForFunction(() => !new URLSearchParams(location.search).has('failures'))
    assert(!new URL(page.url()).searchParams.has('days'))
    await button('调用概览').click()
    await button('排查模型 beta').waitFor()
    assert.equal(await page.getByLabel('统计范围').inputValue(), days)
  }
})

scenario('对话模式在小屏可见，历史、键盘和返回不丢草稿', async ({ page, open }) => {
  await page.setViewportSize({ width: 320, height: 800 })
  await open('chat.memory?source=check', '/m/chat/')
  const input = page.getByLabel('输入消息', { exact: true })
  const rail = page.locator('.chat__rail')
  const selected = rail.locator('[aria-selected=true]')
  const checkMode = async () => {
    await page.waitForURL('**/m/chat/chat.memory?source=check')
    await page.waitForFunction(() => {
      const rail = document.querySelector('.chat__rail')
      if (!rail) return false
      const box = rail.getBoundingClientRect()
      const tab = rail.querySelector('[aria-selected=true]')
      const bounds = tab.getBoundingClientRect()
      return tab.textContent.includes('长期记忆') && bounds.left >= box.left - 1 && bounds.right <= box.right + 1
    })
  }
  for (const width of [320, 390, 640, 320]) {
    await page.setViewportSize({ width, height: 800 })
    await checkMode()
  }
  // 连续跨过可全部显示的宽度，中间不等一帧，覆盖 scrollLeft 被浏览器归零的情况。
  for (let attempt = 0; attempt < 3; attempt++) {
    await page.setViewportSize({ width: 640, height: 800 })
    await page.setViewportSize({ width: 320, height: 800 })
    await checkMode()
  }
  if (process.env.REPORT_SHOTS)
    await page.screenshot({ path: process.env.REPORT_SHOTS + '/chat-rail-320.png' })
  await input.fill('待发送的消息')
  await rail.getByText('同步', { exact: true }).click()
  await page.waitForURL('**/m/chat/chat.sync?source=check')
  await page.goBack()
  await checkMode()
  assert.equal(await input.inputValue(), '待发送的消息')
  await page.getByRole('button', { name: '新会话' }).click()
  await selected.press('Home')
  await page.waitForURL('**/m/chat/chat.sync?source=check')
  await page.getByRole('button', { name: '会话记录' }).click()
  await page.getByRole('button', { name: /继续会话/ }).click()
  await checkMode()
  assert.equal(await input.inputValue(), '待发送的消息')
  assert(!(await page.title()).includes('待发送的消息'))
  await page.reload()
  await checkMode()
})

scenario('键盘选择智能体模式和多模态能力，切换后保留输入和文件', async ({ page, open }) => {
  await page.setViewportSize({ width: 320, height: 800 })
  await open('agent', '/m/')
  const goal = page.getByLabel('目标输入', { exact: true })
  assert((await goal.boundingBox()).y < 500)
  await goal.fill('保持这个目标')
  await page.locator('.ag__chooser summary').press('Enter')
  await page.keyboard.press('Tab')
  const modes = page.locator('.ag__mode')
  for (const [key, index] of [['End', -1], ['Home', 0], ['ArrowRight', 1], ['ArrowLeft', 0]]) {
    await page.keyboard.press(key)
    assert(await modes.nth(index).evaluate(el => el === document.activeElement && el.getAttribute('aria-pressed') === 'true'))
  }
  assert.equal(await goal.inputValue(), '保持这个目标')
  await open('multimodal', '/m/')
  const groups = page.getByRole('group', { name: '输入类型' })
  const file = page.locator('#media-panel-image input[type=file]')
  await file.setInputFiles({ name: '本地图片.png', mimeType: 'image/png', buffer: Buffer.from('png') })
  const tab = page.locator('.mm__opt[aria-selected=true]:visible')
  await tab.press('ArrowRight')
  const text = page.locator('#media-panel-image textarea').first()
  await text.fill('待处理的输入')
  await groups.getByText('图像').press('End')
  assert(await page.locator('#media-panel-voice').isVisible())
  await groups.getByText('语音').press('Home')
  assert.equal(await text.inputValue(), '待处理的输入')
  await tab.press('Home')
  assert.equal(await file.evaluate(el => el.files[0]?.name), '本地图片.png')
  await tab.press('Tab')
  assert(await page.locator('#media-panel-image').evaluate(el => el.contains(document.activeElement)))
})

scenario('退款提交取消、异常回执、原单核对与流程编号校验', async ({ page, open }) => {
  const button = name => page.getByRole('button', { name, exact: true })
  const starts = []
  const checks = []
  await page.route('**/workflow/refund/start', r => {
    starts.push(r.request().postDataJSON())
    return r.fulfill({ json: { error: '未取得完整回执' } })
  })
  await page.route('**/workflow/refund/receipt', r => {
    checks.push(r.request().postDataJSON())
    return r.fulfill({ json: { instanceId: 'F-1', status: 'WAITING_APPROVAL', taskId: 'T-1' } })
  })
  await open('workflow.refund.start', '/m/workflow/')
  const message = '订单100，商品破损，申请退款'
  const field = page.locator('#refund-message')
  await field.fill(message)
  await button('核对并提交申请').click()
  await page.getByRole('dialog').getByText(new RegExp(message)).waitFor()
  await page.keyboard.press('Escape')
  assert.equal(starts.length, 0)
  assert.equal(await field.inputValue(), message)
  await field.press('Control+Enter')
  await button('提交退款申请').click()
  await button('核对原申请回执').waitFor()
  assert(await field.isDisabled())
  assert.equal(starts[0].message, message)
  assert(starts[0].dedupeId)
  await button('核对原申请回执').click()
  await page.getByText('等待审批', { exact: true }).waitFor()
  assert.equal(starts.length, 1)
  assert.deepEqual(checks, starts)
  await page.getByText('跟踪此流程 →').click()
  await page.locator('#flow-id').waitFor()
  assert.equal(await page.locator('#flow-id').inputValue(), 'F-1')
  let instanceId = 'F-2'
  await page.route('**/workflow/instances/F-1', r => r.fulfill({ json: { instanceId, status: 'COMPLETED', reply: '已处理' } }))
  await button('查询流程').click()
  await page.getByText(/返回的流程编号或状态不匹配/).waitFor()
  assert.equal(await page.getByText('已处理', { exact: true }).count(), 0)
  instanceId = 'F-1'
  await button('查询流程').click()
  await page.getByText('已处理', { exact: true }).waitFor()
  await page.locator('#flow-id').fill('F-3')
  assert.equal(await page.getByText('已处理', { exact: true }).count(), 0)
})

scenario('开发者模块目录跳转、展开和返回不重置表单', async ({ page, open }) => {
  await page.setViewportSize({ width: 320, height: 800 })
  const nav = page.getByRole('navigation', { name: '模块目录' })
  for (const [path, last] of [
    ['workflow', '④ 危险区'], ['channel', '入站事件'], ['interop-eval', '评测 Eval'], ['tasks', '会话任务时间线'],
  ]) {
    await open(path, '/m/')
    await nav.getByRole('button', { name: last, exact: true }).press('Enter')
    await page.waitForFunction(() => document.activeElement.matches('.wb-sec, .mon__timeline'))
    const section = page.locator('.wb-sec:focus, .mon__timeline:focus')
    assert((await section.boundingBox()).y < 760)
    await section.getByText('返回目录').press('Enter')
    await page.waitForFunction(() => document.activeElement.classList.contains('module-directory'))
    if (path === 'workflow') {
      const first = page.locator('.wb-sec').first()
      const field = first.locator('textarea').first()
      await field.fill('待核对的退款')
      await first.locator('.wb-sec__toggle').click()
      assert(!await field.isVisible())
      await nav.getByRole('button').first().click()
      assert.equal(await field.inputValue(), '待核对的退款')
      await page.getByRole('button', { name: '刷新待办', exact: true }).click()
      await nav.getByText('最近结果').click()
      await page.waitForFunction(() => document.activeElement.classList.contains('wb-sec__body'))
    }
  }
})

scenario('业务菜单全入口的八档宽度和主栏边距', async ({ page, open }) => {
  await open('tasks')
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
})

scenario('手机与触屏平板的相邻操作可独立点击', async ({ page, open }) => {
  // 检查浏览器实际分配的热区，并采样靠近边缘的落点，防止图标层或相邻链接截获点击。
  const hitArea = async (locator) => {
    await locator.first().waitFor()
    for (const target of await locator.all()) {
      await target.evaluate((el) => el.scrollIntoView({ block: 'center', inline: 'center' }))
      const result = await target.evaluate((el) => {
        const { x, y, width, height } = el.getBoundingClientRect()
        const center = x + width / 2
        const row = y + height / 2
        const points = [[center, row], [x + 4, row], [x + width - 4, row], [center, y + 4], [center, y + height - 4]]
        const hits = points.every(([left, top]) => el.contains(document.elementFromPoint(left, top)))
        return { width, height, hits, label: el.ariaLabel || el.textContent.trim() }
      })
      assert(result.width >= 44 && result.height >= 44 && result.hits, JSON.stringify(result))
    }
  }
  for (const width of [320, 390, 641]) {
    await page.setViewportSize({ width, height: 850 })
    await open('tasks')
    assert(await page.evaluate(() => matchMedia('(pointer: coarse)').matches))
    await hitArea(page.locator('label.task-select'))
    await hitArea(page.locator('main .toolbar select'))
    if (width === 641) {
      const list = page.getByLabel('任务列表', { exact: true })
      assert(await list.evaluate(el => el.scrollWidth <= el.clientWidth + 1), '更新日期被固定操作列遮挡')
    }
    await hitArea(page.locator('.header__menu, .header__search, .bell > button, .authctl__btn, .header__more-btn'))
    await open('notifications')
    await hitArea(page.locator('button.batch'))
    await hitArea(page.locator('main .work-tabs button'))
    await open('approvals')
    await hitArea(page.locator('.wf__summary'))
    await open('libraries')
    await hitArea(page.locator('main .link:visible'))
    await open('chat.extract', '/m/chat/')
    const presets = page.locator('main .btn--chip')
    await hitArea(presets)
    await presets.nth(1).tap()
    assert.match(await page.getByLabel(/待抽取文本/).inputValue(), /支付失败/)
    await hitArea(page.locator('main .btn--chip'))
  }
  await page.setViewportSize({ width: 1024, height: 850 })
  await open('rag.upload.file.shared', '/m/rag/')
  await hitArea(page.locator('.crumbs a'))
  assert(await page.locator('.crumbs__li').evaluateAll(items =>
    items.length === 3 && items.every(el => el.scrollWidth <= el.clientWidth + 1)
  ), '面包屑链接和分隔符互相挤压')
}, { hasTouch: true })
