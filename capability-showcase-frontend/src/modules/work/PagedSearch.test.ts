import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import Access from './Access.vue'
import Libraries from './Libraries.vue'

vi.mock('vue-router', async (original) => ({
  ...(await original<typeof import('vue-router')>()),
  useRoute: () => ({ query: {} }),
  onBeforeRouteLeave: vi.fn(),
}))

const global = { stubs: { RouterLink: RouterLinkStub } }
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it('成员目录返回第一页、改页长与失败重试都沿用已提交的关键词', async () => {
  setupCatalog()
  const queries: string[] = []
  let fail = false
  vi.stubGlobal('fetch', async (url: string) => {
    if (url === '/auth/me') return jsonResponse({ username: 'admin', tenant: 'demo', scopes: ['role-admin'] })
    if (!url.includes('/admin/users?')) return jsonResponse([])
    queries.push(url.split('?')[1])
    if (fail) return jsonResponse({}, 503)
    return jsonResponse(Array.from({ length: 11 }, (_, i) => ({ username: 'member' + i, roles: [] })))
  })
  const view = mount(Access, { global })
  const click = async (label: string) => {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await flushPromises()
  await click('成员')
  const input = view.get('[aria-label="搜索账号或租户"]')
  await input.setValue(' A ')
  await view.get('form.toolbar').trigger('submit')
  await flushPromises()
  fail = true
  await click('下一页')
  await input.setValue('B')
  expect(view.text()).toContain('第 2 页加载失败')
  expect(view.text()).toContain('当前按「A」查询')
  fail = false
  await click('重试')
  await click('上一页')
  await view.get('select[aria-label="每页条数"]').setValue('20')
  await flushPromises()
  expect(queries.slice(-4)).toEqual([
    'offset=10&limit=11&term=A', 'offset=10&limit=11&term=A',
    'offset=0&limit=11&term=A', 'offset=0&limit=21&term=A',
  ])
  await view.get('form.toolbar').trigger('submit')
  await flushPromises()
  expect(queries.at(-1)).toBe('offset=0&limit=21&term=B')
  expect(view.text()).not.toContain('新关键词尚未提交')
  view.unmount()
})

it('文档末页消失仍能返回，原页重试保留勾选，提交不同关键词才清空', async () => {
  setupCatalog()
  const urls: string[] = []
  let failed = false
  vi.stubGlobal('fetch', async (url: string) => {
    if (url.includes('/assets?')) return jsonResponse([{
      id: 'a', title: '甲', mine: true, kind: 'library', state: 'TEAM', revision: 1, config: { documents: [] },
    }])
    if (!url.includes('/rag/documents')) return jsonResponse([])
    urls.push(url)
    if (url.includes('page=2')) {
      if (failed) return jsonResponse({ items: [], total: 1, totalPages: 1 })
      failed = true
      return jsonResponse({}, 503)
    }
    return jsonResponse({ items: [{ docId: 'a', displayName: 'A' }], total: 11, totalPages: 2 })
  })
  const view = mount(Libraries, { global })
  const click = async (label: string) => {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await flushPromises()
  await view.get('[aria-label="打开集合 甲"]').trigger('click')
  await flushPromises()
  await click('文档维护')
  await click('全选本页')
  const input = view.get('[aria-label="搜索租户文档"]')
  await input.setValue('new')
  await click('下一页')
  expect(view.text()).toContain('第 2 页文档加载失败')
  await click('重试本页')
  expect(urls.at(-1)).toBe(urls.at(-2))
  expect(urls.at(-1)).not.toContain('keyword')
  expect(view.text()).toContain('本页已没有文档')
  expect(view.text()).not.toContain('上传第一份文档')
  await click('上一页')
  expect(view.text()).toContain('批量加入 (1)')
  await input.setValue(' ')
  input.element.closest('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
  await flushPromises()
  expect(view.text()).toContain('批量加入 (1)')
  await input.setValue('new')
  input.element.closest('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
  await flushPromises()
  expect(view.text()).toContain('批量加入 (0)')
  expect(urls.at(-1)).toContain('keyword=new')
  view.unmount()
})

it('跨页混选按动作分别保存，取消、失败和重试均保留未处理的勾选', async () => {
  setupCatalog()
  let item = {
    id: 'lib', title: '甲', mine: true, kind: 'library', state: 'TEAM', revision: 2,
    config: { documents: ['old'] },
  }
  const writes: { expected: number; config: { documents: string[] } }[] = []
  const confirm = vi.fn(() => true)
  vi.stubGlobal('confirm', confirm)
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url.includes('/assets?')) return jsonResponse([item])
    if (url.endsWith('/assets/lib') && init?.method === 'PUT') {
      const body = JSON.parse(String(init.body))
      writes.push(body)
      if (writes.length === 2) return jsonResponse({}, 503)
      item = { ...item, config: body.config, revision: item.revision + 1 }
      return jsonResponse(item)
    }
    if (!url.includes('/rag/documents')) return jsonResponse([])
    const docId = url.includes('page=2') ? 'new' : 'old'
    return jsonResponse({ items: [{ docId, displayName: '同名手册' }], total: 11, totalPages: 2 })
  })
  const view = mount(Libraries, { global })
  const click = async (label: string) => {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await flushPromises()
  await view.get('[aria-label="打开集合 甲"]').trigger('click')
  await flushPromises()
  await click('文档维护')
  await click('全选本页')
  await click('下一页')
  await click('全选本页')
  const list = view.get('[aria-label="已勾选文档"]')
  expect(list.text()).toContain('可移出 · 同名手册 · old')
  expect(list.text()).toContain('可加入 · 同名手册 · new')
  await list.get('[aria-label="取消勾选 同名手册 new"]').trigger('click')
  expect(view.text()).toContain('批量加入 (0)')
  await click('全选本页')
  await click('批量加入 (1)')
  expect(writes[0].config.documents).toEqual(['old', 'new'])
  expect(view.text()).toContain('批量移出 (1)')
  expect(view.text()).toContain('批量加入 (0)')
  expect(confirm).toHaveBeenCalledWith(expect.stringContaining('加入 1 份'))
  confirm.mockReturnValueOnce(false)
  await click('批量移出 (1)')
  expect(writes).toHaveLength(1)
  await click('批量移出 (1)')
  expect(view.text()).toContain('503')
  await click('批量移出 (1)')
  expect(writes[2]).toEqual(writes[1])
  expect(writes[2].expected).toBe(3)
  expect(writes[2].config.documents).toEqual(['new'])
  expect(view.text()).toContain('已选 0 份')
  view.unmount()
})

it.each([
  ['成员', 'users', 'username', 'roles', 'reader'],
  ['角色', 'roles', 'name', 'scopes', 'chat'],
  ['用户组', 'groups', 'name', 'roles', 'reader'],
  ['租户', 'tenants', 'tenant', 'baseRoles', 'reader'],
])('%s详情重试只读当前对象，重读失败保留筛选和选择并阻止旧版本提交', async (title, kind, id, field, choice) => {
  setupCatalog()
  const path = '/auth/admin/' + kind
  const record = { [id]: 'sales', [field]: [choice], version: 1 }
  let reads = 0
  let lists = 0
  let writes = 0
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (init.method === 'PUT') writes++
    if (url === '/auth/me') return jsonResponse({ username: 'admin', tenant: 'demo', scopes: ['role-admin'] })
    if (url.split('?')[0] === path) {
      lists++
      return jsonResponse([record])
    }
    if (url === path + '/sales') {
      reads++
      if (reads === 1) return jsonResponse({}, 503)
      if (reads === 3) return jsonResponse({ ...record, [id]: 'other' })
      if (reads === 4) return jsonResponse({ ...record, [field]: [null] })
      return jsonResponse({ ...record, version: reads })
    }
    if (url.endsWith('/effective-permissions')) return jsonResponse({ effectiveScopes: [], sources: {} })
    return jsonResponse([{ name: choice }])
  })
  const view = mount(Access, { global, attachTo: document.body })
  const click = async (label: string) => {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  try {
    await flushPromises()
    await click(title)
    await view.get('[aria-label=选择目录记录]').setValue('sales')
    await flushPromises()
    expect(view.get('[role=alert]').text()).toContain('sales')
    expect(document.activeElement).toBe(buttonByText(view, '重试详情').element)
    await click('重试详情')
    const option = 'fieldset input[value=' + choice + ']'
    await view.get(option).setValue(false)
    const filter = view.get<HTMLInputElement>('[aria-label=筛选授权选项]')
    await filter.setValue('none')
    await click('重读详情')
    for (const error of ['选择不一致', '授权列表']) {
      expect(view.get('[role=alert]').text()).toContain(error)
      expect(filter.element.value).toBe('none')
      expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
      await click('重试详情')
    }
    expect(filter.element.value).toBe('none')
    await click('清除授权筛选')
    expect(document.activeElement).toBe(filter.element)
    expect(view.get<HTMLInputElement>(option).element.checked).toBe(false)
    expect(buttonByText(view, '确认更新').attributes('disabled')).toBeUndefined()
    expect({ lists, reads, writes }).toEqual({ lists: 1, reads: 5, writes: 0 })
  } finally {
    view.unmount()
  }
})
