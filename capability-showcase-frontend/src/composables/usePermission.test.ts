import { useWorkspacePermissions } from '../modules/work/permissions'
import { describe, it, expect, beforeEach } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import { usePermission } from './usePermission'
import { useAuthStore } from '../stores/auth'
import { useSessionStore } from '../stores/session'

beforeEach(() => setActivePinia(createPinia()))

function loginAs(scopes: string[]): void {
  const auth = useAuthStore()
  auth.accessToken = 'tok'
  auth.user = { username: 'a', tenant: 't', scopes }
}

describe('usePermission.evaluate', () => {
  it('无凭证 → need-login（不放行）', () => {
    const v = usePermission().evaluate(['chat'])
    expect(v).toMatchObject({ allowed: false, reason: 'need-login' })
  })

  it('api-key 模式 → 放行但 unknown（反应式鉴权）', () => {
    useSessionStore().setApiKey('sk')
    const v = usePermission().evaluate(['role-admin'])
    expect(v).toMatchObject({ allowed: true, reason: 'unknown-apikey' })
  })

  it('bearer 命中所需 scope → ok', () => {
    loginAs(['chat', 'role-admin'])
    expect(usePermission().evaluate(['role-admin'])).toMatchObject({ allowed: true, reason: 'ok' })
  })

  it('bearer 缺 scope → missing-scope（含缺失列表，不放行）', () => {
    loginAs(['chat'])
    const v = usePermission().evaluate(['role-admin', 'ingest'])
    expect(v.allowed).toBe(false)
    expect(v.reason).toBe('missing-scope')
    expect(v.missingScopes).toEqual(['role-admin', 'ingest'])
  })
})

describe('工作区页面权限', () => {
  it('权限变更即时更新菜单和深链，保留只读页与个人配额', () => {
    loginAs(['approve', 'ingest', 'role-admin', 'usage.read', 'agent'])
    const { available, deniedScope } = useWorkspacePermissions()
    const links = () => available.value.map((item) => item.path)
    const restricted = ['approvals', 'sources', 'review', 'quality', 'models', 'usage', 'agents']
      .map((name) => '/work/' + name)
    expect(links()).toEqual(expect.arrayContaining(restricted))
    loginAs(['chat'])
    for (const path of restricted) {
      expect(links()).not.toContain(path)
      expect(deniedScope(path.toUpperCase() + '/')).toBeTruthy()
    }
    expect(links()).toEqual(expect.arrayContaining(['/work/access', '/work/operations', '/work/libraries', '/work/studio']))
    expect(deniedScope('/m/rag/rag.upload.file')).toBe('ingest')
    loginAs(['ingest'])
    expect(deniedScope('/m/rag/rag.upload.file')).toBe('')
    expect(deniedScope('/m/rag/rag.upload.file.shared')).toBe('public-ingest')
  })
  it('使用 API Key 时不套用另一个登录身份的权限', () => {
    loginAs(['chat'])
    const { deniedScope } = useWorkspacePermissions()
    expect(deniedScope('/work/models')).toBe('role-admin')
    useSessionStore().setApiKey('fixture')
    expect(deniedScope('/work/models')).toBe('')
  })
})
