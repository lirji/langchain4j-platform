import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import MemoryGovernancePanel from './MemoryGovernancePanel.vue'
import { buttonByText, cleanup, deferred, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { useSessionStore } from '../../stores/session'
const row = { recordId: 7, id: 'x', text: '希望使用中文', type: 'preference', createdAtEpochMs: 1,
  sourceChatId: 'chat-1', state: 'PENDING', version: 0, pinned: false, expiresAtEpochMs: null }
const state = { enabled: true, generation: 0, items: [row] }
describe('记忆治理', () => {
  beforeEach(() => setupCatalog())
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); cleanup() })
  it('格式异常不渲染操作，重新加载后恢复', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(jsonResponse([])).mockResolvedValueOnce(jsonResponse(state)))
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('记忆列表返回格式异常')
    await buttonByText(view, '管理记忆').trigger('click')
    await flushPromises()
    expect(view.text()).toContain(row.text)
    expect(view.text()).not.toContain('格式异常')
    view.unmount()
  })
  it('按真实版本确认候选并刷新，遗忘需要确认', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse(state))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(jsonResponse({ ...state, items: [{ ...row, state: 'ACTIVE', version: 1 }] }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel)
    expect(fetcher).not.toHaveBeenCalled()
    await buttonByText(view, '管理记忆').trigger('click'); await flushPromises()
    expect(view.text()).toContain('来源会话：chat-1')
    await buttonByText(view, '确认记忆').trigger('click'); await flushPromises()
    expect(JSON.parse(fetcher.mock.calls[1][1].body)).toEqual({ expectedVersion: 0, action: 'APPROVE' })
    expect(view.text()).toContain('已生效')
    await buttonByText(view, '遗忘').trigger('click')
    expect(fetcher).toHaveBeenCalledTimes(3)
    expect(view.text()).toContain('确认遗忘')
    view.unmount()
  })
  it('冲突保留编辑内容且显示恢复操作', async () => {
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse(state))
      .mockResolvedValueOnce(jsonResponse({ code: 'conflict' }, 409))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click'); await flushPromises()
    await buttonByText(view, '修改').trigger('click')
    await view.get('textarea').setValue('用户的新偏好')
    await view.get('form').trigger('submit'); await flushPromises()
    expect(view.get('[role=alert]').text()).toContain('请刷新后核对')
    expect((view.get('textarea').element as HTMLTextAreaElement).value).toBe('用户的新偏好')
    view.unmount()
  })
  it('身份改变丢弃旧请求结果', async () => {
    let resolve!: (r: Response) => void
    vi.stubGlobal('fetch', vi.fn().mockImplementation(() => new Promise<Response>(r => { resolve = r })))
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click')
    useSessionStore().apiKey = 'another-test-key'; await flushPromises()
    resolve(jsonResponse(state)); await flushPromises()
    expect(view.text()).not.toContain('希望使用中文')
    view.unmount()
  })
  it('搜索候选后需核对原文，按两条记录的版本替换', async () => {
    const old = { ...row, recordId: 8, state: 'ACTIVE', text: '偏好英文', version: 4 }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items: [old, row] }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(jsonResponse({ ...state, items: [{ ...row, state: 'ACTIVE' }] }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click'); await flushPromises()
    await view.get('input[type=search]').setValue('中文')
    expect(view.findAll('article')).toHaveLength(1)
    await buttonByText(view, '替换旧记忆').trigger('click')
    await view.get('select').setValue('8')
    expect(view.text()).toContain('偏好英文')
    expect(fetcher).toHaveBeenCalledTimes(1)
    await buttonByText(view, '确认替换').trigger('click'); await flushPromises()
    expect(JSON.parse(fetcher.mock.calls[1][1].body)).toEqual({
      action: 'REPLACE', expectedVersion: 0, targetId: 8, targetVersion: 4,
    })
    expect(view.find('select').exists()).toBe(false)
    view.unmount()
  })

  it('按筛选重置勾选，批量逐条校验版本并指出冲突', async () => {
    const first = { ...row, type: 'communication', confidence: 87 }
    const second = { ...row, recordId: 8, text: '我是工程师', type: 'work', confidence: 91, version: 2 }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items: [first, second] }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(jsonResponse({ code: 'conflict' }, 409))
      .mockResolvedValueOnce(jsonResponse({ ...state, items: [{ ...first, state: 'ACTIVE' }, second] }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click'); await flushPromises()
    expect(view.text()).toContain('沟通偏好')
    expect(view.text()).toContain('模型自评 87%')
    await view.get('input[type=checkbox]').setValue(true)
    await view.get('input[type=search]').setValue('工作背景')
    expect(view.findAll('article')).toHaveLength(1)
    await view.get('input[type=search]').setValue('')
    for (const checkbox of view.findAll('input[type=checkbox]')) {
      expect((checkbox.element as HTMLInputElement).checked).toBe(false)
      await checkbox.setValue(true)
    }
    await buttonByText(view, '确认所选').trigger('click'); await flushPromises()
    expect(fetcher.mock.calls.map(c => c[0])).toEqual(['/memory/governance',
      '/memory/governance/7/decision', '/memory/governance/8/decision', '/memory/governance'])
    expect(JSON.parse(fetcher.mock.calls[2][1].body)).toEqual({ action: 'APPROVE', expectedVersion: 2 })
    expect(view.text()).toContain('已确认 1 条')
    expect(view.text()).toContain('需核对记录 8')
    view.unmount()
  })

  it('批量拒绝遇到未知结果后停止发送并核对快照', async () => {
    const data = { ...state, items: [row, { ...row, recordId: 8 }] }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse(data))
      .mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce(jsonResponse(data))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel)
    await buttonByText(view, '管理记忆').trigger('click'); await flushPromises()
    for (const checkbox of view.findAll('input[type=checkbox]')) await checkbox.setValue(true)
    await buttonByText(view, '拒绝所选').trigger('click'); await flushPromises()
    expect(fetcher).toHaveBeenCalledTimes(3)
    expect(JSON.parse(fetcher.mock.calls[1][1].body).action).toBe('REJECT')
    expect(view.text()).toContain('需核对记录 7、8')
    view.unmount()
  })

  it('独立中心拒绝版本不一致的语义结果，保留关键词检索', async () => {
    const current = { ...row, state: 'ACTIVE', version: 3, visibility: 'USER' }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items: [current] }))
      .mockResolvedValueOnce(jsonResponse([{ recordId: 7, version: 2, score: .92, relation: 'duplicate' }]))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel, { props: { standalone: true } })
    await flushPromises()
    expect(fetcher).toHaveBeenCalledTimes(1)
    await view.get('input[type=search]').setValue('中文')
    await buttonByText(view, '语义搜索').trigger('click'); await flushPromises()
    expect(fetcher.mock.calls[1][0]).toBe('/agent/memory/search')
    expect(view.text()).toContain('请刷新后重新搜索')
    expect(view.text()).not.toContain('可能重复')
    expect(view.text()).toContain(row.text)
    view.unmount()
  })

  it('共享只提交所选范围与旧版本，刷新后展示实际状态', async () => {
    const current = { ...row, state: 'ACTIVE', version: 3, visibility: 'USER' }
    const changed = { ...current, visibility: 'AGENT', audience: 'worker', version: 4 }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items: [current] }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(jsonResponse({ ...state, items: [changed] }))
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel, { props: { standalone: true } })
    await flushPromises()
    await buttonByText(view, '共享权限').trigger('click')
    await view.get('select').setValue('AGENT')
    await view.get('select[aria-label="角色"]').setValue('worker')
    await view.get('form').trigger('submit'); await flushPromises()
    expect(fetcher.mock.calls[1][0]).toBe('/memory/governance/7/access')
    expect(JSON.parse(fetcher.mock.calls[1][1].body)).toEqual({ expectedVersion: 3, visibility: 'AGENT', audience: 'worker' })
    expect(view.text()).toContain('Agent 私有 worker')
    view.unmount()
  })
})

