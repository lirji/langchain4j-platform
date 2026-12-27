import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { cleanup, deferred, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { useUiStore } from '../../stores/ui'
import CommandPalette from './CommandPalette.vue'

const push = vi.hoisted(() => vi.fn())
vi.mock('vue-router', async original => ({
  ...(await original<typeof import('vue-router')>()),
  useRouter: () => ({ push }),
}))

let view: VueWrapper
beforeEach(async () => {
  setupCatalog()
  vi.useFakeTimers()
  push.mockClear()
  view = mount(CommandPalette, { global: { stubs: { teleport: true } } })
  useUiStore().openCmdk()
  await nextTick()
})
afterEach(() => {
  view.unmount()
  vi.useRealTimers()
  vi.unstubAllGlobals()
  cleanup()
})
async function settle() {
  await vi.advanceTimersByTimeAsync(360)
  await flushPromises()
}
const input = () => view.get('[role=combobox]')
const selected = () => view.get('[aria-selected=true]').text()
const rows = ['first', 'second'].map(id => ({ id, title: '退款助手', revision: 3, mine: true }))

it('迟到的同名业务记录不替换键盘已选能力，输入法确认不跳转', async () => {
  const pending = deferred<Response>()
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.includes('kind=agent')) return pending.promise
    return jsonResponse(url.includes('/rag/documents') ? { items: [] } : [])
  })
  await input().setValue('审批')
  await input().trigger('keydown', { key: 'ArrowDown' })
  const label = selected()
  expect(label).toContain('审批待办')
  await settle()
  pending.resolve(jsonResponse(rows))
  await flushPromises()
  expect(view.findAll('.cmdk__record')).toHaveLength(2)
  expect(selected()).toBe(label)
  for (const init of [{ isComposing: true }, { keyCode: 229 }, { repeat: true }, { ctrlKey: true }]) {
    await input().trigger('keydown', { key: 'Enter', ...init })
  }
  expect(push).not.toHaveBeenCalled()
  await input().trigger('keydown', { key: 'Enter' })
  expect(push.mock.calls[0][0]).toContain('/m/workflow/')
})

it('等待、全失败和部分恢复互斥，选择同名第二条按 ID 跳转', async () => {
  let failed = true
  vi.stubGlobal('fetch', async (url: string) =>
    !failed && url.includes('kind=library') ? jsonResponse(rows) : jsonResponse({}, 503),
  )
  await input().setValue('退款助手')
  expect(view.text()).toContain('正在搜索')
  expect(view.text()).not.toContain('无匹配结果')
  await settle()
  expect(view.text()).toContain('业务数据暂时无法查询')
  expect(view.text()).not.toContain('无匹配结果')
  failed = false
  await view.get('.cmdk__feedback button').trigger('click')
  await settle()
  expect(view.text()).toContain('部分来源不可用')
  const records = view.findAll('.cmdk__record')
  expect(records[1].text()).toContain('second')
  await records[1].trigger('click')
  expect(push).toHaveBeenCalledWith('/work/libraries?term=' + encodeURIComponent('退款助手') + '&asset=second')
})

it('同名同尾号展示完整标识，更新关键词后不接收旧结果', async () => {
  const old = deferred<Response>()
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.includes('kind=app')) {
      if (url.includes('term=old')) return old.promise
      return jsonResponse(rows.map(row => ({ ...row, id: row.id + '-12345678' })))
    }
    return jsonResponse(url.includes('/rag/documents') ? { items: [] } : [])
  })
  await input().setValue('old')
  await settle()
  await input().setValue('new')
  await settle()
  old.resolve(jsonResponse([{ ...rows[0], title: '过期结果' }]))
  await flushPromises()
  expect(view.text()).not.toContain('过期结果')
  expect(view.text()).toContain('first-12345678')
  expect(view.text()).toContain('second-12345678')
})
