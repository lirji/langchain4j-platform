import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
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
  const view = mount(WorkflowDeskView, {
    attachTo: document.body,
    props: { moduleId: 'workflow', inboxOnly: true, initialId },
    global: { stubs: { RouterLink: RouterLinkStub } },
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
