import { mount, flushPromises } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import { useSessionStore } from '../../stores/session'
import { useRefundStore } from '../workflow/refund'
import Tasks from './Tasks.vue'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import { capability } from '../../test/interactionHarness'
import Usage from './Usage.vue'
import Agents from './Agents.vue'

describe('业务工作台', () => {
  beforeEach(() => {
    setupCatalog()
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    cleanup()
  })

  it('取消任务需确认，完成后以服务端返回的最终状态为准', async () => {
    const job = { taskId: 'job-1', kind: 'report', status: 'RUNNING' }
    let deletes = 0
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string, init: RequestInit) => {
        if (init.method === 'DELETE') {
          deletes++
          job.status = 'SUCCEEDED'
          return jsonResponse({ cancelled: false })
        }
        return jsonResponse(url.endsWith('/job-1') ? job : [job])
      }),
    )
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/:pathMatch(.*)*', component: Tasks }],
    })
    await router.push('/work/tasks?id=job-1&status=active')
    const wrapper = mount(Tasks, { global: { plugins: [router] } })
    await flushPromises()
    vi.stubGlobal('confirm', vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true))
    await buttonByText(wrapper, '取消任务').trigger('click')
    expect(deletes).toBe(0)
    await buttonByText(wrapper, '取消任务').trigger('click')
    await flushPromises()
    expect(deletes).toBe(1)
    expect(wrapper.text()).toContain('已完成')
    expect(wrapper.text()).toContain('没有符合条件的任务')
    wrapper.unmount()
  })

  it('真实零值、未定价与刷新失败展示不同，清除过期数据', async () => {
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(
          jsonResponse({
            tenant: 'tenant-a',
            day: '2026-01-01',
            used: 0,
            budget: 100,
            usd: null,
          }),
        )
        .mockResolvedValueOnce(jsonResponse({}, 503)),
    )
    const wrapper = mount(Usage, { global: { stubs: { RouterLink: true } } })
    await flushPromises()
    expect(wrapper.get('progress').attributes('value')).toBe('0')
    expect(wrapper.text()).toContain('未配置单价')
    await buttonByText(wrapper, '刷新用量').trigger('click')
    await flushPromises()
    expect(wrapper.find('progress').exists()).toBe(false)
    expect(wrapper.find('.problem').exists()).toBe(true)
    wrapper.unmount()
  })

  it('并发写入冲突保留草稿，禁止用旧版本静默覆盖', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(jsonResponse([]))
      .mockResolvedValueOnce(jsonResponse({}, 409))
    vi.stubGlobal('fetch', fetchMock)
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/:pathMatch(.*)*', component: Agents }],
    })
    await router.push('/')
    const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [router] } })
    await flushPromises()
    await buttonByText(wrapper, '新建').trigger('click')
    await wrapper.get('input').setValue('客服')
    await wrapper.get('textarea').setValue('总结问题')
    await buttonByText(wrapper, '保存草稿').trigger('click')
    await flushPromises()
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toMatchObject({ expected: 0, publish: false })
    expect(wrapper.text()).toContain('版本已变化')
    expect(wrapper.get('textarea').element.value).toBe('总结问题')
    wrapper.unmount()
  })

  it('退款响应未知只查询原始回执，核对失败不允许重复发起', async () => {
    const send = vi.fn().mockRejectedValueOnce(new Error('网络中断'))
      .mockResolvedValueOnce(jsonResponse({}, 404))
      .mockResolvedValueOnce(jsonResponse({ instanceId: 'flow-1' }))
    vi.stubGlobal('fetch', send)
    const wrapper = mount(CapabilityRunner, {
      props: { cap: capability('workflow.refund.start') },
      global: { stubs: { RouterLink: RouterLinkStub } },
    })
    await buttonByText(wrapper, '执行').trigger('click')
    await flushPromises()
    const original = JSON.parse(send.mock.calls[0][1].body)
    expect(original.dedupeId).toBeTruthy()
    await buttonByText(wrapper, '核对原申请回执').trigger('click')
    await flushPromises()
    expect(buttonByText(wrapper, '执行').attributes('disabled')).toBeDefined()
    await buttonByText(wrapper, '核对原申请回执').trigger('click')
    await flushPromises()
    expect(send.mock.calls.map(c => c[0])).toEqual([
      '/workflow/refund/start', '/workflow/refund/receipt', '/workflow/refund/receipt',
    ])
    expect(JSON.parse(send.mock.calls[2][1].body)).toEqual(original)
    expect(wrapper.text()).toContain('已确认原申请')
    wrapper.unmount()
  })

  it('切换身份即清除待核对的退款原文', () => {
    const store = useRefundStore()
    store.pending = { dedupeId: 'request-a' }
    useSessionStore().setApiKey('another-key')
    expect(store.pending).toBeNull()
  })
})
