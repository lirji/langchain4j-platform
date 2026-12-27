import { afterEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { deferred } from '../../test/interactionHarness'
import CopyButton from './CopyButton.vue'
import SseConsole from '../capability/SseConsole.vue'
import ResultTable from '../../modules/_shared/ResultTable.vue'

const clipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
const legacy = Object.getOwnPropertyDescriptor(document, 'execCommand')
const text = '原文\n包含空格  和编号-001'
function replaceClipboard(writeText?: (value: string) => Promise<void>) {
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value: writeText ? { writeText } : undefined,
  })
}
function legacyCopy(handler: (name: string) => boolean) {
  const fn = vi.fn(handler)
  Object.defineProperty(document, 'execCommand', { configurable: true, value: fn })
  return fn
}
afterEach(() => {
  if (clipboard) Object.defineProperty(navigator, 'clipboard', clipboard)
  else Reflect.deleteProperty(navigator, 'clipboard')
  if (legacy) Object.defineProperty(document, 'execCommand', legacy)
  else Reflect.deleteProperty(document, 'execCommand')
  vi.useRealTimers()
  document.body.replaceChildren()
})

it('复制准确原文，忙碌期间按键不重复写，结果播报后恢复原按钮', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  const wait = deferred<void>()
  const write = vi.fn(() => wait.promise)
  replaceClipboard(write)
  const view = mount(CopyButton, { props: { text, label: '复制任务编号' }, attachTo: document.body })
  try {
    const button = view.get('button')
    button.element.focus()
    await button.trigger('click')
    await button.trigger('click')
    expect(write.mock.calls).toEqual([[text]])
    expect(button.attributes('aria-disabled')).toBe('true')
    expect(button.text()).toContain('复制中')
    wait.resolve()
    await flushPromises()
    expect(button.text()).toContain('已复制')
    expect(view.get('[role=status]').text()).toContain('成功')
    expect(document.activeElement).toBe(button.element)
    await vi.advanceTimersByTimeAsync(1800)
    expect(button.text()).toBe('复制任务编号')
    expect(view.get('[role=status]').text()).toBe('')
  } finally {
    view.unmount()
  }
})

it('系统拒绝后提示失败，不回退到旧接口，不显示原文或异常，允许主动重试', async () => {
  const write = vi.fn().mockRejectedValueOnce(new Error(text)).mockResolvedValue(undefined)
  const fallback = legacyCopy(() => true)
  replaceClipboard(write)
  const view = mount(CopyButton, { props: { text } })
  try {
    await view.get('button').trigger('click')
    await flushPromises()
    expect(view.get('button').text()).toBe('复制失败')
    expect(view.get('[role=status]').text()).toContain('手动')
    expect(view.html()).not.toContain('编号-001')
    expect(fallback).not.toHaveBeenCalled()
    await view.get('button').trigger('click')
    await flushPromises()
    expect(view.get('button').text()).toContain('已复制')
    expect(write).toHaveBeenCalledTimes(2)
  } finally {
    view.unmount()
  }
})

it.each(['成功', '拒绝', '异常'])('缺少新接口时在当前模态内复制，旧接口%s均释放临时输入并恢复焦点', async result => {
  replaceClipboard()
  const dialog = document.createElement('dialog')
  dialog.open = true
  document.body.append(dialog)
  const snapshots: string[] = []
  const fallback = legacyCopy(() => {
    const node = dialog.querySelector('textarea')
    if (node) snapshots.push(node.value.slice(node.selectionStart, node.selectionEnd))
    if (result === '异常') throw new Error('unavailable')
    return result === '成功'
  })
  const view = mount(CopyButton, { props: { text }, attachTo: dialog })
  try {
    const button = view.get('button')
    button.element.focus()
    await button.trigger('click')
    await flushPromises()
    expect(fallback.mock.calls).toEqual([['copy']])
    expect(document.querySelector('textarea')).toBeNull()
    expect(snapshots).toEqual([text])
    expect(button.text()).toContain(result === '成功' ? '已复制' : '复制失败')
    expect(document.activeElement).toBe(button.element)
  } finally {
    view.unmount()
  }
})

it('内容 A 到 B 再回 A 后，迟到的写入不改变当前反馈，卸载清掉计时器', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  const wait = deferred<void>()
  const write = vi.fn().mockReturnValueOnce(wait.promise).mockResolvedValue(undefined)
  replaceClipboard(write)
  const view = mount(CopyButton, { props: { text } })
  try {
    await view.get('button').trigger('click')
    await view.setProps({ text: '替换' })
    await view.setProps({ text })
    wait.resolve()
    await flushPromises()
    expect(view.get('button').text()).toBe('复制')
    await view.get('button').trigger('click')
    await flushPromises()
    expect(view.get('button').text()).toContain('已复制')
    expect(vi.getTimerCount()).toBe(1)
  } finally {
    view.unmount()
  }
  expect(vi.getTimerCount()).toBe(0)
})

it('记录详情来回翻条后不能把上一笔复制结果贴到当前访问', async () => {
  const wait = deferred<void>()
  const write = vi.fn(() => wait.promise)
  replaceClipboard(write)
  const rows = [{ id: 'first', value: [0, false] }, { id: 'second' }]
  const view = mount(ResultTable, {props: { rows }, attachTo: document.body})
  try {
    await view.get('tbody .rt__action button').trigger('click')
    const copy = () => view.findAll('dialog button').find(el => el.text().includes('复制'))!
    await copy().trigger('click')
    expect(write).toHaveBeenCalledWith(JSON.stringify(rows[0], null, 2))
    await view.get('dialog .rt__pager button:last-child').trigger('click')
    await view.get('dialog .rt__pager button:first-child').trigger('click')
    wait.resolve()
    await flushPromises()
    expect(copy().text()).toBe('复制完整记录')
  } finally {
    view.unmount()
  }
})

it('无法序列化的字段仍能查看，复制失败不会清空剪贴板', async () => {
  const write = vi.fn(async () => {})
  replaceClipboard(write)
  const view = mount(ResultTable, { props: { rows: [{ id: 'kept', amount: BigInt(42) }] } })
  try {
    await view.get('tbody .rt__action button').trigger('click')
    expect(view.get('dialog').text()).toContain('42')
    await view.get('dialog .copy-btn').trigger('click')
    await flushPromises()
    expect(view.get('dialog .copy-btn').text()).toContain('复制失败')
    expect(write).not.toHaveBeenCalled()
  } finally {
    view.unmount()
  }
})

it('复制反馈不替换流式护栏提示，收到新内容后不再显示旧反馈', async () => {
  replaceClipboard(vi.fn().mockRejectedValue(new Error('denied')))
  const view = mount(SseConsole, { props: {
    tokens: '合成文本', events: [], status: 'streaming', note: '护栏提示',
  } })
  try {
    await view.get('.copy-btn').trigger('click')
    await flushPromises()
    expect(view.get('.copy-btn').text()).toBe('复制失败')
    expect(view.get('.sse__note[role=status]').text()).toBe('护栏提示')
    await view.setProps({ tokens: '合成文本继续输出' })
    expect(view.get('.copy-btn').text()).toBe('复制')
    expect(view.get('.sse__note[role=status]').text()).toBe('护栏提示')
  } finally {
    view.unmount()
  }
})
