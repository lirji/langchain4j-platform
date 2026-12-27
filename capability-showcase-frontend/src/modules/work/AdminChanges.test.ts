import { mountRoutePage } from '../../test/routeHarness'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, it, expect, vi } from 'vitest'
import { buttonByText, cleanup, deferred, jsonResponse, RouterLinkStub, setupCatalog } from '../../test/interactionHarness'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import Access from './Access.vue'
import DepartmentBudget from './DepartmentBudget.vue'
import Governance from './Governance.vue'
import Notifications from './Notifications.vue'
import { checkedBudget, checkedQuota, checkedReviews, personalUsage } from './requestLimits'
import { adminImpact, sameGrants } from './directoryGrants'

const global = { stubs: { RouterLink: RouterLinkStub } }
const quota = { user: 'admin', admin: true, userLimit: 20, userUsed: 1, tenantLimit: 60, tenantUsed: 10 }
const budget = { department: 'east', admin: true, used: 4, limit: 60 }
const request = { id: 'one', author: 'alice', department: 'east', limit: 80, expected: 60, expires: Date.now() + 86400000 }
const admin = { username: 'admin', tenant: 'demo', scopes: ['role-admin'] }
const member = { username: 'alice', tenant: 'demo', roles: ['reader'], version: 1 }
const confirm = vi.fn(() => true)
async function click(view: VueWrapper, name: string) {
  await buttonByText(view, name).trigger('click')
  await flushPromises()
}
beforeEach(() => {
  setupCatalog()
  confirm.mockClear()
  vi.stubGlobal('confirm', confirm)
})
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

it('角色与用户组按权限清单识别间接管理权，不根据名称猜测，授权比较不依赖顺序', () => {
  const options = new Map([['ops', ['role-admin']], ['admin', ['chat']]])
  expect(adminImpact(['ops'], options)).toContain('role-admin')
  expect(adminImpact(['admin'], options)).toBe('')
  expect(adminImpact(['new'], options)).toContain('无法判断')
  expect(sameGrants(['a', 'b'], ['b', 'a'])).toBe(true)
  expect(sameGrants(['a', 'a'], ['a', 'b'])).toBe(false)
  expect(sameGrants([], [])).toBe(true)
})

it('授权写入中禁止跳离，冲突后取消放弃仍能看到筛选外变更', async () => {
  const pending = deferred<Response>()
  let writes = 0
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (url === '/auth/me') return jsonResponse(admin)
    if (url.includes('/users?')) return jsonResponse([member])
    if (url.endsWith('/users/alice')) return jsonResponse(member)
    if (url.endsWith('/effective-permissions')) {
      return jsonResponse({ effectiveScopes: ['chat'], sources: { chat: ['role:reader'] } })
    }
    if (init.method === 'PUT') {
      writes++
      return pending.promise
    }
    return jsonResponse([{ name: 'ops', scopes: ['role-admin'] }, { name: 'reader', scopes: ['chat'] }])
  })
  const view = await mountRoutePage(Access)
  try {
    await flushPromises()
    await click(view, '成员')
    await view.get('[aria-label=选择目录记录]').setValue('alice')
    await flushPromises()
    await view.get('input[value=ops]').setValue(true)
    await view.get('[aria-label=筛选授权选项]').setValue('reader')
    await click(view, '确认更新')
    const router = view.vm.$router
    await router.push('/other')
    expect(view.vm.$route.path).toBe('/subject')
    expect(confirm).toHaveBeenCalledTimes(1)
    pending.resolve(jsonResponse({}, 412))
    await flushPromises()
    expect(view.text()).toContain('记录已被修改')
    confirm.mockReturnValueOnce(false)
    await router.push('/other')
    expect(confirm).toHaveBeenLastCalledWith(expect.stringContaining('放弃 alice 未保存的修改'))
    expect(view.vm.$route.path).toBe('/subject')
    expect(view.text()).toContain('筛选外还有 1 项变更')
    await router.push('/other')
    expect(view.vm.$route.path).toBe('/other')
    expect(writes).toBe(1)
  } finally {
    view.unmount()
  }
})

