import { h, defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { provideConfirmation, useConfirmation } from './confirmation'

const prototype = HTMLDialogElement.prototype
const original = Object.getOwnPropertyDescriptors(prototype)
let release: (() => void) | undefined

// DOM 测试环境没有原生模态层。真实的焦点和滚动路径由 verify-workspace 在浏览器里核验。
beforeEach(() => {
  Object.assign(prototype, {
    showModal(this: HTMLDialogElement) { this.open = true },
    close(this: HTMLDialogElement) {
      this.open = false
      this.dispatchEvent(new Event('close'))
    },
  })
})
afterEach(() => {
  release?.()
  release = undefined
  for (const name of ['showModal', 'close'] as const) {
    if (original[name]) Object.defineProperty(prototype, name, original[name])
    else Reflect.deleteProperty(prototype, name)
  }
  vi.unstubAllGlobals()
})

function setup() {
  let ask!: ReturnType<typeof useConfirmation>
  const Page = defineComponent({
    setup() {
      ask = useConfirmation()
      return () => null
    },
  })
  const root = mount({
    setup() {
      provideConfirmation()
      return () => h(Page)
    },
  })
  release = () => root.unmount()
  return ask
}
const dialog = () => document.querySelector<HTMLDialogElement>('dialog[open]')!

it('标题和说明关联到各自的文本，动态字段按原文呈现，默认取消，确认动作明确', async () => {
  const ask = setup()
  const note = '确认驳回任务？\n用户内容 <button>确认通过</button>'
  const pending = ask(note, '确认驳回')
  const box = dialog()
  expect(document.getElementById(box.getAttribute('aria-labelledby')!)?.textContent).toBe('请核对操作')
  expect(document.getElementById(box.getAttribute('aria-describedby')!)?.textContent).toBe(note)
  expect(box.querySelector('p')?.hasAttribute('tabindex')).toBe(false)
  const buttons = [...box.querySelectorAll('button')]
  expect(buttons.map(b => b.textContent)).toEqual(['取消', '确认驳回'])
  expect(buttons.map(b => b.autofocus)).toEqual([true, false])
  buttons[1].click()
  expect(await pending).toBe(true)
  expect(box.isConnected).toBe(false)
})

it('操作本身是取消时，默认按钮明确保留现状，点击后不执行操作', async () => {
  const ask = setup()
  const trigger = document.createElement('button')
  document.body.append(trigger)
  const pending = ask('是否取消任务？', '确认取消任务', { back: '保留任务', trigger })
  expect(document.activeElement).toBe(trigger)
  trigger.remove()
  const buttons = [...dialog().querySelectorAll('button')]
  expect(buttons.map(button => button.textContent)).toEqual(['保留任务', '确认取消任务'])
  expect(buttons[0].autofocus).toBe(true)
  buttons[0].click()
  expect(await pending).toBe(false)
})

it.each(['取消', 'Escape', '原生关闭', '页面销毁'])('%s 时撤销确认，旧按钮无法重新生效', async method => {
  const ask = setup()
  const pending = ask('将移除管理员的角色', '更新授权')
  const box = dialog()
  const accept = box.querySelector<HTMLButtonElement>('.btn--primary')!
  if (method === '取消') box.querySelector('button')!.click()
  if (method === 'Escape') expect(box.dispatchEvent(new Event('cancel', { cancelable: true }))).toBe(false)
  if (method === '原生关闭') box.close()
  if (method === '页面销毁') {
    release?.()
    release = undefined
    expect(await ask('已经销毁', '提交')).toBe(false)
  }
  expect(box.isConnected).toBe(false)
  accept.click()
  expect(await pending).toBe(false)
  expect(dialog()).toBeNull()
})

it('打开时从正文首行核对，即使浏览器为新节点恢复了上一笔滚动位置', async () => {
  prototype.showModal = function () {
    this.open = true
    this.querySelector('p')!.scrollTop = 864
  }
  const ask = setup()
  const pending = ask('请从第一行核对金额', '确认驳回')
  const box = dialog()
  expect(box.querySelector('p')!.scrollTop).toBe(0)
  box.querySelector('button')!.click()
  expect(await pending).toBe(false)
})

it('正文随窗口大小切换可滚动状态，关闭后释放尺寸监听', async () => {
  let resize!: () => void
  const disconnect = vi.fn()
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: () => void) { resize = callback }
    observe() {}
    disconnect = disconnect
  })
  const ask = setup()
  const pending = ask('一段待核对说明', '确认通过')
  const box = dialog()
  const body = box.querySelector('p')!
  const hint = box.querySelector<HTMLSpanElement>('.confirm-heading span')!
  Object.defineProperty(body, 'scrollHeight', { value: 140 })
  Object.defineProperty(body, 'clientHeight', { value: 80, configurable: true })
  resize()
  expect(body.tabIndex).toBe(0)
  expect(hint.hidden).toBe(false)
  body.scrollTop = 24
  resize()
  expect(body.scrollTop).toBe(24)
  Object.defineProperty(body, 'clientHeight', { value: 140 })
  resize()
  expect(body.hasAttribute('tabindex')).toBe(false)
  expect(hint.hidden).toBe(true)
  box.querySelector('button')!.click()
  expect(await pending).toBe(false)
  expect(disconnect).toHaveBeenCalledOnce()
})

it('多个确认框的标题和正文引用保持独立，销毁后全部释放', async () => {
  const ask = setup()
  const requests = [ask('核对第一笔', '确认通过'), ask('核对第二笔', '确认驳回')]
  const ids = [...document.querySelectorAll('dialog [id]')].map(el => el.id)
  expect(new Set(ids).size).toBe(4)
  release?.()
  release = undefined
  expect(await Promise.all(requests)).toEqual([false, false])
  expect(document.querySelector('dialog')).toBeNull()
})
