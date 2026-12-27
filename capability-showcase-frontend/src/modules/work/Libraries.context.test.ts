import { useAuthStore } from '../../stores/auth'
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

it.each([
  { ingest: false, mine: false },
  { ingest: false, mine: true },
  { ingest: true, mine: false },
  { ingest: true, mine: true },
])('区分租户运营和集合维护权 ingest=$ingest mine=$mine', async ({ ingest, mine }) => {
  setupCatalog('')
  const auth = useAuthStore()
  auth.accessToken = 'test'
  auth.user = { username: 'member', tenant: 'team', scopes: ingest ? ['chat', 'ingest'] : ['chat'] }
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.includes('/assets?')) return jsonResponse([{
      id: 'lib', title: '指南', mine, state: 'TEAM', revision: 1, config: { documents: ['one'] },
    }])
    if (url.includes('/rag/documents')) return jsonResponse({ items: [], total: 0 })
    if (url.endsWith('/rag/query')) return jsonResponse({ hits: [] })
    return jsonResponse([])
  })
  const view = mount(Libraries, { global: { stubs: { RouterLink: RouterLinkStub } } })
  await flushPromises()
  await view.get('[aria-label="打开集合 指南"]').trigger('click')
  await flushPromises()
  await buttonByText(view, '运营与权限').trigger('click')
  const links = (name: string) => view.findAll('[data-to="/work/' + name + '"]').length
  expect(links('review')).toBe(ingest ? 1 : 0)
  expect(view.get('nav[aria-label="知识库功能"]').findAll('[data-to="/work/review"]')).toHaveLength(ingest ? 1 : 0)
  expect(links('sources')).toBe(ingest ? 1 : 0)
  expect(links('quality')).toBe(ingest ? 1 : 0)
  expect(links('access')).toBeGreaterThan(0)
  const editable = mine && ingest
  await buttonByText(view, editable ? '文档维护' : '文档浏览').trigger('click')
  expect(view.text().includes('批量加入')).toBe(editable)
  expect(view.text().includes('已选 0 份')).toBe(editable)
  await buttonByText(view, '检索对比').trigger('click')
  const input = view.get('[aria-label="测试问题"]')
  await input.setValue('如何报销')
  input.element.closest('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
  await flushPromises()
  expect(view.text()).toContain('提交检索反馈')
  expect(view.text().includes('审核与修订')).toBe(ingest)
  expect(view.text().includes('从反馈建立评测集')).toBe(ingest)
  view.unmount()
})
