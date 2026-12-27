import { computed } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { menus } from './menus'

export const scopeNames: Record<string, string> = {
  approve: '流程审批',
  'role-admin': '目录与配额管理',
  'usage.read': '用量与报表',
  chat: '对话',
  ingest: '知识入库',
  agent: '智能体',
  channel: '渠道',
  eval: '评测',
  vision: '视觉',
  voice: '语音',
  analytics: '分析',
  'public-ingest': '公共知识入库',
}

// 仅登记整页需要的权限。运营页仍提供个人配额，配置列表与知识集合也可只读浏览。
export const pageScopes = new Map([
  ['/work/sources', 'ingest'],
  ['/work/review', 'ingest'],
  ['/work/quality', 'ingest'],
  ['/work/approvals', 'approve'],
  ['/work/agents', 'agent'],
  ['/work/usage', 'usage.read'],
  ['/work/models', 'role-admin'],
  ['/m/rag/rag.upload.file', 'ingest'],
  ['/m/rag/rag.upload.file.shared', 'public-ingest'],
  ['/m/rag/rag.upload.json', 'ingest'],
  ['/m/rag/rag.upload.json.shared', 'public-ingest'],
])

export function useWorkspacePermissions() {
  const auth = useAuthStore()
  const session = useSessionStore()
  // 仅 Bearer 会话具备可预判的权限。API Key 不继承后台登录账号的权限，最终由服务端裁决。
  function can(scope: string) {
    return session.credentialMode !== 'bearer' || auth.hasScope(scope)
  }
  function deniedScope(path: string) {
    const required = pageScopes.get(path.replace(/\/$/, '').toLowerCase())
    return required && !can(required) ? required : ''
  }
  const available = computed(() => menus.filter((menu) => !deniedScope(menu.path)))
  return { can, deniedScope, available }
}
