import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { buttonByText, cleanup, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { submitTaskAction, supportsRetry } from './taskActions'
import Tasks from './Tasks.vue'

const job = {
  taskId: 'source', kind: 'agent.readonly.dag.v2', status: 'FAILED',
  createdAt: '2026-12-26T00:00:00Z', updatedAt: '2026-12-26T00:00:00Z',
}
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it('重试只接受调度器支持的失败任务类型和版本', () => {
  expect(supportsRetry(job)).toBe(true)
  expect(supportsRetry({ ...job, status: 'RUNNING' })).toBe(false)
  for (const kind of ['run.v2', 'dag.v3', 'unknown.v1', 'dag']) {
    expect(supportsRetry({ ...job, kind: 'agent.readonly.' + kind })).toBe(false)
  }
})

it('取消结果必须同时确认任务编号和取消状态', async () => {
  setupCatalog()
  const ctx = useSessionStore().runContext()
  const running = { ...job, status: 'RUNNING' }
  for (const reply of [null, {}, { taskId: 'other', cancelled: true }, { taskId: 'source', cancelled: false }]) {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse(reply)))
    expect(await submitTaskAction(running, false, ctx)).toBeNull()
  }
  vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ taskId: 'source', cancelled: true })))
  expect(await submitTaskAction(running, false, ctx)).toBe('source')
})

async function openTasks(url = '/work/tasks?status=FAILED&id=source') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/:pathMatch(.*)*', component: Tasks }],
  })
  await router.push(url)
  const view = mount(Tasks, { global: { plugins: [router] } })
  await flushPromises()
  return { router, view }
}

it('没有智能体权限时可看原因，详情和批量操作都不开放重试', async () => {
  setupCatalog()
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'test'
  useAuthStore().user = { username: 'viewer', tenant: 'demo', scopes: ['chat'] }
  vi.stubGlobal('fetch', vi.fn(async (url: string) => jsonResponse(url.endsWith('/source') ? job : [job])))
  const { view } = await openTasks()
  expect(view.text()).toContain('重试需要智能体权限')
  expect(view.text()).not.toContain('重试只读任务')
  expect(view.get('[aria-label="选择任务 source"]').attributes('disabled')).toBeDefined()
  view.unmount()
})

it('回执不匹配时留在原任务，重试得到已有派生任务后保留过滤条件', async () => {
  setupCatalog()
  const child = { ...job, taskId: 'child', status: 'PENDING' }
  const replies = [null, {}, job, { ...child, kind: 'report' }, child]
  vi.stubGlobal('confirm', () => true)
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/retry')) return jsonResponse(replies.shift())
    if (url.endsWith('/child')) return jsonResponse(child)
    return jsonResponse(url.endsWith('/source') ? job : [job, child])
  }))
  const { router, view } = await openTasks()
  for (let attempt = 0; attempt < 4; attempt++) {
    await buttonByText(view, '重试只读任务').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('无法确认操作结果')
    expect(router.currentRoute.value.query.id).toBe('source')
  }
  await buttonByText(view, '重试只读任务').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.query).toEqual({ status: 'FAILED', id: 'child' })
  expect(view.text()).not.toContain('无法确认操作结果')
  view.unmount()
})

it('批量操作区分已确认、待核对和跳过，按回执链接原任务或派生任务', async () => {
  setupCatalog()
  const jobs = [job, { ...job, taskId: 'bad' }, { ...job, taskId: 'busy', status: 'RUNNING' }]
  vi.stubGlobal('confirm', () => true)
  const writes: string[] = []
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (!url.endsWith('/retry')) return jsonResponse(jobs)
    writes.push(url)
    return url.includes('/bad/') ? jsonResponse({}, 503) : jsonResponse({ ...job, taskId: 'new' }, 202)
  }))
  const { view } = await openTasks('/work/tasks')
  await view.get('[aria-label="选择本页可操作任务"]').setValue(true)
  await buttonByText(view, '重试失败的只读任务').trigger('click')
  await flushPromises()
  expect(writes).toEqual(['/async/tasks/source/retry', '/async/tasks/bad/retry'])
  for (const label of ['已确认 1 项', '待核对 1 项', '跳过 1 项']) expect(view.text()).toContain(label)
  for (const id of ['source', 'bad', 'busy']) {
    expect(view.get<HTMLInputElement>('[aria-label="选择任务 ' + id + '"]').element.checked).toBe(id === 'busy')
  }
  expect(view.get('[data-receipt="new"]').attributes('href')).toContain('id=new')
  expect(view.get('[data-receipt="bad"]').attributes('href')).toContain('id=bad')
  view.unmount()
})

