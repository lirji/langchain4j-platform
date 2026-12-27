import { mount, flushPromises, RouterLinkStub } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import KnowledgeOperationsPanel from './KnowledgeOperationsPanel.vue'
import { buttonByText, cleanup, deferred, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { mountRoutePage } from '../../test/routeHarness'
import { useSessionStore } from '../../stores/session'
const global = { stubs: { RouterLink: RouterLinkStub } }
const row = { id: 'candidate-1', tenantId: 'tenant', documentId: 'doc-1', feedbackId: null, rollbackOf: null,
  draft: { title: '退款政策', content: '三天退款', category: null, checks: [{ question: '退款多久', requiredText: '三天' }] },
  status: 'APPROVED', version: 2, evaluation: null, probe: null, release: { documentVersion: 0, reviewer: 'editor', publisher: null, jobId: null }, createdBy: 'editor', updatedBy: 'editor', createdAt: 1, updatedAt: 1 }
describe('知识运营闭环', () => {
  beforeEach(() => setupCatalog())
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); cleanup() })
  it('202显示发布中并携带服务端修订号，不显示发布完成', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse([row]))
      .mockResolvedValueOnce(jsonResponse({ ...row, status: 'PUBLISHING', version: 4,
        release: { ...row.release, documentVersion: 1, publisher: 'editor', jobId: 'job-1' } }, 202))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(KnowledgeOperationsPanel, { global })
    expect(fetcher).not.toHaveBeenCalled()
    await buttonByText(view, '查看修订候选').trigger('click'); await flushPromises()
    await buttonByText(view, '退款政策 · 已审核').trigger('click')
    await buttonByText(view, '发布到知识库').trigger('click'); await flushPromises()
    expect(JSON.parse(fetcher.mock.calls[1][1].body)).toEqual({ expectedVersion: 2 })
    expect(view.text()).toContain('入库处理中')
    expect(view.text()).not.toContain('已发布')
    expect(view.text()).toContain('同步入库状态')
    view.unmount()
  })
  it('409后保留草稿，刷新只更新详情，合并前不能提交', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse([row]))
      .mockResolvedValueOnce(jsonResponse({ code: 'conflict' }, 409))
      .mockResolvedValueOnce(jsonResponse({ ...row, version: 5 }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(KnowledgeOperationsPanel, { global })
    await buttonByText(view, '查看修订候选').trigger('click'); await flushPromises()
    await buttonByText(view, '退款政策 · 已审核').trigger('click')
    await buttonByText(view, '编辑草稿').trigger('click')
    await view.get('form[aria-label="知识草稿"] textarea').setValue('新政策内容')
    await view.get('form[aria-label="知识草稿"]').trigger('submit'); await flushPromises()
    expect(view.get('[role=alert]').text()).toContain('编辑内容已保留')
    await buttonByText(view, '刷新详情').trigger('click'); await flushPromises()
    expect((view.get('form[aria-label="知识草稿"] textarea').element as HTMLTextAreaElement).value).toBe('新政策内容')
    expect(fetcher).toHaveBeenCalledTimes(3)
    const form = view.get('form[aria-label="知识草稿"]')
    expect(buttonByText(view, '保存草稿').attributes('disabled')).toBeDefined()
    await form.trigger('submit')
    expect(fetcher).toHaveBeenCalledTimes(3)
    expect(form.text()).toContain('编辑基于修订 2')
    expect(form.text()).toContain('修订 2 与 5')
    view.unmount()
  })
  it('跨页归集重复问题，切换身份后清空', async () => {
    const item = (id: number, question: string) => ({ id: String(id), input: { question, reason: 'NO_ANSWER', comment: '' } })
    const page = Array.from({length:20}, (_, i) => item(i, i ? '第'+i+'题' : 'AI  使用'))
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse(page))
      .mockResolvedValueOnce(jsonResponse([item(20, 'ai 使用')]))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(KnowledgeOperationsPanel, { global })
    await buttonByText(view,'查看反馈收件箱').trigger('click')
    await flushPromises()
    await buttonByText(view,'下一页反馈').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('已加载 21 条')
    expect(view.text()).toContain('AI  使用 · 2 次')
    useSessionStore().apiKey = 'other-test-key'
    await flushPromises()
    expect(view.text()).not.toContain('已加载 21 条')
    view.unmount()
  })
  it('权限拒绝不显示空收件箱，身份改变清除旧响应', async () => {
    let resolve!: (r: Response) => void
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ code: 'forbidden' }, 403))
      .mockImplementationOnce(() => new Promise<Response>(r => { resolve = r }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(KnowledgeOperationsPanel, { global })
    await buttonByText(view, '查看反馈收件箱').trigger('click'); await flushPromises()
    expect(view.text()).toContain('需要 ingest 权限')
    expect(view.text()).not.toContain('暂无记录')
    await buttonByText(view, '查看修订候选').trigger('click')
    useSessionStore().apiKey = 'other-test-key'; await flushPromises()
    resolve(jsonResponse([row])); await flushPromises()
    expect(view.text()).not.toContain('退款政策')
    view.unmount()
  })
  it('网络失败重试反馈复用幂等键，变更输入生成新意图', async () => {
    const fetcher = vi.fn().mockRejectedValue(new TypeError('network'))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(KnowledgeOperationsPanel, { global, props: { query: '退款多久' } })
    await buttonByText(view, '使用当前检索问题').trigger('click')
    const form = view.get('form[aria-label="检索反馈"]')
    await form.trigger('submit'); await flushPromises()
    await form.trigger('submit'); await flushPromises()
    const first = JSON.parse(fetcher.mock.calls[0][1].body).idempotencyKey
    expect(JSON.parse(fetcher.mock.calls[1][1].body).idempotencyKey).toBe(first)
    await form.get('textarea').setValue('补充信息')
    await form.trigger('submit'); await flushPromises()
    expect(JSON.parse(fetcher.mock.calls[2][1].body).idempotencyKey).not.toBe(first)
    view.unmount()
  })
})