it.each([
  ['空回执', null],
  ['其他账号', { username: 'bob' }],
  ['其他租户', { tenant: 'other' }],
  ['版本未增加', { version: 1 }],
  ['授权缺项', { roles: ['reader'] }],
  ['授权重复', { roles: ['ops', 'ops'] }],
])('授权返回%s时保留筛选外的草稿，重读同版本也更新来源', async (_, patch) => {
  let writes = 0, reads = 0
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (url === '/auth/me') return jsonResponse(admin)
    if (url.includes('/users?')) return jsonResponse([member])
    if (url.endsWith('/users/alice')) return jsonResponse(member)
    if (url.endsWith('/effective-permissions')) {
      reads++
      return jsonResponse({ effectiveScopes: ['chat'], sources: { chat: ['role:reader'] } })
    }
    if (init.method === 'PUT') {
      writes++
      return jsonResponse(patch && { ...member, version: 2, roles: ['reader', 'ops'], ...patch })
    }
    return jsonResponse([{ name: 'ops', scopes: ['role-admin'] }, { name: 'reader', scopes: ['chat'] }])
  })
  const view = await mountRoutePage(Access)
  await flushPromises()
  await click(view, '成员')
  await view.get('[aria-label=选择目录记录]').setValue('alice')
  await flushPromises()
  await view.get('input[value=ops]').setValue(true)
  await view.get('[aria-label=筛选授权选项]').setValue('reader')
  expect(view.text()).toContain('筛选外还有 1 项变更')
  await click(view, '确认更新')
  expect(confirm).toHaveBeenCalledWith(expect.stringContaining('包含目录与配额管理权限'))
  expect(view.text()).toContain('无法确认')
  expect(view.text()).not.toContain('alice 已更新')
  expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
  await click(view, '重读详情')
  expect(reads).toBe(2)
  expect(writes).toBe(1)
  expect(view.get('fieldset').text()).toContain('新增 · ops')
  view.unmount()
})

it('部门待审列表失败与缺少归属时禁止新增和复核，仅重试列表；异常回执不重发', async () => {
  let budgetReads = 0, pendingReads = 0, writes = 0
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (init.method === 'POST') {
      writes++
      return jsonResponse({ ...request, department: 'west' })
    }
    if (url.endsWith('/pending')) {
      pendingReads++
      if (pendingReads === 1) return jsonResponse({}, 503)
      return jsonResponse(pendingReads === 2 ? [{ request }] : [])
    }
    budgetReads++
    return jsonResponse(budget)
  })
  const view = mount(DepartmentBudget, { attachTo: document.body })
  await flushPromises()
  for (const reason of ['503', '数据异常']) {
    expect(view.get('[role=alert]').text()).toContain(reason)
    expect(view.find('input[type=number]').exists()).toBe(false)
    expect(view.text()).not.toContain('批准并立即生效')
    await click(view, '重试待复核申请')
  }
  expect(budgetReads).toBe(1)
  for (const value of ['3.5', '60', '-1', '100000001']) {
    await view.get('input[type=number]').setValue(value)
    expect(buttonByText(view, '申请调整').attributes('disabled')).toBeDefined()
  }
  await view.get('input[type=number]').setValue('80')
  await click(view, '申请调整')
  expect(view.text()).toContain('回执与提交内容不一致')
  expect(view.text()).not.toContain('申请已提交')
  expect(buttonByText(view, '申请调整').attributes('disabled')).toBeDefined()
  await click(view, '刷新部门预算')
  expect(writes).toBe(1)
  expect(view.get<HTMLInputElement>('input[type=number]').element.value).toBe('80')
  view.unmount()
})

it('已过期的申请不再提交，提交其他部门的决定不丢当前部门输入', async () => {
  let expired = true
  const writes: string[] = []
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (init.method === 'POST') {
      writes.push(url)
      return jsonResponse(null, 204)
    }
    if (url.endsWith('/pending')) return jsonResponse(writes.length ? [] : [
      { mine: false, request: { ...request, department: 'west', expires: expired ? 1 : request.expires } },
    ])
    return jsonResponse(budget)
  })
  const view = mount(DepartmentBudget, { attachTo: document.body })
  await flushPromises()
  await view.get('input[type=number]').setValue('99')
  await click(view, '批准')
  expect(view.text()).toContain('已到期')
  expect(confirm).not.toHaveBeenCalled()
  expired = false
  await click(view, '刷新部门预算')
  await click(view, '批准')
  expect(confirm).toHaveBeenCalledWith(expect.stringContaining('部门「west」'))
  expect(writes).toEqual(['/chat/workspace/departments/one/APPROVE'])
  expect(view.get<HTMLInputElement>('input[type=number]').element.value).toBe('99')
  view.unmount()
})

it('配额缺失和越界不显示为不限；只允许租户用量使用不可见标记；拒绝重复申请', () => {
  expect(() => personalUsage({ userUsed: 0 } as typeof quota)).toThrow()
  expect(() => checkedQuota({ ...quota, userLimit: -1 })).toThrow()
  expect(() => checkedQuota({ ...quota, tenantUsed: -1 })).not.toThrow()
  expect(() => checkedBudget(budget, 'west')).toThrow('不一致')
  const review = { mine: true, request }
  expect(() => checkedReviews([review, review])).toThrow()
  expect(() => checkedReviews([review, { mine: false, request: { ...request, id: 'two' } }])).toThrow()
})