it('正常取消的说明不使用失败告警', async () => {
  setupCatalog()
  const cancelled = { ...job, status: 'CANCELLED', error: 'cancelled by user' }
  vi.stubGlobal('fetch', vi.fn(async (url: string) => jsonResponse(url.endsWith('/source') ? cancelled : [cancelled])))
  const { view } = await openTasks('/work/tasks?id=source')
  expect(view.text()).toContain('用户主动取消')
  expect(view.text()).not.toContain('失败原因')
  expect(view.find('.task-failure').exists()).toBe(false)
  view.unmount()
})

it('刷新连续失败后核对跨页选择，取消意图不转成重试', async () => {
  setupCatalog()
  const tasks = Array.from({ length: 12 }, (_, i) => ({
    ...job, taskId: 't' + i, status: i % 2 ? 'FAILED' : 'RUNNING',
  }))
  let failed = false
  vi.stubGlobal('fetch', async () => failed ? jsonResponse({}, 503) : jsonResponse(tasks))
  const { view, router } = await openTasks('/work/tasks')
  const pick = (i: number) => view.get<HTMLInputElement>('[aria-label="选择任务 t' + i + '"]')
  for (const i of [0, 1, 2, 3]) await pick(i).setValue(true)
  await router.replace('/work/tasks?page=2')
  await flushPromises()
  await pick(10).setValue(true)
  expect(view.text()).toContain('其中 4 项在其他页')
  failed = true
  for (const label of ['刷新', '重试']) {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
    expect(view.text()).toContain('已保留 5 项')
    expect(view.text()).not.toContain('取消进行中的任务')
    expect(view.text()).not.toContain('重试失败的只读任务')
  }
  failed = false
  tasks[0].status = 'FAILED'
  tasks[1].kind = 'agent.readonly.run.v1'
  tasks[2].status = 'SUCCEEDED'
  await buttonByText(view, '重试').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('刷新后有 3 项')
  expect(view.text()).toContain('共选中 2 项')
  expect(pick(10).element.checked).toBe(true)
  await router.replace('/work/tasks')
  await flushPromises()
  expect([0, 1, 2, 3].map(i => pick(i).element.checked)).toEqual([false, false, false, true])
  view.unmount()
})

it.each(['清空', '筛选'])('失败时主动%s选择后重试不恢复旧勾选', async action => {
  setupCatalog()
  let failed = false
  vi.stubGlobal('fetch', async () => failed ? jsonResponse({}, 503) : jsonResponse([job]))
  const { view } = await openTasks('/work/tasks')
  await view.get('[aria-label="选择任务 source"]').setValue(true)
  failed = true
  await buttonByText(view, '刷新').trigger('click')
  await flushPromises()
  if (action === '清空') await buttonByText(view, '清空选择').trigger('click')
  else await view.get('input[type=search]').setValue('source')
  failed = false
  await buttonByText(view, '重试').trigger('click')
  await flushPromises()
  expect(view.get<HTMLInputElement>('[aria-label="选择任务 source"]').element.checked).toBe(false)
  view.unmount()
})

it('同一任务重复出现时不开放批量操作，恢复后只列一次', async () => {
  setupCatalog()
  let duplicate = true
  vi.stubGlobal('fetch', async () => jsonResponse(duplicate ? [job, job] : [job]))
  const { view } = await openTasks('/work/tasks')
  expect(view.get('[role=alert]').text()).toContain('任务编号重复')
  expect(view.find('[aria-label="选择本页可操作任务"]').exists()).toBe(false)
  duplicate = false
  await buttonByText(view, '重试').trigger('click')
  await flushPromises()
  expect(view.findAll('[aria-label="选择任务 source"]')).toHaveLength(1)
  view.unmount()
})
