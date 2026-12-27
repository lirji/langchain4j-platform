import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import CapabilityRunner from '../capability/CapabilityRunner.vue'
import AgentLabView from '../../modules/agent/AgentLabView.vue'
import ChatConsoleView from '../../modules/chat/ChatConsoleView.vue'
import { capability, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'

const global = { stubs: { RouterLink: RouterLinkStub } }
const forms = [
  ['对话', '.chat__textarea', '/chat?', () => mount(ChatConsoleView, { props: { moduleId: 'chat', capId: 'chat.sync' }, global })],
  ['智能体', '[aria-label="目标输入"]', '/agent/run', () => mount(AgentLabView, { props: { moduleId: 'agent' }, global })],
  ['退款', 'textarea', '/workflow/refund/start', () => mount(CapabilityRunner,
    { props: { cap: capability('workflow.refund.start') }, global })],
] as const

beforeEach(() => { setupCatalog() })
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

describe.each(forms)('%s · 执行快捷键', (_, selector, path, factory) => {
  it.each(['ctrlKey', 'metaKey'] as const)('%s 只响应一次明确提交，跳过输入法与已处理的按键', async modifier => {
    const send = vi.fn().mockResolvedValue(jsonResponse({
      answer: '收到', reply: '收到', status: 'COMPLETED', instanceId: 'F-1',
    }))
    vi.stubGlobal('fetch', send)
    const view = factory()
    try {
      const input = view.get<HTMLTextAreaElement>(selector)
      await input.setValue('确认后发出')
      const dispatch = async (extra: KeyboardEventInit = {}, handled = false) => {
        const key = new KeyboardEvent('keydown', { key: 'Enter', [modifier]: true, bubbles: true, cancelable: true, ...extra })
        if (handled) key.preventDefault()
        input.element.dispatchEvent(key)
        await flushPromises()
        return key.defaultPrevented
      }
      expect(await dispatch({ isComposing: true })).toBe(false)
      expect(await dispatch({ keyCode: 229 })).toBe(false)
      expect(await dispatch({ altKey: true })).toBe(false)
      expect(await dispatch({ shiftKey: true })).toBe(false)
      await dispatch({}, true)
      expect(await dispatch({ repeat: true })).toBe(true)
      expect(input.element.value).toBe('确认后发出')
      expect(send).not.toHaveBeenCalled()
      expect(await dispatch()).toBe(true)
      await flushPromises()
      await dispatch({ repeat: true })
      expect(send).toHaveBeenCalledTimes(1)
      expect(send.mock.calls[0][0]).toContain(path)
    } finally {
      view.unmount()
    }
  })
})

describe.each(forms)('%s · 运行中退出', (_, selector, _path, factory) => {
  it('输入法和重复 Esc 不取消请求，普通 Esc 停止等待且不重发', async () => {
    let signal: AbortSignal | undefined
    const send = vi.fn((_url: string, init: RequestInit) => new Promise((_resolve, reject) => {
      signal = init.signal ?? undefined
      signal?.addEventListener('abort', () => reject(new DOMException('取消', 'AbortError')), { once: true })
    }))
    vi.stubGlobal('fetch', send)
    const view = factory()
    try {
      const input = view.get<HTMLTextAreaElement>(selector)
      await input.setValue('输入尚未结束')
      await input.trigger('keydown', { key: 'Enter', ctrlKey: true })
      await flushPromises()
      expect(signal?.aborted).toBe(false)
      await input.trigger('keydown', { key: 'Escape', isComposing: true })
      await input.trigger('keydown', { key: 'Escape', repeat: true })
      expect(signal?.aborted).toBe(false)
      await input.trigger('keydown', { key: 'Escape' })
      await flushPromises()
      expect(signal?.aborted).toBe(true)
      expect(send).toHaveBeenCalledTimes(1)
    } finally {
      view.unmount()
    }
  })
})
