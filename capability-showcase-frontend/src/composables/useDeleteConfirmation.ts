import { ref } from 'vue'
import type { DeleteScope } from '../types/api'
import { getDocument } from '../api/knowledge'
import { assertDocumentSnapshot } from '../api/documentDeletion'
import { governanceJson } from '../api/governanceTransport'
import { useAuthStore } from '../stores/auth'
import { useSessionStore } from '../stores/session'
import { useKnowledgeScope } from '../modules/rag/useKnowledgeScope'
import { useConfirmation } from '../modules/work/confirmation'
import { useAbortable } from './useAbortable'
import type { FormValues } from '../utils/validation'

interface Identity {
  tenant: string
  username: string
}

export function deleteAction(id: string, values: FormValues) {
  switch (id) {
    case 'memory.profile.clear':
      return { label: '清除全部画像', impact: '将清除该用户在此租户全部会话和作用域的长期记忆、候选及版本正文。无法撤销。' }
    case 'chat.cache.clear':
      return { label: '清空租户缓存', impact: '将清空此租户所有用户的 L1 语义响应缓存。无法撤销。' }
    case 'rag.documents.delete':
      return { label: '删除文档', impact: '将删除文档「' + values.docId + '」，该文档将无法继续用于检索。' }
    case 'async.cancel':
    case 'agent.tasks.cancel':
      return { label: '取消任务', impact: '将请求取消' + (id === 'agent.tasks.cancel' ? '智能体' : '异步') + '任务「' + values.taskId + '」。已完成的步骤不会撤销。' }
    case 'workflow.data.purge':
      return { label: '清理流程数据', impact: '将清理会话「' + values.chatId + '」的流程数据。无法撤销。' }
    default:
      return { label: '确认删除', impact: '即将执行删除操作，请核对影响范围。' }
  }
}

/** 确认只授权当前身份的这一次请求。API Key 与登录会话可同时存在，不能借用登录人的租户。 */
export function useDeleteConfirmation() {
  const session = useSessionStore()
  const auth = useAuthStore()
  const scope = useKnowledgeScope()
  const ask = useConfirmation()
  const request = useAbortable()
  const checking = ref(false)
  const issue = ref('')
  async function confirmDelete(id: string, values: FormValues = {}): Promise<DeleteScope | undefined> {
    if (checking.value || !session.hasCredential) return
    const { signal } = request.fresh()
    const started = scope.value
    let checkingDocument = false
    checking.value = true
    issue.value = ''
    try {
      const identity = session.credentialMode === 'bearer' ? auth.user :
        await governanceJson<Identity>('/auth/me', session.runContext(signal))
      if (signal.aborted || started !== scope.value) return
      if (!identity?.tenant?.trim() || !identity.username?.trim()) throw new Error()
      const { tenant, username } = identity
      const target: DeleteScope = { expectedTenant: tenant }
      const action = deleteAction(id, values)
      let detail = ''
      if (id === 'rag.documents.delete') {
        checkingDocument = true
        const docId = String(values.docId)
        const document = await getDocument(docId, 'tenant', session.runContext(signal))
        if (signal.aborted || started !== scope.value) return
        if (document?.docId !== docId || document.tenantId !== tenant || 'error' in document) throw new Error()
        const { version, uploadedAt } = document
        target.expectedDocument = { docId, version, uploadedAt }
        assertDocumentSnapshot(target.expectedDocument)
        detail = '\n版本 ' + version + ' · 上传时间 ' + uploadedAt
      }
      const accepted = await ask('租户「' + tenant + '」 · 用户「' + username + '」\n' + action.impact + detail + '\n确认' + action.label + '？', '确认' + action.label)
      if (accepted && !signal.aborted && started === scope.value) return target
    } catch {
      if (!signal.aborted && started === scope.value) {
        issue.value = checkingDocument
          ? '无法核实该租户的文档编号与版本，未删除。请检查文档或刷新列表后重试。'
          : '无法核实当前租户与用户，未执行操作。请刷新身份后重试。'
      }
    } finally {
      checking.value = false
    }
  }
  return { confirmDelete, checking, issue }
}
