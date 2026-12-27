import assert from 'node:assert/strict'

// 只在隔离的新页面替换两种接口。模拟拒绝、延迟、兼容失败，不触及系统剪贴板。
async function clipboard(page) {
  return page.evaluateHandle(() => {
    const writes = []
    const commands = []
    let pending
    let outcome
    const api = {
      writeText(value) {
        writes.push(value)
        return new Promise((resolve, reject) => { pending = ok => ok ? resolve() : reject(new Error('denied')) })
      },
    }
    Object.defineProperty(navigator, 'clipboard', {configurable: true, value: api})
    Object.defineProperty(document, 'execCommand', {
      configurable: true,
      value(command) {
        const field = document.activeElement
        commands.push({
          command,
          modal: !!field.closest('dialog[open]'),
          text: field.value.slice(field.selectionStart, field.selectionEnd),
        })
        if (outcome === 'throw') throw new Error('unavailable')
        return outcome === 'accept'
      },
    })
    return {
      writes, commands,
      finish(ok) { pending(ok) },
      legacy(mode) {
        Object.defineProperty(navigator, 'clipboard', {value: undefined})
        outcome = mode
      },
    }
  })
}

async function feedback(button, expected) {
  await button.getByText(expected, {exact: true}).waitFor()
  const state = await button.evaluate(el => {
    const {top, left, bottom, right, width, height} = el.getBoundingClientRect()
    const owned = el.contains(document.elementFromPoint(left + width / 2, top + height / 2))
    const msg = el.nextElementSibling
    return {
      text: msg?.getAttribute('role') === 'status' && !!msg.textContent.trim(),
      fit: top >= 0 && left >= 0 && bottom <= innerHeight + 1 && right <= innerWidth + 1 &&
        el.scrollWidth <= el.clientWidth + 1 && el.scrollHeight <= el.clientHeight + 1,
      focused: el === document.activeElement,
      owned,
    }
  })
  assert.deepEqual(state, {text: true, fit: true, focused: true, owned: true})
}

export async function verifyCopy({page, open, engine}) {
  const shot = async name => {
    if (process.env.REPORT_SHOTS)
      await page.screenshot({path: process.env.REPORT_SHOTS + '/copy-' + engine + '-' + name + '.png'})
  }
  const taskId = 'review-order-2026-08-03-000000017289'
  const jobs = /\/async\/tasks(?:\?.*)?$/
  const send = route => route.fulfill({
    json: [{taskId, status: 'PENDING', kind: 'report', createdAt: '2026-12-22T02:10:00Z'}],
    headers: { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*' },
  })
  await page.route(jobs, send)
  try {
    await page.setViewportSize({width: 320, height: 600})
    await open('tasks')
    const task = page.locator('.task-card')
    await task.locator('summary').press('Enter')
    const btn = task.getByRole('button', {name: '复制任务编号'})
    await btn.waitFor()
    const api = await clipboard(page)
    const size = async () => btn.evaluate(el => [el.offsetWidth, el.offsetHeight])
    const initial = await size()
    await btn.press('Enter')
    await feedback(btn, '复制中…')
    await page.keyboard.press('Space')
    assert.deepEqual(await api.evaluate(a => a.writes), [taskId])
    await api.evaluate(a => a.finish(false))
    await feedback(btn, '复制失败')
    assert.deepEqual(await size(), initial)
    assert.deepEqual(await api.evaluate(a => a.commands), [])
    await shot('denied')
    await page.keyboard.press('Enter')
    await api.evaluate(a => a.finish(true))
    await feedback(btn, '已复制')
    assert.deepEqual(await size(), initial)
    assert.deepEqual(await api.evaluate(a => a.writes), [taskId, taskId])
    await shot('accepted')
    await api.dispose()
  } finally {
    await page.unroute(jobs, send)
  }

  await page.setViewportSize({width: 568, height: 320})
  await open('operations')
  const api = await clipboard(page)
  await page.getByRole('button', { name: '调用记录', exact: true }).click()
  await page.locator('.work .rt tbody button').first().click()
  const dialog = page.getByRole('dialog', {name:'记录详情'})
  const btn = dialog.getByRole('button', {name:'复制完整记录'})
  await btn.press('Enter')
  await feedback(btn, '复制中…')
  await dialog.getByRole('button', { name: '下一条' }).click()
  await dialog.getByRole('button', { name: '上一条' }).click()
  await api.evaluate(a => a.finish(true))
  assert.equal(await btn.innerText(), '复制完整记录')
  for (const mode of ['reject', 'throw', 'accept']) {
    await api.evaluate((a, mode) => a.legacy(mode), mode)
    await btn.press('Enter')
    await feedback(btn, mode === 'accept' ? '已复制' : '复制失败')
    assert.equal(await dialog.locator('textarea').count(), 0)
    if (mode === 'throw') await shot('legacy')
  }
  const valid = await api.evaluate(({writes, commands}) =>
    writes.length === 1 && Object.keys(JSON.parse(writes[0])).length > 0 &&
    commands.length === 3 && commands.every(c => c.modal && c.command === 'copy' && c.text === writes[0]))
  assert(valid, '兼容复制应在当前对话框内选中同一条完整记录')
  await api.dispose()
}
