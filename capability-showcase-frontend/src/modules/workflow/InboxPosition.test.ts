import { mountRoutePage } from '../../test/routeHarness'
import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import WorkflowDeskView from './WorkflowDeskView.vue'

const tasks = Array.from({ length: 24 }, (_, i) => ({ taskId: 'T-' + (i + 1), summary: '订单 ' + (i + 1) }))

beforeEach(() => { setupCatalog() })
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

async function openInbox(initialId?: string) {
  let response: unknown = tasks
  vi.stubGlobal('fetch', vi.fn(async () => jsonResponse(response, response === null ? 503 : 200)))
  const view = await mountRoutePage(WorkflowDeskView, {
    attachTo: document.body,
    props: { moduleId: 'workflow', inboxOnly: true, initialId },
  })
  await flushPromises()
  async function refresh(data: unknown) {
    response = data
    const button = buttonByText(view, '刷新待办')
    button.element.focus()
    await button.trigger('click')
    await flushPromises()
  }
  return { view, refresh }
}

it('筛选翻页后连续失败保留原页，恢复时按有效末页显示，缩至一项也留在列表', async () => {
  const { view, refresh } = await openInbox()
  await view.get('[aria-label="搜索待办"]').setValue('订单')
  for (let i = 0; i < 2; i++) await buttonByText(view, '下一页').trigger('click')
  expect(view.get('[data-review]').attributes('data-review')).toBe('T-21')
  await refresh(null)
  await refresh({ invalid: true })
  expect(view.get('[role=alert]').text()).toContain('第 3 页')
  expect(view.find('[data-review]').exists()).toBe(false)
  await refresh(tasks.slice(0, 14))
  expect(view.get('[data-review]').attributes('data-review')).toBe('T-11')
  expect(document.activeElement).toBe(buttonByText(view, '刷新待办').element)
  await refresh(tasks.slice(0, 1))
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  expect(view.get('[data-review]').isVisible()).toBe(true)
  view.unmount()
})

it('恢复时按任务编号跟随跨页移动的草稿，原任务消失后只保留意见', async () => {
  const { view, refresh } = await openInbox('T-22')
  await view.get('.wf__comment-area').setValue('核对凭证')
  await refresh(null)
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  expect(view.get('.saved-opinions').text()).toContain('核对凭证')
  await refresh([...tasks].reverse())
  expect(view.get('.wf__detail-card').text()).toContain('订单 22')
  expect((view.get('.wf__comment-area').element as HTMLTextAreaElement).value).toBe('核对凭证')
  await refresh(tasks.slice(0, 1))
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  expect(view.get('.saved-opinions').text()).toContain('核对凭证')
  view.unmount()
})

it('认领和取消认领后同事已接手时，展示最新分工并保留审批意见', async () => {
  vi.stubGlobal('confirm', () => true)
  const { view } = await openInbox('T-22')
  await view.get('.wf__comment-area').setValue('核对凭证')
  const assigned = (assignee: string) => ({ ...tasks[21], assignee })
  const requests = vi.fn()
    .mockResolvedValueOnce(jsonResponse(assigned('alice')))
    .mockResolvedValueOnce(jsonResponse([assigned('sam')]))
    .mockResolvedValueOnce(jsonResponse(null, 204))
    .mockResolvedValueOnce(jsonResponse([assigned('alex')]))
  vi.stubGlobal('fetch', requests)
  await buttonByText(view, '认领').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('当前由 sam 认领')
  expect(view.text()).not.toContain('已认领任务')
  await buttonByText(view, '取消认领').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('当前由 alex 认领')
  expect(view.text()).not.toContain('已取消认领任务')
  expect((view.get('.wf__comment-area').element as HTMLTextAreaElement).value).toBe('核对凭证')
  expect(requests).toHaveBeenCalledTimes(4)
  view.unmount()
})

