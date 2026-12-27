import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, deferred, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import Libraries from './Libraries.vue'

vi.mock('vue-router', async (original) => ({
  ...(await original<typeof import('vue-router')>()),
  useRoute: () => ({ query: {} }),
  onBeforeRouteLeave: vi.fn(),
}))

afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it.each([200, 503])('切换集合后清除历史版本错误，隔离旧请求返回的 %i', async status => {
  setupCatalog()
  const assets = ['甲', '乙'].map(title => ({
    id: title === '甲' ? 'a' : 'b', title, mine: true, kind: 'library', state: 'TEAM',
    createdAt: Date.now(), revision: 3, config: { documents: [] },
  }))
  const pending = deferred<Response>()
  let attempts = 0
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.includes('/assets?')) return jsonResponse(assets)
    if (url.endsWith('/a/history')) return attempts++ ? pending.promise : jsonResponse({}, 503)
    if (url.endsWith('/b/history')) return jsonResponse([{ ...assets[1], revision: 2 }])
    if (url.includes('/rag/documents')) return jsonResponse({ items: [], total: 0 })
    return jsonResponse([])
  }))
  const view = mount(Libraries, { global: { stubs: { RouterLink: RouterLinkStub } } })
  await flushPromises()
  async function open(name: string) {
    await view.get('[aria-label="打开集合 ' + name + '"]').trigger('click')
    await flushPromises()
  }
  async function click(label: string) {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await open('甲')
  await click('读取最近 30 版')
  expect(view.find('[role=alert]').exists()).toBe(true)
  await click('返回集合列表')
  await open('乙')
  expect(view.find('[role=alert]').exists()).toBe(false)
  await click('返回集合列表')
  await open('甲')
  await click('读取最近 30 版')
  expect(view.text()).toContain('正在读取版本')
  await click('返回集合列表')
  await open('乙')
  expect(buttonByText(view, '读取最近 30 版').attributes('disabled')).toBeUndefined()
  await click('读取最近 30 版')
  await view.get('.version-select select').setValue('2')
  pending.resolve(jsonResponse([assets[0]], status))
  await flushPromises()
  expect(view.text()).toContain('从 v2 到 v3')
  expect(view.get('.version-select').text()).toContain('乙')
  expect(view.find('[role=alert]').exists()).toBe(false)
  view.unmount()
})

it.each([503, 200])('自动反馈回执异常（HTTP %i）只重试反馈，同一问题不会重复记录', async status => {
  setupCatalog()
  const queries: string[] = []
  const submissions: { question: string; idempotencyKey: string }[] = []
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url.includes('/assets?')) return jsonResponse([{
      id: 'lib', title: '资料', mine: true, state: 'TEAM', revision: 1, config: { documents: ['one'] },
    }])
    if (url.includes('/rag/documents')) return jsonResponse({ items: [], total: 0 })
    if (url.endsWith('/rag/query')) {
      queries.push(JSON.parse(String(init?.body)).query)
      return jsonResponse({ hits: [] })
    }
    if (url.endsWith('/operations/feedback')) {
      const input = JSON.parse(String(init?.body))
      submissions.push(input)
      if (submissions.length === 1) return jsonResponse({}, status)
      return jsonResponse({ id: 'ok', input })
    }
    return jsonResponse([])
  })
  const view = mount(Libraries, { global: { stubs: { RouterLink: RouterLinkStub } } })
  await flushPromises()
  await view.get('[aria-label="打开集合 资料"]').trigger('click')
  await flushPromises()
  const click = async (label: string) => {
    if (label === '运行对比')
      question.element.closest('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
    else await buttonByText(view, label).trigger("click")
    await flushPromises()
  }
  await click('检索对比')
  const question = view.get('[aria-label="测试问题"]')
  const section = question.element.closest('section')!
  const capture = view.findAll('input[type=checkbox]').find(node => section.contains(node.element))!
  await capture.setValue(true)
  await question.setValue('问题甲')
  await click('运行对比')
  expect(section.textContent).toContain('自动记录未确认')
  expect(section.textContent).not.toContain('反馈本次检索')
  await click('仅重试反馈')
  expect(queries).toEqual(['问题甲'])
  expect(submissions).toHaveLength(2)
  expect(submissions[1]).toEqual(submissions[0])
  expect(section.textContent).toContain('已进入反馈收件箱')
  await click('运行对比')
  expect(submissions).toHaveLength(2)
  await question.setValue('问题乙')
  expect(section.textContent).not.toContain('已进入反馈收件箱')
  await click('运行对比')
  expect(submissions[2].question).toBe('问题乙')
  expect(submissions[2].idempotencyKey).not.toBe(submissions[0].idempotencyKey)
  await capture.setValue(false)
  await question.setValue('问题丙')
  await click('运行对比')
  expect(section.textContent).toContain('反馈本次检索')
  expect(submissions).toHaveLength(3)
  view.unmount()
})
