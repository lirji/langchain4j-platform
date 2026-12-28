import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import ChatConsoleView from './ChatConsoleView.vue'
import { buttonByText, cleanup, deferred, jsonResponse, setupCatalog, sseResponse } from '../../test/interactionHarness'

/**
 * Chat 控制台交互测试：参数映射→请求→气泡状态机→SSE 终态→画像读写。
 * 疑似 bug（issue-10/11）以 skip+期望行为呈现，不锁定错误现状。
 */

async function settle(): Promise<void> {
  for (let i = 0; i < 4; i += 1) {
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
  }
  await flushPromises()
}

function mode(wrapper: ReturnType<typeof mount>, label: string) {
  const value = wrapper.findAll('.chat__mode').find((b) => b.text().includes(label))
  if (!value) throw new Error(`missing mode ${label}`)
  return value
}

describe('ChatConsoleView interaction', () => {
  beforeEach(() => {
    setupCatalog()
    vi.stubGlobal('crypto', {
      ...globalThis.crypto,
      randomUUID: () => '12345678-abcd-ef00-1111-222222222222',
    })
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
    cleanup()
  })

  it('切换会话时保留原消息的待确认评价，新会话提交不取消旧评价', async () => {
    const pending = deferred<Response>()
    const sent: { body: Record<string, string>; signal: AbortSignal }[] = []
    vi.stubGlobal('confirm', () => true)
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (!url.endsWith('/operations/feedback')) return jsonResponse({ reply: '回答' })
      const body = JSON.parse(String(init.body))
      sent.push({ body, signal: init.signal! })
      if (sent.length === 1) return pending.promise
      return jsonResponse({ id: 'other', input: body })
    })
    const view = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' } })
    async function click(label: string) {
      await buttonByText(view, label).trigger('click')
      await settle()
    }
    await view.get('.chat__textarea').setValue('甲问题')
    await click('发送')
    await click('有帮助')
    await click('新会话')
    await view.get('.chat__textarea').setValue('乙问题')
    await click('发送')
    await click('未解决')
    expect(view.text()).toContain('已反馈 · 未解决')
    expect(sent[0].signal.aborted).toBe(false)
    await click('会话记录')
    const row = view.findAll('input[aria-label="会话标题"]').find(n => (n.element as HTMLInputElement).value === '甲问题')!
    const resume = row.element.closest('section')!.querySelector('button')!
    resume.click()
    await settle()
    expect(view.text()).toContain('正在提交评价')
    pending.resolve(jsonResponse({ id: 'first', input: sent[0].body }))
    await settle()
    expect(view.text()).toContain('已反馈 · 有帮助')
    expect(sent).toHaveLength(2)
    view.unmount()
  })

  it('键盘切换模式时保留输入，示例只填入空草稿并聚焦', async () => {
    const view = mount(ChatConsoleView, { attachTo: document.body, props: { moduleId: 'chat', capId: 'chat.sync' } })
    try {
      const tabs = view.findAll('.chat__mode')
      await tabs[0].trigger('keydown', { key: 'End' })
      expect(tabs.at(-1)!.attributes('aria-selected')).toBe('true')
      await tabs.at(-1)!.trigger('keydown', { key: 'ArrowRight' })
      expect(tabs[0].attributes('tabindex')).toBe('0')
      await view.get('.chat__starter').trigger('click')
      await flushPromises()
      const field = view.get<HTMLTextAreaElement>('.chat__textarea')
      expect(document.activeElement).toBe(field.element)
      expect(field.element.value).not.toBe('')
      expect(view.find('.chat__starter').exists()).toBe(false)
      await field.setValue('未发送的问题')
      await tabs[0].trigger('keydown', { key: 'ArrowRight' })
      expect(field.element.value).toBe('未发送的问题')
    } finally {
      view.unmount()
    }
  })

  it('新会话保留上次草稿，可按分组和标题找回', async()=>{
    const view=mount(ChatConsoleView,{props:{moduleId:'chat',capId:'chat.sync'}})
    await view.get('.chat__textarea').setValue('未提交内容')
    await buttonByText(view,'新会话').trigger('click')
    expect((view.get('.chat__textarea').element as HTMLTextAreaElement).value).toBe('')
    await buttonByText(view,'会话记录').trigger('click')
    await view.get('[aria-label="会话标题"]').setValue('售后')
    await view.get('[aria-label="会话分组"]').setValue('客服')
    await view.get('[aria-label="搜索会话"]').setValue('客服')
    await buttonByText(view,'继续会话').trigger('click')
    expect((view.get('.chat__textarea').element as HTMLTextAreaElement).value).toBe('未提交内容')
    view.unmount()
  })

  it('同步：参数表单映射到 query/body，成功形成用户/助手气泡并消毒 HTML', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ reply: '<img src=x onerror="boom()">**ok**' }))
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' } })
    await buttonByText(wrapper, '参数').trigger('click')
    const params = wrapper.findAll('.chat__param-input')
    expect((params[0].element as HTMLInputElement).value).toBe('web-12345678')
    await params[1].setValue(' policy ')
    await wrapper.get('textarea[placeholder*="输入消息"]').setValue(' hello ')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(url).toBe('/chat?chatId=web-12345678')
    expect(JSON.parse(String(init.body))).toEqual({ message: 'hello', category: 'policy' })
    expect(wrapper.findAll('.msg--user')).toHaveLength(1)
    expect(wrapper.findAll('.msg--assistant')).toHaveLength(1)
    expect(wrapper.get('.msg__md').text()).toContain('ok')
    // 无条件强断言：消毒后不得残留任何 on* 事件 handler 或 script 节点。
    expect(wrapper.find('.msg__md [onerror]').exists()).toBe(false)
    expect(wrapper.find('.msg__md script').exists()).toBe(false)
    expect(wrapper.text()).toContain('trace trace-12')
    wrapper.unmount()
  })

  it('流式：跨 chunk token、护栏 note 与 done 分别进入助手/系统消息', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse([
      'data: hel',
      'lo\n\nevent: blocked\ndata: unsafe\n\n',
      'data: world\n\nevent: done\ndata: {}\n\n',
    ])))
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await wrapper.get('.chat__textarea').setValue('stream me')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    expect(wrapper.get('.msg--assistant').text()).toContain('helloworld')
    expect(wrapper.get('.msg--system').text()).toContain('unsafe')
    expect(wrapper.find('.msg--streaming').exists()).toBe(false)
    wrapper.unmount()
  })

  it('HTTP 失败把助手气泡置 error，不残留「等待响应」或 markdown success', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse({ message: 'invalid category' }, 400)))
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' } })
    await wrapper.get('.chat__textarea').setValue('x')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    const bubble = wrapper.get('.msg--assistant')
    expect(bubble.classes()).toContain('msg--error')
    expect(bubble.text()).toContain('invalid category')
    expect(bubble.text()).not.toContain('等待响应')
    wrapper.unmount()
  })

  it('停止流会中止 signal 并把部分 token 标记为已中断', async () => {
    const encoder = new TextEncoder()
    let controller!: ReadableStreamDefaultController<Uint8Array>
    const body = new ReadableStream<Uint8Array>({
      start(c) {
        controller = c
        c.enqueue(encoder.encode('data: partial\n\n'))
      },
    })
    const fetchMock = vi.fn().mockImplementation((_url: string, init: RequestInit) => {
      init.signal?.addEventListener('abort', () =>
        controller.error(new DOMException('', 'AbortError')),
      )
      return Promise.resolve(new Response(body, { status: 200 }))
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await wrapper.get('.chat__textarea').setValue('x')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    await buttonByText(wrapper, '停止').trigger('click')
    await settle()
    expect((fetchMock.mock.calls[0][1] as RequestInit).signal?.aborted).toBe(true)
    expect(wrapper.get('.msg--assistant').text()).toContain('partial')
    expect(wrapper.get('.msg--assistant').text()).toContain('已中断')
    wrapper.unmount()
  })

  it('流式自动滚动守卫：上滑离底暂停跟随，回底部附近自动恢复', async () => {
    const encoder = new TextEncoder()
    let controller!: ReadableStreamDefaultController<Uint8Array>
    const body = new ReadableStream<Uint8Array>({
      start(c) {
        controller = c
        c.enqueue(encoder.encode('data: first\n\n'))
      },
    })
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(body, { status: 200 })))
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await wrapper.get('.chat__textarea').setValue('x')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()

    // jsdom 无排版：手工注入滚动几何。离底 1000-100-400=500 > 80 → 视为用户上滑中。
    const el = wrapper.get('.chat__transcript').element as HTMLElement
    Object.defineProperty(el, 'scrollHeight', { value: 1000, configurable: true })
    Object.defineProperty(el, 'clientHeight', { value: 400, configurable: true })
    Object.defineProperty(el, 'scrollTop', { value: 100, writable: true, configurable: true })

    controller.enqueue(encoder.encode('data: more\n\n'))
    await settle()
    expect(el.scrollTop).toBe(100) // 上滑中：新 token 不得拽回底部

    await buttonByText(wrapper, '回到最新消息 ↓').trigger('click')
    await settle()
    expect(el.scrollTop).toBe(1000)
    expect(wrapper.find('.chat__jump').exists()).toBe(false)
    el.scrollTop = 550 // 离底 50，恢复自动跟随
    controller.enqueue(encoder.encode('data: tail\n\nevent: done\ndata: {}\n\n'))
    await settle()
    expect(el.scrollTop).toBe(1000) // 恢复跟随：滚到 scrollHeight
    wrapper.unmount()
  })

  it('auto/cascade/memory 模式只发送各自目录声明的参数', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ reply: 'ok' }))
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    for (const [label, path] of [
      ['意图路由', '/chat/auto'],
      ['级联降级', '/chat/cascade'],
      ['长期记忆', '/agent/chat'],
    ] as const) {
      await mode(wrapper, label).trigger('click')
      await wrapper.get('.chat__textarea').setValue(label)
      await buttonByText(wrapper, '发送').trigger('click')
      await settle()
      const [url, init] = fetchMock.mock.calls.at(-1)! as [string, RequestInit]
      expect(url.startsWith(path)).toBe(true)
      const body = JSON.parse(String(init.body)) as Record<string, unknown>
      expect(body.message).toBe(label)
      if (path === '/agent/chat') {
        expect(url).toBe(path)
        expect(body).toEqual({ chatId: 'web-12345678', message: label })
      }
      if (path === '/chat/cascade') expect(Object.keys(body)).toEqual(['message'])
    }
    wrapper.unmount()
  })

  it('记忆候选显示待确认状态，可直接展开治理面板核对', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse({ reply: '好', preferenceStatus: 'pending' }))
      .mockResolvedValueOnce(jsonResponse({ enabled: true, generation: 0, items: [] }))
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.memory' } })
    await wrapper.get('.chat__textarea').setValue('我喜欢喝茶')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    expect(wrapper.get('.msg--assistant').text()).toContain('待确认')
    await wrapper.get('.chat__hint button').trigger('click')
    await settle()
    expect(fetchMock.mock.calls[1][0]).toBe('/memory/governance')
    expect(wrapper.get('.memory-governance').isVisible()).toBe(true)
    expect(wrapper.get('.memory-governance').text()).toContain('记忆已启用')
    wrapper.unmount()
  })

  it('MCP 当前 flag-off：composer 禁用且点击/快捷键均 0 fetch', async () => {
    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await mode(wrapper, 'MCP 工具').trigger('click')
    await wrapper.get('.chat__textarea').setValue('call tool')
    expect(buttonByText(wrapper, '发送').attributes('disabled')).toBeDefined()
    await wrapper.get('.chat__textarea').trigger('keydown', { ctrlKey: true, key: 'Enter' })
    expect(fetchMock).not.toHaveBeenCalled()
    expect(wrapper.get('.chat__gate').text()).toContain('app.conversation.mcp.enabled')
    wrapper.unmount()
  })

  it('画像 GET/DELETE 不按 chatId 分区，并区分空画像、成功清除与错误', async () => {
    vi.stubGlobal('confirm', () => true)
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse({ profile: ['vip'] }))
      .mockResolvedValueOnce(jsonResponse({ tenant: 'team', username: 'alice' }))
      .mockResolvedValueOnce(jsonResponse({ tenantId: 'team', removed: 1 }))
      .mockResolvedValueOnce(jsonResponse(null))
      .mockResolvedValueOnce(jsonResponse({ message: 'profile backend down' }, 500))
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await mode(wrapper, '长期记忆').trigger('click')
    await buttonByText(wrapper, '长期用户画像').trigger('click')
    await buttonByText(wrapper, '查看画像').trigger('click')
    await settle()
    expect(fetchMock.mock.calls[0][0]).toBe('/memory/profile')
    expect(wrapper.get('.chat__memory-pre').text()).toContain('vip')
    await buttonByText(wrapper, '清除画像').trigger('click')
    await settle()
    expect(fetchMock.mock.calls[1][0]).toBe('/auth/me')
    expect(fetchMock.mock.calls[2][0]).toBe('/memory/profile')
    expect((fetchMock.mock.calls[2][1] as RequestInit).method).toBe('DELETE')
    expect(wrapper.get('.chat__memory-pre').text()).toContain('已清除')
    // null 响应 → 诚实的「空画像」占位，而非崩溃或空白。
    await buttonByText(wrapper, '查看画像').trigger('click')
    await settle()
    expect(wrapper.get('.chat__memory-pre').text()).toContain('空画像')
    // 500 → memError 以 role=alert 呈现，不伪装成功。
    await buttonByText(wrapper, '查看画像').trigger('click')
    await settle()
    expect(wrapper.get('[data-mem-error]').text()).toContain('profile backend down')
    wrapper.unmount()
  })

  it('issue-10 回归：业务 error 保留已收 token，并另显示错误', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sseResponse([
      'data: partial answer\n\n',
      'event: error\ndata: tool failed\n\n',
    ])))
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await wrapper.get('.chat__textarea').setValue('x')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    expect(wrapper.get('.msg--assistant').text()).toContain('partial answer')
    expect(wrapper.get('.msg--system').text()).toContain('tool failed')
    wrapper.unmount()
  })

  it('抽取工单：气泡动作把文本送入工具并渲染 Ticket 卡片', async () => {
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse({ reply: '登录页打不开，很急' }))
      .mockResolvedValueOnce(
        jsonResponse({
          title: '登录失败',
          priority: 'HIGH',
          category: 'auth',
          summary: '手机打不开登录页',
          nextSteps: ['查网关日志'],
        }),
      )
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' } })
    await wrapper.get('.chat__textarea').setValue('登录页打不开')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    const extractBtns = wrapper.findAll('.msg--assistant button').filter((b) => b.text().includes('抽取工单'))
    expect(extractBtns.length).toBeGreaterThan(0)
    await extractBtns[0].trigger('click')
    expect((wrapper.get('[aria-label="待抽取文本"]').element as HTMLTextAreaElement).value).toContain(
      '登录页打不开，很急',
    )
    await wrapper.get('[data-tool="extract"] .btn--primary').trigger('click')
    await settle()
    const extractCall = fetchMock.mock.calls.find(([url]) => String(url).startsWith('/extract'))
    expect(extractCall).toBeTruthy()
    expect(String(extractCall![0])).toContain('/extract')
    expect(JSON.parse(String((extractCall![1] as RequestInit).body))).toEqual({ text: '登录页打不开，很急' })
    expect(wrapper.get('[data-ticket="true"]').text()).toContain('登录失败')
    expect(wrapper.get('[data-ticket="true"]').text()).toContain('HIGH')
    wrapper.unmount()
  })

  it('重复抽取同一条消息会重新定位，覆盖工单草稿需要确认且不会自动发起请求', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ reply: '原始回答' }))
    vi.stubGlobal('fetch', fetchMock)
    const confirm = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    vi.stubGlobal('confirm', confirm)
    const view = mount(ChatConsoleView, { attachTo: document.body, props: { moduleId: 'chat', capId: 'chat.sync' } })
    try {
      await view.get('.chat__textarea').setValue('如何处理')
      await buttonByText(view, '发送').trigger('click')
      await settle()
      const choose = () => buttonByText(view, '抽取工单').trigger('click')
      const field = view.get<HTMLTextAreaElement>('[aria-label="待抽取文本"]')
      await choose()
      await settle()
      expect(document.activeElement).toBe(field.element)
      await buttonByText(view, '会话工具').trigger('click')
      await choose()
      await settle()
      expect(field.isVisible()).toBe(true)
      expect(confirm).not.toHaveBeenCalled()
      await field.setValue('手工补充内容')
      await choose()
      await settle()
      expect(field.element.value).toBe('手工补充内容')
      await choose()
      await settle()
      expect(field.element.value).toBe('原始回答')
      expect(confirm).toHaveBeenCalledTimes(2)
      expect(fetchMock).toHaveBeenCalledTimes(1)
    } finally {
      view.unmount()
    }
  })

  it('单独的工单草稿随会话恢复，新会话和清空对话不沿用旧草稿', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse({ reply: '已收到' })))
    vi.stubGlobal('confirm', () => true)
    const view = mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' } })
    const field = view.get<HTMLTextAreaElement>('[aria-label="待抽取文本"]')
    await field.setValue('旧会话的工单草稿')
    await buttonByText(view, '新会话').trigger('click')
    expect(field.element.value).toBe('')
    await buttonByText(view, '会话记录').trigger('click')
    await buttonByText(view, '继续会话').trigger('click')
    expect(field.element.value).toBe('旧会话的工单草稿')
    await view.get('.chat__textarea').setValue('请处理')
    await buttonByText(view, '发送').trigger('click')
    await settle()
    await buttonByText(view, '清空').trigger('click')
    await settle()
    expect(field.element.value).toBe('')
    view.unmount()
  })

  it('工单只显示当前输入的结果，连改和迟到响应不会将旧内容贴到新草稿', async () => {
    const old = deferred<Response>()
    const fetchMock = vi.fn()
      .mockReturnValueOnce(old.promise)
      .mockResolvedValueOnce(jsonResponse({ title: '当前结果' }))
      .mockResolvedValueOnce(jsonResponse(null))
    vi.stubGlobal('fetch', fetchMock)
    const view = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    const field = view.get<HTMLTextAreaElement>('[aria-label="待抽取文本"]')
    const submit = view.get('[data-tool="extract"] .btn--primary')
    await field.setValue('旧内容')
    await submit.trigger('click')
    await settle()
    await field.setValue('新内容')
    await submit.trigger('click')
    await settle()
    expect(view.get('[data-ticket]').text()).toContain('当前结果')
    old.resolve(jsonResponse({ title: '过期结果' }))
    await settle()
    expect(view.get('[data-ticket]').text()).toContain('当前结果')
    await field.setValue('另一个问题')
    expect(view.find('[data-ticket]').exists()).toBe(false)
    await submit.trigger('click')
    await settle()
    expect(view.text()).toContain('未返回抽取结果')
    expect(view.find('[data-ticket]').exists()).toBe(false)
    view.unmount()
  })

  it('issue-11 回归：清空换 chatId 后清理旧画像且旧请求不能晚到', async () => {
    let resolveProfile!: (r: Response) => void
    const pending = new Promise<Response>((resolve) => { resolveProfile = resolve })
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(jsonResponse({ profile: 'old' }))
      .mockResolvedValueOnce(jsonResponse({ reply: 'ok' }))
      .mockReturnValueOnce(pending)
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(ChatConsoleView, { props: { moduleId: 'chat' } })
    await mode(wrapper, '长期记忆').trigger('click')
    await buttonByText(wrapper, '长期用户画像').trigger('click')
    await buttonByText(wrapper, '查看画像').trigger('click')
    await settle()
    expect(wrapper.get('.chat__memory-pre').text()).toContain('old')
    await wrapper.get('.chat__textarea').setValue('seed')
    await buttonByText(wrapper, '发送').trigger('click')
    await settle()
    // 发起一个 pending 的画像请求，随后清空（换 chatId）——旧请求晚到不得写入新会话抽屉。
    await buttonByText(wrapper, '查看画像').trigger('click')
    const confirmClear = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    vi.stubGlobal('confirm', confirmClear)
    await buttonByText(wrapper, '清空').trigger('click')
    await settle()
    expect(wrapper.get('.chat__memory-pre').text()).toContain('old')
    await buttonByText(wrapper, '清空').trigger('click')
    await settle()
    expect(wrapper.find('.chat__memory-pre').exists()).toBe(false)
    resolveProfile(jsonResponse({ profile: 'stale-late' }))
    await settle()
    expect(wrapper.find('.chat__memory-pre').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('stale-late')
    wrapper.unmount()
  })
})
