// 通过 verify-workspace.mjs 运行。用真实浏览器的键盘、焦点、路由与请求记录验证操作边界。
import assert from 'node:assert/strict'
import { scenario } from './workspace-fixture.mjs'

const button = (page, name) => page.getByRole('button', { name, exact: true })
const tenant = '示例组织'
const uploadedAt = '2026-12-25T09:10:11.123456789Z'

// 主动放行响应，避免依赖电脑性能和任意的睡眠时长。
function barrier() {
  let release
  const wait = new Promise(resolve => { release = resolve })
  return { wait, release }
}

scenario('五种删除或取消均可用 Esc 放弃，重新按快捷键确认只发送一次', async ({ page, open }) => {
  const writes = []
  await page.route('**/rag/documents/id-2', route => route.fulfill({
    json: { docId: 'id-2', tenantId: tenant, uploadedAt, version: 7 },
  }))
  await page.route('**/*', route => {
    if (route.request().method() !== 'DELETE') return route.fallback()
    const url = new URL(route.request().url())
    writes.push(url)
    const json = url.pathname === '/rag/documents/id-2'
      ? { docId: 'id-2', deleted: true } : { tenantId: tenant, removed: 0 }
    return route.fulfill({ json })
  })
  const cases = [
    ['chat/memory.profile.clear', '清除全部画像', '/memory/profile'],
    ['chat/chat.cache.clear', '清空租户缓存', '/chat/cache'],
    ['rag/rag.documents.delete', '删除文档', '/rag/documents/id-2'],
    ['agent/agent.tasks.cancel', '取消任务', '/agent/tasks/id-3'],
    ['tasks/async.cancel', '取消任务', '/async/tasks/id-4'],
  ]
  for (const [i, [path, label, expected]] of cases.entries()) {
    await open(path, '/m/')
    const input = page.locator('.dynform input')
    if (i > 1) await input.fill('id-' + i)
    else assert.equal(await input.count(), 0)
    const action = button(page.locator('.runner__actions'), label)
    await action.click()
    const dialog = page.getByRole('dialog', { name: '请核对操作' })
    const detail = await dialog.innerText()
    assert(detail.includes(tenant) && detail.includes('管理员'))
    if (i > 1) assert(detail.includes('id-' + i))
    if (i === 0) assert(detail.includes('全部会话'))
    await page.keyboard.press('Escape')
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(writes.length, i)
    await action.press('Control+Enter')
    await dialog.waitFor()
    assert.equal(writes.length, i)
    const response = page.waitForResponse(r => r.request().method() === 'DELETE')
    await button(dialog, '确认' + label).click()
    await response
    await action.waitFor()
    assert.equal(writes.length, i + 1)
    assert.equal(writes[i].pathname, expected)
    assert(!writes[i].searchParams.has('chatId'))
  }
})

scenario('删除文档锁定已确认版本，拒绝不同租户及错误回执', async ({ page, open }) => {
  const requests = []
  const document = { tenantId: tenant, docId: 'legal-1', version: 8, uploadedAt }
  await page.route('**/rag/documents/*', route => {
    if (route.request().method() === 'GET') return route.fulfill({ json: document })
    requests.push(new URL(route.request().url()))
    return route.fulfill(requests.length === 1
      ? { status: 412, json: { code: 'document_version_conflict' } }
      : { json: { deleted: true, docId: 'other' } })
  })
  await open('rag/rag.documents.delete', '/m/')
  await page.locator('.dynform input').fill(document.docId)
  const remove = button(page, '删除文档')
  for (const [version, message] of [[8, '文档已更新，本次未删除'], [9, '未收到与该文档匹配的删除回执']]) {
    document.version = version
    await remove.click()
    await page.getByRole('dialog').getByText('版本 ' + version + ' · 上传时间').waitFor()
    await button(page, '确认删除文档').click()
    await page.getByText(message).waitFor()
    const query = requests.at(-1).searchParams
    assert.equal(query.get('expectedVersion'), String(version))
    assert.equal(query.get('expectedUploadedAt'), uploadedAt)
  }
  document.tenantId = 'other'
  await remove.click()
  await page.getByText('无法核实该租户的文档编号与版本').waitFor()
  assert.equal(requests.length, 2)
  assert.equal(await page.getByRole('dialog').count(), 0)
})

scenario('对话工具按用户读写画像，拒绝 HTTP 200 错误体，允许清除零条', async ({ page, open }) => {
  const calls = []
  await page.route('**/memory/profile*', route => {
    const req = route.request()
    calls.push([req.method(), new URL(req.url()).search])
    if (req.method() === 'GET') return route.fulfill({ json: { label: '用户偏好' } })
    return route.fulfill({ json: calls.length === 2 ? { error: 'feature disabled' } : { tenantId: tenant, removed: 0 } })
  })
  await open('chat/chat.memory', '/m/')
  await button(page, '管理记忆').click()
  const tools = page.locator('.chat__memory')
  await button(tools, '查看画像').click()
  await tools.getByText(/用户偏好/).waitFor()
  await button(tools, '清除画像').click()
  await page.getByRole('dialog').getByText(/全部会话/).waitFor()
  await button(page, '取消').click()
  assert.deepEqual(calls, [['GET', '']])
  await button(tools, '清除画像').click()
  await button(page, '确认清除全部画像').click()
  await tools.locator('[data-mem-error]').waitFor()
  assert.equal(await tools.getByText(/已清除/).count(), 0)
  await button(tools, '清除画像').click()
  await button(page, '确认清除全部画像').click()
  await tools.getByText('已清除 0 条记忆').waitFor()
  assert.deepEqual(calls, [['GET', ''], ['DELETE', ''], ['DELETE', '']])
})