it('用户查询错位不开放修改，错误回执阻止重复提交；租户回执可返回操作者视图', async () => {
  let writes = 0, limit = 60
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (init.method === 'PUT') {
      writes++
      if (writes === 1) return jsonResponse({ ...quota, userLimit: 45 })
      limit = 45
      return jsonResponse({ ...quota, tenantLimit: limit })
    }
    if (url.includes('/quota?')) return jsonResponse({
      ...quota, user: url.endsWith('alice') ? 'alice' : 'admin', tenantLimit: limit,
    })
    if (url.endsWith('/departments')) return jsonResponse(budget)
    return jsonResponse([])
  })
  const view = mount(Governance, { global, attachTo: document.body })
  await click(view, '配额管理')
  const query = async (user: string) => {
    await view.get('#quota input[maxlength]').setValue(user)
    await click(view, '查询用户')
  }
  await query('bob')
  expect(view.get('#quota').text()).toContain('用户与查询不一致')
  expect(view.find('#quota input[type=number]').exists()).toBe(false)
  await query('alice')
  await view.get('#quota input[type=number]').setValue(45)
  await click(view, '修改 alice 配额')
  expect(view.text()).toContain('无法确认用户')
  expect(view.text()).not.toContain('已保存')
  expect(buttonByText(view, '修改租户配额').attributes('disabled')).toBeDefined()
  await click(view, '刷新配额')
  expect(writes).toBe(1)
  await click(view, '修改租户配额')
  expect(view.text()).toContain('当前租户的配额已保存')
  expect(confirm).toHaveBeenLastCalledWith(expect.stringContaining('60 → 45'))
  expect(writes).toBe(2)
  view.unmount()
})

it('普通成员通知不因部门响应的管理标志而读取复核队列', async () => {
  useSessionStore().setApiKey('')
  useAuthStore().accessToken = 'test'
  useAuthStore().user = { username: 'member', tenant: 'demo', scopes: ['chat'] }
  const calls = vi.fn(async (url: string) => {
    if (url.endsWith('/quota')) return jsonResponse({ ...quota, userUsed: null })
    if (url.endsWith('/departments')) return jsonResponse(budget)
    return jsonResponse([])
  })
  vi.stubGlobal('fetch', calls)
  const view = mount(Notifications, { global })
  await flushPromises()
  expect(calls.mock.calls.some(([path]) => path.endsWith('/pending'))).toBe(false)
  expect(view.text()).toContain('个人请求配额数据不完整')
  view.unmount()
})

it('身份缺少权限或目录标识重复时不开放编辑，刷新有效身份后可继续查询', async () => {
  let ok = false
  vi.stubGlobal('fetch', async (url: string) => {
    if (url === '/auth/me') return jsonResponse(ok ? admin : { ...admin, scopes: 'role-admin' })
    return jsonResponse([member, { ...member, tenant: 'other' }])
  })
  const view = await mountRoutePage(Access)
  await flushPromises()
  expect(view.text()).toContain('身份或权限清单不完整')
  expect(view.find('nav').exists()).toBe(false)
  ok = true
  await click(view, '刷新身份')
  await click(view, '成员')
  expect(view.text()).toContain('目录记录缺少唯一标识')
  expect(view.find('[aria-label=选择目录记录]').exists()).toBe(false)
  view.unmount()
})

it('重读时成员已转入其他租户，旧草稿不能套用新版本', async () => {
  let moved = false
  const calls = vi.fn(async (url: string, _init: RequestInit) => {
    if (url === '/auth/me') return jsonResponse(admin)
    if (url.includes('/users?')) return jsonResponse([member])
    if (url.endsWith('/users/alice')) return jsonResponse(moved ? { ...member, tenant: 'other', version: 2 } : member)
    if (url.endsWith('/effective-permissions')) return jsonResponse({ effectiveScopes: [], sources: {} })
    return jsonResponse([{ name: 'reader', scopes: ['chat'] }])
  })
  vi.stubGlobal('fetch', calls)
  const view = await mountRoutePage(Access)
  await flushPromises()
  await click(view, '成员')
  await view.get('[aria-label=选择目录记录]').setValue('alice')
  await flushPromises()
  await view.get('input[value=reader]').setValue(false)
  moved = true
  await click(view, '重读详情')
  expect(view.text()).toContain('成员所属租户或身份已变化')
  expect(view.get('fieldset').text()).toContain('移除 · reader')
  expect(buttonByText(view, '确认更新').attributes('disabled')).toBeDefined()
  expect(calls.mock.calls.every(([, init]) => init.method === 'GET')).toBe(true)
  view.unmount()
})
