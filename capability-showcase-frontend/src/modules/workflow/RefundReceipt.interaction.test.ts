import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import { useHistoryStore } from '../../stores/history'
import { useSessionStore } from '../../stores/session'
import { buttonByText, capability, cleanup, deferred, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import { flowReceipt, refundReceipt, useRefundStore } from './refund'

const waiting = { instanceId: 'F-1', taskId: 'T-1', status: 'WAITING_APPROVAL' }
const finished = { instanceId: 'F-2', status: 'COMPLETED', taskId: null, deduplicated: true }
let view: VueWrapper
beforeEach(() => {
  setupCatalog()
  view = mount(CapabilityRunner, {
    attachTo: document.body,
    props: { cap: capability('workflow.refund.start') },
    global: { stubs: { RouterLink: RouterLinkStub } },
  })
})
afterEach(() => {
  cleanup(view)
  vi.unstubAllGlobals()
})

async function click(name: string) {
  const button = buttonByText(view, name)
  button.element.focus()
  await button.trigger('click')
  await flushPromises()
}

it('拒绝缺失、空白、错误编号和互相冲突的状态，旧版仅编号只适用于原单查询', () => {
  for (const value of [
    null, true, { ...waiting, error: '失败' }, { instanceId: 'F-1', status: 'WAITING_APPROVAL' },
    { instanceId: ' ' }, { instanceId: '../F-1' },
    { ...waiting, instanceId: 1 }, { ...waiting, status: 'INVALID' },
    { ...waiting, taskId: '' }, { ...waiting, taskId: null }, { ...waiting, status: 'COMPLETED' },
    { ...finished, deduplicated: 'false' }, { ...finished, reply: {} },
  ]) expect(refundReceipt(value, true)).toBeNull()
  expect(refundReceipt({ instanceId: 'F-1' })).toBeNull()
  expect(refundReceipt({ instanceId: 'F-1' }, true)).toEqual({ instanceId: 'F-1' })
  expect(refundReceipt(finished)).toEqual(finished)
  expect(refundReceipt(waiting)).toEqual(waiting)
})

it('流程查询核对实例号和状态，允许等待审批时不带待办编号', () => {
  const view = { instanceId: 'F-1', status: 'WAITING_APPROVAL', reply: null }
  expect(flowReceipt(view, 'F-1')).toEqual(view)
  expect(flowReceipt(view, 'F-2')).toBeUndefined()
  expect(flowReceipt({ ...view, error: '查询失败' }, 'F-1')).toBeUndefined()
  expect(flowReceipt({ ...view, status: '待处理' }, 'F-1')).toBeUndefined()
})

it('HTTP 200 没有可核对回执时冻结写入，改过草稿也只查原单，恢复后提供正确流程链接', async () => {
  const send = vi.fn()
    .mockResolvedValueOnce(jsonResponse({ status: 'WAITING_APPROVAL' }))
    .mockResolvedValueOnce(jsonResponse({ instanceId: '../F-1' }))
    .mockResolvedValueOnce(jsonResponse(waiting))
  vi.stubGlobal('fetch', send)
  await view.get('textarea').setValue('原始申请')
  await click('执行')
  expect(view.emitted('result')).toBeUndefined()
  expect(useHistoryStore().entries[0]).toMatchObject({ ok: false, status: 200 })
  expect(document.activeElement).toBe(buttonByText(view, '核对原申请回执').element)
  expect(view.get('.refund-receipt').text()).toContain('流程编号或状态不完整')
  expect(buttonByText(view, '执行').attributes('disabled')).toBeDefined()
  await view.get('textarea').setValue('新的输入')
  await view.get('.runner').trigger('keydown', { key: 'Enter', ctrlKey: true })
  expect(send).toHaveBeenCalledTimes(1)
  await click('核对原申请回执')
  expect(view.get('.refund-receipt').text()).toContain('暂未确认原申请')
  expect(view.find('.refund-receipt a').exists()).toBe(false)
  await click('核对原申请回执')
  const bodies = send.mock.calls.map(([, init]) => JSON.parse(init.body))
  expect(bodies[0]).toMatchObject({ message: '原始申请', dedupeId: expect.any(String) })
  expect(bodies.slice(1)).toEqual([bodies[0], bodies[0]])
  expect(send.mock.calls.map(([url]) => url)).toEqual(['/workflow/refund/start', '/workflow/refund/receipt', '/workflow/refund/receipt'])
  expect((view.get('textarea').element as HTMLTextAreaElement).value).toBe('新的输入')
  expect(view.emitted('result')).toHaveLength(1)
  expect(view.get('.refund-receipt a').attributes('data-to')).toBe('/work/history?id=F-1')
  expect(view.get('.refund-receipt').text()).toContain('等待审批')
  expect(useRefundStore().pending).toBeNull()
  await view.setProps({ settledRefundId: 'different' })
  expect(view.get('.refund-receipt').text()).toContain('等待审批')
  await view.setProps({ settledRefundId: 'F-1' })
  expect(view.get('.refund-receipt').text()).toContain('已办结')
})

it('已办结的原申请不显示为待审批，已明确拒绝的请求允许改正后重试', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse({}, 422)).mockResolvedValueOnce(jsonResponse(finished)))
  await click('执行')
  expect(buttonByText(view, '执行').attributes('disabled')).toBeUndefined()
  await click('执行')
  expect(view.get('.refund-receipt').text()).toContain('已办结')
  expect(view.get('.refund-receipt').text()).toContain('已匹配原申请')
  expect(view.get('.refund-receipt a').attributes('data-to')).toBe('/work/history?id=F-2')
})

it('核对时更换身份，晚到的原回执不进入新身份的流程入口', async () => {
  const later = deferred<Response>()
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse({}, 503)).mockReturnValueOnce(later.promise))
  await click('执行')
  await click('核对原申请回执')
  useSessionStore().setApiKey('another')
  later.resolve(jsonResponse(waiting))
  await flushPromises()
  expect(view.find('.refund-receipt').exists()).toBe(false)
  expect(view.emitted('result')).toBeUndefined()
})