scenario('草稿冲突保留原文与修订号，明确合并后才能保存，保存期间锁定输入', async ({ page, open }) => {
  const row = {
    id: 'c1', documentId: 'doc1', status: 'DRAFT', version: 1,
    draft: { title: '原稿', content: '旧版', checks: [{ question: '何时退款', requiredText: '三天' }] },
  }
  const latest = { ...row, version: 2, draft: { ...row.draft, content: '其他人修改', category: '服务政策' } }
  const saved = []
  const saving = barrier()
  await page.route('**/rag/operations/candidates**', async route => {
    const req = route.request()
    if (req.method() === 'GET') return route.fulfill({ json: req.url().includes('?') ? [row] : latest })
    const body = req.postDataJSON()
    saved.push(body)
    if (saved.length === 1) return route.fulfill({ status: 409, json: {} })
    await saving.wait
    return route.fulfill({ json: { ...latest, version: 3, draft: body.draft } })
  })
  await page.setViewportSize({ width: 1280, height: 720 })
  await open('review')
  const click = name => button(page, name).click()
  await click('查看修订候选')
  await click('原稿 · 草稿')
  await click('编辑草稿')
  const form = page.getByRole('form', { name: '知识草稿' })
  const field = form.locator('textarea').first()
  await field.fill('本地基于修订一')
  assert.equal(await button(page, '编辑草稿').count(), 0)
  await click('取消编辑')
  await click('取消')
  await page.getByRole('navigation', { name: '知识库功能' }).getByText('数据源同步').click()
  await click('取消')
  assert.equal(await field.inputValue(), '本地基于修订一')
  await click('保存草稿')
  const alert = form.getByRole('alert').filter({ hasText: '编辑内容已保留' })
  await alert.waitFor()
  await page.waitForFunction(() => {
    const area = document.activeElement
    const box = area?.querySelector('[role=alert]')?.getBoundingClientRect()
    return area?.matches('.draft-actions') && box?.top >= 0 && box.bottom <= innerHeight
  })
  if (process.env.REPORT_SHOTS) await page.screenshot({ path: process.env.REPORT_SHOTS + '/revision-conflict.png' })
  await click('比较最新版本')
  await button(page, '合并到草稿').waitFor()
  assert.equal(await field.inputValue(), '本地基于修订一')
  assert(await button(page, '保存草稿').isDisabled())
  assert(await button(page, '合并到草稿').isDisabled())
  await page.getByLabel('正文冲突').selectOption('local')
  await click('合并到草稿')
  try {
    await click('保存草稿')
    await button(page, '正在保存…').waitFor()
    assert.equal(await form.locator('input:enabled, textarea:enabled').count(), 0)
  } finally {
    saving.release()
  }
  await page.getByText(/修订 3 · 文档/).waitFor()
  assert.deepEqual(saved.map(entry => entry.expectedVersion), [1, 2])
  assert.equal(saved[1].draft.content, '本地基于修订一')
  assert.equal(saved[1].draft.category, '服务政策')
  await click('原稿 · 草稿')
  await page.getByText(/修订 3 · 文档/).waitFor()
})

scenario('通知自动刷新保留焦点与快照，暂停标记并能追到第十一条模型告警', async ({ page, open }) => {
  const models = Array.from({ length: 11 }, (_, i) => ({
    label: 'model-' + i, calls: 30, failures: 20 - i, elapsed: 800, tokens: 3, measured: i % 2, priced: 0, usd: 0,
  }))
  await page.route('**/summary?group=model*', route => route.fulfill({ json: models }))
  await open('notifications')
  await page.getByText(/已收录 10 \/ 11/).waitFor()
  const entries = page.locator('.entries')
  const ids = () => entries.locator('[data-notice]').evaluateAll(links => links.map(el => el.dataset.notice))
  const before = await ids()
  assert(before.length)
  const focused = () => page.evaluate(() => document.activeElement.dataset.notice)
  const quota = barrier()
  await page.route('**/quota*', async route => {
    await quota.wait
    return route.fallback()
  })
  try {
    await entries.locator('[data-notice]').first().focus()
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
    await page.getByText(/正在更新，暂时显示上次结果/).waitFor()
    assert.deepEqual(await ids(), before)
    assert.equal(await focused(), before[0])
    assert(await page.locator('.batch').isDisabled())
  } finally {
    quota.release()
  }
  await page.locator('.entries[aria-busy=false]').waitFor()
  assert.equal(await focused(), before[0])
  await page.getByText('查看全部模型告警 →').click()
  await page.locator('#models').getByText('下一页').click()
  await page.locator('#models').getByText('model-10', { exact: true }).waitFor()
})

scenario('办理页与开发者视图双向保留退款说明和手改的查询编号', async ({ page, open }) => {
  for (const [path, selector, control, text] of [
    ['workflow.refund.start', '#refund-message', 'textarea', '订单 310 申请退款'],
    ['workflow.instances.get?id=F-1', '#flow-id', 'input', 'F-2'],
  ]) {
    await open('workflow/' + path, '/m/')
    const field = page.locator(selector)
    await field.fill(text)
    await page.getByText('开发者详情').click()
    await page.getByText('打开通用运行器 →').click()
    const dev = page.locator('.dynform ' + control)
    assert.equal(await dev.inputValue(), text)
    // 交叉淡入时旧表单会短暂保留。等它卸载，避免把旧字段当作返回后的值。
    await page.waitForFunction(() => !document.querySelector('.route-leave-active'))
    await dev.fill(text + '-3')
    await page.goBack()
    await page.waitForFunction(() => !document.querySelector('.route-leave-active'))
    assert.equal(await field.inputValue(), text + '-3')
    await field.fill('')
  }
})