describe('知识草稿并发编辑', () => {
  beforeEach(() => setupCatalog())
  afterEach(() => { vi.unstubAllGlobals(); cleanup() })
  async function editor() {
    const view = await mountRoutePage(KnowledgeOperationsPanel)
    await buttonByText(view, '查看修订候选').trigger('click')
    await flushPromises()
    await buttonByText(view, '退款政策 · 已审核').trigger('click')
    await flushPromises()
    await buttonByText(view, '编辑草稿').trigger('click')
    const form = view.get('form[aria-label="知识草稿"]')
    await form.get('textarea').setValue('本地修改')
    return { view, form }
  }

  it('旧编辑不能借用新版本，逐项合并后保留服务端类目，保存期间锁定全部输入', async () => {
    const latest = { ...row, version: 3, draft: { ...row.draft, content: '服务器修改', category: '售后' } }
    const delayed = deferred<Response>()
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse([row])).mockResolvedValueOnce(jsonResponse(latest))
      .mockReturnValueOnce(delayed.promise)
    vi.stubGlobal('fetch', fetcher)
    const { view, form } = await editor()
    await buttonByText(view, '刷新详情').trigger('click')
    await flushPromises()
    await form.trigger('submit')
    expect(fetcher).toHaveBeenCalledTimes(2)
    expect(buttonByText(view, '合并到草稿').attributes('disabled')).toBeDefined()
    await form.get('.comparison select').setValue('local')
    await buttonByText(view, '合并到草稿').trigger('click')
    expect(fetcher).toHaveBeenCalledTimes(2)
    await form.trigger('submit')
    expect(form.get('fieldset').attributes('disabled')).toBeDefined()
    await form.trigger('submit')
    expect(fetcher).toHaveBeenCalledTimes(3)
    const sent = JSON.parse(fetcher.mock.calls[2][1].body)
    expect(sent).toEqual({ expectedVersion: 3, draft: { ...latest.draft, content: '本地修改' } })
    delayed.resolve(jsonResponse({ ...latest, draft: sent.draft, version: 4, status: 'DRAFT' }))
    await flushPromises()
    await buttonByText(view, '退款政策 · 草稿').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('修订 4')
    view.unmount()
  })

  it('切换候选、新建和取消都保护草稿及新增检查项', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse([row, {
      ...row, id: 'b', draft: { ...row.draft, title: '其他候选' },
    }])))
    const ask = vi.fn(() => false)
    vi.stubGlobal('confirm', ask)
    const { view, form } = await editor()
    await buttonByText(view, '添加检查项').trigger('click')
    for (const action of ['新建知识草稿', '其他候选', '取消编辑']) {
      await buttonByText(view, action).trigger('click')
      await flushPromises()
      expect(form.findAll('.ops-check')).toHaveLength(2)
      expect((form.get('textarea').element as HTMLTextAreaElement).value).toBe('本地修改')
    }
    expect(ask).toHaveBeenCalledTimes(3)
    view.unmount()
  })

  it('取消离页后仍保留原稿，明确放弃后才允许跨页', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse([row])))
    const ask = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    vi.stubGlobal('confirm', ask)
    const { view, form } = await editor()
    const router = view.vm.$router
    await router.push('/work/sync')
    expect(router.currentRoute.value.path).toBe('/subject')
    expect((form.get('textarea').element as HTMLTextAreaElement).value).toBe('本地修改')
    await router.push('/work/sync')
    expect(router.currentRoute.value.path).toBe('/work/sync')
    expect(ask).toHaveBeenCalledTimes(2)
    view.unmount()
  })

  it('同一候选刷新后能比较修订，再次点列表不会回到旧版本，跨文档明确标注', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse([row, {
      ...row, id: 'b', documentId: 'doc-2', draft: { ...row.draft, title: '其他候选' },
    }])).mockResolvedValueOnce(jsonResponse({ ...row, version: 3, status: 'DRAFT' })))
    const view = await mountRoutePage(KnowledgeOperationsPanel)
    await buttonByText(view, '查看修订候选').trigger('click')
    await flushPromises()
    await buttonByText(view, '退款政策 · 已审核').trigger('click')
    await flushPromises()
    await buttonByText(view, '设为对比基准').trigger('click')
    await buttonByText(view, '刷新详情').trigger('click')
    await flushPromises()
    await buttonByText(view, '退款政策 · 草稿').trigger('click')
    await flushPromises()
    expect(view.get('.comparison').text()).toContain('修订 2 与 3')
    await buttonByText(view, '其他候选').trigger('click')
    await flushPromises()
    expect(view.get('.comparison').text()).toContain('跨文档对比')
    await buttonByText(view, '结束对比').trigger('click')
    expect(view.find('.comparison').exists()).toBe(false)
    view.unmount()
  })
})
