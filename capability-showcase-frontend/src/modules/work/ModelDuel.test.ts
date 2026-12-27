import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, deferred, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import ModelDuel from './ModelDuel.vue'

afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

const routes = ['日常问答', '文档检索', '售后咨询'].map((title, i) => ({
  id: 'r' + i,
  title,
  revision: i + 2,
  state: 'TEAM',
}))

async function prepare(choices = routes) {
  setupCatalog()
  const first = deferred<Response>()
  const calls: [string, string][] = []
  const confirm = vi.fn<() => boolean | Promise<boolean>>(() => true)
  vi.stubGlobal('confirm', confirm)
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (url.includes('/assets?')) return jsonResponse(choices)
    calls.push([url, JSON.parse(String(init.body)).question])
    return url.endsWith('/r0') ? first.promise : jsonResponse({}, 503)
  })
  const view = mount(ModelDuel, { attrs: { open: true } })
  await flushPromises()
  const [a, b] = view.findAll('select')
  await a.setValue('r0')
  await b.setValue('r1')
  await view.get('textarea').setValue('  原始问题  ')
  const run = buttonByText(view, '运行两条路由')
  return { view, a, b, run, first, calls, confirm }
}

it('响应乱序、部分失败、修改草稿和取消后，结果与评分仍属于原路由', async () => {
  const { view, a, run, first, calls, confirm } = await prepare()
  await run.trigger('click')
  await flushPromises()
  expect(calls).toEqual([
    ['/chat/workspace/compare/route/r0', '原始问题'],
    ['/chat/workspace/compare/route/r1', '原始问题'],
  ])
  const [left, right] = view.findAll('section')
  expect(left.text()).toContain('等待响应')
  expect(right.text()).toContain('503')
  first.resolve(
    jsonResponse({
      answer: { model: 'alpha', elapsed: 12, reply: '原回答', fallback: true },
    }),
  )
  await flushPromises()
  await left.get('select').setValue('4')
  await a.setValue('r2')
  await view.get('textarea').setValue('新问题')
  confirm.mockReturnValue(false)
  await run.trigger('click')
  await flushPromises()
  expect(left.text()).toContain('日常问答')
  expect(left.text()).not.toContain('售后咨询')
  expect(left.text()).toContain('原回答')
  expect(left.text()).toContain('备用')
  expect(right.text()).toContain('文档检索')
  expect(view.text()).toContain('原始问题')
  expect(view.text()).toContain('仍为上次对比结果')
  expect(left.get('select').element.value).toBe('4')
  expect(calls).toHaveLength(2)
  expect(confirm).toHaveBeenLastCalledWith(expect.stringContaining('售后咨询'))
  view.unmount()
})

it('确认期间重复触发只询问一次，取消不发出对比请求', async () => {
  const { view, run, confirm, calls } = await prepare()
  const pending = deferred<boolean>()
  confirm.mockImplementation(() => pending.promise)
  await Promise.all([run.trigger('click'), run.trigger('click')])
  expect(run.text()).toContain('运行两条路由')
  pending.resolve(false)
  await flushPromises()
  expect(confirm).toHaveBeenCalledTimes(1)
  expect(calls).toEqual([])
  expect(view.findAll('section')).toHaveLength(0)
  view.unmount()
})

it('同名不同路由可区分，空响应不再显示等待，也不自动重发', async () => {
  const { view, run, first, confirm, calls } = await prepare(routes.map((r) => ({ ...r, title: '同名路由' })))
  first.resolve(jsonResponse({}))
  await run.trigger('click')
  await flushPromises()
  expect(confirm).toHaveBeenCalledWith(expect.stringMatching(/同名路由.*r0.*同名路由.*r1/))
  expect(view.findAll('section')[0].text()).toContain('r0')
  expect(view.findAll('section')[1].text()).toContain('r1')
  expect(view.findAll('section')[0].text()).toContain('未收到有效回答')
  expect(calls).toHaveLength(2)
  view.unmount()
})

it('同名同版本在选择前可区分，搜索到新版后确认信息同步，历史结果不变', async () => {
  const choices = routes.map((r) => ({ ...r, title: '共享路由', revision: 2 }))
  const { view, a, run, first, confirm, calls } = await prepare(choices)
  expect(a.get('option[value="r0"]').text()).toContain('r0')
  expect(a.get('option[value="r1"]').text()).toContain('r1')
  first.resolve(jsonResponse({ answer: { reply: '旧回答', model: 'alpha', elapsed: 30 } }))
  await run.trigger('click')
  await flushPromises()
  choices[0] = { ...choices[0], title: '新名称', revision: 3 }
  await buttonByText(view, '搜索').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('仍为上次对比结果')
  expect(view.get('section').text()).toContain('选择时版本 v2')
  confirm.mockReturnValue(false)
  await run.trigger('click')
  await flushPromises()
  expect(confirm).toHaveBeenLastCalledWith(expect.stringMatching(/新名称.*v3.*共享路由.*v2/))
  expect(calls).toHaveLength(2)
  view.unmount()
})

it('跨页保留已选项的名称、版本和标识，清空后不残留', async () => {
  const choices = Array.from({ length: 51 }, (_, i) => ({
    ...routes[0],
    id: 'r' + i,
  }))
  const { view, a } = await prepare(choices)
  choices.splice(0, 50)
  await buttonByText(view, '下一页').trigger('click')
  await flushPromises()
  expect(a.get('option[value="r0"]').text()).toMatch(/日常问答.*v2.*r0/)
  expect(view.get('#' + a.attributes('aria-describedby')).text()).toContain('已选项不在本页 · r0')
  expect(a.element.value).toBe('r0')
  await a.setValue('')
  expect(a.find('option[value="r0"]').exists()).toBe(false)
  expect(a.attributes('aria-describedby')).toBeUndefined()
  view.unmount()
})
