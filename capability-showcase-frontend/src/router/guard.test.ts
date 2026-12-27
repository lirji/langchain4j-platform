import { describe, it, expect } from 'vitest'
import type { RouteLocationNormalized } from 'vue-router'
import {
  resolveAuthNavigation,
  resolveRouteAccess,
  resolveScrollBehavior,
  sanitizeRedirect,
  type RouteAccessContext,
} from './index'

/** 构造守卫入参（只取用到的字段）。 */
function to(partial: Record<string, unknown>): Pick<RouteLocationNormalized, 'name' | 'fullPath' | 'meta' | 'query'> {
  return {
    name: undefined,
    fullPath: '/',
    meta: {},
    query: {},
    ...partial,
  } as unknown as Pick<RouteLocationNormalized, 'name' | 'fullPath' | 'meta' | 'query'>
}

describe('sanitizeRedirect', () => {
  it('接受站内绝对路径', () => {
    expect(sanitizeRedirect('/m/agent/agent.run')).toBe('/m/agent/agent.run')
  })
  it('拒绝开放重定向与非法值', () => {
    expect(sanitizeRedirect('//evil.com')).toBeNull()
    expect(sanitizeRedirect('http://evil.com')).toBeNull()
    expect(sanitizeRedirect('/\\evil')).toBeNull()
    expect(sanitizeRedirect('/ok\u0000bad')).toBeNull()
    expect(sanitizeRedirect('')).toBeNull()
    expect(sanitizeRedirect(123)).toBeNull()
    expect(sanitizeRedirect(undefined)).toBeNull()
  })
})

describe('resolveAuthNavigation', () => {
  it('未强制登录一律放行（回滚/纯 api-key 模式）', () => {
    expect(
      resolveAuthNavigation(to({ name: 'overview' }), { isAuthenticated: false, requireLogin: false }),
    ).toBe(true)
  })

  it('未登录访问受保护路由 → 跳 /login 带 redirect', () => {
    expect(
      resolveAuthNavigation(to({ name: 'module', fullPath: '/m/agent' }), {
        isAuthenticated: false,
        requireLogin: true,
      }),
    ).toEqual({ name: 'login', query: { redirect: '/m/agent' } })
  })

  it('未登录访问 public 页放行', () => {
    expect(
      resolveAuthNavigation(to({ name: 'login', meta: { public: true } }), {
        isAuthenticated: false,
        requireLogin: true,
      }),
    ).toBe(true)
  })

  it('已登录访问受保护路由放行', () => {
    expect(
      resolveAuthNavigation(to({ name: 'overview' }), { isAuthenticated: true, requireLogin: true }),
    ).toBe(true)
  })

  it('已登录访问 /login → 回 redirect 深链', () => {
    expect(
      resolveAuthNavigation(to({ name: 'login', meta: { public: true }, query: { redirect: '/m/rag' } }), {
        isAuthenticated: true,
        requireLogin: true,
      }),
    ).toBe('/m/rag')
  })

  it('已登录访问 /login 无 redirect → 首页', () => {
    expect(
      resolveAuthNavigation(to({ name: 'login', meta: { public: true } }), {
        isAuthenticated: true,
        requireLogin: true,
      }),
    ).toEqual({ path: '/' })
  })

  it('已登录 /login 的 redirect 为开放重定向 → 忽略回首页', () => {
    expect(
      resolveAuthNavigation(to({ name: 'login', meta: { public: true }, query: { redirect: '//evil' } }), {
        isAuthenticated: true,
        requireLogin: true,
      }),
    ).toEqual({ path: '/' })
  })
})

describe('resolveRouteAccess（组合守卫：登录层 + register 门禁）', () => {
  const base: RouteAccessContext = {
    isAuthenticated: true,
    requireLogin: true,
    registrationEnabled: null,
  }
  const ctx = (p: Partial<RouteAccessContext> = {}): RouteAccessContext => ({ ...base, ...p })

  it('注册开关和已有登录态都保留合法的站内深链', () => {
    const redirect = '/work/tasks?id=t-1#detail'
    const register = to({ name: 'register', meta: { public: true }, query: { redirect } })
    expect(resolveRouteAccess(register, ctx({ isAuthenticated: false }))).toEqual({ name: 'login', query: { redirect } })
    expect(resolveRouteAccess(register, ctx())).toBe(redirect)
  })

  it.each(['//example.com', '/login?redirect=/work/tasks', '/register/', '/\\outside'])(
    '注册不转发外部或循环地址 %s', redirect => {
      const register = to({ name: 'register', meta: { public: true }, query: { redirect } })
      expect(resolveRouteAccess(register, ctx({ isAuthenticated: false }))).toEqual({ name: 'login' })
      expect(resolveRouteAccess(register, ctx())).toEqual({ path: '/' })
    },
  )

  it('/register：registrationEnabled=true 未登录 → 放行', () => {
    expect(
      resolveRouteAccess(to({ name: 'register', meta: { public: true } }), ctx({ isAuthenticated: false, registrationEnabled: true })),
    ).toBe(true)
  })

  it('/register：registrationEnabled=false 或 null → 回 /login（fail-closed）', () => {
    expect(
      resolveRouteAccess(to({ name: 'register', meta: { public: true } }), ctx({ isAuthenticated: false, registrationEnabled: false })),
    ).toEqual({ name: 'login' })
    expect(
      resolveRouteAccess(to({ name: 'register', meta: { public: true } }), ctx({ isAuthenticated: false, registrationEnabled: null })),
    ).toEqual({ name: 'login' })
  })

  it('/register：已登录 → 回首页', () => {
    expect(
      resolveRouteAccess(to({ name: 'register', meta: { public: true } }), ctx({ registrationEnabled: true })),
    ).toEqual({ path: '/' })
  })

  it('普通已登录路由 → 放行', () => {
    expect(resolveRouteAccess(to({ name: 'overview' }), ctx())).toBe(true)
  })
})

describe('resolveScrollBehavior', () => {
  it('同模块工作台内切能力不滚回顶部', () => {
    expect(
      resolveScrollBehavior(
        { name: 'capability', params: { moduleId: 'rag', capId: 'rag.upload.file' } },
        { name: 'module', params: { moduleId: 'rag' } },
      ),
    ).toBe(false)
    expect(
      resolveScrollBehavior(
        { name: 'capability', params: { moduleId: 'rag', capId: 'rag.graph.query' } },
        { name: 'capability', params: { moduleId: 'rag', capId: 'rag.upload.file' } },
      ),
    ).toBe(false)
  })

  it('跨模块或回总览仍归顶', () => {
    expect(
      resolveScrollBehavior(
        { name: 'capability', params: { moduleId: 'chat', capId: 'chat.extract' } },
        { name: 'module', params: { moduleId: 'rag' } },
      ),
    ).toEqual({ top: 0 })
    expect(
      resolveScrollBehavior({ name: 'overview', params: {} }, { name: 'module', params: { moduleId: 'rag' } }),
    ).toEqual({ top: 0 })
  })
})