describe('记忆查询和清除范围', () => {
  const items = [
    { ...row, recordId: 1, text: '苹果', state: 'ACTIVE', type: 'work', importance: 0, useCount: 0 },
    { ...row, recordId: 2, text: '香蕉，包含工作背景', state: 'ACTIVE', type: 'goal' },
  ]
  async function start(fetcher: ReturnType<typeof vi.fn>) {
    setupCatalog()
    vi.stubGlobal('fetch', fetcher)
    const view = mount(MemoryGovernancePanel, { props: { standalone: true } })
    await flushPromises()
    return view
  }
  afterEach(() => { vi.unstubAllGlobals(); cleanup() })

  it.each(['旧成功', '旧失败', '切回原词'])('语义搜索丢弃%s，保留最新条件与结果', async (scenario) => {
    const slow = deferred<Response>()
    const view = await start(vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items }))
      .mockReturnValueOnce(slow.promise).mockResolvedValueOnce(jsonResponse([{ recordId: 2, version: 0, relation: 'other', score: 1 }])))
    const search = view.get('input[type=search]')
    await search.setValue('苹果')
    await buttonByText(view, '语义搜索').trigger('click')
    await search.setValue('香蕉')
    if (scenario === '切回原词') await search.setValue('苹果')
    await buttonByText(view, '语义搜索').trigger('click')
    await flushPromises()
    slow.resolve(scenario === '旧失败' ? jsonResponse({}, 500) : jsonResponse([{ recordId: 1, version: 0, score: 1 }]))
    await flushPromises()
    expect(view.get('.memory-text').text()).toBe(items[1]!.text)
    expect(view.text()).toContain('关联记忆')
    expect(view.text()).not.toContain('语义检索暂不可用')
    view.unmount()
  })

  it('分类精确匹配，缺失值不填零，真实 0 保留', async () => {
    const view = await start(vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items })))
    expect(view.findAll('article')[1]!.text()).not.toContain('重要性')
    await buttonByText(view, '工作背景 · 1').trigger('click')
    expect(view.findAll('article')).toHaveLength(1)
    expect(view.get('article').text()).toContain('重要性 0')
    expect(view.get('article').text()).toContain('入选 0 次')
    expect(view.text()).not.toContain(items[1]!.text)
    view.unmount()
  })

  it.each([null, { error: 'disabled' }, { removed: 1, tenantId: 'other' }, { tenantId: 'team', removed: -1 }])(
    '异常清除回执 %j 不提示成功', async receipt => {
      vi.stubGlobal('confirm', () => true)
      const view = await start(vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items }))
        .mockResolvedValueOnce(jsonResponse({ username: 'alice', tenant: 'team' })).mockResolvedValueOnce(jsonResponse(receipt)))
      await buttonByText(view, '清空记忆').trigger('click')
      await flushPromises()
      expect(view.get('[role=alert]').text()).toContain('清除')
      expect(view.text()).not.toMatch(/已保存|已清除/)
      view.unmount()
    },
  )

  it('确认说明租户和用户，取消时不执行，0 条清除回执有效', async () => {
    const ask = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    vi.stubGlobal('confirm', ask)
    const identity = { username: 'alice', tenant: 'team' }
    const fetcher = vi.fn().mockResolvedValueOnce(jsonResponse({ ...state, items }))
      .mockResolvedValueOnce(jsonResponse(identity)).mockResolvedValueOnce(jsonResponse(identity))
      .mockResolvedValueOnce(jsonResponse({ tenantId: 'team', removed: 0 })).mockResolvedValueOnce(jsonResponse({ ...state, items: [] }))
    const view = await start(fetcher)
    await buttonByText(view, '清空记忆').trigger('click')
    await flushPromises()
    expect(ask.mock.calls[0]![0]).toMatch(/team.*alice[\s\S]*全部会话/)
    expect(fetcher).toHaveBeenCalledTimes(2)
    await buttonByText(view, '清空记忆').trigger('click')
    await flushPromises()
    expect(view.text()).toContain('已清除 0 条记忆')
    view.unmount()
  })
})