it('任务编号冲突或字段异常时撤下操作，数据恢复后仅按原编号恢复意见', async () => {
  const { view, refresh } = await openInbox('T-22')
  await view.get('.wf__comment-area').setValue('核对凭证')
  for (const invalid of [{ ...tasks[21], instanceId: 'other' }, { taskId: false }, { taskId: 'Z', assignee: {} }]) {
    await refresh([...tasks, invalid])
    expect(view.get('[role=alert]').text()).toContain('待办数据异常')
    expect(view.find('.wf__detail-card').exists()).toBe(false)
    expect(view.get('.saved-opinions').text()).toContain('核对凭证')
  }
  await refresh(tasks)
  expect((view.get('.wf__comment-area').element as HTMLTextAreaElement).value).toBe('核对凭证')
  view.unmount()
})

it('认领已确认但重读失败，仅刷新列表，不重复认领', async () => {
  const { view } = await openInbox('T-22')
  const assigned = { ...tasks[21], assignee: 'alice' }
  const requests = vi.fn()
    .mockResolvedValueOnce(jsonResponse(assigned))
    .mockResolvedValueOnce(jsonResponse({}, 503))
    .mockResolvedValueOnce(jsonResponse([assigned]))
  vi.stubGlobal('fetch', requests)
  await buttonByText(view, '认领').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('认领已确认，当前分工仍需刷新核对')
  expect(view.find('.wf__detail-card').exists()).toBe(false)
  await buttonByText(view, '刷新待办').trigger('click')
  await flushPromises()
  expect(view.text()).not.toContain('当前分工仍需刷新核对')
  expect(view.get('.wf__detail-card').text()).toContain('@alice')
  expect(requests.mock.calls.map(([, init]) => init.method)).toEqual(['POST', 'GET', 'GET'])
  view.unmount()
})

it('审批回执已确认但重读仍有旧待办时，保留回执并暂停重复办理', async () => {
  const task = { taskId: 'T-1', instanceId: 'F-1', summary: '旧任务' }
  const fetch = vi.fn()
    .mockResolvedValueOnce(jsonResponse([task]))
    .mockResolvedValueOnce(jsonResponse({ instanceId: 'F-1', status: 'COMPLETED', approved: true }))
    .mockResolvedValueOnce(jsonResponse([task]))
  vi.stubGlobal('fetch', fetch)
  vi.stubGlobal('confirm', () => true)
  const view = await mountRoutePage(WorkflowDeskView, {
    props: { moduleId: 'workflow', inboxOnly: true, initialId: 'T-1' },
  })
  await flushPromises()
  await buttonByText(view, '✓ 通过').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('任务 T-1 已通过')
  expect(view.text()).toContain('已暂停重复办理')
  expect(view.find('[data-review]').exists()).toBe(false)
  expect(view.text()).not.toContain('✓ 通过')
  expect(fetch.mock.calls.map(([url]) => url)).toEqual(['/workflow/tasks', '/workflow/tasks/T-1/complete', '/workflow/tasks'])
  view.unmount()
})

it('取消离开仍能继续审批，确认离开后撤销卸载提醒', async () => {
  const confirm = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
  vi.stubGlobal('confirm', confirm)
  const { view } = await openInbox('T-22')
  try {
    const router = view.vm.$router
    await view.get('.wf__comment-area').setValue('待核对')
    const blocked = () => !window.dispatchEvent(new Event('beforeunload', { cancelable: true }))
    expect(blocked()).toBe(true)
    await router.push('/other')
    expect(router.currentRoute.value.path).toBe('/subject')
    expect(confirm).toHaveBeenCalledWith(expect.stringContaining('1 条审批意见'))
    expect(view.get<HTMLTextAreaElement>('.wf__comment-area').element.value).toBe('待核对')
    await router.push('/other')
    await flushPromises()
    expect(view.text()).toBe('目标页')
    expect(blocked()).toBe(false)
  } finally {
    view.unmount()
  }
})
